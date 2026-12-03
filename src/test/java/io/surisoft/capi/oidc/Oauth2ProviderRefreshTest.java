package io.surisoft.capi.oidc;

import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.proc.DefaultJWTProcessor;
import com.sun.net.httpserver.HttpServer;
import io.surisoft.capi.utils.TestJwts;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** Keys follow the identity provider: rotation, removal, outages, and the optional iss/aud checks. */
class Oauth2ProviderRefreshTest {

    private static final RSAKey KEY_A = TestJwts.newKey();
    private static final RSAKey KEY_B = TestJwts.newKey();
    private static final long HOUR = 3_600_000;

    private HttpServer idp;
    private final AtomicReference<String> jwks = new AtomicReference<>();
    private final AtomicInteger status = new AtomicInteger(200);
    private final AtomicInteger fetches = new AtomicInteger();
    private String endpoint;
    private Oauth2Provider provider;

    @BeforeEach
    void startIdp() throws Exception {
        idp = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        idp.createContext("/certs", exchange -> {
            fetches.incrementAndGet();
            byte[] body = jwks.get().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status.get(), body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        idp.start();
        endpoint = "http://127.0.0.1:" + idp.getAddress().getPort() + "/certs";
        serve(KEY_A);
    }

    @AfterEach
    void stopIdp() {
        if (provider != null) {
            provider.close();
        }
        idp.stop(0);
    }

    private void serve(RSAKey... keys) {
        jwks.set(new JWKSet(List.of(keys)).toPublicJWKSet().toString());
    }

    private DefaultJWTProcessor<SecurityContext> start(List<String> issuers, List<String> audiences, long refreshMs) {
        provider = new Oauth2Provider(List.of(endpoint), issuers, audiences, refreshMs);
        return provider.getJwtProcessor(null).get(0);
    }

    private static boolean accepts(DefaultJWTProcessor<SecurityContext> processor, String token) {
        try {
            processor.process(token, null);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static String token(RSAKey key, String issuer, List<String> audience) {
        JWTClaimsSet.Builder claims = new JWTClaimsSet.Builder().subject("alice")
                .expirationTime(new Date(System.currentTimeMillis() + 300_000));
        if (issuer != null) {
            claims.issuer(issuer);
        }
        if (audience != null) {
            claims.audience(audience);
        }
        return TestJwts.sign(key, claims.build());
    }

    @Test
    void rotatedKey_isPickedUpWithoutARestart() throws Exception {
        DefaultJWTProcessor<SecurityContext> processor = start(null, null, HOUR);
        String signedWithB = TestJwts.token(KEY_B, "alice", 300);
        serve(KEY_A, KEY_B);

        assertFalse(accepts(processor, signedWithB), "the token naming the new key is refused, not held");
        long deadline = System.currentTimeMillis() + 5_000;
        while (!accepts(processor, signedWithB) && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        assertTrue(accepts(processor, signedWithB), "an unknown kid triggers an early refresh");
        assertTrue(provider.getLoadedKeyIds().get(endpoint).contains(KEY_B.getKeyID()));
    }

    @Test
    void unknownKids_refreshAtMostOncePerCooldown() throws Exception {
        DefaultJWTProcessor<SecurityContext> processor = start(null, null, HOUR);
        String unknown = TestJwts.token(KEY_B, "alice", 300);
        int before = fetches.get();
        for (int i = 0; i < 50; i++) {
            accepts(processor, unknown);
        }
        Thread.sleep(300);
        assertEquals(before + 1, fetches.get(), "a flood of unknown kids must not become a flood of fetches");
    }

    @Test
    void removedKey_stopsBeingTrusted() {
        DefaultJWTProcessor<SecurityContext> processor = start(null, null, HOUR);
        String signedWithA = TestJwts.token(KEY_A, "alice", 300);
        assertTrue(accepts(processor, signedWithA));

        serve(KEY_B);
        provider.refresh(endpoint);

        assertFalse(accepts(processor, signedWithA), "a key the provider removed is no longer trusted");
    }

    @Test
    void failedRefresh_keepsTheCurrentKeys() {
        DefaultJWTProcessor<SecurityContext> processor = start(null, null, HOUR);
        String signedWithA = TestJwts.token(KEY_A, "alice", 300);

        status.set(500);
        provider.refresh(endpoint);
        jwks.set("not json");
        status.set(200);
        provider.refresh(endpoint);

        assertTrue(accepts(processor, signedWithA), "an outage or a bad answer must not drop working keys");
    }

    @Test
    void endpointDownAtStartup_recoversOnRefresh() {
        status.set(503);
        DefaultJWTProcessor<SecurityContext> processor = start(null, null, HOUR);
        String signedWithA = TestJwts.token(KEY_A, "alice", 300);
        assertFalse(accepts(processor, signedWithA));
        assertEquals(List.of(), provider.getLoadedKeyIds().get(endpoint));

        status.set(200);
        provider.refresh(endpoint);

        assertTrue(accepts(processor, signedWithA), "used to need a restart");
    }

    @Test
    void refreshOff_fetchesOnlyAtStartup() throws Exception {
        DefaultJWTProcessor<SecurityContext> processor = start(null, null, 0);
        int afterStartup = fetches.get();
        accepts(processor, TestJwts.token(KEY_B, "alice", 300));
        Thread.sleep(300);
        assertEquals(afterStartup, fetches.get(), "keysRefreshInterval: 0 keeps the old fetch-once behaviour");
    }

    @Test
    void noClaimRules_acceptAnyIssuerAndAudience() {
        DefaultJWTProcessor<SecurityContext> processor = start(null, null, 0);
        assertTrue(accepts(processor, token(KEY_A, "https://other", List.of("other-client"))));
        assertTrue(accepts(processor, token(KEY_A, null, null)));
    }

    @Test
    void issuers_onlyAcceptedIssuersPass() {
        DefaultJWTProcessor<SecurityContext> processor = start(List.of("https://idp/realms/a"), null, 0);
        assertTrue(accepts(processor, token(KEY_A, "https://idp/realms/a", null)));
        assertFalse(accepts(processor, token(KEY_A, "https://idp/realms/b", null)));
        assertFalse(accepts(processor, token(KEY_A, null, null)), "no iss at all is refused");
    }

    @Test
    void audiences_oneAcceptedValueIsEnough() {
        DefaultJWTProcessor<SecurityContext> processor = start(null, List.of("capi"), 0);
        assertTrue(accepts(processor, token(KEY_A, null, List.of("account", "capi"))));
        assertFalse(accepts(processor, token(KEY_A, null, List.of("another-client"))),
                "another client's token (or an ID token) is refused");
        assertFalse(accepts(processor, token(KEY_A, null, null)), "no aud at all is refused");
    }

    @Test
    void expiry_isStillChecked_withClaimRules() {
        DefaultJWTProcessor<SecurityContext> processor = start(List.of("https://idp/realms/a"), List.of("capi"), 0);
        JWTClaimsSet expired = new JWTClaimsSet.Builder().subject("alice").issuer("https://idp/realms/a")
                .audience("capi").expirationTime(new Date(System.currentTimeMillis() - 600_000)).build();
        assertFalse(accepts(processor, TestJwts.sign(KEY_A, expired)));
    }
}
