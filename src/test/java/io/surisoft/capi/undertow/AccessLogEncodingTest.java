package io.surisoft.capi.undertow;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import net.logstash.logback.encoder.LogstashEncoder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import static net.logstash.logback.argument.StructuredArguments.v;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Locks the access-log wire format: the JSON that LogstashEncoder actually ships to
 * Logstash/Data Prepper/OpenSearch.
 *
 * <p>{@code RestGatewayTest} asserts the fields are attached to the logging event; this asserts
 * they survive serialisation, which is what dashboards query. Without it, a change to the encoder
 * config (for example dropping {@code includeStructuredArguments}) would leave every unit test
 * green while silently reverting the fields to an unparsed {@code message} string.
 */
class AccessLogEncodingTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private Logger accessLogger;
    private ListAppender<ILoggingEvent> captured;

    @BeforeEach
    void setUp() {
        accessLogger = (Logger) LoggerFactory.getLogger("capi.access.encodingtest");
        captured = new ListAppender<>();
        captured.start();
        accessLogger.addAppender(captured);
    }

    @AfterEach
    void tearDown() {
        accessLogger.detachAppender(captured);
    }

    private JsonNode encodeAccessLine() throws Exception {
        accessLogger.info("{} {} {} {}ms {}",
                v("http_method", "GET"),
                v("http_path", "/capi/orders/v1/orders/list"),
                v("http_status", 200),
                v("duration_ms", 29L),
                v("client_ip", "203.0.113.7"));

        LogstashEncoder encoder = new LogstashEncoder();
        encoder.setContext((LoggerContext) LoggerFactory.getILoggerFactory());
        // Mirrors the customFields on the ACCESS-LOGSTASH appender in logback.xml.
        encoder.setCustomFields("{\"log_type\":\"access\",\"service\":\"capi-instance-external\"}");
        encoder.start();
        return MAPPER.readTree(encoder.encode(captured.list.get(0)));
    }

    @Test
    void eachAccessLogPartIsItsOwnJsonField() throws Exception {
        JsonNode json = encodeAccessLine();

        assertEquals("GET", json.path("http_method").asText());
        assertEquals("/capi/orders/v1/orders/list",
                json.path("http_path").asText());
        assertEquals(200, json.path("http_status").asInt());
        assertEquals(29, json.path("duration_ms").asLong());
        assertEquals("203.0.113.7", json.path("client_ip").asText());
    }

    @Test
    void statusAndDurationAreNumericSoDashboardsCanAggregate() throws Exception {
        JsonNode json = encodeAccessLine();

        assertTrue(json.path("http_status").isNumber(), "http_status must not be a string");
        assertTrue(json.path("duration_ms").isNumber(), "duration_ms must not be a string");
    }

    @Test
    void messageIsRetainedUnchangedForExistingConsumers() throws Exception {
        JsonNode json = encodeAccessLine();

        assertEquals("GET /capi/orders/v1/orders/list 200 29ms 203.0.113.7",
                json.path("message").asText());
    }

    @Test
    void extraFields_areJsonOnly_andTheChainIsOneString() throws Exception {
        accessLogger.info("{} {} {} {}ms {}",
                v("http_method", "GET"), v("http_path", "/capi/orders/v1"), v("http_status", 200),
                v("duration_ms", 3L), v("client_ip", "203.0.113.7"),
                v("user_agent", "okhttp/4.11.0"),
                v("forwarded_for", "203.0.113.7, 198.51.100.2"),
                v("peer", "10.0.0.5"),
                v("response_bytes", 11L));

        LogstashEncoder encoder = new LogstashEncoder();
        encoder.setContext((LoggerContext) LoggerFactory.getILoggerFactory());
        encoder.start();
        JsonNode json = MAPPER.readTree(encoder.encode(captured.list.get(0)));

        assertEquals("GET /capi/orders/v1 200 3ms 203.0.113.7", json.path("message").asText(),
                "arguments without a placeholder stay out of the plain-text line");
        assertEquals("okhttp/4.11.0", json.path("user_agent").asText());
        assertEquals("203.0.113.7, 198.51.100.2", json.path("forwarded_for").asText(),
                "a string, so a pipeline that flattens arrays keeps one field");
        assertEquals("10.0.0.5", json.path("peer").asText());
        assertTrue(json.path("response_bytes").isNumber());
    }

    @Test
    void customFieldsStillPresentAlongsideTheNewOnes() throws Exception {
        JsonNode json = encodeAccessLine();

        assertEquals("access", json.path("log_type").asText());
        assertEquals("capi-instance-external", json.path("service").asText());
    }
}
