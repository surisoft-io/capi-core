package io.surisoft.capi.undertow;

import io.surisoft.capi.exception.CapiUndertowException;
import io.surisoft.capi.schema.WebsocketClient;
import io.surisoft.capi.utils.Constants;
import io.surisoft.capi.utils.WebsocketUtils;
import io.undertow.server.HttpHandler;
import io.undertow.server.HttpServerExchange;
import io.undertow.server.ServerConnection;
import io.undertow.util.HeaderMap;
import io.undertow.util.HttpString;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.quality.Strictness;
import org.mockito.junit.jupiter.MockitoSettings;

import javax.net.ssl.SSLContext;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class WebsocketGatewayTest {

    @Mock
    private WebsocketUtils websocketUtils;
    @Mock
    private SSLContext sslContext;

    private Map<String, WebsocketClient> webSocketClients;
    private List<String> accessControlAllowHeaders;

    private WebsocketGateway runningGateway;

    @BeforeEach
    void setUp() {
        webSocketClients = new HashMap<>();
        accessControlAllowHeaders = new ArrayList<>(List.of("Authorization", "Content-Type"));
    }

    @AfterEach
    void tearDown() {
        if (runningGateway != null) {
            runningGateway.stop();
            runningGateway = null;
        }
    }

    @Test
    void constructor_initializesFields() {
        WebsocketGateway gateway = new WebsocketGateway(
                8080, 2, webSocketClients, websocketUtils, sslContext,
                accessControlAllowHeaders, "oauth2-cookie"
        );
        assertNotNull(gateway);
    }

    @Test
    void constructor_withNullSslContext_initializesFields() {
        WebsocketGateway gateway = new WebsocketGateway(
                8080, 2, webSocketClients, websocketUtils, null,
                accessControlAllowHeaders, "oauth2-cookie"
        );
        assertNotNull(gateway);
    }

    @Test
    void constructor_withEmptyHeaders_initializesFields() {
        WebsocketGateway gateway = new WebsocketGateway(
                8080, 2, webSocketClients, websocketUtils, null,
                Collections.emptyList(), null
        );
        assertNotNull(gateway);
    }

    @Test
    void constructor_withNullOauth2CookieName_initializesFields() {
        WebsocketGateway gateway = new WebsocketGateway(
                8080, 2, webSocketClients, websocketUtils, sslContext,
                accessControlAllowHeaders, null
        );
        assertNotNull(gateway);
    }

    @Test
    void constructor_withEmptyOauth2CookieName_initializesFields() {
        WebsocketGateway gateway = new WebsocketGateway(
                8080, 2, webSocketClients, websocketUtils, sslContext,
                accessControlAllowHeaders, ""
        );
        assertNotNull(gateway);
    }

    @Test
    void stop_whenServerIsNull_doesNotThrow() {
        WebsocketGateway gateway = new WebsocketGateway(
                8080, 2, webSocketClients, websocketUtils, null,
                accessControlAllowHeaders, null
        );
        // server is null because runProxy() was never called
        assertDoesNotThrow(gateway::stop);
    }

    @Test
    void stop_whenServerIsNull_withSsl_doesNotThrow() {
        WebsocketGateway gateway = new WebsocketGateway(
                8080, 2, webSocketClients, websocketUtils, sslContext,
                accessControlAllowHeaders, "cookie"
        );
        assertDoesNotThrow(gateway::stop);
    }

    @Test
    void constructor_withWebsocketClients_preservesMap() {
        WebsocketClient client = new WebsocketClient();
        client.setServiceId("test-ws-service");
        client.setPath("/ws/test");
        webSocketClients.put("/test/ws", client);

        WebsocketGateway gateway = new WebsocketGateway(
                8080, 2, webSocketClients, websocketUtils, null,
                accessControlAllowHeaders, null
        );
        assertNotNull(gateway);
    }

    @Test
    void constructor_differentPorts() {
        WebsocketGateway gateway1 = new WebsocketGateway(
                8081, 2, webSocketClients, websocketUtils, null,
                accessControlAllowHeaders, null
        );
        WebsocketGateway gateway2 = new WebsocketGateway(
                9090, 2, webSocketClients, websocketUtils, null,
                accessControlAllowHeaders, null
        );
        assertNotNull(gateway1);
        assertNotNull(gateway2);
    }

    // === New tests to increase coverage ===

    // ---- SEC-07 / F13: cross-site WebSocket hijacking ----

    private java.lang.reflect.Method originAllowedMethod() throws Exception {
        java.lang.reflect.Method m = WebsocketGateway.class.getDeclaredMethod(
                "originAllowed", HttpServerExchange.class, WebsocketClient.class);
        m.setAccessible(true);
        return m;
    }

    private WebsocketGateway originGateway(boolean enforce, java.util.List<String> allowed) {
        WebsocketGateway gw = new WebsocketGateway(
                8080, 2, webSocketClients, websocketUtils, null, accessControlAllowHeaders, null);
        gw.setEnforceOriginCheck(enforce);
        gw.setCorsPolicy(new io.surisoft.capi.utils.CorsPolicy(allowed));
        return gw;
    }

    private static HttpServerExchange exchangeWithOrigin(String origin) {
        HttpServerExchange exchange = mock(HttpServerExchange.class);
        HeaderMap headers = new HeaderMap();
        if (origin != null) {
            headers.put(HttpString.tryFromString("Origin"), origin);
        }
        when(exchange.getRequestHeaders()).thenReturn(headers);
        return exchange;
    }

    private static WebsocketClient wsClient() {
        WebsocketClient client = new WebsocketClient();
        client.setServiceId("/chat/v1");
        return client;
    }

    @Test
    void noOriginHeader_isAlwaysAllowed() throws Exception {
        // Browsers always send Origin on a handshake, so its absence means a non-browser client —
        // which is not what cross-site hijacking uses. Refusing these would break every
        // server-to-server WebSocket client for no security gain.
        WebsocketGateway gw = originGateway(true, List.of("https://app.example"));
        assertTrue((boolean) originAllowedMethod().invoke(gw, exchangeWithOrigin(null), wsClient()));
    }

    @Test
    void allowlistedOrigin_isAllowedWhileEnforcing() throws Exception {
        WebsocketGateway gw = originGateway(true, List.of("https://app.example"));
        assertTrue((boolean) originAllowedMethod().invoke(gw, exchangeWithOrigin("https://app.example"), wsClient()));
    }

    @Test
    void unlistedOrigin_isRefusedWhileEnforcing() throws Exception {
        WebsocketGateway gw = originGateway(true, List.of("https://app.example"));
        assertFalse((boolean) originAllowedMethod().invoke(gw, exchangeWithOrigin("https://evil.example"), wsClient()));
    }

    @Test
    void unlistedOrigin_isAllowedWhileObserving() throws Exception {
        // The default: counted, not refused, so an upgrade that works today keeps working.
        WebsocketGateway gw = originGateway(false, List.of("https://app.example"));
        assertTrue((boolean) originAllowedMethod().invoke(gw, exchangeWithOrigin("https://evil.example"), wsClient()));
    }

    @Test
    void perServiceOriginsOverrideTheGatewayList() throws Exception {
        WebsocketGateway gw = originGateway(true, List.of("https://portal.example"));
        WebsocketClient owned = wsClient();
        owned.setCorsPolicy(io.surisoft.capi.utils.CorsPolicy.fromCsv("https://team-app.example"));

        assertTrue((boolean) originAllowedMethod().invoke(gw, exchangeWithOrigin("https://team-app.example"), owned));
        // Declaring origins replaces the gateway list for that service, as it does for CORS.
        assertFalse((boolean) originAllowedMethod().invoke(gw, exchangeWithOrigin("https://portal.example"), owned));
    }

    @Test
    void wildcardAllowsAnyOrigin() throws Exception {
        WebsocketGateway gw = originGateway(true, List.of("*"));
        assertTrue((boolean) originAllowedMethod().invoke(gw, exchangeWithOrigin("https://anything.example"), wsClient()));
    }

    @Test
    void processOrigin_validOrigin_setsResponseHeader() throws Exception {
        io.surisoft.capi.configuration.CAPIConfiguration.Websocket wsConfig = new io.surisoft.capi.configuration.CAPIConfiguration.Websocket();
        wsConfig.setContextPath("/ws/*");
        WebsocketUtils realUtils = new WebsocketUtils(wsConfig, null, null);
        realUtils.setCorsEnabled(true);
        realUtils.setCorsPolicy(new io.surisoft.capi.utils.CorsPolicy(List.of("http://example.com")));

        HttpServerExchange exchange = mock(HttpServerExchange.class);
        HeaderMap responseHeaders = new HeaderMap();
        when(exchange.getResponseHeaders()).thenReturn(responseHeaders);

        Method processOrigin = WebsocketUtils.class.getDeclaredMethod("processOrigin", HttpServerExchange.class, String.class);
        processOrigin.setAccessible(true);
        processOrigin.invoke(realUtils, exchange, "http://example.com");

        String value = responseHeaders.getFirst(HttpString.tryFromString(Constants.ACCESS_CONTROL_ALLOW_ORIGIN));
        assertEquals("http://example.com", value);
    }

    @Test
    void processOrigin_originNotOnAllowlist_doesNotSetHeader() throws Exception {
        io.surisoft.capi.configuration.CAPIConfiguration.Websocket wsConfig = new io.surisoft.capi.configuration.CAPIConfiguration.Websocket();
        wsConfig.setContextPath("/ws/*");
        WebsocketUtils realUtils = new WebsocketUtils(wsConfig, null, null);
        realUtils.setCorsEnabled(true);
        realUtils.setCorsPolicy(new io.surisoft.capi.utils.CorsPolicy(List.of("http://example.com")));

        HttpServerExchange exchange = mock(HttpServerExchange.class);
        HeaderMap responseHeaders = new HeaderMap();
        when(exchange.getResponseHeaders()).thenReturn(responseHeaders);

        Method processOrigin = WebsocketUtils.class.getDeclaredMethod("processOrigin", HttpServerExchange.class, String.class);
        processOrigin.setAccessible(true);
        // Syntactically valid, but not configured — must not be echoed.
        processOrigin.invoke(realUtils, exchange, "http://evil.example");

        assertNull(responseHeaders.getFirst(HttpString.tryFromString(Constants.ACCESS_CONTROL_ALLOW_ORIGIN)));
    }

    @Test
    void processOrigin_invalidOrigin_doesNotSetHeader() throws Exception {
        io.surisoft.capi.configuration.CAPIConfiguration.Websocket wsConfig = new io.surisoft.capi.configuration.CAPIConfiguration.Websocket();
        wsConfig.setContextPath("/ws/*");
        WebsocketUtils realUtils = new WebsocketUtils(wsConfig, null, null);

        HttpServerExchange exchange = mock(HttpServerExchange.class);
        HeaderMap responseHeaders = new HeaderMap();
        when(exchange.getResponseHeaders()).thenReturn(responseHeaders);

        Method processOrigin = WebsocketUtils.class.getDeclaredMethod("processOrigin", HttpServerExchange.class, String.class);
        processOrigin.setAccessible(true);
        processOrigin.invoke(realUtils, exchange, "not a url");

        assertNull(responseHeaders.getFirst(HttpString.tryFromString(Constants.ACCESS_CONTROL_ALLOW_ORIGIN)));
    }

    @Test
    void isValidOrigin_validUrl_returnsTrue() throws Exception {
        io.surisoft.capi.configuration.CAPIConfiguration.Websocket wsConfig = new io.surisoft.capi.configuration.CAPIConfiguration.Websocket();
        wsConfig.setContextPath("/ws/*");
        WebsocketUtils realUtils = new WebsocketUtils(wsConfig, null, null);

        Method isValidOrigin = WebsocketUtils.class.getDeclaredMethod("isValidOrigin", String.class);
        isValidOrigin.setAccessible(true);
        assertTrue((Boolean) isValidOrigin.invoke(realUtils, "http://example.com"));
        assertTrue((Boolean) isValidOrigin.invoke(realUtils, "https://example.com:8080/path"));
    }

    @Test
    void isValidOrigin_invalidUrl_returnsFalse() throws Exception {
        io.surisoft.capi.configuration.CAPIConfiguration.Websocket wsConfig = new io.surisoft.capi.configuration.CAPIConfiguration.Websocket();
        wsConfig.setContextPath("/ws/*");
        WebsocketUtils realUtils = new WebsocketUtils(wsConfig, null, null);

        Method isValidOrigin = WebsocketUtils.class.getDeclaredMethod("isValidOrigin", String.class);
        isValidOrigin.setAccessible(true);
        assertFalse((Boolean) isValidOrigin.invoke(realUtils, "not-a-url"));
        assertFalse((Boolean) isValidOrigin.invoke(realUtils, ""));
    }

    @Test
    void processOrigin_originWithNewlines_sanitizes() throws Exception {
        io.surisoft.capi.configuration.CAPIConfiguration.Websocket wsConfig = new io.surisoft.capi.configuration.CAPIConfiguration.Websocket();
        wsConfig.setContextPath("/ws/*");
        WebsocketUtils realUtils = new WebsocketUtils(wsConfig, null, null);
        realUtils.setCorsEnabled(true);
        realUtils.setCorsPolicy(new io.surisoft.capi.utils.CorsPolicy(List.of("http://example.com")));

        HttpServerExchange exchange = mock(HttpServerExchange.class);
        HeaderMap responseHeaders = new HeaderMap();
        when(exchange.getResponseHeaders()).thenReturn(responseHeaders);

        Method processOrigin = WebsocketUtils.class.getDeclaredMethod("processOrigin", HttpServerExchange.class, String.class);
        processOrigin.setAccessible(true);
        processOrigin.invoke(realUtils, exchange, "http://example.com\n");

        // The newline is stripped before the allowlist comparison, so the sanitized origin still
        // matches and the emitted header carries no CR/LF.
        String value = responseHeaders.getFirst(HttpString.tryFromString(Constants.ACCESS_CONTROL_ALLOW_ORIGIN));
        assertNotNull(value);
        assertFalse(value.contains("\n"));
        assertEquals("http://example.com", value);
    }

    @Test
    void constructor_managedHeaders_includesAccessControlAllowHeaders() throws Exception {
        List<String> headers = List.of("Authorization", "Content-Type", "X-Custom");
        WebsocketGateway gateway = new WebsocketGateway(
                8080, 2, webSocketClients, websocketUtils, null,
                headers, null
        );

        Field managedHeadersField = WebsocketGateway.class.getDeclaredField("managedHeaders");
        managedHeadersField.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, String> managedHeaders = (Map<String, String>) managedHeadersField.get(gateway);

        assertTrue(managedHeaders.containsKey("Access-Control-Allow-Headers"));
        String headerValue = managedHeaders.get("Access-Control-Allow-Headers");
        assertTrue(headerValue.contains("Authorization"));
        assertTrue(headerValue.contains("Content-Type"));
        assertTrue(headerValue.contains("X-Custom"));
    }

    @Test
    void constructor_managedHeaders_excludesCredentialsAndIncludesMethods() throws Exception {
        WebsocketGateway gateway = new WebsocketGateway(
                8080, 2, webSocketClients, websocketUtils, null,
                accessControlAllowHeaders, null
        );

        Field managedHeadersField = WebsocketGateway.class.getDeclaredField("managedHeaders");
        managedHeadersField.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, String> managedHeaders = (Map<String, String>) managedHeadersField.get(gateway);

        // Allow-Credentials is emitted per request for an allowlisted origin, never unconditionally.
        assertFalse(managedHeaders.containsKey("Access-Control-Allow-Credentials"));
        assertTrue(managedHeaders.containsKey("Access-Control-Allow-Methods"));
        assertTrue(managedHeaders.containsKey("Access-Control-Max-Age"));
    }

    @Test
    void isValidOrigin_httpsUrl_returnsTrue() throws Exception {
        io.surisoft.capi.configuration.CAPIConfiguration.Websocket wsConfig = new io.surisoft.capi.configuration.CAPIConfiguration.Websocket();
        wsConfig.setContextPath("/ws/*");
        WebsocketUtils realUtils = new WebsocketUtils(wsConfig, null, null);

        Method isValidOrigin = WebsocketUtils.class.getDeclaredMethod("isValidOrigin", String.class);
        isValidOrigin.setAccessible(true);
        assertTrue((Boolean) isValidOrigin.invoke(realUtils, "https://secure.example.com"));
    }

    @Test
    void isValidOrigin_malformedUrl_returnsFalse() throws Exception {
        io.surisoft.capi.configuration.CAPIConfiguration.Websocket wsConfig = new io.surisoft.capi.configuration.CAPIConfiguration.Websocket();
        wsConfig.setContextPath("/ws/*");
        WebsocketUtils realUtils = new WebsocketUtils(wsConfig, null, null);

        Method isValidOrigin = WebsocketUtils.class.getDeclaredMethod("isValidOrigin", String.class);
        isValidOrigin.setAccessible(true);
        assertFalse((Boolean) isValidOrigin.invoke(realUtils, "://bad"));
    }

    // === Integration tests: start real Undertow server and send HTTP requests ===

    private int pickPort() {
        return io.surisoft.capi.TestPorts.next();
    }

    @Test
    void runProxy_healthEndpoint_returns200() throws Exception {
        int port = pickPort();

        runningGateway = new WebsocketGateway(
                port, 2, webSocketClients, websocketUtils, null,
                accessControlAllowHeaders, null
        );
        runningGateway.runProxy();

        HttpClient client = HttpClient.newHttpClient();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/health"))
                .GET()
                .build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode());
    }

    @Test
    void runProxy_unknownPath_returns404() throws Exception {
        int port = pickPort();
        when(websocketUtils.getWebclientId("/unknown/path")).thenReturn("unknown-client");

        runningGateway = new WebsocketGateway(
                port, 2, webSocketClients, websocketUtils, null,
                accessControlAllowHeaders, null
        );
        runningGateway.runProxy();

        HttpClient client = HttpClient.newHttpClient();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/unknown/path"))
                .GET()
                .build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

        assertEquals(404, response.statusCode());
    }

    @Test
    void runProxy_knownPath_noAuth_noSubscription_forwards() throws Exception {
        int port = pickPort();

        String clientKey = "/test/ws";
        String requestPath = "/capi/test/ws/extra";
        when(websocketUtils.getWebclientId(requestPath)).thenReturn(clientKey);
        when(websocketUtils.normalizePathForForwarding(any(WebsocketClient.class), eq(requestPath))).thenReturn("/extra");

        WebsocketClient wsClient = new WebsocketClient();
        wsClient.setServiceId("test");
        wsClient.setPath("/capi/test/ws");
        wsClient.setRequiresSubscription(false);
        // Set a mock HttpHandler that returns 200
        HttpHandler mockHandler = exchange -> {
            exchange.setStatusCode(200);
            exchange.endExchange();
        };
        wsClient.setHttpHandler(mockHandler);
        webSocketClients.put(clientKey, wsClient);

        runningGateway = new WebsocketGateway(
                port, 2, webSocketClients, websocketUtils, null,
                accessControlAllowHeaders, null
        );
        runningGateway.runProxy();

        HttpClient client = HttpClient.newHttpClient();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + requestPath))
                .GET()
                .build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode());
    }

    @Test
    void accessLog_hasTheSameFieldsAsRest_andTheLeftmostEntryAsClientIp() throws Exception {
        int port = pickPort();
        String clientKey = "/test/ws";
        String requestPath = "/capi/test/ws/extra";
        when(websocketUtils.getWebclientId(requestPath)).thenReturn(clientKey);
        when(websocketUtils.normalizePathForForwarding(any(WebsocketClient.class), eq(requestPath))).thenReturn("/extra");
        WebsocketClient wsClient = new WebsocketClient();
        wsClient.setServiceId("test");
        wsClient.setPath("/capi/test/ws");
        wsClient.setRequiresSubscription(false);
        wsClient.setHttpHandler(exchange -> {
            exchange.setStatusCode(200);
            exchange.endExchange();
        });
        webSocketClients.put(clientKey, wsClient);
        runningGateway = new WebsocketGateway(port, 2, webSocketClients, websocketUtils, null,
                accessControlAllowHeaders, null);
        runningGateway.runProxy();

        ch.qos.logback.classic.Logger accessLogger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger("capi.access");
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        accessLogger.addAppender(appender);
        accessLogger.setLevel(ch.qos.logback.classic.Level.INFO);
        try {
            HttpClient.newHttpClient().send(HttpRequest.newBuilder()
                    .uri(URI.create("http://localhost:" + port + requestPath))
                    .header("X-Forwarded-For", "203.0.113.50, 70.41.3.18")
                    .header("User-Agent", "okhttp/4.11.0")
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            for (int i = 0; i < 200 && appender.list.isEmpty(); i++) {
                Thread.sleep(10);
            }
            assertEquals(1, appender.list.size());
            var event = appender.list.get(0);

            assertTrue(event.getFormattedMessage().matches("GET /capi/test/ws/extra 200 \\d+ms 203\\.0\\.113\\.50"),
                    "the leftmost entry, not the whole first header line: " + event.getFormattedMessage());
            java.util.Map<String, Object> fields = new java.util.HashMap<>();
            for (Object argument : event.getArgumentArray()) {
                var marker = (net.logstash.logback.marker.SingleFieldAppendingMarker) argument;
                var getter = net.logstash.logback.marker.SingleFieldAppendingMarker.class.getDeclaredMethod("getFieldValue");
                getter.setAccessible(true);
                fields.put(marker.getFieldName(), getter.invoke(marker));
            }
            assertEquals("203.0.113.50", fields.get("client_ip"));
            assertEquals("203.0.113.50, 70.41.3.18", fields.get("forwarded_for"));
            assertEquals("127.0.0.1", fields.get("peer"));
            assertEquals("okhttp/4.11.0", fields.get("user_agent"));
            assertTrue(fields.containsKey("response_bytes"));
        } finally {
            accessLogger.detachAppender(appender);
        }
    }

    @Test
    void authorize_recordsTheVerifiedSubject_onlyWhenEnabled() {
        com.nimbusds.jose.jwk.RSAKey trusted = io.surisoft.capi.utils.TestJwts.newKey();
        WebsocketGateway gateway = new WebsocketGateway(pickPort(), 2, webSocketClients, websocketUtils, null,
                accessControlAllowHeaders, null);
        gateway.setHttpUtils(new io.surisoft.capi.utils.HttpUtils(null,
                List.of(io.surisoft.capi.utils.TestJwts.processorFor(trusted))));
        WebsocketClient wsClient = new WebsocketClient();
        wsClient.setServiceId("test");
        wsClient.setCanonicalServiceId("test:v1");
        wsClient.setRequiresSubscription(true);
        wsClient.setSubscriptionRole("premium");
        String good = io.surisoft.capi.utils.TestJwts.tokenWithSubscriptions(trusted, "user-1", 300, "premium");

        io.undertow.server.HttpServerExchange off = upgradeWithBearer(good);
        assertEquals(0, gateway.authorize(wsClient, off));
        assertNull(off.getAttachment(io.surisoft.capi.utils.AccessLogFields.VERIFIED_SUBJECT), "off by default");

        gateway.setAccessLogSubject(true);
        io.undertow.server.HttpServerExchange on = upgradeWithBearer(good);
        assertEquals(0, gateway.authorize(wsClient, on));
        assertEquals("user-1", on.getAttachment(io.surisoft.capi.utils.AccessLogFields.VERIFIED_SUBJECT));

        io.undertow.server.HttpServerExchange refused = upgradeWithBearer(
                io.surisoft.capi.utils.TestJwts.tokenWithSubscriptions(trusted, "other", 300, "basic"));
        assertEquals(403, gateway.authorize(wsClient, refused));
        assertNull(refused.getAttachment(io.surisoft.capi.utils.AccessLogFields.VERIFIED_SUBJECT));
    }

    private static io.undertow.server.HttpServerExchange upgradeWithBearer(String token) {
        io.undertow.server.HttpServerExchange exchange = new io.undertow.server.HttpServerExchange(null);
        exchange.setRequestMethod(io.undertow.util.Methods.GET);
        exchange.getRequestHeaders().put(io.undertow.util.Headers.AUTHORIZATION, "Bearer " + token);
        return exchange;
    }

    @Test
    void runProxy_blockedPath_returns404AndNeverForwards() throws Exception {
        int port = pickPort();

        String clientKey = "/test/ws";
        when(websocketUtils.getWebclientId(anyString())).thenReturn(clientKey);
        when(websocketUtils.normalizePathForForwarding(any(WebsocketClient.class), anyString())).thenReturn("/extra");

        java.util.concurrent.atomic.AtomicInteger forwarded = new java.util.concurrent.atomic.AtomicInteger();
        WebsocketClient wsClient = new WebsocketClient();
        wsClient.setServiceId("test");
        wsClient.setPath("/capi/test/ws");
        wsClient.setRequiresSubscription(false);
        wsClient.setHttpHandler(exchange -> {
            forwarded.incrementAndGet();
            exchange.setStatusCode(200);
            exchange.endExchange();
        });
        webSocketClients.put(clientKey, wsClient);

        runningGateway = new WebsocketGateway(
                port, 2, webSocketClients, websocketUtils, null,
                accessControlAllowHeaders, null
        );
        runningGateway.setPathBlocklist(io.surisoft.capi.utils.PathBlocklist.of(List.of("/actuator")));
        runningGateway.runProxy();

        HttpClient client = HttpClient.newHttpClient();
        for (String path : List.of("/capi/test/ws/actuator", "/capi/test/ws/%61ctuator/env")) {
            HttpResponse<String> blocked = client.send(HttpRequest.newBuilder()
                    .uri(URI.create("http://localhost:" + port + path)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(404, blocked.statusCode(), "must be blocked: " + path);
        }
        assertEquals(0, forwarded.get(), "a blocked request must never be forwarded");

        HttpResponse<String> allowed = client.send(HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/capi/test/ws/extra")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, allowed.statusCode());
        assertEquals(1, forwarded.get());
    }

    @Test
    void runProxy_knownPath_noAuth_requiresSubscription_returns403() throws Exception {
        int port = pickPort();

        String clientKey = "/test/ws";
        String requestPath = "/capi/test/ws/data";
        when(websocketUtils.getWebclientId(requestPath)).thenReturn(clientKey);

        WebsocketClient wsClient = new WebsocketClient();
        wsClient.setServiceId("test");
        wsClient.setPath("/capi/test/ws");
        wsClient.setRequiresSubscription(true);
        wsClient.setHttpHandler(exchange -> {
            exchange.setStatusCode(200);
            exchange.endExchange();
        });
        webSocketClients.put(clientKey, wsClient);

        runningGateway = new WebsocketGateway(
                port, 2, webSocketClients, websocketUtils, null,
                accessControlAllowHeaders, null
        );
        runningGateway.runProxy();

        HttpClient client = HttpClient.newHttpClient();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + requestPath))
                .GET()
                .build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

        assertEquals(403, response.statusCode());
    }

    @Test
    void runProxy_withoutTokenVerification_stillServesHealth() throws Exception {
        int port = pickPort();

        runningGateway = new WebsocketGateway(
                port, 2, webSocketClients, websocketUtils, null,
                accessControlAllowHeaders, null
        );
        // No HttpUtils / OPA wired: protected services are refused, the listener still starts.
        assertDoesNotThrow(() -> runningGateway.runProxy());

        // Verify it still works (health endpoint)
        HttpClient client = HttpClient.newHttpClient();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/health"))
                .GET()
                .build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
    }

    @Test
    void runProxy_bluecoatHeaderIsRemoved() throws Exception {
        int port = pickPort();

        runningGateway = new WebsocketGateway(
                port, 2, webSocketClients, websocketUtils, null,
                accessControlAllowHeaders, null
        );
        runningGateway.runProxy();

        // Send a request with BlueCoat header to /health - the handler should remove the header
        // and still return 200
        HttpClient client = HttpClient.newHttpClient();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/health"))
                .header("X-BlueCoat-Via", "some-proxy")
                .GET()
                .build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode());
    }

    @Test
    void runProxy_optionsRequest_knownPath_returnsCorsHeaders() throws Exception {
        int port = pickPort();
        io.surisoft.capi.configuration.CAPIConfiguration.Websocket wsConfig = new io.surisoft.capi.configuration.CAPIConfiguration.Websocket();
        wsConfig.setContextPath("/ws/*");
        WebsocketUtils realUtils = new WebsocketUtils(wsConfig, null, null);
        realUtils.setCorsEnabled(true);
        realUtils.setCorsPolicy(new io.surisoft.capi.utils.CorsPolicy(List.of("http://example.com")));
        doAnswer(inv -> { realUtils.handleOptionsRequest(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2), inv.getArgument(3), inv.getArgument(4)); return null; })
                .when(websocketUtils).handleOptionsRequest(any(), any(), any(), any(), any());

        String clientKey = "/test/ws";
        String requestPath = "/capi/test/ws/stream";
        when(websocketUtils.getWebclientId(requestPath)).thenReturn(clientKey);

        WebsocketClient wsClient = new WebsocketClient();
        wsClient.setServiceId("test");
        wsClient.setPath("/capi/test/ws");
        wsClient.setRequiresSubscription(false);
        wsClient.setHttpHandler(exchange -> {
            exchange.setStatusCode(200);
            exchange.endExchange();
        });
        webSocketClients.put(clientKey, wsClient);

        runningGateway = new WebsocketGateway(
                port, 2, webSocketClients, websocketUtils, null,
                accessControlAllowHeaders, "oauth2-cookie"
        );
        runningGateway.runProxy();

        HttpClient client = HttpClient.newHttpClient();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + requestPath))
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                .header("Origin", "http://example.com")
                .build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

        assertEquals(204, response.statusCode());
        // Verify CORS headers are present
        assertTrue(response.headers().firstValue("Access-Control-Allow-Credentials").isPresent());
        assertTrue(response.headers().firstValue("Access-Control-Allow-Methods").isPresent());
        assertTrue(response.headers().firstValue("Access-Control-Max-Age").isPresent());
        assertTrue(response.headers().firstValue("Access-Control-Allow-Origin").isPresent());
        assertEquals("http://example.com", response.headers().firstValue("Access-Control-Allow-Origin").get());
    }

    @Test
    void runProxy_xForwardedForHeader_doesNotThrow() throws Exception {
        int port = pickPort();

        runningGateway = new WebsocketGateway(
                port, 2, webSocketClients, websocketUtils, null,
                accessControlAllowHeaders, null
        );
        runningGateway.runProxy();

        // The finally block reads X-Forwarded-For if present
        HttpClient client = HttpClient.newHttpClient();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/health"))
                .header("X-Forwarded-For", "10.0.0.1")
                .GET()
                .build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode());
    }

    @Test
    void runProxy_stopAfterStart_stopsCleanly() throws Exception {
        int port = pickPort();

        runningGateway = new WebsocketGateway(
                port, 2, webSocketClients, websocketUtils, null,
                accessControlAllowHeaders, null
        );
        runningGateway.runProxy();

        // Verify the server is running
        HttpClient client = HttpClient.newHttpClient();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/health"))
                .GET()
                .build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());

        // Stop the server
        assertDoesNotThrow(() -> runningGateway.stop());
        runningGateway = null; // prevent double-stop in tearDown
    }

    @Test
    void runProxy_optionsRequest_withoutOauth2Cookie_returnsCors() throws Exception {
        int port = pickPort();
        io.surisoft.capi.configuration.CAPIConfiguration.Websocket wsConfig = new io.surisoft.capi.configuration.CAPIConfiguration.Websocket();
        wsConfig.setContextPath("/ws/*");
        WebsocketUtils realUtils = new WebsocketUtils(wsConfig, null, null);
        realUtils.setCorsEnabled(true);
        realUtils.setCorsPolicy(new io.surisoft.capi.utils.CorsPolicy(List.of("http://example.com")));
        doAnswer(inv -> { realUtils.handleOptionsRequest(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2), inv.getArgument(3), inv.getArgument(4)); return null; })
                .when(websocketUtils).handleOptionsRequest(any(), any(), any(), any(), any());

        String clientKey = "/test/ws";
        String requestPath = "/capi/test/ws/stream";
        when(websocketUtils.getWebclientId(requestPath)).thenReturn(clientKey);

        WebsocketClient wsClient = new WebsocketClient();
        wsClient.setServiceId("test");
        wsClient.setPath("/capi/test/ws");
        wsClient.setRequiresSubscription(false);
        wsClient.setHttpHandler(exchange -> {
            exchange.setStatusCode(200);
            exchange.endExchange();
        });
        webSocketClients.put(clientKey, wsClient);

        // null oauth2CookieName - so the localAccessControlAllowHeaders branch is skipped
        runningGateway = new WebsocketGateway(
                port, 2, webSocketClients, websocketUtils, null,
                accessControlAllowHeaders, null
        );
        runningGateway.runProxy();

        HttpClient client = HttpClient.newHttpClient();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + requestPath))
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                .header("Origin", "http://example.com")
                .build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

        assertEquals(204, response.statusCode());
        assertTrue(response.headers().firstValue("Access-Control-Allow-Credentials").isPresent());
    }

    @Test
    void runProxy_bluecoatHeaderRemoved_thenNotFound() throws Exception {
        int port = pickPort();
        when(websocketUtils.getWebclientId("/some/unknown/path")).thenReturn("missing-client");

        runningGateway = new WebsocketGateway(
                port, 2, webSocketClients, websocketUtils, null,
                accessControlAllowHeaders, null
        );
        runningGateway.runProxy();

        HttpClient client = HttpClient.newHttpClient();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/some/unknown/path"))
                .header("X-BlueCoat-Via", "proxy-server")
                .GET()
                .build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

        assertEquals(404, response.statusCode());
    }

    // ---- Shared access gate (AccessGate) on the upgrade request ----

    /** A protected WebSocket service whose backend records the forwarded query string. */
    private WebsocketClient gatedClient(String group, String rego, java.util.List<String> forwardedQueries) {
        WebsocketClient wsClient = new WebsocketClient();
        wsClient.setServiceId("test");
        wsClient.setCanonicalServiceId("test:v1");
        wsClient.setPath("/capi/test/ws");
        wsClient.setRequiresSubscription(false);
        wsClient.setSubscriptionRole(group);
        wsClient.setOpaRego(rego);
        wsClient.setHttpHandler(exchange -> {
            forwardedQueries.add(exchange.getQueryString());
            exchange.setStatusCode(200);
            exchange.endExchange();
        });
        return wsClient;
    }

    private int upgradeStatus(int port, String pathAndQuery, String authorization) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder().uri(URI.create("http://localhost:" + port + pathAndQuery)).GET();
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    @Test
    void policyOnUnsecuredService_staysProtected_andAQueryTokenIsAcceptedThenStripped() throws Exception {
        int port = pickPort();
        com.nimbusds.jose.jwk.RSAKey trusted = io.surisoft.capi.utils.TestJwts.newKey();
        when(websocketUtils.getWebclientId(anyString())).thenReturn("/test/ws");
        when(websocketUtils.normalizePathForForwarding(any(WebsocketClient.class), anyString())).thenReturn("/extra");
        java.util.List<String> forwarded = new java.util.concurrent.CopyOnWriteArrayList<>();
        webSocketClients.put("/test/ws", gatedClient(null, "capi/ws", forwarded));

        io.surisoft.capi.service.OpaWasmService opa = mock(io.surisoft.capi.service.OpaWasmService.class);
        when(opa.isReady()).thenReturn(true);
        when(opa.hasPolicy("capi/ws")).thenReturn(true);
        io.surisoft.capi.schema.OpaResult allow = new io.surisoft.capi.schema.OpaResult();
        allow.setResult(true);
        when(opa.evaluate(eq("test:v1"), eq("capi/ws"), anyString(), eq(true), any())).thenReturn(allow);

        runningGateway = new WebsocketGateway(port, 2, webSocketClients, websocketUtils, null, accessControlAllowHeaders, null);
        runningGateway.setHttpUtils(new io.surisoft.capi.utils.HttpUtils(null,
                java.util.List.of(io.surisoft.capi.utils.TestJwts.processorFor(trusted))));
        runningGateway.setOpaWasmService(opa);
        runningGateway.runProxy();

        assertEquals(401, upgradeStatus(port, "/capi/test/ws/extra", null));
        String token = io.surisoft.capi.utils.TestJwts.token(trusted, "user-1", 300);
        assertEquals(200, upgradeStatus(port, "/capi/test/ws/extra?room=a&access_token=" + token, null));
        assertEquals(java.util.List.of("room=a"), forwarded, "the token must not be forwarded in the query");
    }

    @Test
    void groupIsTheSubscriptionsClaim_andAMissingRuleRefuses() throws Exception {
        int port = pickPort();
        com.nimbusds.jose.jwk.RSAKey trusted = io.surisoft.capi.utils.TestJwts.newKey();
        when(websocketUtils.getWebclientId(anyString())).thenReturn("/test/ws");
        when(websocketUtils.normalizePathForForwarding(any(WebsocketClient.class), anyString())).thenReturn("/extra");
        java.util.List<String> forwarded = new java.util.concurrent.CopyOnWriteArrayList<>();
        WebsocketClient client = gatedClient("premium", null, forwarded);
        client.setRequiresSubscription(true);
        webSocketClients.put("/test/ws", client);

        runningGateway = new WebsocketGateway(port, 2, webSocketClients, websocketUtils, null, accessControlAllowHeaders, null);
        runningGateway.setHttpUtils(new io.surisoft.capi.utils.HttpUtils(null,
                java.util.List.of(io.surisoft.capi.utils.TestJwts.processorFor(trusted))));
        runningGateway.runProxy();

        assertEquals(403, upgradeStatus(port, "/capi/test/ws/extra",
                "Bearer " + io.surisoft.capi.utils.TestJwts.tokenWithSubscriptions(trusted, "u", 300, "basic")));
        assertEquals(200, upgradeStatus(port, "/capi/test/ws/extra",
                "Bearer " + io.surisoft.capi.utils.TestJwts.tokenWithSubscriptions(trusted, "u", 300, "premium")));

        client.setSubscriptionRole(null);
        assertEquals(403, upgradeStatus(port, "/capi/test/ws/extra",
                "Bearer " + io.surisoft.capi.utils.TestJwts.tokenWithSubscriptions(trusted, "u", 300, "premium")),
                "secured with neither group nor policy is refused");
        assertEquals(1, forwarded.size());
    }
}
