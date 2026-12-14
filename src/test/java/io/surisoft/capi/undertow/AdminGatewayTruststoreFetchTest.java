package io.surisoft.capi.undertow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import io.surisoft.capi.TestPorts;
import io.surisoft.capi.configuration.CAPIConfiguration;
import io.surisoft.capi.schema.Service;
import io.surisoft.capi.service.CapiTrustManager;
import io.surisoft.capi.service.ConsulStore;
import io.surisoft.capi.utils.HttpUtils;
import io.surisoft.capi.utils.TlsChainFetcher;
import io.surisoft.capi.utils.TlsTestServer;
import io.undertow.server.HttpServerExchange;
import org.cache2k.Cache;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.cert.X509Certificate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * {@code POST /info/truststore/fetch} end to end: a real admin listener, a real TLS endpoint, and a
 * mocked Consul store standing in for the KV write.
 */
class AdminGatewayTruststoreFetchTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static TlsTestServer endpoint;

    private CAPIConfiguration capiConfiguration;
    private CapiTrustManager capiTrustManager;
    private HttpUtils httpUtils;
    private ConsulStore consulStore;

    @BeforeAll
    static void startEndpoint() throws Exception {
        endpoint = new TlsTestServer("backend.test");
    }

    @AfterAll
    static void stopEndpoint() throws Exception {
        endpoint.close();
    }

    @BeforeEach
    void setUp() throws Exception {
        capiConfiguration = mock(CAPIConfiguration.class);
        CAPIConfiguration.TrustStore ts = new CAPIConfiguration.TrustStore();
        ts.setEnabled(true);
        when(capiConfiguration.getTrustStore()).thenReturn(ts);
        CAPIConfiguration.Oauth2 oauth2 = new CAPIConfiguration.Oauth2();
        oauth2.setEnabled(true);
        when(capiConfiguration.getOauth2()).thenReturn(oauth2);
        capiTrustManager = mock(CapiTrustManager.class);
        when(capiTrustManager.getAcceptedIssuers()).thenReturn(new X509Certificate[0]);
        httpUtils = mock(HttpUtils.class);
        when(httpUtils.processAuthorizationAccessToken(any(HttpServerExchange.class))).thenReturn("token");
        when(httpUtils.isAuthorized("token", "capi-admin")).thenReturn(true);
        consulStore = mock(ConsulStore.class);
    }

    @SuppressWarnings("unchecked")
    private AdminGateway gateway(int port, boolean protectedListener) {
        AdminGateway gw = new AdminGateway(port, mock(PrometheusMeterRegistry.class), capiConfiguration,
                (Cache<String, Service>) mock(Cache.class), null, capiTrustManager, new java.util.HashMap<>(),
                protectedListener, "capi-admin", protectedListener ? httpUtils : null);
        gw.setConsulStore(consulStore);
        return gw;
    }

    private static HttpResponse<String> post(int port, String body) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/info/truststore/fetch"))
                .header("Authorization", "Bearer token")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String target() {
        return "https://localhost:" + endpoint.port();
    }

    @Test
    void preview_returnsTheChain_andAddsNothing() throws Exception {
        int port = TestPorts.next();
        try (AdminGateway gw = gateway(port, true)) {
            gw.start();
            HttpResponse<String> r = post(port, "{\"url\":\"" + target() + "\"}");
            assertEquals(200, r.statusCode(), r.body());
            JsonNode body = JSON.readTree(r.body());
            assertEquals(endpoint.port(), body.get("port").asInt());
            JsonNode leaf = body.get("chain").get(0);
            assertEquals("CN=backend.test", leaf.get("subject").asText());
            assertEquals(TlsChainFetcher.sha256(endpoint.certificate()), leaf.get("sha256").asText());
            assertEquals("backend.test", leaf.get("alias").asText());
            assertFalse(leaf.get("alreadyTrusted").asBoolean());
            assertTrue(leaf.get("pem").asText().startsWith("-----BEGIN CERTIFICATE-----"));
        }
        verifyNoInteractions(consulStore);
    }

    @Test
    void preview_marksACertificateAlreadyTrusted() throws Exception {
        when(capiTrustManager.getAcceptedIssuers()).thenReturn(new X509Certificate[]{endpoint.certificate()});
        int port = TestPorts.next();
        try (AdminGateway gw = gateway(port, true)) {
            gw.start();
            HttpResponse<String> r = post(port, "{\"url\":\"" + target() + "\"}");
            assertTrue(JSON.readTree(r.body()).get("chain").get(0).get("alreadyTrusted").asBoolean());
        }
    }

    @Test
    void add_withTheFingerprint_addsThatCertificate() throws Exception {
        when(consulStore.addCertificate(anyString())).thenReturn(null);
        String sha = TlsChainFetcher.sha256(endpoint.certificate()).replace(":", "").toLowerCase();
        int port = TestPorts.next();
        try (AdminGateway gw = gateway(port, true)) {
            gw.start();
            HttpResponse<String> r = post(port, "{\"url\":\"" + target() + "\",\"sha256\":\"" + sha + "\"}");
            assertEquals(200, r.statusCode(), r.body());
            assertEquals("backend.test", JSON.readTree(r.body()).get("alias").asText());
        }
        ArgumentCaptor<String> pem = ArgumentCaptor.forClass(String.class);
        verify(consulStore).addCertificate(pem.capture());
        assertEquals(TlsChainFetcher.toPem(endpoint.certificate()), pem.getValue());
    }

    @Test
    void add_withAFingerprintTheEndpointDoesNotPresent_addsNothing() throws Exception {
        int port = TestPorts.next();
        String other = "00:".repeat(31) + "00";
        try (AdminGateway gw = gateway(port, true)) {
            gw.start();
            HttpResponse<String> r = post(port, "{\"url\":\"" + target() + "\",\"sha256\":\"" + other + "\"}");
            assertEquals(409, r.statusCode(), r.body());
        }
        verifyNoInteractions(consulStore);
    }

    @Test
    void add_alreadyStored_isAConflict() throws Exception {
        when(consulStore.addCertificate(anyString())).thenReturn("Certificate with alias 'backend.test' already exists in trust store");
        int port = TestPorts.next();
        try (AdminGateway gw = gateway(port, true)) {
            gw.start();
            HttpResponse<String> r = post(port, "{\"url\":\"" + target() + "\",\"sha256\":\""
                    + TlsChainFetcher.sha256(endpoint.certificate()) + "\"}");
            assertEquals(409, r.statusCode());
            assertTrue(r.body().contains("already exists"));
        }
    }

    @Test
    void badInput_isA400() throws Exception {
        int port = TestPorts.next();
        try (AdminGateway gw = gateway(port, true)) {
            gw.start();
            assertEquals(400, post(port, "not json").statusCode());
            assertEquals(400, post(port, "{}").statusCode());
            assertEquals(400, post(port, "{\"url\":\"http://localhost:1\"}").statusCode());
            assertEquals(400, post(port, "{\"url\":\"" + target() + "\",\"sha256\":\"abc\"}").statusCode());
        }
        verifyNoInteractions(consulStore);
    }

    @Test
    void unreachableEndpoint_isA502() throws Exception {
        int closed;
        try (ServerSocket s = new ServerSocket(0)) {
            closed = s.getLocalPort();
        }
        int port = TestPorts.next();
        try (AdminGateway gw = gateway(port, true)) {
            gw.start();
            HttpResponse<String> r = post(port, "{\"url\":\"https://localhost:" + closed + "\"}");
            assertEquals(502, r.statusCode(), r.body());
        }
    }

    @Test
    void unprotectedListener_refusesEvenThePreview() throws Exception {
        int port = TestPorts.next();
        try (AdminGateway gw = gateway(port, false)) {
            gw.start();
            HttpResponse<String> r = post(port, "{\"url\":\"" + target() + "\"}");
            assertEquals(403, r.statusCode());
        }
        verifyNoInteractions(consulStore);
    }

    @Test
    void onlyPost() throws Exception {
        int port = TestPorts.next();
        try (AdminGateway gw = gateway(port, true)) {
            gw.start();
            HttpResponse<String> r = HttpClient.newHttpClient().send(HttpRequest.newBuilder()
                    .uri(URI.create("http://localhost:" + port + "/info/truststore/fetch"))
                    .header("Authorization", "Bearer token").GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(405, r.statusCode());
        }
    }

    @Test
    void withoutToken_isA401() throws Exception {
        when(httpUtils.processAuthorizationAccessToken(any(HttpServerExchange.class))).thenReturn(null);
        int port = TestPorts.next();
        try (AdminGateway gw = gateway(port, true)) {
            gw.start();
            assertEquals(401, post(port, "{\"url\":\"" + target() + "\"}").statusCode());
        }
        verifyNoInteractions(consulStore);
    }
}
