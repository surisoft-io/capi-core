package io.surisoft.capi.utils;

import io.surisoft.capi.exception.HttpErrorHandler;
import io.undertow.server.HttpServerExchange;
import io.undertow.util.AttachmentKey;
import io.undertow.util.HeaderValues;
import io.undertow.util.Headers;
import jakarta.annotation.Nullable;

import java.util.ArrayList;
import java.util.List;

import static net.logstash.logback.argument.StructuredArguments.v;

/**
 * The access-log fields that only reach the JSON document, not the plain-text line.
 *
 * <p>The access line is logged with five placeholders ({@code VERB PATH STATUS Nms IP}); everything
 * built here is passed as extra arguments after them. SLF4J leaves arguments without a placeholder
 * out of the message, and the Logstash encoder still writes each one as its own field, so the
 * text consumers keep the line they parse and the dashboards get the new fields. A field with no
 * value is left out rather than written as {@code null}.
 */
public final class AccessLogFields {

    /** The {@code sub} of a token an authorization gate verified for this request. */
    public static final AttachmentKey<String> VERIFIED_SUBJECT = AttachmentKey.create(String.class);

    /** Longer user agents are cut: the header is caller-controlled and the log line is not its store. */
    static final int USER_AGENT_MAX = 512;

    private AccessLogFields() {
    }

    /**
     * {@code trace_id}, {@code user_agent}, {@code peer} (the connection address: the last hop, not
     * necessarily the client), {@code forwarded_for} (the chain as received, one string as in the
     * header, so log pipelines that flatten arrays keep it as one field),
     * {@code request_bytes} (declared {@code Content-Length}; absent for a body sent without one),
     * {@code response_bytes} (bytes actually sent), and {@code user_subject} when
     * {@code logSubject} is on and the exchange carries a verified subject.
     */
    public static List<Object> extra(HttpServerExchange exchange, boolean logSubject) {
        List<Object> fields = new ArrayList<>(6);

        String traceId = exchange.getAttachment(HttpErrorHandler.TRACE_ID_KEY);
        if (traceId != null) {
            fields.add(v("trace_id", traceId));
        }

        String userAgent = userAgent(exchange);
        if (userAgent != null) {
            fields.add(v("user_agent", userAgent));
        }

        String peer = ClientAddress.peer(exchange);
        if (!ClientAddress.UNKNOWN.equals(peer)) {
            fields.add(v("peer", peer));
        }

        List<String> chain = ClientAddress.forwardedFor(exchange.getRequestHeaders());
        if (!chain.isEmpty()) {
            fields.add(v("forwarded_for", String.join(", ", chain)));
        }

        long requestBytes = exchange.getRequestContentLength();
        if (requestBytes >= 0) {
            fields.add(v("request_bytes", requestBytes));
        }
        fields.add(v("response_bytes", exchange.getResponseBytesSent()));

        if (logSubject) {
            String subject = exchange.getAttachment(VERIFIED_SUBJECT);
            if (subject != null) {
                fields.add(v("user_subject", subject));
            }
        }
        return fields;
    }

    /** The five fields of the plain-text line, followed by {@link #extra}: the argument array for the access logger. */
    public static Object[] arguments(Object[] lineFields, HttpServerExchange exchange, boolean logSubject) {
        List<Object> all = new ArrayList<>(List.of(lineFields));
        all.addAll(extra(exchange, logSubject));
        return all.toArray();
    }

    /** The {@code User-Agent} header cut at {@link #USER_AGENT_MAX}, or null when absent or blank. */
    @Nullable
    public static String userAgent(HttpServerExchange exchange) {
        HeaderValues values = exchange.getRequestHeaders() == null ? null
                : exchange.getRequestHeaders().get(Headers.USER_AGENT);
        if (values == null || values.isEmpty() || values.getFirst().isBlank()) {
            return null;
        }
        String userAgent = values.getFirst();
        return userAgent.length() > USER_AGENT_MAX ? userAgent.substring(0, USER_AGENT_MAX) : userAgent;
    }
}
