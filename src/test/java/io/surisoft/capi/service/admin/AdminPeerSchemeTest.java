package io.surisoft.capi.service.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.surisoft.capi.configuration.CAPIConfiguration;
import io.surisoft.capi.utils.Constants;
import org.junit.jupiter.api.Test;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 2026-12-29 scan, H4: the admin MCP fan-out took each peer's scheme from the peer's own Consul meta,
 * so a {@code capi-admin} entry without (or with a forged) {@code admin-scheme} received the caller's
 * admin token in clear text from an HTTPS cluster.
 */
class AdminPeerSchemeTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static JsonNode entries(Map<String, String> peerMeta) {
        ArrayNode entries = JSON.createArrayNode();
        ObjectNode entry = entries.addObject();
        ObjectNode service = entry.putObject("Service");
        service.put("ID", "capi-admin-prod-peer");
        service.put("Address", "10.0.0.2");
        service.put("Port", 8381);
        ObjectNode meta = service.putObject("Meta");
        meta.put(Constants.CAPI_ADMIN_META_CLUSTER, "prod");
        peerMeta.forEach(meta::put);
        return entries;
    }

    private static AdminNodeDirectory directory(String selfScheme) {
        AdminNode self = new AdminNode("capi-admin-prod-self", "10.0.0.1", 8381, selfScheme, true);
        return new AdminNodeDirectory(new CAPIConfiguration.HostConfig(), HttpClient::newHttpClient, "prod", self,
                Duration.ofSeconds(1));
    }

    @Test
    void httpsNode_dialsEveryPeerOverHttps_whateverThePeerMetaSays() {
        AdminNodeDirectory directory = directory("https");
        assertEquals("https", directory.parse(entries(Map.of())).get(0).scheme(), "missing admin-scheme");
        assertEquals("https", directory.parse(entries(Map.of(Constants.CAPI_ADMIN_META_SCHEME, "http"))).get(0).scheme(),
                "forged admin-scheme");
    }

    @Test
    void httpNode_stillReadsThePeerScheme() {
        AdminNodeDirectory directory = directory("http");
        assertEquals("http", directory.parse(entries(Map.of())).get(0).scheme());
        assertEquals("https", directory.parse(entries(Map.of(Constants.CAPI_ADMIN_META_SCHEME, "https"))).get(0).scheme());
    }

    @Test
    void fanOutOnAnHttpsNode_neverSendsTheTokenOverPlainHttp() {
        AtomicBoolean dialled = new AtomicBoolean();
        AdminFanOut fanOut = new AdminFanOut(() -> {
            dialled.set(true);
            return HttpClient.newHttpClient();
        }, Duration.ofSeconds(1), true);

        AdminFanOut.NodeResult result = fanOut.get(new AdminNode("peer", "127.0.0.1", 1, "http", false),
                "/info/health", "Bearer secret").join();

        assertFalse(result.ok());
        assertTrue(result.error().startsWith("refused"), result.error());
        assertFalse(dialled.get(), "no request may be built, let alone sent");
    }

    @Test
    void fanOutOnAnHttpNode_isUnchanged() {
        AtomicBoolean dialled = new AtomicBoolean();
        AdminFanOut fanOut = new AdminFanOut(() -> {
            dialled.set(true);
            return HttpClient.newHttpClient();
        }, Duration.ofMillis(300));

        fanOut.getAll(List.of(new AdminNode("peer", "127.0.0.1", 1, "http", false)), "/info/health", "Bearer t").join();

        assertTrue(dialled.get());
    }
}
