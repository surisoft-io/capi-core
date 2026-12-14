package io.surisoft.capi.utils;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.ServerSocket;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class TlsChainFetcherTest {

    @Test
    void parseTarget_acceptsBareHostHostPortAndHttpsUrl() {
        assertEquals(new TlsChainFetcher.Target("backend.example.com", 443), TlsChainFetcher.parseTarget("backend.example.com"));
        assertEquals(new TlsChainFetcher.Target("backend.example.com", 8443), TlsChainFetcher.parseTarget("backend.example.com:8443"));
        assertEquals(new TlsChainFetcher.Target("backend.example.com", 8443),
                TlsChainFetcher.parseTarget("https://backend.example.com:8443/some/path?x=1"));
        assertEquals(new TlsChainFetcher.Target("10.0.0.5", 443), TlsChainFetcher.parseTarget(" https://10.0.0.5 "));
        assertEquals(new TlsChainFetcher.Target("::1", 9443), TlsChainFetcher.parseTarget("https://[::1]:9443"));
    }

    @Test
    void parseTarget_refusesWhatIsNotAnHttpsEndpoint() {
        for (String bad : new String[]{null, "", "  ", "http://backend.example.com", "ldap://backend.example.com",
                "https://user:secret@backend.example.com", "https://", "https://host:70000"}) {
            assertThrows(IllegalArgumentException.class, () -> TlsChainFetcher.parseTarget(bad), String.valueOf(bad));
        }
    }

    @Test
    void normalizeSha256_acceptsTheUsualSpellings() {
        String canonical = "AB:CD:EF:01:23:45:67:89:AB:CD:EF:01:23:45:67:89:AB:CD:EF:01:23:45:67:89:AB:CD:EF:01:23:45:67:89";
        assertEquals(canonical, TlsChainFetcher.normalizeSha256(canonical));
        assertEquals(canonical, TlsChainFetcher.normalizeSha256(canonical.toLowerCase()));
        assertEquals(canonical, TlsChainFetcher.normalizeSha256(canonical.replace(":", "")));
        assertEquals(canonical, TlsChainFetcher.normalizeSha256(canonical.replace(":", " ")));
        assertNull(TlsChainFetcher.normalizeSha256("AB:CD"));
        assertNull(TlsChainFetcher.normalizeSha256(canonical.replace("AB", "ZZ")));
        assertNull(TlsChainFetcher.normalizeSha256(null));
    }

    @Test
    void fetch_returnsTheChainTheEndpointPresents_withoutTrustingIt() throws Exception {
        try (TlsTestServer server = new TlsTestServer("backend.test")) {
            List<X509Certificate> chain = TlsChainFetcher.fetch(
                    new TlsChainFetcher.Target("localhost", server.port()), 5000);
            assertEquals(1, chain.size());
            assertEquals(server.certificate(), chain.get(0));
            assertEquals(TlsChainFetcher.sha256(server.certificate()), TlsChainFetcher.sha256(chain.get(0)));
        }
    }

    @Test
    void fetch_failsWhenNothingSpeaksTlsThere() throws Exception {
        int closedPort;
        try (ServerSocket s = new ServerSocket(0)) {
            closedPort = s.getLocalPort();
        }
        assertThrows(IOException.class,
                () -> TlsChainFetcher.fetch(new TlsChainFetcher.Target("localhost", closedPort), 2000));
    }

    @Test
    void toPem_roundTrips() throws Exception {
        try (TlsTestServer server = new TlsTestServer("pem.test")) {
            String pem = TlsChainFetcher.toPem(server.certificate());
            X509Certificate back = (X509Certificate) CertificateFactory.getInstance("X.509")
                    .generateCertificate(new java.io.ByteArrayInputStream(pem.getBytes()));
            assertEquals(server.certificate(), back);
            assertFalse(TlsChainFetcher.isCa(back));
        }
    }
}
