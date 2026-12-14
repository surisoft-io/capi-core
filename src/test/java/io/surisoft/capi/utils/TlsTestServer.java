package io.surisoft.capi.utils;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.net.InetAddress;
import java.nio.file.Files;
import java.security.KeyStore;
import java.security.cert.X509Certificate;

/**
 * A local TLS endpoint presenting a fresh self-signed certificate (generated with keytool, as
 * {@code CapiTrustManagerTest} does, to stay off internal JDK APIs). It only completes handshakes.
 */
public final class TlsTestServer implements AutoCloseable {

    private static final String PASSWORD = "changeit";

    private final SSLServerSocket server;
    private final X509Certificate certificate;
    private final Thread acceptor;

    public TlsTestServer(String cn) throws Exception {
        File dir = Files.createTempDirectory("tls-test").toFile();
        File ks = new File(dir, "server.p12");
        Process p = new ProcessBuilder("keytool", "-genkeypair", "-alias", "server", "-keyalg", "RSA", "-keysize", "2048",
                "-dname", "CN=" + cn, "-validity", "2", "-storetype", "PKCS12",
                "-keystore", ks.getAbsolutePath(), "-storepass", PASSWORD, "-keypass", PASSWORD)
                .redirectErrorStream(true).start();
        if (p.waitFor() != 0) {
            throw new IllegalStateException("keytool failed: " + new String(p.getInputStream().readAllBytes()));
        }
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        try (InputStream in = new FileInputStream(ks)) {
            keyStore.load(in, PASSWORD.toCharArray());
        }
        certificate = (X509Certificate) keyStore.getCertificate("server");
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(keyStore, PASSWORD.toCharArray());
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(kmf.getKeyManagers(), null, null);
        server = (SSLServerSocket) ctx.getServerSocketFactory().createServerSocket(0, 10, InetAddress.getLoopbackAddress());
        acceptor = new Thread(() -> {
            while (!server.isClosed()) {
                try (SSLSocket s = (SSLSocket) server.accept()) {
                    s.setSoTimeout(5000);
                    s.startHandshake();
                } catch (Exception ignored) {
                    // client hung up after the handshake, or the server is closing
                }
            }
        }, "tls-test-server");
        acceptor.setDaemon(true);
        acceptor.start();
    }

    public int port() {
        return server.getLocalPort();
    }

    public X509Certificate certificate() {
        return certificate;
    }

    @Override
    public void close() throws Exception {
        server.close();
        acceptor.join(2000);
    }
}
