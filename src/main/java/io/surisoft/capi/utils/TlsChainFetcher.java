package io.surisoft.capi.utils;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.net.IDN;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URISyntaxException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.security.cert.CertificateEncodingException;
import java.security.cert.X509Certificate;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Reads the certificate chain a TLS endpoint presents, for {@code POST /info/truststore/fetch}.
 *
 * <p>Only the handshake happens: no HTTP request is sent, and the connection is closed right after.
 * The chain is recorded <b>without</b> being verified — that is the point, since the caller wants to
 * trust a certificate CAPI does not trust yet. Nothing fetched here is trusted by this class; the
 * admin endpoint only adds a certificate whose SHA-256 the caller supplied, which is what makes this
 * safe against a man-in-the-middle at fetch time.
 *
 * <p>Blocking (socket connect and handshake, bounded by {@code timeoutMs}): never call it on an
 * Undertow I/O thread.
 */
public final class TlsChainFetcher {

    public record Target(String host, int port) {}

    private TlsChainFetcher() {}

    /**
     * Accepts {@code host}, {@code host:port} or an {@code https://} URL (path and query ignored).
     * The port defaults to 443.
     *
     * @throws IllegalArgumentException with a message fit for the caller
     */
    public static Target parseTarget(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("url is required");
        }
        String value = raw.trim();
        if (!value.contains("://")) {
            value = "https://" + value;
        }
        URI uri;
        try {
            uri = new URI(value);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("url is not valid: " + e.getMessage());
        }
        if (!"https".equalsIgnoreCase(uri.getScheme())) {
            throw new IllegalArgumentException("url must be https (or a bare host[:port])");
        }
        if (uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException("url must not contain credentials");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("url has no host");
        }
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        int port = uri.getPort() == -1 ? 443 : uri.getPort();
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("port out of range");
        }
        return new Target(host, port);
    }

    /**
     * Connects, performs the TLS handshake and returns the chain the server sent, leaf first.
     *
     * @throws IOException when the endpoint cannot be reached or sent no certificate
     */
    public static List<X509Certificate> fetch(Target target, int timeoutMs) throws IOException {
        AtomicReference<X509Certificate[]> captured = new AtomicReference<>();
        X509TrustManager capture = new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) {
                // not a server
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) {
                // Recorded, not verified: see the class comment.
                captured.set(chain);
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        };
        SSLContext ctx;
        try {
            ctx = SSLContext.getInstance("TLS");
            ctx.init(null, new X509TrustManager[]{capture}, new SecureRandom());
        } catch (Exception e) {
            throw new IOException("TLS is not available: " + e.getMessage(), e);
        }

        try (Socket raw = new Socket()) {
            raw.connect(new InetSocketAddress(target.host(), target.port()), timeoutMs);
            raw.setSoTimeout(timeoutMs);
            try (SSLSocket tls = (SSLSocket) ctx.getSocketFactory().createSocket(raw, target.host(), target.port(), false)) {
                if (!isIpLiteral(target.host())) {
                    SSLParameters params = tls.getSSLParameters();
                    params.setServerNames(List.of(new SNIHostName(IDN.toASCII(target.host()))));
                    tls.setSSLParameters(params);
                }
                try {
                    tls.startHandshake();
                } catch (SSLException e) {
                    // A server that requires a client certificate aborts after sending its own chain;
                    // what it sent is still what the caller asked for.
                    if (captured.get() == null) {
                        throw e;
                    }
                }
            }
        }
        X509Certificate[] chain = captured.get();
        if (chain == null || chain.length == 0) {
            throw new IOException("The endpoint presented no certificate");
        }
        return List.of(chain);
    }

    /** SHA-256 of the DER encoding, as upper-case hex pairs separated by colons. */
    public static String sha256(X509Certificate cert) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(cert.getEncoded());
            return HexFormat.ofDelimiter(":").withUpperCase().formatHex(digest);
        } catch (NoSuchAlgorithmException | CertificateEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Normalises a fingerprint as callers paste it — with or without colons or spaces, any case — to
     * the form {@link #sha256} returns. Returns null when it is not 32 bytes of hex.
     */
    public static String normalizeSha256(String value) {
        if (value == null) {
            return null;
        }
        String hex = value.replaceAll("[\\s:]", "").toUpperCase(Locale.ROOT);
        if (!hex.matches("[0-9A-F]{64}")) {
            return null;
        }
        return HexFormat.ofDelimiter(":").withUpperCase().formatHex(HexFormat.of().parseHex(hex));
    }

    public static String toPem(X509Certificate cert) {
        try {
            String b64 = Base64.getMimeEncoder(64, "\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII))
                    .encodeToString(cert.getEncoded());
            return "-----BEGIN CERTIFICATE-----\n" + b64 + "\n-----END CERTIFICATE-----\n";
        } catch (CertificateEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** True for a CA certificate (basicConstraints CA:true). */
    public static boolean isCa(X509Certificate cert) {
        return cert.getBasicConstraints() >= 0;
    }

    private static boolean isIpLiteral(String host) {
        return host.contains(":") || host.matches("\\d{1,3}(\\.\\d{1,3}){3}");
    }
}
