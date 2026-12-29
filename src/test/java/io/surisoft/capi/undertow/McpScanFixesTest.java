package io.surisoft.capi.undertow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.surisoft.capi.configuration.CAPIConfiguration;
import io.surisoft.capi.schema.McpSession;
import io.surisoft.capi.schema.Service;
import io.surisoft.capi.schema.ServiceMeta;
import io.surisoft.capi.service.LocalMcpSessionStore;
import io.surisoft.capi.service.McpBackendLoadBalancer;
import io.surisoft.capi.service.McpToolRegistry;
import io.surisoft.capi.utils.HttpUtils;
import io.surisoft.capi.utils.PathBlocklist;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.Paths;
import org.cache2k.Cache;
import org.cache2k.Cache2kBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * MCP fixes from the 2026-12-29 scan, through a real MCP listener:
 * <ul>
 *   <li>H3 — a service REST protects with an API key alone ({@code api-key-enabled}, not
 *       {@code secured}) was listed and callable over MCP with no key at all;</li>
 *   <li>{@code capi.blockedPaths} was not applied to the REST path a promoted tool resolves to.</li>
 * </ul>
 */
class McpScanFixesTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private McpGateway gateway;
    private Cache<String, Service> serviceCache;
    private Cache<String, McpSession> sessionCache;
    private int port;

    @BeforeEach
    void setUp() {
        port = io.surisoft.capi.TestPorts.next();
        serviceCache = new Cache2kBuilder<String, Service>() {}
                .name("mcpScanFixes-svc-" + System.nanoTime()).eternal(true).entryCapacity(10).storeByReference(true).build();
        sessionCache = new Cache2kBuilder<String, McpSession>() {}
                .name("mcpScanFixes-sess-" + System.nanoTime()).expireAfterWrite(60_000, TimeUnit.MILLISECONDS)
                .entryCapacity(10).storeByReference(true).build();

        CAPIConfiguration config = new CAPIConfiguration();
        CAPIConfiguration.Mcp mcp = new CAPIConfiguration.Mcp();
        mcp.setEnabled(true);
        mcp.setPort(port);
        mcp.setSessionTtl(60_000);
        mcp.setToolCallTimeout(5_000);
        config.setMcp(mcp);
        config.setVersion("test");
        CAPIConfiguration.Oauth2 oauth2 = new CAPIConfiguration.Oauth2();
        oauth2.setEnabled(false);
        config.setOauth2(oauth2);

        gateway = new McpGateway(port, null, new McpToolRegistry(serviceCache), new HttpUtils(null, null), null,
                HttpClient.newHttpClient(), new LocalMcpSessionStore(sessionCache), config, new McpBackendLoadBalancer(30_000));
        gateway.setPathBlocklist(PathBlocklist.of(List.of("/actuator")));
        gateway.start();
    }

    @AfterEach
    void tearDown() {
        gateway.stop();
        serviceCache.close();
        sessionCache.close();
    }

    /** An unsecured service promoting {@code GET /items/{id}} and {@code GET /actuator/{name}}; no backend mapped. */
    private void promotedService(String id, boolean apiKeyEnabled) {
        Paths paths = new Paths();
        paths.addPathItem("/items/{id}", new PathItem().get(new Operation().operationId(id + "_getItem")));
        paths.addPathItem("/actuator/{name}", new PathItem().get(new Operation().operationId(id + "_readActuator")));
        ServiceMeta meta = new ServiceMeta();
        meta.setApiKeyEnabled(apiKeyEnabled);
        meta.handleUnknown("mcp-from-openapi", "true");
        Service service = new Service();
        service.setId(id + ":v1");
        service.setName(id);
        service.setContext("/" + id + "/v1");
        service.setServiceMeta(meta);
        service.setOpenAPI(new OpenAPI().paths(paths));
        serviceCache.put(service.getId(), service);
    }

    @Test
    void apiKeyOnlyService_isNeitherListedNorCallable() throws Exception {
        promotedService("open", false);
        promotedService("keyed", true);
        String session = initialize();

        List<String> listed = new ArrayList<>();
        for (JsonNode tool : rpc(session, "tools/list", Map.of()).path("result").path("tools")) {
            listed.add(tool.path("name").asText());
        }
        assertTrue(listed.contains("open_getItem"), listed.toString());
        assertFalse(listed.stream().anyMatch(n -> n.startsWith("keyed_")), listed.toString());

        JsonNode refused = rpc(session, "tools/call", Map.of("name", "keyed_getItem", "arguments", Map.of("id", "1")));
        assertTrue(refused.path("error").path("message").asText().contains("API key"), refused.toString());

        // The open service gets past authorization; it fails later only because no backend is mapped.
        JsonNode open = rpc(session, "tools/call", Map.of("name", "open_getItem", "arguments", Map.of("id", "1")));
        assertTrue(open.path("error").path("message").asText().contains("No backend available"), open.toString());
    }

    @Test
    void blockedPath_isAnsweredLikeAnUnknownTool() throws Exception {
        promotedService("svc", false);
        String session = initialize();

        JsonNode blocked = rpc(session, "tools/call", Map.of("name", "svc_readActuator", "arguments", Map.of("name", "env")));
        assertEquals("Tool not found: svc_readActuator", blocked.path("error").path("message").asText(), blocked.toString());

        // An argument that spells the blocked segment is caught too: the path is decoded before matching.
        JsonNode viaArgument = rpc(session, "tools/call", Map.of("name", "svc_getItem", "arguments", Map.of("id", "actuator")));
        assertEquals("Tool not found: svc_getItem", viaArgument.path("error").path("message").asText(), viaArgument.toString());

        JsonNode allowed = rpc(session, "tools/call", Map.of("name", "svc_getItem", "arguments", Map.of("id", "42")));
        assertTrue(allowed.path("error").path("message").asText().contains("No backend available"), allowed.toString());
    }

    // ---- helpers ----

    private String initialize() throws Exception {
        HttpResponse<String> response = post(JSON.writeValueAsString(Map.of("jsonrpc", "2.0", "method", "initialize", "id", 1)), null);
        return response.headers().firstValue("Mcp-Session-Id").orElseThrow();
    }

    private JsonNode rpc(String session, String method, Map<String, Object> params) throws Exception {
        HttpResponse<String> response = post(JSON.writeValueAsString(
                Map.of("jsonrpc", "2.0", "method", method, "id", 2, "params", params)), session);
        assertEquals(200, response.statusCode(), response.body());
        return JSON.readTree(response.body());
    }

    private HttpResponse<String> post(String body, String session) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/mcp"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (session != null) {
            request.header("Mcp-Session-Id", session);
        }
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
