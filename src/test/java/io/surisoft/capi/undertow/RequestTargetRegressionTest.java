package io.surisoft.capi.undertow;

import io.surisoft.capi.configuration.CAPIConfiguration;
import io.surisoft.capi.schema.Mapping;
import io.surisoft.capi.schema.Service;
import io.surisoft.capi.schema.ServiceMeta;
import io.surisoft.capi.schema.WebDavClient;
import io.surisoft.capi.schema.WebsocketClient;
import io.surisoft.capi.service.WebDavSessionStore;
import io.surisoft.capi.utils.PathBlocklist;
import io.surisoft.capi.utils.WebDavUtils;
import io.surisoft.capi.utils.WebsocketUtils;
import io.undertow.Undertow;
import io.undertow.server.HttpHandler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression tests for the 2026-12-29 scan: the WebSocket/SSE and WebDAV listeners built the forward
 * path from the percent-decoded request path, so {@code %0d%0a} reached the backend as a real CR LF
 * and split one client request into several backend requests; the WebSocket listener also removed
 * the service id with a regex anywhere in the path, walking past {@code capi.blockedPaths}.
 *
 * <p>Every test runs the real listener and the real {@link CAPIProxyHandler} against a backend that
 * records the raw bytes it receives, so what is asserted is what goes on the wire — the outcome the
 * scan asked for is either a 400 or a single backend request whose target is still encoded.
 */
class RequestTargetRegressionTest {

    private static final Pattern REQUEST_LINE = Pattern.compile("(?:^|\\r\\n)([A-Z]+) (\\S*) HTTP/1\\.1\\r\\n");

    private RawBackend backend;
    private final List<Runnable> cleanup = new ArrayList<>();

    @BeforeEach
    void startBackend() throws IOException {
        backend = new RawBackend();
    }

    @AfterEach
    void stopAll() {
        cleanup.forEach(Runnable::run);
        backend.close();
    }

    // ------------------------------------------------------------------ WebSocket / SSE listener

    private int startWebsocketGateway(String rootContext, PathBlocklist blocklist) {
        CAPIConfiguration.Websocket config = new CAPIConfiguration.Websocket();
        config.setContextPath("/capi/*");
        WebsocketUtils utils = new WebsocketUtils(config, List.of(), null);

        Mapping mapping = new Mapping();
        mapping.setHostname("127.0.0.1");
        mapping.setPort(backend.port());
        mapping.setRootContext(rootContext);
        Service service = new Service();
        service.setId("svc:grp");
        service.setContext("/svc/grp");
        service.setMappingList(Set.of(mapping));
        service.setServiceMeta(new ServiceMeta()); // secured: false, no opa-rego: no credential needed
        WebsocketClient client = utils.createWebsocketClient(service);

        Map<String, WebsocketClient> clients = new ConcurrentHashMap<>(Map.of("/svc/grp", client));
        int port = io.surisoft.capi.TestPorts.next();
        WebsocketGateway gateway = new WebsocketGateway(port, 2, clients, utils, null, List.of(), null);
        gateway.setPathBlocklist(blocklist);
        gateway.runProxy();
        cleanup.add(gateway::stop);
        return port;
    }

    @Test
    void websocket_encodedCrLf_isForwardedAsOneRequestWithTheTargetStillEncoded() throws Exception {
        int port = startWebsocketGateway("/", PathBlocklist.EMPTY);

        String status = send(port, "GET /capi/svc/grp/x%20HTTP/1.1%0d%0aHost:%20b%0d%0a%0d%0a"
                + "POST%20/internal/admin/reset%20HTTP/1.1%0d%0aHost:%20b%0d%0aContent-Length:%200%0d%0a%0d%0a"
                + "GET%20/y HTTP/1.1\r\nHost: gw\r\nConnection: close\r\n\r\n");

        assertTrue(status.startsWith("HTTP/1.1 200"), status);
        List<String[]> requests = backend.awaitRequestLines(1);
        assertEquals(1, requests.size(), "exactly one backend request: " + backend.received());
        assertEquals("GET", requests.get(0)[0]);
        assertTrue(requests.get(0)[1].startsWith("/x%20HTTP/1.1%0d%0aHost:%20b%0d%0a"), requests.get(0)[1]);
        assertFalse(backend.received().contains("POST /internal/admin/reset"), backend.received());
    }

    @Test
    void websocket_charAboveFF_isNotTruncatedIntoACarriageReturn() throws Exception {
        int port = startWebsocketGateway("/", PathBlocklist.EMPTY);

        // %C4%8D decodes to U+010D, whose low byte is 0x0D.
        send(port, "GET /capi/svc/grp/a%C4%8D%C4%8AGET%20/z HTTP/1.1\r\nHost: gw\r\nConnection: close\r\n\r\n");

        List<String[]> requests = backend.awaitRequestLines(1);
        assertEquals(1, requests.size(), backend.received());
        assertEquals("/a%C4%8D%C4%8AGET%20/z", requests.get(0)[1]);
    }

    @Test
    void websocket_serviceIdIsStrippedOnceAsAPrefix_soABlockedSegmentCannotBeReassembled() throws Exception {
        int port = startWebsocketGateway("/", PathBlocklist.of(List.of("/actuator")));

        String blocked = send(port, "GET /capi/svc/grp/actuator/env HTTP/1.1\r\nHost: gw\r\nConnection: close\r\n\r\n");
        assertTrue(blocked.startsWith("HTTP/1.1 404"), blocked);

        send(port, "GET /capi/svc/grp/actu/svc/grpator/env HTTP/1.1\r\nHost: gw\r\nConnection: close\r\n\r\n");
        List<String[]> requests = backend.awaitRequestLines(1);
        assertEquals(1, requests.size(), backend.received());
        assertEquals("/actu/svc/grpator/env", requests.get(0)[1], "the service id elsewhere in the path is not removed");
    }

    @Test
    void websocket_rootContextIsPrependedToTheEncodedRemainder() throws Exception {
        int port = startWebsocketGateway("/api", PathBlocklist.EMPTY);

        send(port, "GET /capi/svc/grp/chat%20room?x=1 HTTP/1.1\r\nHost: gw\r\nConnection: close\r\n\r\n");

        List<String[]> requests = backend.awaitRequestLines(1);
        assertEquals("/api/chat%20room?x=1", requests.get(0)[1]);
    }

    @Test
    void websocket_percentEncodedServicePrefix_isRefused() throws Exception {
        int port = startWebsocketGateway("/", PathBlocklist.EMPTY);

        // Routed on the decoded /capi/svc/grp, but the raw URI does not carry that prefix literally.
        String status = send(port, "GET /capi/sv%63/grp/x HTTP/1.1\r\nHost: gw\r\nConnection: close\r\n\r\n");

        assertTrue(status.startsWith("HTTP/1.1 400"), status);
        assertEquals(0, backend.awaitRequestLines(0).size(), backend.received());
    }

    // ------------------------------------------------------------------ WebDAV listener

    private int startWebDavGateway(boolean readOnly, WebDavSessionStore sessions) {
        Mapping mapping = new Mapping();
        mapping.setHostname("127.0.0.1");
        mapping.setPort(backend.port());
        mapping.setRootContext("/");
        Service service = new Service();
        service.setId("files:v1");
        service.setContext("/files/v1");
        service.setMappingList(Set.of(mapping));
        service.setServiceMeta(new ServiceMeta());

        WebDavClient client = new WebDavClient();
        client.setServiceId("/files/v1");
        client.setMappingList(Set.of(mapping));
        client.setReadOnly(readOnly);
        client.setRequiresSubscription(false);
        client.setHttpHandler(new WebDavUtils(null, CAPILoadBalancerProxyClient.PoolSettings.DEFAULTS, 30_000)
                .createClientHttpHandler(client, service));

        CAPIConfiguration.WebDav config = new CAPIConfiguration.WebDav();
        config.setRouting("path");
        int port = io.surisoft.capi.TestPorts.next();
        WebDavGateway gateway = new WebDavGateway(port, new ConcurrentHashMap<>(Map.of("/files/v1", client)), null, config);
        gateway.setSessionStore(sessions);
        gateway.runProxy();
        cleanup.add(gateway::stop);
        return port;
    }

    private static WebDavSessionStore oneSession(String id) {
        return new WebDavSessionStore() {
            public String create(String accessToken) { return id; }
            public String resolve(String candidate) { return id.equals(candidate) ? "token" : null; }
            public int size() { return 1; }
        };
    }

    @Test
    void webdav_pathMode_smuggledDeleteNeverReachesTheReadOnlyBackend() throws Exception {
        int port = startWebDavGateway(true, null);

        send(port, "GET /files/v1/a%20HTTP/1.1%0d%0aHost:%20x%0d%0aContent-Length:%200%0d%0a%0d%0a"
                + "DELETE%20/secret.docx%20HTTP/1.1%0d%0aX-J:%20 HTTP/1.1\r\nHost: gw\r\nConnection: close\r\n\r\n");

        List<String[]> requests = backend.awaitRequestLines(1);
        assertEquals(1, requests.size(), backend.received());
        assertEquals("GET", requests.get(0)[0]);
        assertFalse(backend.received().contains("DELETE /secret.docx"), backend.received());
    }

    @Test
    void webdav_sessionPath_forwardsTheEncodedRemainder() throws Exception {
        int port = startWebDavGateway(false, oneSession("abc123"));

        send(port, "GET /s/abc123/files/v1/my%20report%0d%0a.docx HTTP/1.1\r\nHost: gw\r\nConnection: close\r\n\r\n");

        List<String[]> requests = backend.awaitRequestLines(1);
        assertEquals(1, requests.size(), backend.received());
        assertEquals("/my%20report%0d%0a.docx", requests.get(0)[1]);
    }

    @Test
    void webdav_encodedQuestionMarkStaysInThePath() throws Exception {
        int port = startWebDavGateway(false, null);

        send(port, "GET /files/v1/what%3f.txt HTTP/1.1\r\nHost: gw\r\nConnection: close\r\n\r\n");

        assertEquals("/what%3f.txt", backend.awaitRequestLines(1).get(0)[1]);
    }

    @Test
    void webdav_doubleEncodedDotSegment_isRefused() throws Exception {
        int port = startWebDavGateway(false, null);

        String status = send(port, "GET /files/v1/a/%252e%252e/%252e%252e/etc HTTP/1.1\r\nHost: gw\r\nConnection: close\r\n\r\n");

        assertTrue(status.startsWith("HTTP/1.1 400"), status);
        assertEquals(0, backend.awaitRequestLines(0).size(), backend.received());
    }

    @Test
    void webdav_doubleEncodedDotSegmentInDestination_isRefused() throws Exception {
        int port = startWebDavGateway(false, null);

        String status = send(port, "COPY /files/v1/a.txt HTTP/1.1\r\nHost: gw\r\n"
                + "Destination: http://gw/files/v1/%252e%252e/b.txt\r\nConnection: close\r\n\r\n");

        assertTrue(status.startsWith("HTTP/1.1 400"), status);
    }

    @Test
    void webdav_readOnly_isAnAllowList() throws Exception {
        int port = startWebDavGateway(true, null);

        for (String verb : List.of("ACL", "BIND", "MKCALENDAR", "PUT", "LOCK")) {
            String status = send(port, verb + " /files/v1/a.txt HTTP/1.1\r\nHost: gw\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
            assertTrue(status.startsWith("HTTP/1.1 403"), verb + ": " + status);
        }
        String propfind = send(port, "PROPFIND /files/v1/ HTTP/1.1\r\nHost: gw\r\nDepth: 1\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
        assertTrue(propfind.startsWith("HTTP/1.1 200"), propfind);
        assertEquals(1, backend.awaitRequestLines(1).size(), backend.received());
    }

    @Test
    void webdav_percentEncodedSessionPrefix_isRefused() throws Exception {
        int port = startWebDavGateway(false, oneSession("abc123"));

        String status = send(port, "GET /s/abc%3123/files/v1/a.txt HTTP/1.1\r\nHost: gw\r\nConnection: close\r\n\r\n");

        assertTrue(status.startsWith("HTTP/1.1 400"), status);
        assertEquals(0, backend.awaitRequestLines(0).size(), backend.received());
    }

    // ------------------------------------------------------------------ REST listener

    /** A real REST listener whose service proxies, through the real CAPIProxyHandler, to the raw backend. */
    private int startRestGateway(String rootContext) throws Exception {
        java.lang.reflect.Field connected = io.surisoft.capi.service.consul.ConsulCatalogService.class
                .getDeclaredField("connectedToConsul");
        connected.setAccessible(true);
        connected.set(null, true);
        cleanup.add(() -> {
            try {
                connected.set(null, false);
            } catch (IllegalAccessException ignored) {
                // test teardown
            }
        });

        CAPIConfiguration.Websocket config = new CAPIConfiguration.Websocket();
        config.setContextPath("/capi/*");
        WebsocketUtils utils = new WebsocketUtils(config, List.of(), null);
        Mapping mapping = new Mapping();
        mapping.setHostname("127.0.0.1");
        mapping.setPort(backend.port());
        mapping.setRootContext(rootContext);
        WebsocketClient proxyTemplate = new WebsocketClient();
        proxyTemplate.setMappingList(Set.of(mapping));
        Service service = new Service();
        service.setServiceMeta(new ServiceMeta());

        io.surisoft.capi.schema.RestClient rest = new io.surisoft.capi.schema.RestClient();
        rest.setServiceId("/orders/v1");
        rest.setCanonicalServiceId("orders:v1");
        rest.setRootContext(rootContext);
        rest.setHttpHandler(utils.createClientHttpHandler(proxyTemplate, service, null)); // as ConsulStore does

        org.cache2k.Cache<String, Service> cache = org.cache2k.Cache2kBuilder.of(String.class, Service.class)
                .name("restTarget-" + System.nanoTime()).eternal(true).entryCapacity(10).build();
        cleanup.add(cache::close);
        int port = io.surisoft.capi.TestPorts.next();
        RestGateway gateway = new RestGateway(port, 2, "/api", new java.util.HashMap<>(Map.of("/orders/v1", rest)),
                new io.surisoft.capi.utils.HttpUtils(null, List.of()), cache, null, new ArrayList<>(List.of("Authorization")), null);
        gateway.setWebsocketUtils(utils);
        gateway.runProxy();
        cleanup.add(gateway::stop);
        return port;
    }

    /**
     * An absolute-form request ({@code GET http://host/path}) sets Undertow's host-included flag, and
     * {@code setRequestURI(String)} leaves it set. {@link CAPIProxyHandler} then treats the first
     * {@code //} in the rewritten path as a scheme separator and cuts everything up to the next
     * {@code /}, so the backend would serve a different path from the one that was authorized.
     */
    @Test
    void rest_absoluteFormRequest_forwardsThePathUnchanged() throws Exception {
        int port = startRestGateway("/");

        send(port, "GET http://gw/api/orders/v1/public//internal/admin HTTP/1.1\r\nHost: gw\r\nConnection: close\r\n\r\n");

        List<String[]> requests = backend.awaitRequestLines(1);
        assertEquals(1, requests.size(), backend.received());
        assertEquals("/public//internal/admin", requests.get(0)[1]);
    }

    @Test
    void rest_absoluteFormRequest_withRootContext_forwardsThePathUnchanged() throws Exception {
        int port = startRestGateway("/base");

        send(port, "GET http://gw/api/orders/v1/a//b/c HTTP/1.1\r\nHost: gw\r\nConnection: close\r\n\r\n");

        assertEquals("/base/a//b/c", backend.awaitRequestLines(1).get(0)[1]);
    }

    @Test
    void rest_originFormRequest_withDoubleSlash_isUnchanged() throws Exception {
        int port = startRestGateway("/");

        send(port, "GET /api/orders/v1/public//internal/admin HTTP/1.1\r\nHost: gw\r\nConnection: close\r\n\r\n");

        assertEquals("/public//internal/admin", backend.awaitRequestLines(1).get(0)[1]);
    }

    // ------------------------------------------------------------------ the sink guard itself

    /**
     * A listener that makes the old mistake — forwarding the decoded path — must still not split the
     * request: {@link CAPIProxyHandler} refuses a target that is not in wire form before it picks a backend.
     */
    @Test
    void proxyHandler_refusesADecodedTargetFromAnyListener() throws Exception {
        CAPIConfiguration.Websocket config = new CAPIConfiguration.Websocket();
        config.setContextPath("/capi/*");
        WebsocketUtils utils = new WebsocketUtils(config, List.of(), null);
        Mapping mapping = new Mapping();
        mapping.setHostname("127.0.0.1");
        mapping.setPort(backend.port());
        mapping.setRootContext("/");
        WebsocketClient client = new WebsocketClient();
        client.setMappingList(Set.of(mapping));
        Service service = new Service();
        service.setServiceMeta(new ServiceMeta());
        HttpHandler proxy = utils.createClientHttpHandler(client, service, null);

        int port = io.surisoft.capi.TestPorts.next();
        Undertow server = Undertow.builder()
                .addHttpListener(port, "127.0.0.1")
                .setHandler(exchange -> {
                    exchange.setRequestURI(exchange.getRequestPath(), false); // the bug, deliberately
                    exchange.setRelativePath(exchange.getRequestPath());
                    proxy.handleRequest(exchange);
                })
                .build();
        server.start();
        cleanup.add(server::stop);

        assertTrue(send(port, "GET /a%0d%0aX:%20y HTTP/1.1\r\nHost: gw\r\nConnection: close\r\n\r\n").startsWith("HTTP/1.1 400"));
        assertTrue(send(port, "GET /a%20b HTTP/1.1\r\nHost: gw\r\nConnection: close\r\n\r\n").startsWith("HTTP/1.1 400"));
        assertTrue(send(port, "GET /a%C4%8D HTTP/1.1\r\nHost: gw\r\nConnection: close\r\n\r\n").startsWith("HTTP/1.1 400"));
        assertEquals(0, backend.awaitRequestLines(0).size(), backend.received());

        assertTrue(send(port, "GET /plain/path HTTP/1.1\r\nHost: gw\r\nConnection: close\r\n\r\n").startsWith("HTTP/1.1 200"));
        assertEquals("/plain/path", backend.awaitRequestLines(1).get(0)[1]);
    }

    /** A URI that really is absolute still has its scheme and authority removed before forwarding. */
    @Test
    void proxyHandler_stillStripsTheAuthorityFromARealAbsoluteFormUri() throws Exception {
        CAPIConfiguration.Websocket config = new CAPIConfiguration.Websocket();
        config.setContextPath("/capi/*");
        Mapping mapping = new Mapping();
        mapping.setHostname("127.0.0.1");
        mapping.setPort(backend.port());
        mapping.setRootContext("/");
        WebsocketClient client = new WebsocketClient();
        client.setMappingList(Set.of(mapping));
        Service service = new Service();
        service.setServiceMeta(new ServiceMeta());
        HttpHandler proxy = new WebsocketUtils(config, List.of(), null).createClientHttpHandler(client, service, null);

        int port = io.surisoft.capi.TestPorts.next();
        Undertow server = Undertow.builder().addHttpListener(port, "127.0.0.1").setHandler(proxy).build();
        server.start();
        cleanup.add(server::stop);

        send(port, "GET http://gw/files/a//b/c.txt HTTP/1.1\r\nHost: gw\r\nConnection: close\r\n\r\n");

        assertEquals("/files/a//b/c.txt", backend.awaitRequestLines(1).get(0)[1]);
    }

    @Test
    void isWireSafe_acceptsOnlyVisibleAscii() {
        assertTrue(CAPIProxyHandler.isWireSafe(null));
        assertTrue(CAPIProxyHandler.isWireSafe(""));
        assertTrue(CAPIProxyHandler.isWireSafe("/a/b%20c?x=1&y=%0d%0a"));
        assertFalse(CAPIProxyHandler.isWireSafe("/a\r\nb"));
        assertFalse(CAPIProxyHandler.isWireSafe("/a b"));
        assertFalse(CAPIProxyHandler.isWireSafe("/a\tb"));
        assertFalse(CAPIProxyHandler.isWireSafe("/a\u007fb"));
        assertFalse(CAPIProxyHandler.isWireSafe("/ačb"), "U+010D would be written as 0x0D");
        assertFalse(CAPIProxyHandler.isWireSafe("/café"));
    }

    @Test
    void isH2cUpgrade_isCaseInsensitiveAndReadsTheTokenList() {
        assertTrue(CAPIProxyHandler.isH2cUpgrade("h2c"));
        assertTrue(CAPIProxyHandler.isH2cUpgrade("H2C"));
        assertTrue(CAPIProxyHandler.isH2cUpgrade("foo, h2c"));
        assertFalse(CAPIProxyHandler.isH2cUpgrade("websocket"));
        assertFalse(CAPIProxyHandler.isH2cUpgrade(null));
    }

    // ------------------------------------------------------------------ helpers

    /** Sends {@code request} verbatim and returns the status line (empty when the connection closed first). */
    private static String send(int port, String request) throws IOException {
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.setSoTimeout(5_000);
            OutputStream out = socket.getOutputStream();
            out.write(request.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            InputStream in = socket.getInputStream();
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            int b;
            while ((b = in.read()) != -1 && b != '\n') {
                line.write(b);
            }
            return line.toString(StandardCharsets.ISO_8859_1).trim();
        }
    }

    /**
     * A backend that answers every request head with an empty 200 and records every byte it receives,
     * across all connections, so extra requests smuggled into one connection are visible.
     */
    private static final class RawBackend implements AutoCloseable {
        private final ServerSocket server;
        private final ByteArrayOutputStream received = new ByteArrayOutputStream();
        private volatile boolean closed;

        RawBackend() throws IOException {
            server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            Thread acceptor = new Thread(this::acceptLoop, "raw-backend");
            acceptor.setDaemon(true);
            acceptor.start();
        }

        int port() {
            return server.getLocalPort();
        }

        private void acceptLoop() {
            while (!closed) {
                try {
                    Socket socket = server.accept();
                    Thread t = new Thread(() -> serve(socket), "raw-backend-conn");
                    t.setDaemon(true);
                    t.start();
                } catch (IOException e) {
                    return;
                }
            }
        }

        private void serve(Socket socket) {
            try (socket) {
                socket.setSoTimeout(400);
                InputStream in = socket.getInputStream();
                OutputStream out = socket.getOutputStream();
                StringBuilder connection = new StringBuilder();
                int answered = 0;
                byte[] buffer = new byte[8192];
                while (true) {
                    int n;
                    try {
                        n = in.read(buffer);
                    } catch (SocketTimeoutException idle) {
                        return;
                    }
                    if (n < 0) {
                        return;
                    }
                    synchronized (received) {
                        received.write(buffer, 0, n);
                    }
                    connection.append(new String(buffer, 0, n, StandardCharsets.ISO_8859_1));
                    // One response per request head seen on this connection, like a real HTTP/1.1 server.
                    int heads = connection.toString().split("\r\n\r\n", -1).length - 1;
                    while (answered < heads) {
                        out.write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                        out.flush();
                        answered++;
                    }
                }
            } catch (IOException ignored) {
                // connection torn down by the test
            }
        }

        String received() {
            synchronized (received) {
                return received.toString(StandardCharsets.ISO_8859_1);
            }
        }

        /** The request lines received, after waiting up to 2 s for at least {@code expected} (and a quiet moment). */
        List<String[]> awaitRequestLines(int expected) throws InterruptedException {
            long deadline = System.currentTimeMillis() + 2_000;
            while (requestLines().size() < expected && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            Thread.sleep(150); // anything smuggled behind the first request arrives in the same write
            return requestLines();
        }

        private List<String[]> requestLines() {
            List<String[]> lines = new ArrayList<>();
            Matcher m = REQUEST_LINE.matcher(received());
            while (m.find()) {
                lines.add(new String[] {m.group(1), m.group(2)});
            }
            return lines;
        }

        @Override
        public void close() {
            closed = true;
            try {
                server.close();
            } catch (IOException ignored) {
                // closing
            }
        }
    }
}
