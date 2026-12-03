package io.surisoft.capi.oidc;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSelector;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.JWSVerificationKeySelector;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.proc.BadJWTException;
import com.nimbusds.jwt.proc.DefaultJWTClaimsVerifier;
import com.nimbusds.jwt.proc.DefaultJWTProcessor;
import io.surisoft.capi.configuration.CapiSslContextHolder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.text.ParseException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The JWT processors for the configured JWKS endpoints, one per endpoint.
 *
 * <p>Keys are refreshed in the background: every {@code keysRefreshInterval}, and early when a token
 * names a key id the current set does not hold (at most once per {@link #UNKNOWN_KID_COOLDOWN_MS}
 * per endpoint). Verification only ever reads the current set, so it never waits on the identity
 * provider: the token that triggered an early refresh is refused, and the next one after the
 * refresh is accepted. A failed refresh keeps the last set that loaded. Before, keys were fetched
 * once at startup, so a rotated key was rejected and a removed key stayed trusted until a restart.
 *
 * <p>When {@code issuers} or {@code audiences} are configured, a token must also carry an accepted
 * {@code iss}, and an {@code aud} with at least one accepted value. Unset, any token signed by a
 * configured key is accepted, as before.
 */
public class Oauth2Provider {

    private static final Logger log = LoggerFactory.getLogger(Oauth2Provider.class);

    public static final long DEFAULT_REFRESH_INTERVAL_MS = 300_000;
    static final long UNKNOWN_KID_COOLDOWN_MS = 30_000;

    private final List<String> providerKeys;
    private final Set<String> issuers;
    private final Set<String> audiences;
    private final long refreshIntervalMs;

    private List<DefaultJWTProcessor<SecurityContext>> jwtProcessorList;
    private CapiSslContextHolder capiSslContextHolder;
    private ScheduledExecutorService refresher;
    private final Map<String, AtomicReference<JWKSet>> keySets = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> lastEarlyRefresh = new ConcurrentHashMap<>();
    /**
     * Per configured JWKS endpoint, the key ids currently loaded (empty = nothing loaded). Published
     * on /info/capi, so a node that could not reach the identity provider is visible.
     */
    private final Map<String, List<String>> loadedKeyIds = Collections.synchronizedMap(new LinkedHashMap<>());

    public Oauth2Provider(List<String> providerKeys) {
        this(providerKeys, null, null, DEFAULT_REFRESH_INTERVAL_MS);
    }

    /**
     * @param refreshIntervalMs how often keys are re-fetched; {@code 0} or less fetches them once,
     *                          at startup, and never again (the behaviour before 2.25.8)
     */
    public Oauth2Provider(List<String> providerKeys, List<String> issuers, List<String> audiences, long refreshIntervalMs) {
        this.providerKeys = providerKeys;
        this.issuers = issuers == null ? Set.of() : Set.copyOf(issuers);
        this.audiences = audiences == null ? Set.of() : Set.copyOf(audiences);
        this.refreshIntervalMs = refreshIntervalMs;
    }

    public List<DefaultJWTProcessor<SecurityContext>> getJwtProcessor(CapiSslContextHolder capiSslContextHolder) {
        log.info("Starting CAPI JWT Processor");
        this.capiSslContextHolder = capiSslContextHolder;
        jwtProcessorList = new ArrayList<>();
        for (String jwkEndpoint : providerKeys) {
            AtomicReference<JWKSet> keySet = new AtomicReference<>(new JWKSet());
            keySets.put(jwkEndpoint, keySet);
            lastEarlyRefresh.put(jwkEndpoint, new AtomicLong());
            try {
                JWKSet loaded = fetch(jwkEndpoint);
                if (loaded != null) {
                    keySet.set(loaded);
                    loadedKeyIds.put(jwkEndpoint, keyIdsOf(loaded));
                } else {
                    // Refused until a refresh succeeds (or until CAPI restarts, with refresh off).
                    loadedKeyIds.put(jwkEndpoint, List.of());
                }
            } catch (URISyntaxException | InterruptedException | IOException | ParseException e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                throw new RuntimeException(e);
            }
            jwtProcessorList.add(processorFor(jwkEndpoint, keySet));
        }
        if (!issuers.isEmpty() || !audiences.isEmpty()) {
            log.info("JWT claims checked: issuers {}, audiences {}",
                    issuers.isEmpty() ? "any" : issuers, audiences.isEmpty() ? "any" : audiences);
        }
        startRefreshing();
        return jwtProcessorList;
    }

    private DefaultJWTProcessor<SecurityContext> processorFor(String jwkEndpoint, AtomicReference<JWKSet> keySet) {
        JWKSource<SecurityContext> source = (JWKSelector selector, SecurityContext context) -> {
            List<JWK> matches = selector.select(keySet.get());
            if (matches.isEmpty()) {
                refreshEarly(jwkEndpoint);
            }
            return matches;
        };
        DefaultJWTProcessor<SecurityContext> processor = new DefaultJWTProcessor<>();
        processor.setJWSKeySelector(new JWSVerificationKeySelector<>(JWSAlgorithm.RS256, source));
        if (!issuers.isEmpty() || !audiences.isEmpty()) {
            processor.setJWTClaimsSetVerifier(new IssuerAudienceVerifier(issuers, audiences));
        }
        return processor;
    }

    private void startRefreshing() {
        if (refreshIntervalMs <= 0 || providerKeys.isEmpty()) {
            return;
        }
        refresher = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "capi-jwks-refresh");
            thread.setDaemon(true);
            return thread;
        });
        refresher.scheduleWithFixedDelay(() -> providerKeys.forEach(this::refresh),
                refreshIntervalMs, refreshIntervalMs, TimeUnit.MILLISECONDS);
    }

    /** Never blocks the caller (a request thread): hands the fetch to the refresh thread. */
    private void refreshEarly(String jwkEndpoint) {
        AtomicLong last = lastEarlyRefresh.get(jwkEndpoint);
        if (refresher == null || last == null) {
            return;
        }
        long now = System.currentTimeMillis();
        long previous = last.get();
        if (now - previous >= UNKNOWN_KID_COOLDOWN_MS && last.compareAndSet(previous, now)) {
            refresher.execute(() -> refresh(jwkEndpoint));
        }
    }

    /** Fetches one endpoint and swaps its keys in; on any failure keeps the keys it has. */
    void refresh(String jwkEndpoint) {
        AtomicReference<JWKSet> keySet = keySets.get(jwkEndpoint);
        if (keySet == null) {
            return;
        }
        try {
            JWKSet loaded = fetch(jwkEndpoint);
            if (loaded == null) {
                return;
            }
            List<String> before = keyIdsOf(keySet.get());
            List<String> after = keyIdsOf(loaded);
            keySet.set(loaded);
            loadedKeyIds.put(jwkEndpoint, after);
            if (!before.equals(after)) {
                log.info("JWKS {} keys changed: {} -> {}", jwkEndpoint, before, after);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.warn("JWKS {} refresh failed, keeping the current keys: {}", jwkEndpoint, e.getMessage());
        }
    }

    /** The endpoint's key set, or null when it answered with something other than 200. */
    private JWKSet fetch(String jwkEndpoint) throws URISyntaxException, IOException, InterruptedException, ParseException {
        HttpClient.Builder httpClientBuilder = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10));
        if (capiSslContextHolder != null) {
            httpClientBuilder.sslContext(capiSslContextHolder.getSslContext());
        }
        HttpRequest request = HttpRequest.newBuilder().uri(new URI(jwkEndpoint)).timeout(Duration.ofSeconds(30)).build();
        try (HttpClient httpClient = httpClientBuilder.build()) {
            HttpResponse<InputStream> response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream body = response.body()) {
                if (response.statusCode() != 200) {
                    log.warn("JWKS endpoint {} returned HTTP {}; its keys are NOT (re)loaded", jwkEndpoint, response.statusCode());
                    return null;
                }
                return JWKSet.load(body);
            }
        }
    }

    /** Configured JWKS endpoint -> key ids loaded from it (empty when nothing has loaded). */
    public Map<String, List<String>> getLoadedKeyIds() {
        synchronized (loadedKeyIds) {
            return Collections.unmodifiableMap(new LinkedHashMap<>(loadedKeyIds));
        }
    }

    /** Sorted key ids; a key without a kid is identified by its RFC 7638 thumbprint. */
    static List<String> keyIdsOf(JWKSet jwkSet) {
        List<String> ids = new ArrayList<>();
        for (JWK jwk : jwkSet.getKeys()) {
            if (jwk.getKeyID() != null) {
                ids.add(jwk.getKeyID());
            } else {
                try {
                    ids.add("thumbprint:" + jwk.computeThumbprint());
                } catch (com.nimbusds.jose.JOSEException e) {
                    ids.add("unidentified-key");
                }
            }
        }
        Collections.sort(ids);
        return ids;
    }

    public List<DefaultJWTProcessor<SecurityContext>> getJwtProcessorList() {
        return jwtProcessorList;
    }

    /** Stops the background refresh. */
    public void close() {
        if (refresher != null) {
            refresher.shutdownNow();
        }
    }

    /**
     * The default checks (expiry, not-before), plus: {@code iss} among the accepted issuers and
     * {@code aud} holding at least one accepted audience, each only when configured.
     */
    static final class IssuerAudienceVerifier extends DefaultJWTClaimsVerifier<SecurityContext> {
        private final Set<String> issuers;

        IssuerAudienceVerifier(Set<String> issuers, Set<String> audiences) {
            super(audiences.isEmpty() ? null : audiences, null, requiredClaims(issuers, audiences), null);
            this.issuers = issuers;
        }

        private static Set<String> requiredClaims(Set<String> issuers, Set<String> audiences) {
            Set<String> required = new HashSet<>();
            if (!issuers.isEmpty()) {
                required.add("iss");
            }
            if (!audiences.isEmpty()) {
                required.add("aud");
            }
            return required;
        }

        @Override
        public void verify(JWTClaimsSet claimsSet, SecurityContext context) throws BadJWTException {
            super.verify(claimsSet, context);
            if (!issuers.isEmpty() && !issuers.contains(claimsSet.getIssuer())) {
                throw new BadJWTException("JWT issuer not accepted");
            }
        }
    }
}
