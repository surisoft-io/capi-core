package io.surisoft.capi.utils;

import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.proc.DefaultJWTProcessor;
import io.surisoft.capi.configuration.CAPIConfiguration;
import io.surisoft.capi.configuration.CapiSslContextHolder;
import io.surisoft.capi.exception.HttpErrorHandler;
import io.surisoft.capi.exception.CapiUndertowException;
import io.surisoft.capi.schema.HttpProtocol;
import io.surisoft.capi.schema.Service;
import io.surisoft.capi.schema.WebsocketClient;
import io.surisoft.capi.undertow.CAPILoadBalancerProxyClient;
import io.surisoft.capi.undertow.CAPIProxyHandler;
import io.undertow.protocols.ssl.UndertowXnioSsl;
import io.undertow.server.HttpHandler;
import io.undertow.server.HttpServerExchange;
import io.undertow.server.handlers.ResponseCodeHandler;
import io.undertow.util.HeaderValues;
import io.undertow.util.HttpString;
import io.undertow.util.Headers;
import jakarta.annotation.Nullable;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xnio.OptionMap;
import org.xnio.Xnio;
import org.xnio.ssl.XnioSsl;

import java.net.MalformedURLException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public class WebsocketUtils {

    private static final Logger log = LoggerFactory.getLogger(WebsocketUtils.class);
    private final List<DefaultJWTProcessor<SecurityContext>> defaultJWTProcessor;
    @Nullable
    private final CapiSslContextHolder capiSslContextHolder;
    private volatile XnioSsl xnioSsl;
    private final CAPIConfiguration.Websocket websocketConfiguration;
    private final CAPILoadBalancerProxyClient.PoolSettings poolSettings;
    private volatile CorsPolicy corsPolicy = CorsPolicy.denyAll();
    private volatile boolean corsEnabled;

    public WebsocketUtils(CAPIConfiguration.Websocket websocketConfiguration,
                          List<DefaultJWTProcessor<SecurityContext>> defaultJWTProcessor,
                          @Nullable CapiSslContextHolder capiSslContextHolder) {
        this(websocketConfiguration, defaultJWTProcessor, capiSslContextHolder, CAPILoadBalancerProxyClient.PoolSettings.DEFAULTS);
    }

    public WebsocketUtils(CAPIConfiguration.Websocket websocketConfiguration,
                          List<DefaultJWTProcessor<SecurityContext>> defaultJWTProcessor,
                          @Nullable CapiSslContextHolder capiSslContextHolder,
                          CAPILoadBalancerProxyClient.PoolSettings poolSettings) {
        this.websocketConfiguration = websocketConfiguration;
        this.defaultJWTProcessor = defaultJWTProcessor;
        this.capiSslContextHolder = capiSslContextHolder;
        this.poolSettings = poolSettings;

        if(capiSslContextHolder != null && capiSslContextHolder.getSslContext() != null) {
            this.xnioSsl = createXnioSsl(capiSslContextHolder.getSslContext());
        }
    }

    public HttpHandler createClientHttpHandler(WebsocketClient webSocketClient, Service service, HttpErrorHandler httpErrorHandler) {
        int globalTimeoutMs = websocketConfiguration != null && websocketConfiguration.getResponseTimeout() > 0
                ? websocketConfiguration.getResponseTimeout()
                : 180000;
        return createClientHttpHandler(webSocketClient, service, httpErrorHandler, globalTimeoutMs);
    }

    public HttpHandler createClientHttpHandler(WebsocketClient webSocketClient, Service service, HttpErrorHandler httpErrorHandler, int globalTimeoutMs) {
        int timeout = service.getServiceMeta().getResponseTimeout() > 0
                ? service.getServiceMeta().getResponseTimeout()
                : globalTimeoutMs;

        CAPILoadBalancerProxyClient loadBalancingProxyClient = new CAPILoadBalancerProxyClient();
        loadBalancingProxyClient.applyPoolSettings(poolSettings);
        webSocketClient.getMappingList().forEach((m) -> {
            String scheme = service.getServiceMeta().getScheme() == null ? HttpProtocol.HTTP.getProtocol() : service.getServiceMeta().getScheme();
            if(xnioSsl != null) {
                loadBalancingProxyClient.addHost(URI.create(scheme + "://" + m.getHostname() + ":" + m.getPort()), null, xnioSsl,
                        BackendTls.withHostnameVerification(OptionMap.EMPTY));
            } else {
                loadBalancingProxyClient.addHost(URI.create(scheme + "://" + m.getHostname() + ":" + m.getPort()));
            }
        });
        CAPIProxyHandler.Builder builder = CAPIProxyHandler.builder()
                .setProxyClient(loadBalancingProxyClient)
                .setMaxRequestTime(timeout)
                .setConnectTimeout(poolSettings.connectTimeoutMs())
                .setNext(ResponseCodeHandler.HANDLE_404);
        if (httpErrorHandler != null) {
            builder.setHttpErrorHandler(httpErrorHandler);
        }
        return builder.build();
    }

    /**
     * The path to forward to the backend: {@code rawPath} — the request URI as received, still
     * percent-encoded — with the CAPI context and the service id removed as one literal prefix, and
     * the root context prepended when one is set.
     *
     * <p>Two earlier mistakes are what this shape avoids. It used to work on the <em>decoded</em>
     * path, so {@code %0d%0a} reached the backend as a real CR LF and split the request; and it removed
     * the service id with {@code replaceAll}, a regular expression applied anywhere in the path, so
     * {@code /actu/svc/grpator} became {@code /actuator} after the blocklist had passed it. REST
     * builds its forward path the same way ({@code RestGateway.normalizePathForForwarding}).
     *
     * @return the forward path, or null when {@code rawPath} does not start with the prefix as whole
     *         segments — the prefix itself was percent-encoded, so the path that was routed and
     *         authorized is not the one that would be sent; the caller refuses it with 400
     */
    @Nullable
    public String normalizePathForForwarding(WebsocketClient websocketClient, String rawPath) {
        String context = normalizeCapiContextPath();
        String prefix = (context.equals("/") ? "" : context) + websocketClient.getServiceId();
        if (rawPath == null || !rawPath.startsWith(prefix)) {
            return null;
        }
        String remainder = rawPath.substring(prefix.length());
        if (!remainder.isEmpty() && remainder.charAt(0) != '/') {
            return null; // /capi/svc/grpX is not under /capi/svc/grp
        }
        if (websocketClient.getRootContext() != null && !websocketClient.getRootContext().isEmpty()) {
            return websocketClient.getRootContext() + remainder;
        }
        return remainder;
    }

    public String normalizeBaseContextName() {
        return websocketConfiguration.getContextPath().replaceAll("/", "").replaceAll("\\*", "");
    }

    public String getWebclientId(String originalRequest) {
        String[] pathParts = originalRequest.split("/");
        if(pathParts.length < 4) {
            return null;
        }
        if(!pathParts[1].equals(normalizeBaseContextName())) {
            return null;
        }
        return  "/" + pathParts[2] + "/" + pathParts[3];
    }

    public WebsocketClient createWebsocketClient(Service service) {
        WebsocketClient websocketClient = new WebsocketClient();

        //The path should be the same for all the nodes, so we take the first just to set the path.
        String rootContext = service.getMappingList().stream().toList().get(0).getRootContext();
        if(rootContext != null && !rootContext.isEmpty() && !rootContext.equals("/") && !rootContext.equals("*")) {
            websocketClient.setRootContext(rootContext);
        }
        String websocketContext = normalizeCapiContextPath() + service.getContext() + service.getMappingList().stream().toList().get(0).getRootContext();

        websocketClient.setServiceId(service.getContext());
        websocketClient.setMappingList(service.getMappingList());
        websocketClient.setPath(websocketContext);
        websocketClient.setRequiresSubscription(service.getServiceMeta().isSecured());
        websocketClient.setSubscriptionRole(service.getServiceMeta().getSubscriptionGroup());
        websocketClient.setOpaRego(service.getServiceMeta().getOpaRego());
        websocketClient.setCanonicalServiceId(service.getId());
        websocketClient.setCorsPolicy(CorsPolicy.fromCsv(service.getServiceMeta().getAllowedOrigins()));
        websocketClient.setHttpHandler(createClientHttpHandler(websocketClient, service, null));
        return websocketClient;
    }

    public void removeClientFromMap(Map<String, WebsocketClient> websocketClientMap, Service service) {
        websocketClientMap.remove(service.getContext());
    }

    public String normalizeCapiContextPath() {
        String normalized = websocketConfiguration.getContextPath().replaceAll("/", "").replaceAll("\\*", "");
        return "/" + normalized;
    }

    private XnioSsl createXnioSsl(javax.net.ssl.SSLContext sslContext) {
        try {
            Xnio xnio = Xnio.getInstance();
            return new UndertowXnioSsl(xnio, OptionMap.EMPTY, sslContext);
        } catch (Exception e) {
            log.error("Failed to create XnioSsl: {}", e.getMessage(), e);
            throw new RuntimeException(e);
        }
    }

    public void refreshXnioSsl() {
        if (capiSslContextHolder != null && capiSslContextHolder.getSslContext() != null) {
            log.info("Refreshing XnioSsl from updated SSLContext");
            this.xnioSsl = createXnioSsl(capiSslContextHolder.getSslContext());
        }
    }

    public void handleOptionsRequest(HttpServerExchange exchange,
                                     List<String> accessControlAllowHeaders,
                                     Map<String, String> managedHeaders,
                                     @Nullable String oauth2CookieName) {
        handleOptionsRequest(exchange, accessControlAllowHeaders, managedHeaders, oauth2CookieName, null);
    }

    /**
     * @param requestPolicy the route's own CORS policy, or null to fall back to the gateway default
     */
    public void handleOptionsRequest(HttpServerExchange exchange,
                                     List<String> accessControlAllowHeaders,
                                     Map<String, String> managedHeaders,
                                     @Nullable String oauth2CookieName,
                                     @Nullable CorsPolicy requestPolicy) {
        if (!corsEnabled) {
            // The preflight still gets an answer; it just carries nothing CORS-related, so a
            // browser blocks the call and `curl -I` shows an operator that CORS really is off.
            exchange.setStatusCode(HttpServletResponse.SC_NO_CONTENT);
            exchange.endExchange();
            return;
        }
        CorsPolicy effectivePolicy = requestPolicy != null ? requestPolicy : corsPolicy;
        List<String> localHeaders = new ArrayList<>(accessControlAllowHeaders);
        if (oauth2CookieName != null && !oauth2CookieName.isEmpty()
                && !localHeaders.contains(oauth2CookieName)) {
            localHeaders.add(oauth2CookieName);
        }
        exchange.getResponseHeaders().put(HttpString.tryFromString("Access-Control-Max-Age"), Constants.ACCESS_CONTROL_MAX_AGE_VALUE);
        HeaderValues originHeader = exchange.getRequestHeaders().get("Origin");
        String origin = (originHeader != null && !originHeader.isEmpty()) ? originHeader.getFirst() : null;
        if (origin != null) {
            processOrigin(exchange, origin, effectivePolicy);
        }
        managedHeaders.forEach((k, v) -> {
            if (k.equals(Constants.ACCESS_CONTROL_ALLOW_HEADERS)) {
                v = StringUtils.join(localHeaders, ",");
            }
            exchange.getResponseHeaders().put(HttpString.tryFromString(k), v);
        });
        // Credentials are offered only to an origin that is actually on the allowlist. This used to
        // be an unconditional entry in CAPI_CORS_MANAGED_HEADERS, so every preflight advertised
        // credential support no matter who asked.
        if (effectivePolicy.allowsCredentials(origin)) {
            exchange.getResponseHeaders().put(
                    HttpString.tryFromString(Constants.ACCESS_CONTROL_ALLOW_CREDENTIALS), "true");
        }
        exchange.setStatusCode(HttpServletResponse.SC_NO_CONTENT);
        exchange.endExchange();
    }

    /** Origins allowed to receive CORS headers. Defaults to denying every origin. */
    public void setCorsPolicy(@Nullable CorsPolicy corsPolicy) {
        this.corsPolicy = corsPolicy != null ? corsPolicy : CorsPolicy.denyAll();
    }

    /** Master switch ({@code capi.corsEnabled}); off suppresses every CORS header. */
    public void setCorsEnabled(boolean corsEnabled) {
        this.corsEnabled = corsEnabled;
    }

    /**
     * Echoes the origin only when it is both syntactically valid and on the configured allowlist.
     * The syntax check alone accepted any parseable URL, which is every attacker's origin too.
     */
    private void processOrigin(HttpServerExchange request, String origin) {
        processOrigin(request, origin, corsEnabled ? corsPolicy : CorsPolicy.denyAll());
    }

    private void processOrigin(HttpServerExchange request, String origin, CorsPolicy policy) {
        if (!isValidOrigin(origin)) {
            return;
        }
        String sanitized = origin.replaceAll("(\r\n|\n)", "");
        String allowOrigin = policy.resolveAllowOrigin(sanitized);
        if (allowOrigin == null) {
            return;
        }
        request.getResponseHeaders().put(Headers.VARY, "Origin");
        request.getResponseHeaders().put(
                HttpString.tryFromString(Constants.ACCESS_CONTROL_ALLOW_ORIGIN),
                allowOrigin);
    }

    private boolean isValidOrigin(String origin) {
        try {
            new URL(origin).toURI();
            return true;
        } catch (MalformedURLException | URISyntaxException e) {
            return false;
        }
    }

    public XnioSsl getXnioSsl() {
        return this.xnioSsl;
    }
}