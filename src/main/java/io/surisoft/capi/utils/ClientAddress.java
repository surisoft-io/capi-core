package io.surisoft.capi.utils;

import io.undertow.server.HttpServerExchange;
import io.undertow.util.HeaderMap;
import io.undertow.util.HeaderValues;
import io.undertow.util.Headers;
import jakarta.annotation.Nullable;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Where a request came from, as CAPI sees it: the {@code X-Forwarded-For} chain and the address of
 * the connection. Handed to OPA as {@code input.client}.
 *
 * <p>Nothing here decides which address is trustworthy. The leftmost {@code X-Forwarded-For} entry
 * ({@link #clientIp}) is whatever the first hop wrote: behind a proxy that overwrites the header it
 * is the real client, behind one that appends to it the caller can choose it. A policy that blocks
 * addresses should read the entry added by a proxy it trusts, counting from the right of
 * {@code forwarded_for}, or {@code peer} when CAPI is reached directly.
 */
public final class ClientAddress {

    public static final String UNKNOWN = "unknown";

    private ClientAddress() {
    }

    /** The {@code X-Forwarded-For} chain, oldest hop first; several header lines are one list (RFC 9110 §5.3). */
    public static List<String> forwardedFor(@Nullable HeaderMap headers) {
        HeaderValues values = headers == null ? null : headers.get(Headers.X_FORWARDED_FOR);
        if (values == null || values.isEmpty()) {
            return Collections.emptyList();
        }
        List<String> chain = new ArrayList<>();
        for (String line : values) {
            for (String hop : line.split(",")) {
                String trimmed = hop.trim();
                if (!trimmed.isEmpty()) {
                    chain.add(trimmed);
                }
            }
        }
        return chain;
    }

    /** The address of the connection CAPI accepted: the last hop, not necessarily the client. */
    public static String peer(@Nullable InetSocketAddress source) {
        if (source == null) {
            return UNKNOWN;
        }
        InetAddress address = source.getAddress();
        return address != null ? address.getHostAddress() : UNKNOWN;
    }

    /** The leftmost {@code X-Forwarded-For} entry, or the peer when there is none. Caller-influenced: see the class note. */
    public static String clientIp(@Nullable HeaderMap headers, @Nullable InetSocketAddress source) {
        List<String> chain = forwardedFor(headers);
        return chain.isEmpty() ? peer(source) : chain.get(0);
    }

    /** The connection address of the exchange, or {@link #UNKNOWN} when there is none. */
    public static String peer(HttpServerExchange exchange) {
        return peer(source(exchange));
    }

    public static String clientIp(HttpServerExchange exchange) {
        return clientIp(exchange.getRequestHeaders(), source(exchange));
    }

    /** {@code input.client}: {@code ip} (as {@link #clientIp}), {@code peer}, and {@code forwarded_for} (always a list). */
    public static Map<String, Object> describe(@Nullable HeaderMap headers, @Nullable InetSocketAddress source) {
        List<String> chain = forwardedFor(headers);
        Map<String, Object> client = new LinkedHashMap<>();
        client.put("ip", chain.isEmpty() ? peer(source) : chain.get(0));
        client.put("peer", peer(source));
        client.put("forwarded_for", chain);
        return client;
    }

    public static Map<String, Object> describe(HttpServerExchange exchange) {
        return describe(exchange.getRequestHeaders(), source(exchange));
    }

    /** The peer address, or null for an exchange with no connection (only built that way in tests). */
    @Nullable
    private static InetSocketAddress source(HttpServerExchange exchange) {
        return exchange.getConnection() == null ? null : exchange.getSourceAddress();
    }
}
