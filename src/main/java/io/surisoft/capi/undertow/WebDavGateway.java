package io.surisoft.capi.undertow;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.surisoft.capi.configuration.CAPIConfiguration;
import io.surisoft.capi.exception.AuthorizationException;
import io.surisoft.capi.oidc.AccessGate;
import io.surisoft.capi.schema.OpaResult;
import io.surisoft.capi.schema.WebDavClient;
import io.surisoft.capi.service.OpaWasmService;
import io.surisoft.capi.utils.Constants;
import io.surisoft.capi.utils.HttpUtils;
import io.surisoft.capi.utils.PathBlocklist;
import io.undertow.Undertow;
import io.undertow.UndertowOptions;
import io.undertow.server.HttpServerExchange;
import io.undertow.util.Headers;
import io.undertow.util.Methods;
import io.undertow.util.StatusCodes;
import io.undertow.util.HttpString;
import jakarta.annotation.Nullable;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.SSLContext;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * WebDAV (RFC 4918) listener. Deliberately shares nothing with {@link RestGateway} beyond the proxy
 * plumbing: WebDAV needs {@code OPTIONS} forwarded rather than answered, arbitrary method tokens
 * rather than the CRUD set, and a {@code 401} challenge rather than CAPI's usual {@code 403}.
 *
 * <p>See WEBDAV-DESIGN.md. Phase 1 covers routing, the authorization gate and verb passthrough. The
 * path-mode response rewriting (207 {@code href} bodies) and {@code Destination} rewriting are phase
 * 3; until then a path-routed service needs its backend configured with its public base URI, which
 * most WebDAV servers support (sabre/dav {@code setBaseUri()}, Apache {@code mod_dav} behind an
 * {@code Alias}).
 */
public class WebDavGateway {

    private static final Logger log = LoggerFactory.getLogger(WebDavGateway.class);

    /**
     * The only verbs a {@code webdav-read-only} service accepts. An allow-list: the deny-list it
     * replaced missed extension verbs that write ({@code ACL}, {@code BIND}, {@code MKCALENDAR}, …),
     * and any verb a future RFC adds would have been let through by default.
     */
    private static final Set<String> READ_ONLY_METHODS = Set.of("GET", "HEAD", "OPTIONS", "PROPFIND");

    private static final HttpString DAV_DEPTH = new HttpString(Constants.WEBDAV_HEADER_DEPTH);
    /** Carries a token resolved from the session path prefix to the authorization gate. */
    /** The Destination of a COPY/MOVE in the same path space as the request path (session prefix removed). */
    private static final io.undertow.util.AttachmentKey<String> DESTINATION_PATH =
            io.undertow.util.AttachmentKey.create(String.class);
    private static final HttpString DAV_DESTINATION = new HttpString(Constants.WEBDAV_HEADER_DESTINATION);
    private static final io.undertow.util.AttachmentKey<String> PATH_TOKEN =
            io.undertow.util.AttachmentKey.create(String.class);

    private final int port;
    private final Map<String, WebDavClient> webDavClients;
    private final SSLContext sslContext;
    private final CAPIConfiguration.WebDav config;
    private HttpUtils httpUtils;
    private OpaWasmService opaWasmService;
    private MeterRegistry meterRegistry;
    private io.surisoft.capi.service.WebDavTicketStore ticketStore;
    private io.surisoft.capi.service.WebDavSessionStore sessionStore;
    private Undertow server;
    private PathBlocklist pathBlocklist = PathBlocklist.EMPTY;

    public WebDavGateway(int port,
                         Map<String, WebDavClient> webDavClients,
                         @Nullable SSLContext sslContext,
                         CAPIConfiguration.WebDav config) {
        this.port = port;
        this.webDavClients = webDavClients;
        this.sslContext = sslContext;
        this.config = config;
    }

    public void setHttpUtils(HttpUtils httpUtils) {
        this.httpUtils = httpUtils;
    }

    public void setOpaWasmService(@Nullable OpaWasmService opaWasmService) {
        this.opaWasmService = opaWasmService;
    }

    public void setMeterRegistry(@Nullable MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    /** The emergency blocklist ({@code capi.blockedPaths}). */
    public void setPathBlocklist(@Nullable PathBlocklist pathBlocklist) {
        this.pathBlocklist = pathBlocklist != null ? pathBlocklist : PathBlocklist.EMPTY;
    }

    public void setTicketStore(@Nullable io.surisoft.capi.service.WebDavTicketStore ticketStore) {
        this.ticketStore = ticketStore;
    }

    public void setSessionStore(@Nullable io.surisoft.capi.service.WebDavSessionStore sessionStore) {
        this.sessionStore = sessionStore;
    }

    public void runProxy() {
        Undertow.Builder builder = Undertow.builder();
        if (sslContext != null) {
            builder.addHttpsListener(port, Constants.UNDERTOW_LISTENING_ADDRESS, sslContext);
        } else {
            builder.addHttpListener(port, Constants.UNDERTOW_LISTENING_ADDRESS);
        }
        // No ENABLE_HTTP2: WebDAV clients are overwhelmingly HTTP/1.1 and nothing in the protocol
        // benefits from h2.
        //
        // Entity size is pinned, not inherited: Undertow's own default became 2 MiB in 2.3.21, which
        // would reject essentially every real WebDAV upload. A large PUT is the normal case here.
        builder.setServerOption(UndertowOptions.MAX_ENTITY_SIZE, config.getMaxRequestSize());
        builder.setHandler(this::handle);
        server = builder.build();
        server.start();
        log.info("WebDAV Gateway started on port {} (routing: {}, maxRequestSize={})", port, config.getRouting(),
                config.getMaxRequestSize() < 0 ? "unlimited" : config.getMaxRequestSize());
    }

    private void handle(HttpServerExchange exchange) throws Exception {
        String requestPath = exchange.getRequestPath();
        String method = exchange.getRequestMethod().toString().toUpperCase(Locale.ROOT);

        if (Constants.CAPI_HEALTH_PATH.equals(requestPath)) {
            exchange.setStatusCode(HttpServletResponse.SC_OK);
            exchange.endExchange();
            return;
        }

        if (ticketStore != null
                && config.getTicket() != null
                && config.getTicket().isEnabled()
                && config.getTicket().getPath().equals(requestPath)) {
            issueTicket(exchange);
            return;
        }

        // A session id in the path, stripped before anything else looks at the path. Unlike a query
        // string this survives the client deriving a parent-collection URL by truncating the filename,
        // which is the only reason the first request authenticated and nothing after it did.
        requestPath = consumeSessionPath(exchange, requestPath);
        if (requestPath == null) {
            log.debug("WebDAV request rejected, session prefix percent-encoded in the request URI");
            exchange.setStatusCode(Constants.BAD_REQUEST_CODE);
            exchange.endExchange();
            return;
        }

        // Host first, then path — a service that opted into a hostname is never also path-reachable.
        WebDavClient client = resolveByHost(exchange);
        boolean hostMode = client != null;
        if (client == null && config.isPathRoutingEnabled()) {
            client = resolveByPath(requestPath);
        }

        // OPTIONS * is a server-wide capability query. It is routable in host mode; in path mode the
        // path is literally "*" and maps to no service, so answer it here — with Allow, and
        // deliberately WITHOUT a DAV header, because CAPI is not itself a WebDAV server and must not
        // assert compliance classes it has not verified.
        if (client == null && "OPTIONS".equals(method) && "*".equals(requestPath)) {
            exchange.setStatusCode(HttpServletResponse.SC_OK);
            exchange.getResponseHeaders().put(Headers.ALLOW,
                    "OPTIONS, GET, HEAD, PUT, DELETE, POST, PROPFIND, PROPPATCH, MKCOL, COPY, MOVE, LOCK, UNLOCK");
            exchange.endExchange();
            return;
        }

        // Emergency blocklist, answered like an unknown service. Checked on the raw URI too, which still
        // carries the session prefix — harmless, the prefix is never a rule segment.
        String blockedBy = pathBlocklist.match(exchange);
        if (blockedBy == null) {
            blockedBy = pathBlocklist.match(requestPath);
        }
        if (blockedBy != null) {
            PathBlocklist.count(meterRegistry, "webdav", blockedBy, client != null ? client.getServiceId() : null);
            log.debug("Blocked by capi.blockedPaths rule {}: {}", blockedBy, requestPath);
            exchange.setStatusCode(Constants.NOT_FOUND_CODE);
            exchange.endExchange();
            return;
        }

        if (client == null) {
            log.debug("No WebDAV service for host={} path={}", hostHeader(exchange), requestPath);
            exchange.setStatusCode(Constants.NOT_FOUND_CODE);
            exchange.endExchange();
            return;
        }

        // The request path and the Destination header are both attacker-influenced filenames, so the
        // dot-segment guard matters more here than on REST. Reuses RestGateway's segment-wise check
        // (a pure static in this package) rather than a second copy that could drift from it. The
        // Destination gets the same check, and its own authorization, in checkDestination().
        // Decoded to a fixed point first: Undertow decodes once, so %252e%252e arrives as the segment
        // %2e%2e, which a backend that decodes again (httpd, nginx) resolves to "..".
        if (RestGateway.containsDotSegment(PathBlocklist.decodeFully(requestPath))) {
            log.debug("WebDAV request rejected, dot segment in path: {}", requestPath);
            exchange.setStatusCode(Constants.BAD_REQUEST_CODE);
            exchange.endExchange();
            return;
        }

        if (client.isReadOnly() && !READ_ONLY_METHODS.contains(method)) {
            log.debug("WebDAV {} refused on read-only service {}", method, client.getServiceId());
            exchange.setStatusCode(Constants.FORBIDDEN_CODE);
            exchange.endExchange();
            return;
        }

        if (!depthAllowed(exchange, client)) {
            exchange.setStatusCode(Constants.FORBIDDEN_CODE);
            exchange.endExchange();
            return;
        }

        if (("COPY".equals(method) || "MOVE".equals(method)) && !checkDestination(exchange, client, hostMode)) {
            return; // checkDestination() has written the status and ended the exchange
        }

        if (!authorize(exchange, client)) {
            return; // authorize() has written the status and ended the exchange
        }

        // A token in the query string must not reach the backend: it would land in the backend's
        // access log, and for WebDAV the backend is frequently a plain file server with no notion
        // that the parameter is a credential. RestGateway does the same.
        if (httpUtils != null) {
            httpUtils.stripQueryParameterToken(exchange);
        }

        if (!hostMode && !stripServicePrefix(exchange, client)) {
            log.debug("WebDAV request rejected, service prefix percent-encoded in the request URI");
            exchange.setStatusCode(Constants.BAD_REQUEST_CODE);
            exchange.endExchange();
            return;
        }

        client.getHttpHandler().handleRequest(exchange);
    }

    /**
     * Resolves and removes a leading {@code /<prefix>/<session-id>} from the request path.
     *
     * <p>The backend must never see it, so the exchange's path, URI and relative path are all rewritten
     * before routing. An unknown or expired id is left in place rather than stripped, so it falls
     * through to normal routing and fails as an ordinary unauthenticated request.
     *
     * <p>The decoded path keeps driving routing and authorization; the request URI — what is forwarded —
     * is cut from the <em>raw</em> URI, so the backend gets the remainder still percent-encoded. Setting
     * it to the decoded remainder, as before, put a decoded CR LF on the backend's request line.
     *
     * @return the path the rest of the handler should use, or null when the raw URI does not carry the
     *         same prefix and id literally (part of it was percent-encoded): refused with 400
     */
    private @Nullable String consumeSessionPath(HttpServerExchange exchange, String requestPath) {
        String prefix = config.getSessionPathPrefix();
        if (sessionStore == null || prefix == null || prefix.isBlank() || !requestPath.startsWith(prefix)) {
            return requestPath;
        }
        int idEnd = requestPath.indexOf('/', prefix.length());
        String id = idEnd < 0 ? requestPath.substring(prefix.length()) : requestPath.substring(prefix.length(), idEnd);
        String token = sessionStore.resolve(id);
        if (token == null) {
            log.debug("WebDAV session id in path is unknown or expired");
            return requestPath;
        }
        String remainder = (idEnd < 0 || idEnd + 1 > requestPath.length()) ? "/" : requestPath.substring(idEnd);
        if (remainder.isEmpty()) {
            remainder = "/";
        }
        String rawPrefix = prefix + id;
        String raw = RestGateway.rawPath(exchange);
        if (!raw.startsWith(rawPrefix) || (raw.length() > rawPrefix.length() && raw.charAt(rawPrefix.length()) != '/')) {
            return null;
        }
        String rawRemainder = raw.length() > rawPrefix.length() ? raw.substring(rawPrefix.length()) : "/";
        exchange.putAttachment(PATH_TOKEN, token);
        exchange.setRequestPath(remainder);
        exchange.setRequestURI(rawRemainder, false);
        exchange.setRelativePath(rawRemainder);
        return remainder;
    }

    // ---- routing ----

    private @Nullable WebDavClient resolveByHost(HttpServerExchange exchange) {
        if (!config.isHostRoutingEnabled()) {
            return null;
        }
        String host = hostHeader(exchange);
        return host == null ? null : clientForHost(host);
    }

    /** Host header, lowercased and with any port removed. IPv6 literals keep their brackets. */
    private static @Nullable String hostHeader(HttpServerExchange exchange) {
        String host = exchange.getRequestHeaders().getFirst(Headers.HOST);
        if (host == null || host.isBlank()) {
            return null;
        }
        host = host.trim().toLowerCase(Locale.ROOT);
        if (host.startsWith("[")) {
            int close = host.indexOf(']');
            return close < 0 ? host : host.substring(0, close + 1);
        }
        int colon = host.indexOf(':');
        return colon < 0 ? host : host.substring(0, colon);
    }

    /** {@code /{service}/{group}/…} → the client registered under {@code /service/group}. */
    private @Nullable WebDavClient resolveByPath(String requestPath) {
        String[] parts = requestPath.split("/");
        if (parts.length < 3) {
            return null;
        }
        return webDavClients.get("/" + parts[1] + "/" + parts[2]);
    }

    /**
     * Rewrites the exchange into backend path space by dropping {@code /{service}/{group}} from the
     * <em>raw</em> request URI as a literal prefix — the same mechanism {@link RestGateway} uses before
     * dispatching to the proxy. The decoded path must never be forwarded: a decoded CR LF in it splits
     * the backend request, and a decoded {@code %3f} or {@code %23} becomes a query or fragment.
     *
     * @return false when the raw URI does not start with the prefix as whole segments (it was
     *         percent-encoded, so the path routed on is not the one that would be forwarded)
     */
    private boolean stripServicePrefix(HttpServerExchange exchange, WebDavClient client) {
        String raw = RestGateway.rawPath(exchange);
        String prefix = client.getServiceId();
        if (!raw.startsWith(prefix) || (raw.length() > prefix.length() && raw.charAt(prefix.length()) != '/')) {
            return false;
        }
        String remainder = raw.substring(prefix.length());
        if (remainder.isEmpty()) {
            remainder = "/";
        }
        String forwardPath = client.getRootContext() != null
                ? client.getRootContext() + (remainder.equals("/") ? "" : remainder)
                : remainder;
        if (forwardPath.isEmpty()) {
            forwardPath = "/";
        }
        exchange.setRequestURI(forwardPath, false);
        exchange.setRelativePath(forwardPath);
        return true;
    }

    // ---- Depth bound ----

    /**
     * {@code Depth: infinity} is an amplification lever: one small request, unbounded backend work
     * and an unbounded response. Some sync clients use it legitimately and this listener is internal
     * only, so it ships observing rather than enforcing — watch
     * {@code capi_webdav_depth_total{action="observed"}} on real traffic before setting
     * {@code enforceMaxDepth: true}.
     */
    private boolean depthAllowed(HttpServerExchange exchange, WebDavClient client) {
        String depth = exchange.getRequestHeaders().getFirst(DAV_DEPTH);
        if (depth == null) {
            return true;
        }
        depth = depth.trim();
        int value;
        if ("infinity".equalsIgnoreCase(depth)) {
            value = Integer.MAX_VALUE;
        } else {
            try {
                value = Integer.parseInt(depth);
            } catch (NumberFormatException e) {
                return true; // let the backend reject a malformed Depth per RFC 4918
            }
        }
        if (config.getMaxDepth() <= 0 || value <= config.getMaxDepth()) {
            return true;
        }
        count("capi_webdav_depth_total", client, config.isEnforceMaxDepth() ? "rejected" : "observed");
        if (!config.isEnforceMaxDepth()) {
            return true;
        }
        log.debug("WebDAV Depth {} exceeds maxDepth {} on {}", depth, config.getMaxDepth(), client.getServiceId());
        return false;
    }

    // ---- authorization ----

    /**
     * The subscription and policy gate. Two deliberate divergences from the rest of CAPI:
     *
     * <ul>
     *   <li>a missing or invalid credential answers {@code 401} with {@code WWW-Authenticate}, not
     *       {@code 403}. A {@code 403} does not make Explorer or Finder prompt for credentials, so
     *       the mount simply fails with no way for the user to authenticate;</li>
     *   <li>an authenticated caller who is not permitted still gets {@code 403}, matching the house
     *       convention.</li>
     * </ul>
     *
     * @return true when the request may proceed; otherwise the response has already been written
     */
    /**
     * Mints a ticket for the caller's own bearer token.
     *
     * <p>Authenticated like any other request: the caller proves who it is with a normal
     * {@code Authorization} header, and the ticket it gets back stands in for exactly that token. It
     * grants nothing extra — the token is still run through the subscription and policy checks when
     * the ticket is redeemed.
     */
    private void issueTicket(HttpServerExchange exchange) {
        // POST only. Minting is a state-changing operation, and on GET it could be triggered by
        // anything that merely follows a link, and cached by an intermediary that ignores no-store.
        if (!Methods.POST.equals(exchange.getRequestMethod())) {
            exchange.setStatusCode(StatusCodes.METHOD_NOT_ALLOWED);
            exchange.getResponseHeaders().put(Headers.ALLOW, "POST");
            exchange.endExchange();
            return;
        }
        if (httpUtils == null) {
            exchange.setStatusCode(Constants.FORBIDDEN_CODE);
            exchange.endExchange();
            return;
        }
        String accessToken;
        try {
            accessToken = httpUtils.processAuthorizationAccessToken(exchange);
        } catch (AuthorizationException e) {
            accessToken = null;
        }
        if (accessToken == null || accessToken.isBlank()) {
            exchange.setStatusCode(Constants.UNAUTHORIZED_CODE);
            exchange.getResponseHeaders().put(Headers.WWW_AUTHENTICATE, "Bearer");
            exchange.endExchange();
            return;
        }

        // Validate before minting. Without this the endpoint hands back a perfectly good-looking
        // ticket for a dead token, and the failure surfaces much later at the authorization gate as
        // an opaque 403 on a document request — a long way from the cause. A credential was presented
        // and rejected, so this is 403 rather than 401.
        try {
            httpUtils.authorizeRequest(accessToken);
        } catch (AuthorizationException e) {
            log.debug("WebDAV ticket refused: the presented token is not valid ({})", e.getMessage());
            exchange.setStatusCode(Constants.FORBIDDEN_CODE);
            exchange.getResponseHeaders().put(Headers.CONTENT_TYPE, "application/json");
            exchange.getResponseHeaders().put(Headers.CACHE_CONTROL, "no-store");
            exchange.getResponseSender().send(
                    "{\"error\":\"invalid_token\",\"message\":\"The access token is expired or not valid.\"}");
            return;
        }
        String ticket = ticketStore.issue(accessToken);
        if (ticket == null) {
            exchange.setStatusCode(503);
            exchange.endExchange();
            return;
        }

        // Also a reusable session, because the single-use ticket only ever reaches the first request:
        // a WebDAV client derives a parent-collection URL by truncating the filename and drops the
        // query string with it. Put the session id in the PATH and it survives that truncation.
        String session = sessionStore == null ? null : sessionStore.create(accessToken);
        String sessionPath = (session == null || config.getSessionPathPrefix() == null
                || config.getSessionPathPrefix().isBlank())
                ? null
                : config.getSessionPathPrefix() + session;

        StringBuilder json = new StringBuilder("{\"ticket\":\"").append(ticket)
                .append("\",\"expiresIn\":").append(config.getTicket().getTtlSeconds());
        if (session != null) {
            json.append(",\"session\":\"").append(session)
                .append("\",\"sessionPath\":\"").append(sessionPath)
                .append("\",\"sessionExpiresIn\":").append(config.getSessionTtlSeconds());
        }
        json.append('}');

        exchange.setStatusCode(HttpServletResponse.SC_OK);
        exchange.getResponseHeaders().put(Headers.CONTENT_TYPE, "application/json");
        exchange.getResponseHeaders().put(Headers.CACHE_CONTROL, "no-store");
        exchange.getResponseSender().send(json.toString());
    }

    /**
     * A ticket in the query string, redeemed into the access token it stands for.
     *
     * <p>Redeeming consumes it, so the copy left behind in the client's recent-documents list cannot
     * be replayed.
     */

    private @Nullable String redeemTicket(HttpServerExchange exchange) {
        if (ticketStore == null || config.getTicket() == null || !config.getTicket().isEnabled()) {
            return null;
        }
        java.util.Deque<String> values = exchange.getQueryParameters().get("ticket");
        if (values == null || values.isEmpty()) {
            return null;
        }
        return ticketStore.redeem(values.getFirst());
    }

    /**
     * Authorization through the shared {@link AccessGate}: the rules of REST, WebSocket and gRPC.
     * The token is verified (signature, expiry) before any policy sees its claims, {@code secured}
     * needs a {@code subscription-group} or an {@code opa-rego}, and a policy with no engine to
     * evaluate it is a refusal.
     *
     * <p>This replaced a bespoke check that only verified the token inside the subscription branch:
     * with {@code secured: false} and {@code opa-rego}, OPA was handed an unverified token, and with
     * no OPA engine configured the service was open (CAPI-02).
     */
    // ---- COPY / MOVE Destination ----

    /**
     * A COPY or MOVE writes to its {@code Destination}, so that path must pass what the request path
     * passes: no dot segments, the same service, and (in {@link #authorize}) the authorization gate.
     * Before, only the source was checked, so a policy scoped by path could be sidestepped by moving
     * an allowed file onto a path it protects. The header still reaches the backend unchanged.
     *
     * @return false when refused, with the response written
     */
    private boolean checkDestination(HttpServerExchange exchange, WebDavClient client, boolean hostMode) {
        String header = exchange.getRequestHeaders().getFirst(DAV_DESTINATION);
        if (header == null || header.isBlank()) {
            return true; // required by RFC 4918; the backend answers 400 for its absence
        }
        java.net.URI destination;
        try {
            destination = new java.net.URI(header.trim());
        } catch (java.net.URISyntaxException e) {
            log.debug("WebDAV {} refused, unparsable Destination", exchange.getRequestMethod());
            exchange.setStatusCode(Constants.BAD_REQUEST_CODE);
            exchange.endExchange();
            return false;
        }
        String rawPath = destination.getRawPath();
        String path = destination.getPath();
        if (rawPath == null || path == null || !path.startsWith("/")) {
            exchange.setStatusCode(Constants.BAD_REQUEST_CODE);
            exchange.endExchange();
            return false;
        }
        if (RestGateway.containsDotSegment(PathBlocklist.decodeFully(rawPath))) {
            log.debug("WebDAV {} refused, dot segment in Destination: {}", exchange.getRequestMethod(), rawPath);
            exchange.setStatusCode(Constants.BAD_REQUEST_CODE);
            exchange.endExchange();
            return false;
        }

        path = withoutSessionPrefix(path);
        boolean sameService;
        if (hostMode) {
            // The host picked the service, so the Destination's host must pick the same one. A
            // relative Destination stays on this host.
            String host = destination.getHost();
            sameService = host == null || client == clientForHost(host.toLowerCase(Locale.ROOT));
        } else {
            // The service's own /{service}/{group} segments, wherever they start: a proxy in front of
            // CAPI may strip a public prefix from the request line, but not from the header the client
            // wrote. Authorization then sees the path from there on, the request's own path space.
            int at = (path + "/").indexOf(client.getServiceId() + "/");
            sameService = at >= 0;
            if (sameService) {
                path = path.substring(at);
            }
        }
        if (!sameService) {
            log.debug("WebDAV {} refused, Destination outside {}", exchange.getRequestMethod(), client.getServiceId());
            exchange.setStatusCode(Constants.FORBIDDEN_CODE);
            exchange.endExchange();
            return false;
        }
        exchange.putAttachment(DESTINATION_PATH, path);
        return true;
    }

    /** {@code /<prefix>/<id>/rest} → {@code /rest}; the id is not resolved, the source request carried it. */
    private String withoutSessionPrefix(String path) {
        String prefix = config.getSessionPathPrefix();
        if (sessionStore == null || prefix == null || prefix.isBlank() || !path.startsWith(prefix)) {
            return path;
        }
        int idEnd = path.indexOf('/', prefix.length());
        return idEnd < 0 ? "/" : path.substring(idEnd);
    }

    private @Nullable WebDavClient clientForHost(String host) {
        for (WebDavClient candidate : webDavClients.values()) {
            if (candidate.getWebdavHost() != null && candidate.getWebdavHost().equals(host)) {
                return candidate;
            }
        }
        return null;
    }

    private boolean authorize(HttpServerExchange exchange, WebDavClient client) {
        String opaRego = client.getOpaRego() == null || client.getOpaRego().isBlank() ? null : client.getOpaRego();
        if (!AccessGate.requiresAuthorization(client.requiresSubscription(), false, false, opaRego)) {
            return true;
        }

        if (httpUtils == null) {
            log.error("WebDAV service {} is secured but no token validator is configured; refusing",
                    client.getServiceId());
            challenge(exchange, client, "Authorization not available");
            return false;
        }

        // Three credential sources, most specific first.
        //
        // 1. a session id in the path, already resolved and stripped before routing. This is the only
        //    one that survives the client deriving a URL by truncating the filename.
        String accessToken = exchange.getAttachment(PATH_TOKEN);

        if (accessToken == null) {
            // 2. a single-use ticket in the query string. Reaches only the request whose URL the
            //    caller authored, so it cannot carry the session on its own.
            accessToken = redeemTicket(exchange);
        }

        if (accessToken == null) {
            // 3. an ordinary Authorization header, query token or oauth2 cookie.
            try {
                accessToken = httpUtils.processAuthorizationAccessToken(exchange);
            } catch (AuthorizationException e) {
                challenge(exchange, client, "Invalid authorization");
                return false;
            }
        }
        if (accessToken == null) {
            challenge(exchange, client, "Authorization required");
            return false;
        }

        AccessGate gate = new AccessGate(httpUtils, opaWasmService);
        String requestMethod = exchange.getRequestMethod() != null ? exchange.getRequestMethod().toString() : null;
        java.util.Map<String, Object> clientAddress = io.surisoft.capi.utils.ClientAddress.describe(exchange);
        AccessGate.Decision decision = gate.authorize(client.getServiceId(), client.getSubscriptionRole(), opaRego,
                accessToken, requestMethod, exchange.getRequestPath(), clientAddress);
        String destinationPath = exchange.getAttachment(DESTINATION_PATH);
        if (decision.allowed() && destinationPath != null) {
            // The same question for the path being written: a policy scoped by path sees both.
            decision = gate.authorize(client.getServiceId(), client.getSubscriptionRole(), opaRego,
                    accessToken, requestMethod, destinationPath, clientAddress);
        }
        switch (decision.outcome()) {
            case ALLOWED -> {
                return true;
            }
            case UNAUTHENTICATED -> {
                challenge(exchange, client, decision.message());
                return false;
            }
            case POLICY_UNAVAILABLE -> {
                // Transient: the OPA bundle is not loaded yet.
                log.debug("WebDAV call to {} refused: {}", client.getServiceId(), decision.message());
                exchange.getResponseHeaders().put(Headers.RETRY_AFTER, "1");
                exchange.setStatusCode(io.undertow.util.StatusCodes.SERVICE_UNAVAILABLE);
                exchange.endExchange();
                return false;
            }
            default -> {
                deny(exchange, decision.message() + " (" + client.getServiceId() + ")");
                return false;
            }
        }
    }

    /**
     * 401 with a plain {@code Bearer} challenge.
     *
     * <p>Deliberately minimal. Richer challenges were tried against a real Office client and all made
     * things worse: {@code Bearer realm=…, authorization_uri=…} is the shape of Microsoft's Azure AD
     * challenge, so Office signed in to Microsoft and then probed the origin instead of the requested
     * path; {@code X-MS-CookieUri} was ignored outright. The client is told it needs a credential and
     * nothing more — a {@code 401} rather than {@code 403} because only the former is recoverable.
     */
    private void challenge(HttpServerExchange exchange, @Nullable WebDavClient client, String message) {
        exchange.setStatusCode(Constants.UNAUTHORIZED_CODE);
        exchange.getResponseHeaders().put(Headers.WWW_AUTHENTICATE, "Bearer");
        log.debug("WebDAV request unauthenticated: {}", message);
        exchange.endExchange();
    }


    /**
     * 403 — the caller authenticated but is not permitted.
     *
     * <p>The reason is logged rather than returned: a bare 403 cannot distinguish "the service
     * declares no subscriptionGroup" from "the token lacks it" from "a policy refused", and those
     * have completely different fixes. It stays out of the response so the gateway does not tell a
     * caller why it failed.
     */
    private void deny(HttpServerExchange exchange, String reason) {
        log.debug("WebDAV request denied: {}", reason);
        exchange.setStatusCode(Constants.FORBIDDEN_CODE);
        exchange.endExchange();
    }

    private void count(String name, WebDavClient client, String action) {
        if (meterRegistry == null) {
            return;
        }
        Counter.builder(name)
                .tag("service", client.getServiceId() != null ? client.getServiceId() : "unknown")
                .tag("action", action)
                .register(meterRegistry)
                .increment();
    }

    public void stop() {
        if (server != null) {
            log.info("Stopping WebDAV Gateway on port {}", port);
            server.stop();
        }
    }
}
