package io.surisoft.capi.undertow;

import com.nimbusds.jose.jwk.RSAKey;
import io.surisoft.capi.configuration.CAPIConfiguration;
import io.surisoft.capi.oidc.AccessGate;
import io.surisoft.capi.schema.OpaResult;
import io.surisoft.capi.schema.McpTool;
import io.surisoft.capi.schema.Service;
import io.surisoft.capi.schema.ServiceMeta;
import io.surisoft.capi.service.OpaWasmService;
import io.surisoft.capi.utils.HttpUtils;
import io.surisoft.capi.utils.TestJwts;
import io.undertow.util.Headers;
import io.undertow.server.HttpServerExchange;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * The MCP-side security fixes: token verification and per-service authorization through the shared
 * AccessGate (CAPI-01, and SEC-01 before it), and the bounds on request body size and session count.
 */
class McpSecurityFixesTest {

    /** The gateway has a large constructor; these tests only touch fields, so build it unconstructed. */
    private static McpGateway bareGateway() throws Exception {
        sun.misc.Unsafe unsafe = unsafe();
        return (McpGateway) unsafe.allocateInstance(McpGateway.class);
    }

    private static sun.misc.Unsafe unsafe() throws Exception {
        Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        return (sun.misc.Unsafe) f.get(null);
    }

    private static void set(Object target, String field, Object value) throws Exception {
        Field f = McpGateway.class.getDeclaredField(field);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static Service serviceWithPolicy(String opaRego) {
        ServiceMeta meta = new ServiceMeta();
        meta.setOpaRego(opaRego);
        Service service = new Service();
        service.setId("svc:v1");
        service.setServiceMeta(meta);
        return service;
    }

    /** Real RS256 verification: the processor trusts {@link #KEY} only. */
    private static final RSAKey KEY = TestJwts.newKey();
    private static final RSAKey OTHER_KEY = TestJwts.newKey();

    private static HttpUtils verifyingHttpUtils() {
        return new HttpUtils(null, List.of(TestJwts.processorFor(KEY)));
    }

    /** A gateway with the real verifier, the shared AccessGate and the given OPA engine (may be null). */
    private static McpGateway gateway(OpaWasmService opa) throws Exception {
        McpGateway gateway = bareGateway();
        HttpUtils httpUtils = verifyingHttpUtils();
        set(gateway, "httpUtils", httpUtils);
        set(gateway, "opaWasmService", opa);
        set(gateway, "accessGate", new AccessGate(httpUtils, opa));
        return gateway;
    }

    private static OpaWasmService readyOpa(Boolean verdict) {
        OpaWasmService opa = mock(OpaWasmService.class);
        when(opa.isReady()).thenReturn(true);
        when(opa.hasPolicy(any())).thenReturn(true);
        if (verdict != null) {
            OpaResult result = new OpaResult();
            result.setResult(verdict);
            when(opa.evaluate(any(), any(), any(), anyBoolean(), any())).thenReturn(result);
        }
        return opa;
    }

    private static Service service(boolean secured, String subscriptionGroup, String opaRego) {
        ServiceMeta meta = new ServiceMeta();
        meta.setSecured(secured);
        meta.setSubscriptionGroup(subscriptionGroup);
        meta.setOpaRego(opaRego);
        Service service = new Service();
        service.setId("svc:v1");
        service.setServiceMeta(meta);
        return service;
    }

    private static HttpServerExchange exchange(String bearer) {
        HttpServerExchange exchange = new HttpServerExchange(null);
        if (bearer != null) {
            exchange.getRequestHeaders().put(Headers.AUTHORIZATION, "Bearer " + bearer);
        }
        return exchange;
    }

    private static AccessGate.Decision authorize(McpGateway gateway, HttpServerExchange exchange, Service service) throws Exception {
        Method m = McpGateway.class.getDeclaredMethod("authorizeService", HttpServerExchange.class, Service.class);
        m.setAccessible(true);
        return (AccessGate.Decision) m.invoke(gateway, exchange, service);
    }

    private static AccessGate.Decision authorizeTool(McpGateway gateway, HttpServerExchange exchange, Service service,
                                                     McpTool tool) throws Exception {
        Method m = McpGateway.class.getDeclaredMethod("authorizeTool", HttpServerExchange.class, Service.class, McpTool.class,
                String.class, String.class);
        m.setAccessible(true);
        return (AccessGate.Decision) m.invoke(gateway, exchange, service, tool, null, null);
    }

    /** A tool promoted from an OpenAPI operation that does, or does not, require security. */
    private static McpTool promoted(boolean operationSecured) {
        McpTool tool = new McpTool();
        tool.setName("svc_op");
        tool.setHttpMethod("GET");
        tool.setHttpPathTemplate("/orders/{id}");
        tool.setOperationSecured(operationSecured);
        return tool;
    }

    private static boolean isVerified(McpGateway gateway, String token) throws Exception {
        Method m = McpGateway.class.getDeclaredMethod("isVerified", String.class);
        m.setAccessible(true);
        return (boolean) m.invoke(gateway, token);
    }

    /** An unsigned token whose payload claims whatever the caller wants: what CAPI-01 accepted. */
    private static String forged(String payloadJson) {
        java.util.Base64.Encoder b64 = java.util.Base64.getUrlEncoder().withoutPadding();
        return b64.encodeToString("{\"alg\":\"none\"}".getBytes()) + "."
                + b64.encodeToString(payloadJson.getBytes()) + ".";
    }

    // ---- CAPI-01: a token is verified before anything trusts it ----

    @Test
    void gate_rejectsAnythingThatIsNotAVerifiedToken() throws Exception {
        McpGateway gateway = gateway(null);
        assertFalse(isVerified(gateway, "valid-test-token-1234567890"), "an arbitrary bearer string");
        assertFalse(isVerified(gateway, forged("{\"sub\":\"admin\",\"realm_access\":{\"roles\":[\"admin\"]}}")),
                "an unsigned token with forged claims");
        assertFalse(isVerified(gateway, TestJwts.token(OTHER_KEY, "alice", 300)), "signed by an untrusted key");
        assertFalse(isVerified(gateway, TestJwts.token(KEY, "alice", -60)), "expired");
        assertFalse(isVerified(gateway, null));
        assertTrue(isVerified(gateway, TestJwts.token(KEY, "alice", 300)), "a real, current token");
    }

    @Test
    void forgedClaims_neverReachThePolicy() throws Exception {
        // The CAPI-01 attack: claims that satisfy any policy, in a token nobody signed.
        OpaWasmService opa = readyOpa(true);
        McpGateway gateway = gateway(opa);

        AccessGate.Decision d = authorize(gateway, exchange(forged("{\"azp\":\"trusted-client\"}")),
                service(false, null, "capi/admin_only"));

        assertEquals(AccessGate.Outcome.UNAUTHENTICATED, d.outcome());
        verify(opa, never()).evaluate(any(), any(), any(), anyBoolean(), any());
    }

    @Test
    void verifiedToken_policyAllows_isAllowed() throws Exception {
        String token = TestJwts.token(KEY, "alice", 300);
        OpaWasmService opa = readyOpa(true);

        AccessGate.Decision d = authorize(gateway(opa), exchange(token), service(false, null, "capi/admin_only"));

        assertTrue(d.allowed());
        verify(opa).evaluate(eq("svc:v1"), eq("capi/admin_only"), eq(token), eq(true), any());
    }

    @Test
    void verifiedToken_policyDenies_isRefused() throws Exception {
        AccessGate.Decision d = authorize(gateway(readyOpa(false)), exchange(TestJwts.token(KEY, "alice", 300)),
                service(false, null, "capi/admin_only"));
        assertEquals(AccessGate.Outcome.FORBIDDEN, d.outcome());
    }

    @Test
    void missingToken_onGovernedService_isRefused() throws Exception {
        // Authenticate once, then drop the Authorization header: the session-based revision would
        // otherwise authorize the call by Mcp-Session-Id alone (SEC-01).
        OpaWasmService opa = readyOpa(true);
        AccessGate.Decision d = authorize(gateway(opa), exchange(null), service(false, null, "capi/admin_only"));
        assertEquals(AccessGate.Outcome.UNAUTHENTICATED, d.outcome());
        verify(opa, never()).evaluate(any(), any(), any(), anyBoolean(), any());
    }

    @Test
    void policyDeclared_butNoOpaEngine_isRefused_notOpen() throws Exception {
        // CAPI-01 part 3: this used to return "allowed".
        AccessGate.Decision d = authorize(gateway(null), exchange(TestJwts.token(KEY, "alice", 300)),
                service(false, null, "capi/admin_only"));
        assertEquals(AccessGate.Outcome.FORBIDDEN, d.outcome());
    }

    @Test
    void securedService_subscriptionGroupIsEnforced() throws Exception {
        // CAPI-01: the MCP gateway used to ignore secured and subscription-group altogether.
        McpGateway gateway = gateway(null);
        Service svc = service(true, "orders-readers", null);

        assertEquals(AccessGate.Outcome.FORBIDDEN,
                authorize(gateway, exchange(TestJwts.tokenWithSubscriptions(KEY, "alice", 300, "other")), svc).outcome());
        assertTrue(authorize(gateway, exchange(TestJwts.tokenWithSubscriptions(KEY, "alice", 300, "orders-readers")), svc).allowed());
    }

    @Test
    void securedService_withNoRule_isRefused_likeRest() throws Exception {
        AccessGate.Decision d = authorize(gateway(null), exchange(TestJwts.token(KEY, "alice", 300)), service(true, null, null));
        assertEquals(AccessGate.Outcome.FORBIDDEN, d.outcome());
    }

    @Test
    void serviceWithNoRule_isOpen_andNeedsNoToken() throws Exception {
        OpaWasmService opa = readyOpa(true);
        assertTrue(authorize(gateway(opa), exchange(null), service(false, null, null)).allowed());
        verify(opa, never()).evaluate(any(), any(), any(), anyBoolean(), any());
    }

    // ---- promoted tools are decided per operation, as REST decides the same operation ----

    @Test
    void promotedSecuredOperation_onUnsecuredService_needsAToken() throws Exception {
        AccessGate.Decision d = authorizeTool(gateway(readyOpa(true)), exchange(null), service(false, null, "capi/orders"), promoted(true));
        assertEquals(AccessGate.Outcome.UNAUTHENTICATED, d.outcome(),
                "REST refuses this operation to anonymous callers; MCP used to serve it");
    }

    @Test
    void promotedSecuredOperation_withNoRule_isRefusedEvenAnonymously() throws Exception {
        assertEquals(AccessGate.Outcome.FORBIDDEN,
                authorizeTool(gateway(null), exchange(null), service(false, null, null), promoted(true)).outcome(),
                "no group and no policy: refused before the token is looked at, as on REST");
    }

    @Test
    void promotedSecuredOperation_withNoRule_isRefused_likeRest() throws Exception {
        AccessGate.Decision d = authorizeTool(gateway(null), exchange(TestJwts.token(KEY, "alice", 300)),
                service(false, null, null), promoted(true));
        assertEquals(AccessGate.Outcome.FORBIDDEN, d.outcome(), "a valid token alone is not a rule");
    }

    @Test
    void promotedSecuredOperation_policyDecides() throws Exception {
        String token = TestJwts.token(KEY, "alice", 300);
        assertTrue(authorizeTool(gateway(readyOpa(true)), exchange(token), service(false, null, "capi/orders"), promoted(true)).allowed());
        assertEquals(AccessGate.Outcome.FORBIDDEN,
                authorizeTool(gateway(readyOpa(false)), exchange(token), service(false, null, "capi/orders"), promoted(true)).outcome());
    }

    @Test
    void promotedAnonymousOperation_isOpen_likeRest() throws Exception {
        OpaWasmService opa = readyOpa(false);
        assertTrue(authorizeTool(gateway(opa), exchange(null), service(false, null, "capi/orders"), promoted(false)).allowed(),
                "with secured: false the spec decides, and this operation is anonymous");
        verify(opa, never()).evaluate(any(), any(), any(), anyBoolean(), any());
    }

    @Test
    void securedService_coversItsAnonymousOperationsToo() throws Exception {
        assertEquals(AccessGate.Outcome.UNAUTHENTICATED,
                authorizeTool(gateway(null), exchange(null), service(true, null, "capi/orders"), promoted(false)).outcome(),
                "secured: true wins over the spec, as on REST");
    }

    @Test
    void toolNotFromASpec_isStillDecidedPerService() throws Exception {
        McpTool tagDefined = new McpTool();
        tagDefined.setName("svc_tag_tool");
        assertEquals(AccessGate.Outcome.UNAUTHENTICATED,
                authorizeTool(gateway(readyOpa(true)), exchange(null), service(false, null, "capi/orders"), tagDefined).outcome());
    }

    @Test
    void promotedToolCall_reachesOpaAsTheRestCallItMapsTo() throws Exception {
        McpGateway gateway = gateway(readyOpa(true));
        CAPIConfiguration config = new CAPIConfiguration();
        CAPIConfiguration.Rest rest = new CAPIConfiguration.Rest();
        rest.setContextPath("/api");
        config.setRest(rest);
        set(gateway, "configuration", config);

        Service service = service(false, null, "capi/orders");
        service.setContext("/orders/v1");
        Method restPathOf = McpGateway.class.getDeclaredMethod("restPathOf", Service.class, McpTool.class, Object.class);
        restPathOf.setAccessible(true);
        assertEquals("/api/orders/v1/orders/a%2Fb", restPathOf.invoke(gateway, service, promoted(true), java.util.Map.of("id", "a/b")));
        assertNull(restPathOf.invoke(gateway, service, promoted(true), java.util.Map.of("id", "..")),
                "an unbuildable path is not guessed at");

        Method m = McpGateway.class.getDeclaredMethod("authorizeTool", HttpServerExchange.class, Service.class, McpTool.class,
                String.class, String.class);
        m.setAccessible(true);
        m.invoke(gateway, exchange(TestJwts.token(KEY, "alice", 300)), service, promoted(true), "GET", "/api/orders/v1/orders/42");

        org.mockito.ArgumentCaptor<java.util.Map<String, Object>> request = org.mockito.ArgumentCaptor.forClass(java.util.Map.class);
        verify((OpaWasmService) field(gateway, "opaWasmService"), atLeastOnce()).evaluate(any(), any(), any(), anyBoolean(), request.capture());
        assertEquals("GET", request.getValue().get("method"));
        assertEquals("/api/orders/v1/orders/42", request.getValue().get("path"), "the path a REST policy already matches");
    }

    private static Object field(Object target, String name) throws Exception {
        java.lang.reflect.Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    // ---- session identity is derived one way, so mint and check agree ----

    @Test
    void clientIdentity_isStableAndDoesNotCarryTheToken() throws Exception {
        Method m = McpGateway.class.getDeclaredMethod("clientIdentityOf", String.class);
        m.setAccessible(true);

        String token = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiJhbGljZSJ9.sig";
        String first = (String) m.invoke(null, token);
        String second = (String) m.invoke(null, token);

        assertEquals(first, second, "the same token must always yield the same identity");
        assertFalse(first.contains("eyJ"), "the identity must not carry a slice of the raw token");
        assertNotEquals(first, m.invoke(null, token + "x"), "different tokens must differ");
        assertEquals("anonymous", m.invoke(null, (Object) null));
    }

    // ---- F4 / F10: the bounds exist and are sane ----

    @Test
    void mcpDefaults_boundBodySizeAndSessionCount() {
        CAPIConfiguration.Mcp mcp = new CAPIConfiguration.Mcp();
        assertEquals(1_048_576L, mcp.getMaxRequestSize(),
                "the body is buffered whole before auth, so it must be bounded by default");
        assertTrue(mcp.getMaxSessions() > 0, "session creation must be bounded by default");
    }
}
