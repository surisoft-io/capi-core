package io.surisoft.capi.utils;

import io.surisoft.capi.exception.HttpErrorHandler;
import io.undertow.server.HttpServerExchange;
import io.undertow.util.Headers;
import io.undertow.util.Methods;
import net.logstash.logback.marker.SingleFieldAppendingMarker;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** The JSON-only access-log fields, built from an exchange. */
class AccessLogFieldsTest {

    private static HttpServerExchange exchange() {
        HttpServerExchange exchange = new HttpServerExchange(null);
        exchange.setRequestMethod(Methods.GET);
        return exchange;
    }

    private static Map<String, Object> fields(HttpServerExchange exchange, boolean logSubject) {
        Map<String, Object> byName = new HashMap<>();
        for (Object field : AccessLogFields.extra(exchange, logSubject)) {
            SingleFieldAppendingMarker marker = (SingleFieldAppendingMarker) field;
            try {
                var getter = SingleFieldAppendingMarker.class.getDeclaredMethod("getFieldValue");
                getter.setAccessible(true);
                byName.put(marker.getFieldName(), getter.invoke(marker));
            } catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
        }
        return byName;
    }

    @Test
    void bareRequest_onlyTheResponseSize() {
        assertEquals(Map.of("response_bytes", 0L), fields(exchange(), true),
                "fields without a value are left out, not written as null (no connection: no peer)");
    }

    @Test
    void traceId_fromTheTracer() {
        HttpServerExchange exchange = exchange();
        exchange.putAttachment(HttpErrorHandler.TRACE_ID_KEY, "4bf92f3577b34da6a3ce929d0e0e4736");
        assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", fields(exchange, false).get("trace_id"));
    }

    @Test
    void userAgent_isCut() {
        HttpServerExchange exchange = exchange();
        exchange.getRequestHeaders().put(Headers.USER_AGENT, "a".repeat(2000));
        assertEquals(AccessLogFields.USER_AGENT_MAX, ((String) fields(exchange, false).get("user_agent")).length());
    }

    @Test
    void forwardedFor_severalLines_areOneString() {
        HttpServerExchange exchange = exchange();
        exchange.getRequestHeaders().add(Headers.X_FORWARDED_FOR, "203.0.113.7");
        exchange.getRequestHeaders().add(Headers.X_FORWARDED_FOR, "198.51.100.2, 192.0.2.1");
        assertEquals("203.0.113.7, 198.51.100.2, 192.0.2.1", fields(exchange, false).get("forwarded_for"),
                "one string, as in the header: pipelines that flatten arrays would split a list into [0], [1]");
    }

    @Test
    void requestBytes_fromContentLength() {
        HttpServerExchange exchange = exchange();
        exchange.getRequestHeaders().put(Headers.CONTENT_LENGTH, "512");
        assertEquals(512L, fields(exchange, false).get("request_bytes"));
    }

    @Test
    void subject_onlyWhenSwitchedOn() {
        HttpServerExchange exchange = exchange();
        exchange.putAttachment(AccessLogFields.VERIFIED_SUBJECT, "user-1");
        assertFalse(fields(exchange, false).containsKey("user_subject"));
        assertEquals("user-1", fields(exchange, true).get("user_subject"));
    }
}
