package io.surisoft.capi.tracer;

import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import io.surisoft.capi.exception.HttpErrorHandler;
import io.surisoft.capi.schema.RestClient;
import io.surisoft.capi.schema.Service;
import io.surisoft.capi.utils.HttpUtils;
import io.undertow.server.HttpServerExchange;
import io.undertow.util.HttpString;
import io.undertow.util.Methods;
import org.cache2k.Cache;
import org.cache2k.Cache2kBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Collection;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** traceparent towards the backend, with a real SDK tracer so span contexts are valid. */
class CapiTracerPropagationTest {

    private static final String CALLER_TRACE = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String CALLER_SPAN = "00f067aa0ba902b7";

    private SdkTracerProvider provider;
    private Cache<String, Service> serviceCache;
    private CapiTracer capiTracer;

    @BeforeEach
    void setUp() {
        // A processor, as TracingBootstrap always registers one: since SDK 1.68 a provider without
        // any hands out no-op spans, whose context is invalid, and nothing would be propagated.
        provider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(new SpanExporter() {
                    @Override
                    public CompletableResultCode export(Collection<SpanData> spans) {
                        return CompletableResultCode.ofSuccess();
                    }

                    @Override
                    public CompletableResultCode flush() {
                        return CompletableResultCode.ofSuccess();
                    }

                    @Override
                    public CompletableResultCode shutdown() {
                        return CompletableResultCode.ofSuccess();
                    }
                }))
                .build();
        serviceCache = Cache2kBuilder.of(String.class, Service.class)
                .name("capiTracerPropagationTest-" + System.nanoTime()).eternal(true).build();
        HttpUtils httpUtils = mock(HttpUtils.class);
        when(httpUtils.contextToRole(anyString())).thenReturn("orders:v1");
        capiTracer = new CapiTracer(provider.get("test"), httpUtils, serviceCache, "test-instance");
    }

    @AfterEach
    void tearDown() {
        serviceCache.close();
        provider.close();
    }

    private static HttpServerExchange exchange() {
        HttpServerExchange exchange = new HttpServerExchange(null);
        exchange.setRequestMethod(Methods.GET);
        exchange.setRequestPath("/api/orders/v1/items");
        return exchange;
    }

    private static RestClient client() {
        RestClient restClient = new RestClient();
        restClient.setServiceId("/orders/v1");
        return restClient;
    }

    private static String header(HttpServerExchange exchange, String name) {
        return exchange.getRequestHeaders().getFirst(name);
    }

    @Test
    void backendReceivesCapisSpan_withTheTraceIdTheAccessLogRecords() {
        HttpServerExchange exchange = exchange();

        capiTracer.traceRequest(exchange, client());

        String traceparent = header(exchange, "traceparent");
        assertNotNull(traceparent, "the backend must be able to join CAPI's trace");
        String[] parts = traceparent.split("-");
        assertEquals("00", parts[0]);
        assertEquals(exchange.getAttachment(HttpErrorHandler.TRACE_ID_KEY), parts[1],
                "same trace id as trace_id in CAPI's access log");
        assertEquals(1, exchange.getRequestHeaders().get("traceparent").size());
    }

    @Test
    void aCallerThatTraces_keepsOneTraceAcrossCapi() {
        HttpServerExchange exchange = exchange();
        exchange.getRequestHeaders().put(new HttpString("traceparent"), "00-" + CALLER_TRACE + "-" + CALLER_SPAN + "-01");
        exchange.getRequestHeaders().put(new HttpString("tracestate"), "vendor=abc");

        capiTracer.traceRequest(exchange, client());

        String[] parts = header(exchange, "traceparent").split("-");
        assertEquals(CALLER_TRACE, parts[1], "CAPI's span joins the caller's trace");
        assertNotEquals(CALLER_SPAN, parts[2], "the backend's parent is CAPI's span, not the caller's");
        assertEquals(CALLER_TRACE, exchange.getAttachment(HttpErrorHandler.TRACE_ID_KEY));
        assertEquals("vendor=abc", header(exchange, "tracestate"), "vendor state travels on");
        assertEquals(1, exchange.getRequestHeaders().get("traceparent").size(), "replaced, not added");
    }

    @Test
    void anInvalidCallerHeader_startsANewTrace() {
        HttpServerExchange exchange = exchange();
        exchange.getRequestHeaders().put(new HttpString("traceparent"), "garbage");

        capiTracer.traceRequest(exchange, client());

        String[] parts = header(exchange, "traceparent").split("-");
        assertEquals(4, parts.length);
        assertEquals(exchange.getAttachment(HttpErrorHandler.TRACE_ID_KEY), parts[1]);
    }
}
