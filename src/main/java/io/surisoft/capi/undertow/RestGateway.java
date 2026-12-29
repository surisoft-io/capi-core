package io.surisoft.capi.undertow;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.surisoft.capi.exception.AuthorizationException;
import io.surisoft.capi.exception.HttpErrorHandler;
import io.surisoft.capi.metrics.OpenAPIDefinition;
import io.surisoft.capi.oidc.AccessGate;
import io.surisoft.capi.processor.ThrottleProcessor;
import io.surisoft.capi.service.consul.ConsulCatalogService;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.surisoft.capi.schema.ApiKeyEntry;
import io.surisoft.capi.schema.ApiKeyStoreEntry;
import io.surisoft.capi.schema.RestClient;
import io.surisoft.capi.schema.Service;
import io.surisoft.capi.schema.ServiceMeta;
import io.surisoft.capi.service.OpaWasmService;
import io.surisoft.capi.service.RestClientSnapshot;
import io.surisoft.capi.tracer.CapiTracer;
import io.surisoft.capi.utils.CorsPolicy;
import io.surisoft.capi.utils.Constants;
import io.surisoft.capi.utils.HttpUtils;
import io.surisoft.capi.utils.PathBlocklist;
import io.surisoft.capi.utils.WebsocketUtils;
import io.undertow.Undertow;
import io.undertow.UndertowOptions;
import io.undertow.server.handlers.Cookie;
import io.undertow.util.*;
import io.undertow.server.HttpServerExchange;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.annotation.Nullable;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.commons.lang3.StringUtils;
import org.cache2k.Cache;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static net.logstash.logback.argument.StructuredArguments.v;

import javax.net.ssl.SSLContext;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

public class RestGateway {
    private static final Logger log = LoggerFactory.getLogger(RestGateway.class);

    /**
     * Set by a gate that verified the request's token (signature and expiry), not merely found one.
     * Only then may anything derived from the token's claims, such as the traced subject, be trusted.
     */
    static final AttachmentKey<Boolean> TOKEN_VERIFIED = AttachmentKey.create(Boolean.class);
    private static final Logger ACCESS_LOG = LoggerFactory.getLogger("capi.access");

    private final int port;
    private final int ioThreads;
    private final String contextPath;
    private final Map<String, RestClient> restClientMap;
    private final HttpUtils httpUtils;
    private final Cache<String, Service> serviceCache;
    private final List<String> accessControlAllowHeaders;
    private final Map<String, String> managedHeaders;
    private final String oauth2CookieName;
    private final SSLContext sslContext;

    @Nullable
    private OpaWasmService opaWasmService;
    private volatile AccessGate accessGate;
    @Nullable
    private ThrottleProcessor throttleProcessor;
    @Nullable
    private Cache<String, ApiKeyStoreEntry> apiKeyCache;
    @Nullable
    private CapiTracer capiTracer;
    @Nullable
    private WebsocketUtils websocketUtils;
    private CorsPolicy corsPolicy = CorsPolicy.denyAll();
    private boolean corsEnabled;
    private boolean rejectDotSegments;
    private boolean requireContextPath;
    private PathBlocklist pathBlocklist = PathBlocklist.EMPTY;
    /** Methods that may appear verbatim as a metric tag value. See {@link #metricMethod}. */
    private static final Set<String> METRIC_METHODS =
            Set.of("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS", "TRACE");
    @Nullable
    private String reverseProxyHost;
    @Nullable
    private String publicEndpointScheme;
    @Nullable
    private MeterRegistry meterRegistry;
    @Nullable
    private OpenAPIDefinition openAPIDefinition;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpErrorHandler httpErrorHandler;
    private Undertow server;

    /** Atomically-published route snapshot. Initialized from the constructor map so
     *  tests that pre-populate restClientMap and never wire a separate snapshot still
     *  see their routes. Production overrides via setRestClientSnapshot(). */
    private volatile RestClientSnapshot restClientSnapshot;

    private static final String DEFINITIONS_OPENAPI_PREFIX = "/definitions/openapi/";
    private static final Pattern SLASH_TRIM = Pattern.compile("^/+|/+$");

    public RestGateway(int port,
                       int ioThreads,
                       String contextPath,
                       Map<String, RestClient> restClientMap,
                       HttpUtils httpUtils,
                       Cache<String, Service> serviceCache,
                       SSLContext sslContext,
                       List<String> accessControlAllowHeaders,
                       String oauth2CookieName) {
        this.port = port;
        this.ioThreads = ioThreads;
        this.contextPath = contextPath;
        this.restClientMap = restClientMap;
        this.httpUtils = httpUtils;
        this.serviceCache = serviceCache;
        this.sslContext = sslContext;
        this.accessControlAllowHeaders = accessControlAllowHeaders;
        this.oauth2CookieName = oauth2CookieName;

        managedHeaders = new java.util.HashMap<>(Constants.CAPI_CORS_MANAGED_HEADERS);
        managedHeaders.put("Access-Control-Allow-Headers", StringUtils.join(accessControlAllowHeaders, ","));

        httpErrorHandler = new HttpErrorHandler(httpUtils);

        // Initialize the snapshot from whatever the live map currently contains.
        // This keeps existing tests (which pre-populate restClientMap then construct
        // the gateway) working unchanged, and gives us a safe empty snapshot in prod
        // until the first Consul cycle publishes one.
        RestClientSnapshot initial = new RestClientSnapshot();
        initial.publish(restClientMap);
        this.restClientSnapshot = initial;
    }

    /** Production wiring: replace the constructor-initialized snapshot with the
     *  shared instance the Consul cycle publishes to. */
    public void setRestClientSnapshot(@Nullable RestClientSnapshot restClientSnapshot) {
        if (restClientSnapshot != null) {
            this.restClientSnapshot = restClientSnapshot;
        }
    }

    public void setThrottleProcessor(@Nullable ThrottleProcessor throttleProcessor) {
        this.throttleProcessor = throttleProcessor;
    }

    public void setApiKeyCache(@Nullable Cache<String, ApiKeyStoreEntry> apiKeyCache) {
        this.apiKeyCache = apiKeyCache;
    }

    public void setRestTracer(@Nullable CapiTracer capiTracer) {
        this.capiTracer = capiTracer;
    }

    public void setWebsocketUtils(@Nullable WebsocketUtils websocketUtils) {
        this.websocketUtils = websocketUtils;
    }

    /** Origins allowed to receive CORS headers. Defaults to denying every origin. */
    public void setCorsPolicy(@Nullable CorsPolicy corsPolicy) {
        this.corsPolicy = corsPolicy != null ? corsPolicy : CorsPolicy.denyAll();
    }

    /**
     * Master switch ({@code capi.corsEnabled}). Off means no CORS header leaves this gateway, no
     * matter what {@code capi.allowedOrigins} or an individual service's {@code allowed-origins}
     * say — so an operator has one line to read, and one to flip in an incident.
     */
    public void setCorsEnabled(boolean corsEnabled) {
        this.corsEnabled = corsEnabled;
    }

    /**
     * Whether a dot-segment path is refused with 400 ({@code capi.rest.rejectDotSegments}).
     *
     * <p>Off by default: rejecting a request that a four-year-old deployment currently forwards is a
     * behaviour change, so the guard first only counts what it sees, via
     * {@code capi_dot_segment_requests_total{action="observed"}}. Watch that stay at zero on real
     * traffic, then turn it on.
     */
    public void setRejectDotSegments(boolean rejectDotSegments) {
        this.rejectDotSegments = rejectDotSegments;
    }

    /**
     * Whether a route is only reachable under the context path ({@code capi.rest.requireContextPath}).
     *
     * <p>Off by default, because without it {@code /orders/v1/x} reaches the same backend as
     * {@code /api/orders/v1/x} and callers may rely on that. Either way, a call that reaches a route
     * without the prefix is counted in {@code capi_context_path_total} ({@code action} = observed or
     * rejected); unknown paths, scanners included, are not.
     */
    public void setRequireContextPath(boolean requireContextPath) {
        this.requireContextPath = requireContextPath;
    }

    /** The emergency blocklist ({@code capi.blockedPaths}). */
    public void setPathBlocklist(@Nullable PathBlocklist pathBlocklist) {
        this.pathBlocklist = pathBlocklist != null ? pathBlocklist : PathBlocklist.EMPTY;
    }

    public void setReverseProxyHost(@Nullable String reverseProxyHost) {
        this.reverseProxyHost = reverseProxyHost;
    }

    public void setPublicEndpointScheme(@Nullable String publicEndpointScheme) {
        this.publicEndpointScheme = publicEndpointScheme;
    }

    public void setPublicEndpoint(@Nullable String publicEndpoint) {
        if (publicEndpoint != null && !publicEndpoint.isEmpty()) {
            this.openAPIDefinition = new OpenAPIDefinition(serviceCache, publicEndpoint);
        }
    }

    public void setMeterRegistry(@Nullable MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    public void setOpaWasmService(@Nullable OpaWasmService opaWasmService) {
        this.opaWasmService = opaWasmService;
        this.accessGate = null;
    }

    /**
     * Largest request body accepted, in bytes; {@code -1} means unlimited.
     *
     * <p>Pinned explicitly rather than inherited: Undertow changed {@code DEFAULT_MAX_ENTITY_SIZE}
     * from unlimited to 2 MiB in 2.3.21, so the 2.23 bump silently began rejecting every upload over
     * 2 MiB with {@code 400 Bad Request} — proxied streaming bodies included. Defaulted to unlimited
     * here as well as in configuration so a missed wiring cannot reintroduce the cap.
     */
    private long maxRequestSize = -1L;

    public void setMaxRequestSize(long maxRequestSize) {
        this.maxRequestSize = maxRequestSize;
    }

    /** Off by default: {@code sub} identifies a person. Only a subject the gate verified is ever logged. */
    private boolean accessLogSubject;

    public void setAccessLogSubject(boolean accessLogSubject) {
        this.accessLogSubject = accessLogSubject;
    }

    public void runProxy() {
        Undertow.Builder builder = Undertow.builder()
                .setIoThreads(ioThreads);

        if (sslContext != null) {
            builder.addHttpsListener(port, Constants.UNDERTOW_LISTENING_ADDRESS, sslContext);
        } else {
            builder.addHttpListener(port, Constants.UNDERTOW_LISTENING_ADDRESS);
        }

        builder.setServerOption(UndertowOptions.MAX_ENTITY_SIZE, maxRequestSize);

        builder.setHandler(this::handleRequest);
        server = builder.build();
        server.start();
        log.info("REST Gateway started on port {} (ioThreads={}, maxRequestSize={})", port, ioThreads,
                maxRequestSize < 0 ? "unlimited" : maxRequestSize);
    }

    public void stop() {
        if (server != null) {
            log.info("Stopping REST Gateway on port {}", port);
            server.stop();
        }
    }

    private void handleRequest(HttpServerExchange exchange) {
        long startNanos = System.nanoTime();
        try {
            String requestPath = exchange.getRequestPath();

            // Strip BlueCoat header
            if (exchange.getRequestHeaders().contains(Constants.BLUECOAT_HEADER)) {
                exchange.getRequestHeaders().remove(Constants.BLUECOAT_HEADER);
            }

            // Access log — fires after the full proxy round-trip completes
            exchange.addExchangeCompleteListener((ex, nextListener) -> {
                try {
                    //We dont want to log health calls
                    if(!requestPath.equals(Constants.CAPI_HEALTH_PATH)) {
                        long durationMs = (System.nanoTime() - startNanos) / 1_000_000;
                        String originalIp = resolveClientIp(ex);
                        // StructuredArguments.v() puts each value in its own JSON field for the
                        // Logstash encoder while rendering only the value into the message, so the
                        // plain-text line (ACCESS-FILE, %msg) is unchanged and dashboards can filter
                        // and aggregate on the fields instead of parsing the string.
                        // The five line fields keep the plain-text line as it was; the rest are
                        // JSON-only fields (AccessLogFields explains how).
                        ACCESS_LOG.info("{} {} {} {}ms {}", io.surisoft.capi.utils.AccessLogFields.arguments(
                                new Object[] {
                                        v("http_method", ex.getRequestMethod().toString()),
                                        v("http_path", ex.getRequestPath()),
                                        v("http_status", ex.getStatusCode()),
                                        v("duration_ms", durationMs),
                                        v("client_ip", originalIp)},
                                ex, accessLogSubject));
                    }
                } finally {
                    // MUST always proceed: proceed() drives the completion-listener chain whose
                    // terminal listener is Undertow's connection cleanup. Skipping it (e.g. on the
                    // health path, or if the body above throws) stalls the chain, so the channel is
                    // never closed and the socket FD leaks. Confirmed root cause of the FD leak.
                    nextListener.proceed();
                }
            });

            // Resolve the route before emitting CORS: the origins allowed for a service come from
            // that service's own registration, so without knowing the route there is no policy to
            // apply. Reused for the routing decision below — this is a map lookup, not a second one.
            String restClientId = extractServiceId(requestPath);
            Map<String, RestClient> activeRoutes = restClientSnapshot.current();
            RestClient routedClient = (restClientId == null) ? null : activeRoutes.get(restClientId);
            if (routedClient != null && contextPathConfigured() && !hasContextPath(requestPath)) {
                // A real route reached without the context path. Unrouted from here on when the
                // prefix is required, so CORS, OPTIONS and the final answer all treat it as unknown.
                if (meterRegistry != null) {
                    Counter.builder("capi_context_path_total")
                            .tag("service", httpUtils.contextToRole(routedClient.getServiceId()))
                            .tag("action", requireContextPath ? "rejected" : "observed")
                            .register(meterRegistry)
                            .increment();
                }
                if (requireContextPath) {
                    routedClient = null;
                }
            }

            // Add CORS headers to all responses (not just OPTIONS)
            addCorsHeaders(exchange, effectiveCorsPolicy(routedClient));

            // Unfinished: the /session browser-clearance endpoint (always refuses for now). A service
            // will opt in through its metadata; CAPI then issues a short-lived signed session cookie,
            // scoped to the gateway domain and the service context path, to a browser that proves it
            // is one, and requires that cookie on the service's calls.
            if (requestPath.equals("/session")) {
                handleSession(exchange, requestPath);
                return;
            }

            // Health check
            if (requestPath.equals(Constants.CAPI_HEALTH_PATH)) {
                handleHealth(exchange);
                return;
            }

            // Emergency blocklist. Before OPTIONS, the definitions endpoint and every auth gate, and
            // answered exactly like an unknown route, so a probe learns neither that the path exists
            // nor whether its credentials would have been accepted.
            String blockedBy = pathBlocklist.match(exchange);
            if (blockedBy != null) {
                String svc = routedClient != null ? httpUtils.contextToRole(routedClient.getServiceId()) : null;
                PathBlocklist.count(meterRegistry, "rest", blockedBy, svc);
                log.debug("Blocked by capi.blockedPaths rule {}: {}", blockedBy, requestPath);
                httpErrorHandler.sendError(exchange, 404, "The requested route was not found, please try again later on.", contextPath);
                return;
            }

            // OPTIONS handling for CORS
            if (exchange.getRequestMethod().equals(HttpString.tryFromString(Constants.OPTIONS_METHODS_VALUE))) {
                handleOptions(exchange, effectiveCorsPolicy(routedClient));
                return;
            }

            // OpenAPI definition endpoint — outside the routing context path, no per-route lookup
            if (requestPath.startsWith(DEFINITIONS_OPENAPI_PREFIX)) {
                handleOpenApiDefinition(exchange, requestPath.substring(DEFINITIONS_OPENAPI_PREFIX.length()));
                return;
            }

            // Parse service ID from path: /api/serviceName/group/... (resolved above for CORS)
            RestClient restClient = routedClient;
            if (restClient == null) {
                httpErrorHandler.sendError(exchange, 404, "The requested route was not found, please try again later on.", contextPath);
                return;
            }

            // Reject event-stream requests on REST gateway. After the route lookup, so an unknown path
            // is a 404 whatever its headers: answering it 400 here told a scanner nothing useful, but
            // made unknown routes look different depending on Accept.
            if (isEventStream(exchange)) {
                httpErrorHandler.sendError(exchange, 400, "Event Stream not allowed in this route, contact your System Administrator");
                return;
            }

            // Record metrics via completion listener
            if (meterRegistry != null) {
                final String metricServiceId = httpUtils.contextToRole(restClient.getServiceId());
                exchange.addExchangeCompleteListener((ex, nextListener) -> {
                    try {
                        String statusGroup = (ex.getStatusCode() / 100) + "xx";
                        String metricMethod = metricMethod(ex);
                        Counter.builder("capi_requests_total")
                                .tag("service", metricServiceId)
                                .tag("method", metricMethod)
                                .tag("status", String.valueOf(ex.getStatusCode()))
                                .tag("status_group", statusGroup)
                                .register(meterRegistry)
                                .increment();
                        long durationNanos = System.nanoTime() - startNanos;
                        Timer.builder("capi_request_duration")
                                .tag("service", metricServiceId)
                                .tag("method", metricMethod)
                                .register(meterRegistry)
                                .record(durationNanos, TimeUnit.NANOSECONDS);
                    } finally {
                        // Always proceed — an exception in the metrics code above must not stall
                        // the completion chain and leak the connection (see the access-log listener).
                        nextListener.proceed();
                    }
                });
            }

            // Reverse proxy headers (set as attachments so CAPIProxyHandler applies them on the outbound request)
            if (publicEndpointScheme != null) {
                exchange.putAttachment(CAPIProxyHandler.REVERSE_PROXY_PROTO, publicEndpointScheme);
            }
            if (reverseProxyHost != null) {
                String prefix = (contextPath != null ? contextPath : "") + restClient.getServiceId();
                exchange.putAttachment(CAPIProxyHandler.REVERSE_PROXY_HOST, reverseProxyHost);
                exchange.putAttachment(CAPIProxyHandler.REVERSE_PROXY_PREFIX, prefix);
            }

            // Dot-segment guard. Must run before any authorization decision: the auth verdict is
            // keyed on the service prefix, and a `..` that survives lets the forwarded path escape
            // the root-context that prefix was meant to confine it to.
            if (containsDotSegment(requestPath)) {
                String svc = httpUtils.contextToRole(restClient.getServiceId());
                if (meterRegistry != null) {
                    Counter.builder("capi_dot_segment_requests_total")
                            .tag("service", svc)
                            .tag("action", rejectDotSegments ? "rejected" : "observed")
                            .register(meterRegistry)
                            .increment();
                }
                if (rejectDotSegments) {
                    log.warn("Rejected dot-segment path for {}: {}", svc, requestPath);
                    httpErrorHandler.sendError(exchange, 400, "Malformed path", contextPath);
                    return;
                }
                // Observe-only: counted and logged at debug, forwarded exactly as before, so the
                // metric can be watched on real traffic before the switch is turned on.
                log.debug("Dot-segment path observed for {} (not rejected): {}", svc, requestPath);
            }

            // Set attachments early for error handler (before auth checks may reject)
            String method = exchange.getRequestMethod().toString().toLowerCase();
            String serviceId = httpUtils.contextToRole(restClient.getServiceId());
            exchange.putAttachment(HttpErrorHandler.REQUEST_URI_KEY, requestPath);
            exchange.putAttachment(HttpErrorHandler.ROUTE_ID_KEY, serviceId + ":" + method);

            // Start trace span early so traceID is available in error responses
            if (capiTracer != null) {
                capiTracer.traceRequest(exchange, restClient);
            }

            // --- Pre-proxy checks (all synchronous, fast, no I/O to backends) ---

            // --- Authorization: one gate, shared with the WebSocket and gRPC listeners (AccessGate) ---

            // 0. OpenAPI operation matching. A declared spec that is not loaded is refused rather than
            // treated as "no spec": with secured: false that would make every operation anonymous.
            boolean openApiDeclared = restClient.isOpenApiDeclared() || restClient.getOpenAPI() != null;
            boolean operationSecured = false;
            if (openApiDeclared) {
                OpenAPI spec = restClient.getOpenAPI();
                if (spec == null) {
                    exchange.getResponseHeaders().put(Headers.RETRY_AFTER, "1");
                    httpErrorHandler.sendError(exchange, 503, "API definition not available");
                    return;
                }
                String apiPath = stripToApiPath(restClient, requestPath);
                Operation operation = apiPath == null ? null : matchOperation(exchange, spec, apiPath);
                if (operation == null) {
                    httpErrorHandler.sendError(exchange, 400, "Call not allowed");
                    return;
                }
                operationSecured = AccessGate.operationRequiresSecurity(spec, operation);
            }

            // 1. API Key check
            boolean apiKeyAuthenticated = false;
            if (restClient.isApiKeyEnabled()) {
                String apiKeyResult = checkApiKey(exchange, restClient);
                if (apiKeyResult != null) {
                    httpErrorHandler.sendError(exchange, 403, apiKeyResult);
                    return;
                }
                // checkApiKey returns null for two reasons:
                // (a) API key was valid — Authorization header removed
                // (b) Bearer token detected — fell through for OAuth2 to handle
                // If the header was removed, the API key path succeeded.
                apiKeyAuthenticated = !exchange.getRequestHeaders().contains(Constants.AUTHORIZATION_HEADER);
            }

            // 2. Access gate
            if (AccessGate.requiresAuthorization(restClient.isSecured(), openApiDeclared, operationSecured, restClient.getOpaRego())) {
                if (apiKeyAuthenticated) {
                    // A valid API key stands in for the token of a `secured` service. It cannot satisfy
                    // a policy (there are no claims to evaluate) nor an operation the spec protects on a
                    // service that is not `secured` — both refused, as before.
                    if (!restClient.isSecured() || restClient.getOpaRego() != null) {
                        httpErrorHandler.sendError(exchange, 403, "API key not accepted for this call");
                        return;
                    }
                } else {
                    String accessToken;
                    try {
                        accessToken = httpUtils.processAuthorizationAccessToken(exchange);
                    } catch (AuthorizationException e) {
                        httpErrorHandler.sendError(exchange, 401, e.getMessage());
                        return;
                    }
                    AccessGate.Decision decision = accessGate().authorize(restClient.getCanonicalServiceId(),
                            restClient.getSubscriptionGroup(), restClient.getOpaRego(), accessToken,
                            exchange.getRequestMethod().toString(), canonicalPath(requestPath),
                            io.surisoft.capi.utils.ClientAddress.describe(exchange));
                    switch (decision.outcome()) {
                        case ALLOWED -> {
                            exchange.putAttachment(TOKEN_VERIFIED, Boolean.TRUE);
                            // Taken from the claims the gate verified, never from the raw token.
                            if (accessLogSubject && decision.claims() != null && decision.claims().getSubject() != null) {
                                exchange.putAttachment(io.surisoft.capi.utils.AccessLogFields.VERIFIED_SUBJECT,
                                        decision.claims().getSubject());
                            }
                        }
                        case UNAUTHENTICATED -> {
                            httpErrorHandler.sendError(exchange, 401, decision.message());
                            return;
                        }
                        case FORBIDDEN -> {
                            httpErrorHandler.sendError(exchange, 403, decision.message());
                            return;
                        }
                        case POLICY_UNAVAILABLE -> {
                            // Transient — tell a well-behaved client to retry.
                            exchange.getResponseHeaders().put(Headers.RETRY_AFTER, "1");
                            httpErrorHandler.sendError(exchange, 503, decision.message());
                            return;
                        }
                    }
                }
            }

            // 4. Throttle check
            if (restClient.isThrottle() && throttleProcessor != null) {
                Service service = serviceCache.get(restClient.getCanonicalServiceId());
                if (service != null && !throttleProcessor.canContinue(service, null, false, -1, -1)) {
                    httpErrorHandler.sendError(exchange, 429, "Too Many requests");
                    return;
                }
            }

            // Every gate has passed. Read before propagation rewrites the credential headers.
            if (capiTracer != null && Boolean.TRUE.equals(exchange.getAttachment(TOKEN_VERIFIED))) {
                capiTracer.recordVerifiedSubject(exchange, httpUtils.processAuthorizationAccessToken(exchange));
            }

            // Propagate authorization to backend
            httpUtils.propagateAuthorization(exchange);

            // The credentials CAPI terminated stop here: the token is now in the Authorization
            // header, so the cookie carrying it (and CAPI's own session cookie) must not travel on.
            httpUtils.stripConsumedCredentialCookies(exchange);

            // Same reasoning for a token in the URL, which would otherwise land in the backend's
            // access log. Counted first so the metric reflects real usage — that is the signal for
            // whether capi.oauth2.allowQueryParameterToken can be turned off.
            if (HttpUtils.hasQueryParameterToken(exchange)) {
                if (meterRegistry != null) {
                    Counter.builder("capi_query_token_requests_total")
                            .tag("service", httpUtils.contextToRole(restClient.getServiceId()))
                            .register(meterRegistry)
                            .increment();
                }
                httpUtils.stripQueryParameterToken(exchange);
            }

            // --- Async proxy handoff ---
            if (restClient.isKeepGroup()) {
                exchange.getRequestHeaders().put(HttpString.tryFromString(Constants.CAPI_GROUP_HEADER), restClient.getServiceId());
            }
            String forwardPath = normalizePathForForwarding(restClient, rawPath(exchange));
            if (forwardPath == null) {
                // The raw URI does not start with the service prefix the decoded path was routed on:
                // the prefix itself was percent-encoded. Forwarding it would send the backend a path
                // other than the one authorized, so it is refused rather than guessed at.
                httpErrorHandler.sendError(exchange, 400, "Bad request");
                return;
            }
            // false clears Undertow's host-included flag. setRequestURI(String) leaves it set for an
            // absolute-form request (GET http://host/path), and CAPIProxyHandler would then take the
            // first "//" in this path for a scheme separator: /a//b/c reached the backend as /c.
            exchange.setRequestURI(forwardPath, false);
            exchange.setRelativePath(forwardPath);
            proxyWithTracing(exchange, restClient, requestPath);

        } catch (Exception e) {
            log.error("Error handling REST request {}: {}", exchange.getRequestPath(), e.getMessage(), e);
            if (!exchange.isResponseStarted()) {
                httpErrorHandler.sendError(exchange, 502, "Gateway error");
            }
        }
    }

    private void proxyWithTracing(HttpServerExchange exchange, RestClient restClient, String requestPath) throws Exception {
        // Tracing and attachments already set before auth checks
        restClient.getHttpHandler().handleRequest(exchange);
    }

    /**
     * Whether any path segment is a dot-segment ({@code .} or {@code ..}).
     *
     * <p>Segment-wise on purpose. A substring test for {@code ".."} rejects perfectly ordinary paths
     * — {@code /range/1..10}, {@code /files/report..pdf}, {@code /a..b}, {@code /...} — none of which
     * is a dot-segment under RFC 3986. Only an entire segment equal to {@code .} or {@code ..} can
     * move the path up a level, and only that is refused.
     *
     * <p>Reads the <em>decoded</em> path, which is what makes this one rule enough: Undertow decodes
     * {@code %2e%2e}, {@code %2E%2E} and mixed {@code .%2e} into {@code ..} before a handler sees it,
     * so no encoding table is needed here. Double-encoded {@code %252e%252e} arrives as the literal
     * segment {@code %2e%2e} and is not treated as a dot-segment — reaching {@code ..} from there
     * needs a backend that percent-decodes twice, which is a bug in that backend.
     *
     * <p>A segment is compared only up to its first {@code ;}. Undertow leaves path parameters in the
     * decoded path, but Tomcat (and so Spring Boot) strips them from each segment before normalising,
     * so {@code ..;/} and {@code ..;x=1/} walk the path there exactly as {@code ../} does.
     */
    static boolean containsDotSegment(String path) {
        if (path == null || path.indexOf('.') < 0) {
            return false;   // fast path: the overwhelming majority of requests
        }
        int start = 0;
        // Found once and only re-searched after it is passed, so a long path stays a single scan.
        int params = path.indexOf(';');
        while (start <= path.length()) {
            int slash = path.indexOf('/', start);
            int end = (slash < 0) ? path.length() : slash;
            if (params >= 0 && params < start) {
                params = path.indexOf(';', start);
            }
            if (params >= 0 && params < end) {
                end = params;
            }
            int len = end - start;
            if (len == 1 && path.charAt(start) == '.') {
                return true;
            }
            if (len == 2 && path.charAt(start) == '.' && path.charAt(start + 1) == '.') {
                return true;
            }
            if (slash < 0) {
                return false;
            }
            start = slash + 1;
        }
        return false;
    }

    /** A context path other than the root, which every path would trivially start with. */
    private boolean contextPathConfigured() {
        return contextPath != null && !contextPath.isEmpty() && !contextPath.equals("/");
    }

    /** Whether the path starts with the context path as whole segments: {@code /api/x}, not {@code /apiZ/x}. */
    private boolean hasContextPath(String path) {
        if (!contextPathConfigured()) {
            return false;
        }
        return path.equals(contextPath) || path.startsWith(contextPath + "/");
    }

    /**
     * The path without the context path. A request without it is still routed (it always has been,
     * and callers may rely on that), which is why OPA is given {@link #canonicalPath} rather than
     * the raw path.
     */
    private String withoutContextPath(String path) {
        return hasContextPath(path) ? path.substring(contextPath.length()) : path;
    }

    /**
     * The path as if the caller had written the context path: what OPA sees, so a policy matching
     * {@code /api/...} cannot be sidestepped by leaving {@code /api} out of the request.
     */
    String canonicalPath(String path) {
        if (!contextPathConfigured() || hasContextPath(path)) {
            return path;
        }
        return contextPath + path;
    }

    /**
     * Extract service ID from request path.
     * Path format: /api/serviceName/group/... → /serviceName/group
     */
    private String extractServiceId(String requestPath) {
        // Strip the context path prefix (e.g., "/api")
        String pathWithoutContext = withoutContextPath(requestPath);

        String[] parts = pathWithoutContext.split("/");
        // Need at least /serviceName/group
        if (parts.length < 3) {
            return null;
        }
        return "/" + parts[1] + "/" + parts[2];
    }

    /**
     * The request path as the OpenAPI spec sees it: CAPI context path and the service ID removed,
     * but WITHOUT the backend root context. The spec's paths (relative to {@code servers.url}) do
     * not include the backend root context, so request validation must match against this, not the
     * backend-forwarding path. Returns "/" when the call targets the service root.
     */
    private String stripToApiPath(RestClient restClient, String requestPath) {
        // Strip context path
        String path = withoutContextPath(requestPath);
        // Strip the service ID as a literal prefix. This was replaceFirst, a regular expression that
        // could match later in the path or not at all, leaving the forwarded path out of step with
        // the one the security check saw (CAPI-03).
        String serviceId = restClient.getServiceId();
        if (!path.startsWith(serviceId)) {
            return null;
        }
        path = path.substring(serviceId.length());
        return path.isEmpty() ? "/" : path;
    }

    /**
     * Normalize the path for forwarding to the backend: the API path (see {@link #stripToApiPath})
     * with the backend root context prepended when one is configured.
     */
    private String normalizePathForForwarding(RestClient restClient, String requestPath) {
        String path = stripToApiPath(restClient, requestPath);
        if (path == null) {
            return null;
        }
        // Prepend root context if set
        if (restClient.getRootContext() != null && !restClient.getRootContext().isEmpty()
                && !restClient.getRootContext().equals("/")) {
            // stripToApiPath returns "/" for the service root; don't emit "<root>/".
            return path.equals("/") ? restClient.getRootContext() : restClient.getRootContext() + path;
        }
        return path;
    }

    private String checkApiKey(HttpServerExchange exchange, RestClient restClient) {
        HeaderValues authHeader = exchange.getRequestHeaders().get(Constants.AUTHORIZATION_HEADER);
        if (authHeader == null || authHeader.isEmpty()) {
            return "API key required";
        }
        String authorization = authHeader.getFirst();
        if (!authorization.startsWith(Constants.API_KEY_SCHEME_PREFIX)) {
            if (!restClient.isSecured()) {
                return "API key required";
            }
            return null; // Fall through to OAuth2
        }
        String rawApiKey = authorization.substring(Constants.API_KEY_SCHEME_PREFIX.length());
        if (apiKeyCache == null) {
            return "API key store not configured";
        }
        String serviceId = httpUtils.contextToRole(restClient.getServiceId());
        ApiKeyStoreEntry storeEntry = apiKeyCache.get(serviceId);
        if (storeEntry == null) {
            return "Invalid API key";
        }
        String keyHash = HttpUtils.hashApiKey(rawApiKey);
        ApiKeyEntry apiKeyEntry = storeEntry.getKeysByHash().get(keyHash);
        if (apiKeyEntry == null || !apiKeyEntry.isEnabled()) {
            return "Invalid API key";
        }

        // Check per-key throttle
        if (apiKeyEntry.getThrottleTotalCalls() > 0 && apiKeyEntry.getThrottleDuration() > 0 && throttleProcessor != null) {
            Service service = serviceCache.get(restClient.getCanonicalServiceId());
            if (service != null) {
                String consumerKey = "apikey:" + keyHash;
                if (!throttleProcessor.canContinue(service, consumerKey, true,
                        apiKeyEntry.getThrottleTotalCalls(), apiKeyEntry.getThrottleDuration())) {
                    return "Too Many requests";
                }
            }
        }
        // Remove auth header before proxying
        exchange.getRequestHeaders().remove(Constants.AUTHORIZATION_HEADER);
        return null; // Authorized
    }

    private void handleOpenApiDefinition(HttpServerExchange exchange, String serviceId) {
        if (!exchange.getRequestMethod().equals(Methods.GET)) {
            httpErrorHandler.sendError(exchange, 405, "Method Not Allowed");
            return;
        }
        if (serviceId.isEmpty() || serviceId.contains("/") || openAPIDefinition == null) {
            httpErrorHandler.sendError(exchange, 404, "Not Found");
            return;
        }
        Service service = serviceCache.get(serviceId);
        ServiceMeta meta = service != null ? service.getServiceMeta() : null;
        if (meta == null || !meta.isExposeOpenApiDefinition()) {
            httpErrorHandler.sendError(exchange, 404, "Not Found");
            return;
        }
        if (meta.isSecureOpenApiDefinition()) {
            String accessToken;
            try {
                accessToken = httpUtils.processAuthorizationAccessToken(exchange);
            } catch (AuthorizationException e) {
                httpErrorHandler.sendError(exchange, 404, "Not Found");
                return;
            }
            if (accessToken == null || !httpUtils.isAuthorized(accessToken, meta.getSubscriptionGroup())) {
                httpErrorHandler.sendError(exchange, 404, "Not Found");
                return;
            }
        }
        Map<String, Object> definition = openAPIDefinition.getCacheOpenApiDefinition(service, serviceId);
        if (definition == null) {
            httpErrorHandler.sendError(exchange, 404, "Not Found");
            return;
        }
        try {
            exchange.getResponseHeaders().put(Headers.CONTENT_TYPE, "application/json");
            exchange.setStatusCode(StatusCodes.OK);
            exchange.getResponseSender().send(objectMapper.writeValueAsString(definition));
        } catch (JsonProcessingException e) {
            httpErrorHandler.sendError(exchange, 404, "Not Found");
        }
    }

    /**
     * The spec operation this request calls, or null when the spec declares none for its path and method.
     *
     * <p>When several paths match, the most specific wins: compared segment by segment from the left,
     * a literal segment beats a template ({@code /items/search} over {@code /items/{id}}), as OpenAPI
     * requires. Taking the first match in declaration order let a templated path capture a literal
     * one, so a protected operation could be authorized as the anonymous operation declared before it.
     */
    private Operation matchOperation(HttpServerExchange exchange, OpenAPI openAPI, String apiPath) {
        if (openAPI.getPaths() == null) {
            return null;
        }
        String callingMethod = exchange.getRequestMethod().toString().toLowerCase();
        Operation best = null;
        String bestPath = null;
        for (Map.Entry<String, io.swagger.v3.oas.models.PathItem> entry : openAPI.getPaths().entrySet()) {
            String path = entry.getKey();
            if (entry.getValue() == null || !isOpenApiPathMatch(apiPath, path)) {
                continue;
            }
            Operation operation = switch (callingMethod) {
                case "get" -> entry.getValue().getGet();
                case "post" -> entry.getValue().getPost();
                case "put" -> entry.getValue().getPut();
                case "patch" -> entry.getValue().getPatch();
                case "delete" -> entry.getValue().getDelete();
                default -> null;
            };
            if (operation != null && (bestPath == null || isMoreSpecific(path, bestPath))) {
                best = operation;
                bestPath = path;
            }
        }
        return best;
    }

    /** Whether {@code a} is more specific than {@code b}: at the first differing segment, a literal beats a template. */
    static boolean isMoreSpecific(String a, String b) {
        String[] as = SLASH_TRIM.matcher(a).replaceAll("").split("/");
        String[] bs = SLASH_TRIM.matcher(b).replaceAll("").split("/");
        for (int i = 0; i < Math.min(as.length, bs.length); i++) {
            boolean aTemplate = isPathTemplate(as[i]);
            boolean bTemplate = isPathTemplate(bs[i]);
            if (aTemplate != bTemplate) {
                return !aTemplate;
            }
        }
        return false;
    }

    private static boolean isPathTemplate(String segment) {
        return segment.length() >= 2 && segment.charAt(0) == '{' && segment.charAt(segment.length() - 1) == '}';
    }

    private AccessGate accessGate() {
        AccessGate gate = accessGate;
        if (gate == null) {
            gate = new AccessGate(httpUtils, opaWasmService);
            accessGate = gate;
        }
        return gate;
    }

    private boolean isOpenApiPathMatch(String requestPath, String definedPath) {
        String req = SLASH_TRIM.matcher(requestPath).replaceAll("");
        String def = SLASH_TRIM.matcher(definedPath).replaceAll("");

        String[] reqSegments = req.split("/");
        String[] defSegments = def.split("/");

        if (reqSegments.length != defSegments.length) return false;

        for (int i = 0; i < reqSegments.length; i++) {
            String defSeg = defSegments[i];
            // Compare without path parameters. Undertow keeps ";v=1" in the segment, Tomcat (and so
            // Spring Boot) strips it before routing: "admin;v=1" must match the literal "admin"
            // operation the backend will run, not a looser "{id}" one (CAPI-03).
            String reqSeg = withoutPathParameters(reqSegments[i]);
            if (defSeg.equals(reqSeg)) continue;
            boolean isPathParam = defSeg.length() >= 2
                    && defSeg.charAt(0) == '{'
                    && defSeg.charAt(defSeg.length() - 1) == '}';
            if (!isPathParam) return false;
            // A dot-segment is never a parameter value: a backend that resolves it walks out of the
            // operation that was matched. /files/../admin would otherwise be authorized as an anonymous
            // GET /files/{dir}/{name} and served as the protected /admin. Independent of
            // rest.rejectDotSegments, which only decides whether such a path is refused outright.
            if (reqSeg.equals(".") || reqSeg.equals("..")) return false;
        }
        return true;
    }

    /** The raw (still encoded) request path, without scheme and authority for an absolute-form request. */
    static String rawPath(HttpServerExchange exchange) {
        String uri = exchange.getRequestURI();
        if (exchange.isHostIncludedInRequestURI()) {
            int scheme = uri.indexOf("://");
            int slash = scheme < 0 ? -1 : uri.indexOf('/', scheme + 3);
            return slash < 0 ? "/" : uri.substring(slash);
        }
        return uri;
    }

    /** The segment up to its first {@code ;}: what Tomcat routes on. */
    static String withoutPathParameters(String segment) {
        int semicolon = segment.indexOf(';');
        return semicolon < 0 ? segment : segment.substring(0, semicolon);
    }

    private void handleHealth(HttpServerExchange exchange) {
        exchange.getResponseHeaders().put(Headers.CONTENT_TYPE, "application/json");
        if(ConsulCatalogService.isConnectedToConsul()) {
            exchange.setStatusCode(StatusCodes.OK);
            exchange.getResponseSender().send("{\"status\":\"UP\"}");
        } else {
            exchange.setStatusCode(StatusCodes.SERVICE_UNAVAILABLE);
            exchange.getResponseSender().send("{\"status\":\"DOWN\"}");
        }
    }

    private void handleOptions(HttpServerExchange exchange, CorsPolicy requestPolicy) {
        if (websocketUtils != null) {
            websocketUtils.handleOptionsRequest(exchange, accessControlAllowHeaders, managedHeaders, oauth2CookieName, requestPolicy);
        } else {
            exchange.setStatusCode(HttpServletResponse.SC_ACCEPTED);
            exchange.endExchange();
        }
    }

    private boolean isEventStream(HttpServerExchange exchange) {
        HeaderValues contentType = exchange.getRequestHeaders().get("Content-Type");
        if (contentType == null) contentType = exchange.getRequestHeaders().get("content-type");
        if (contentType != null && contentType.getFirst().equalsIgnoreCase("text/event-stream")) {
            return true;
        }
        HeaderValues accept = exchange.getRequestHeaders().get("Accept");
        if (accept == null) accept = exchange.getRequestHeaders().get("accept");
        return accept != null && accept.getFirst().equalsIgnoreCase("text/event-stream");
    }

    /**
     * CORS headers for an allowlisted origin only. An origin that is not configured gets no CORS
     * header at all, so a browser refuses to hand the response to the calling page. Reflecting the
     * caller's origin with {@code Allow-Credentials: true}, as this did before, let any site read
     * authenticated responses.
     */
    /**
     * The HTTP method as a metric tag, collapsed to {@code OTHER} for anything unrecognised.
     * Undertow accepts arbitrary method tokens, and Micrometer keeps one time series per distinct
     * tag value for the life of the process, so tagging with the raw method let an unauthenticated
     * caller grow the registry without bound.
     */
    private static String metricMethod(HttpServerExchange exchange) {
        String method = exchange.getRequestMethod().toString();
        return METRIC_METHODS.contains(method) ? method : "OTHER";
    }

    /**
     * The route's own origins when it registered any, otherwise the gateway-wide default. A service
     * owner publishing {@code allowed-origins} in Consul therefore controls CORS for their service
     * alone, without the operator editing CAPI's config and without granting that origin access to
     * every other service on the gateway.
     */
    private CorsPolicy effectiveCorsPolicy(@Nullable RestClient restClient) {
        if (!corsEnabled) {
            return CorsPolicy.denyAll();
        }
        if (restClient != null && restClient.getCorsPolicy() != null) {
            return restClient.getCorsPolicy();
        }
        return corsPolicy;
    }

    private void addCorsHeaders(HttpServerExchange exchange, CorsPolicy corsPolicy) {
        if (corsPolicy.isDenyAll()) {
            return;
        }
        HeaderValues originHeader = exchange.getRequestHeaders().get("Origin");
        if (originHeader == null || originHeader.isEmpty()) {
            return;
        }
        String raw = originHeader.getFirst();
        // Strip CR/LF (CRLF-injection defense). Almost every Origin header is
        // already clean, so short-circuit before allocating.
        String origin = (raw == null || (raw.indexOf('\n') < 0 && raw.indexOf('\r') < 0))
                ? raw
                : raw.replace("\r", "").replace("\n", "");

        String allowOrigin = corsPolicy.resolveAllowOrigin(origin);
        if (allowOrigin == null) {
            return;
        }
        // The response varies by Origin, so a shared cache must not serve one origin's response
        // to another.
        exchange.getResponseHeaders().put(Headers.VARY, "Origin");
        exchange.getResponseHeaders().put(HttpString.tryFromString(Constants.ACCESS_CONTROL_ALLOW_ORIGIN), allowOrigin);
        if (corsPolicy.allowsCredentials(origin)) {
            exchange.getResponseHeaders().put(HttpString.tryFromString(Constants.ACCESS_CONTROL_ALLOW_CREDENTIALS), "true");
        }
    }

    /**
     * The external client IP for the access log.
     *
     * <p>X-Forwarded-For carries the whole hop chain, {@code client, proxy1, proxy2}, oldest
     * first — so the leftmost entry is the original external client and everything after it is
     * infrastructure. Reading the header value as-is yields the entire comma-separated chain as
     * soon as there is more than one hop.
     *
     * <p>NOTE: this trusts the inbound header. That is correct behind an edge that overwrites or
     * appends it, but a direct caller can put any value here, so treat the field as
     * attacker-influenced unless CAPI is known to be fronted.
     */
    private String resolveClientIp(HttpServerExchange exchange) {
        return io.surisoft.capi.utils.ClientAddress.clientIp(exchange);
    }

    // Unfinished: see the /session note in handleRequest.
    private void handleSession(HttpServerExchange exchange, String requestPath) {
        //need service authorized hosts
        String origin = exchange.getRequestHeaders().getFirst("Origin");

        if(!exchange.getRequestMethod().equals(HttpString.tryFromString("POST"))) {
            httpErrorHandler.sendError(exchange, StatusCodes.METHOD_NOT_ALLOWED, "Bad request on.", contextPath);
            return;
        }

        //Here i will need to get the form (maybe url enconded) with the following:
        // 1 - The service id (in context path string representation)
        // 2 - Some form field that may identify the request as a valid human request

        //dummy string;
        String dummyServiceId = "dddd";
        String restClientId = extractServiceId(dummyServiceId);
        Map<String, RestClient> activeRoutes = restClientSnapshot.current();
        RestClient restClient = (restClientId == null) ? null : activeRoutes.get(restClientId);
        if (restClient == null) {
            httpErrorHandler.sendError(exchange, StatusCodes.NOT_FOUND, "The requested route was not found, please try again later on.", dummyServiceId);
            return;
        }

        // After having the service object we will check if this service supports sessions
        // starting with a dummy
        boolean sessionEnabled = false;
        if(sessionEnabled) {
            // check if a list of allowed web applications is present
            // if yes, the origin of this request will need to match of the allowed from the given list
        } else {
            httpErrorHandler.sendError(exchange, StatusCodes.BAD_REQUEST, "Session support not available for .", dummyServiceId);
            return;
        }

        //if cookie exists, we extend the session
        Cookie capiSessionCookie = exchange.getRequestCookie(Constants.CAPI_SESSION_COOKIE_NAME);
        if(capiSessionCookie != null) {
            exchange.setStatusCode(StatusCodes.CREATED);
            //capiSessionCookie.setMaxAge()
            exchange.getResponseSender().send("a success message");
        } else {
            //set the cookie logic
            exchange.setStatusCode(StatusCodes.CREATED);
            exchange.getResponseSender().send("a success message");
        }
    }
}