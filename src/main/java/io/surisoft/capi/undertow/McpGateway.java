package io.surisoft.capi.undertow;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Scope;
import io.surisoft.capi.configuration.CAPIConfiguration;
import io.surisoft.capi.exception.AuthorizationException;
import io.surisoft.capi.oidc.AccessGate;
import io.surisoft.capi.schema.*;
import io.surisoft.capi.service.McpBackendLoadBalancer;
import io.surisoft.capi.service.McpPromptRegistry;
import io.surisoft.capi.service.McpResourceRegistry;
import io.surisoft.capi.service.McpServerClient;
import io.surisoft.capi.service.McpSessionStore;
import io.surisoft.capi.service.McpToolRegistry;
import io.surisoft.capi.service.OpaWasmService;
import io.surisoft.capi.service.OpenApiCallBuilder;
import io.surisoft.capi.tracer.McpTracer;
import io.surisoft.capi.utils.Constants;
import io.surisoft.capi.utils.HttpUtils;
import io.surisoft.capi.utils.PathBlocklist;
import jakarta.annotation.Nullable;
import io.undertow.Undertow;
import io.undertow.UndertowOptions;
import io.undertow.server.HttpServerExchange;
import io.undertow.server.handlers.PathHandler;
import io.undertow.util.Headers;
import io.undertow.util.HttpString;
import io.undertow.util.StatusCodes;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.SSLContext;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;

public class McpGateway implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(McpGateway.class);
    private static final HttpString MCP_SESSION_ID_HEADER = new HttpString(Constants.MCP_SESSION_HEADER);
    private static final String APPLICATION_JSON = "application/json";
    private static final String TEXT_EVENT_STREAM = "text/event-stream";
    /**
     * Concurrent SSE streams allowed. Each one occupies a worker thread for its lifetime, and
     * Undertow's default pool is 8x cores — so this sits well below it, leaving threads for
     * everything else on the listener.
     */
    private static final int MAX_CONCURRENT_SSE_STREAMS = 16;
    private final java.util.concurrent.Semaphore sseStreamSlots =
            new java.util.concurrent.Semaphore(MAX_CONCURRENT_SSE_STREAMS);
    private static final String ACCEPT_HEADER = "Accept";

    private final int port;
    private final SSLContext sslContext;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final McpToolRegistry toolRegistry;
    private final HttpUtils httpUtils;
    private final HttpClient httpClient;
    private final McpSessionStore sessionStore;
    private final CAPIConfiguration configuration;
    private final McpBackendLoadBalancer loadBalancer;
    private final McpServerClient mcpServerClient;
    private final OpaWasmService opaWasmService;
    /** The same per-service rules as REST, WebSocket and gRPC: subscription group, opa-rego, fail closed. */
    private final AccessGate accessGate;
    private final OpenApiCallBuilder openApiCallBuilder = new OpenApiCallBuilder();
    private McpTracer mcpTracer;
    private PathBlocklist pathBlocklist = PathBlocklist.EMPTY;
    private McpResourceRegistry resourceRegistry;
    private McpPromptRegistry promptRegistry;
    private Undertow server;

    public McpGateway(int port,
                      SSLContext sslContext,
                      McpToolRegistry toolRegistry,
                      HttpUtils httpUtils,
                      OpaWasmService opaWasmService,
                      HttpClient httpClient,
                      McpSessionStore sessionStore,
                      CAPIConfiguration configuration,
                      McpBackendLoadBalancer loadBalancer) {
        this(port, sslContext, toolRegistry, httpUtils, opaWasmService, httpClient, sessionStore, configuration, loadBalancer, null);
    }

    public McpGateway(int port,
                      SSLContext sslContext,
                      McpToolRegistry toolRegistry,
                      HttpUtils httpUtils,
                      OpaWasmService opaWasmService,
                      HttpClient httpClient,
                      McpSessionStore sessionStore,
                      CAPIConfiguration configuration,
                      McpBackendLoadBalancer loadBalancer,
                      McpServerClient mcpServerClient) {
        this.port = port;
        this.sslContext = sslContext;
        this.toolRegistry = toolRegistry;
        this.httpUtils = httpUtils;
        this.opaWasmService = opaWasmService;
        this.accessGate = new AccessGate(httpUtils, opaWasmService);
        this.httpClient = httpClient;
        this.sessionStore = sessionStore;
        this.configuration = configuration;
        this.loadBalancer = loadBalancer;
        this.mcpServerClient = mcpServerClient;
    }

    public void setMcpTracer(McpTracer mcpTracer) {
        this.mcpTracer = mcpTracer;
    }

    /**
     * The emergency blocklist ({@code capi.blockedPaths}). Applied to the REST path a promoted tool
     * resolves to, so a path blocked on the REST listener cannot be reached as a tool instead.
     */
    public void setPathBlocklist(PathBlocklist pathBlocklist) {
        this.pathBlocklist = pathBlocklist != null ? pathBlocklist : PathBlocklist.EMPTY;
    }

    public void setResourceRegistry(McpResourceRegistry resourceRegistry) {
        this.resourceRegistry = resourceRegistry;
    }

    public void setPromptRegistry(McpPromptRegistry promptRegistry) {
        this.promptRegistry = promptRegistry;
    }

    public void start() {
        PathHandler pathHandler = new PathHandler()
                .addExactPath("/mcp", this::handleMcp)
                .addExactPath("/mcp/health", this::handleHealth)
                // RFC 9728. Unauthenticated by definition — it is what a client reads to find
                // out how to authenticate at all.
                .addExactPath(Constants.MCP_PROTECTED_RESOURCE_PATH, this::handleProtectedResourceMetadata);

        Undertow.Builder builder = Undertow.builder();
        if (sslContext != null) {
            builder.addHttpsListener(port, "0.0.0.0", sslContext);
        } else {
            builder.addHttpListener(port, "0.0.0.0");
        }
        // Undertow's default entity size is unlimited, and readBody() buffers the whole body before
        // the request is authenticated — so one unauthenticated POST could take the heap with it.
        // Undertow refuses anything larger before a byte reaches the handler.
        builder.setServerOption(UndertowOptions.MAX_ENTITY_SIZE, configuration.getMcp().getMaxRequestSize());
        server = builder.setHandler(pathHandler).build();
        server.start();
        log.info("MCP Gateway started on port {}", port);
    }

    public void stop() {
        if (server != null) {
            log.info("Stopping MCP Gateway on port {}", port);
            server.stop();
        }
    }

    @Override
    public void close() {
        stop();
    }

    private void handleHealth(HttpServerExchange exchange) {
        exchange.getResponseHeaders().put(Headers.CONTENT_TYPE, APPLICATION_JSON);
        exchange.setStatusCode(StatusCodes.OK);
        exchange.getResponseSender().send("{\"status\":\"UP\"}");
    }

    private void handleMcp(HttpServerExchange exchange) {
        if (exchange.isInIoThread()) {
            exchange.dispatch(this::handleMcp);
            return;
        }
        exchange.startBlocking();

        exchange.getResponseHeaders().put(Headers.CONTENT_TYPE, APPLICATION_JSON);

        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod().toString())) {
            exchange.setStatusCode(StatusCodes.METHOD_NOT_ALLOWED);
            exchange.getResponseSender().send("{\"error\":\"Method not allowed\"}");
            return;
        }

        try {
            String body = readBody(exchange);
            JsonRpcRequest request;
            try {
                request = objectMapper.readValue(body, JsonRpcRequest.class);
            } catch (JsonProcessingException e) {
                sendJsonRpc(exchange, StatusCodes.OK,
                        JsonRpcResponse.error(null, Constants.JSONRPC_PARSE_ERROR, "Parse error"));
                return;
            }

            if (!"2.0".equals(request.getJsonrpc())) {
                sendJsonRpc(exchange, StatusCodes.OK,
                        JsonRpcResponse.error(request.getId(), Constants.JSONRPC_INVALID_REQUEST, "Invalid JSON-RPC version"));
                return;
            }

            String method = request.getMethod();
            if (method == null) {
                sendJsonRpc(exchange, StatusCodes.OK,
                        JsonRpcResponse.error(request.getId(), Constants.JSONRPC_INVALID_REQUEST, "Missing method"));
                return;
            }

            // Standard request headers (2026-07-28). They let an upstream proxy route without
            // parsing the body. CAPI validates them when present rather than requiring them:
            // it still serves 2025-03-26 clients, which never send them.
            String headerMismatch = checkStandardHeaders(exchange, request);
            if (headerMismatch != null) {
                sendJsonRpc(exchange, StatusCodes.OK, JsonRpcResponse.error(
                        request.getId(), Constants.JSONRPC_HEADER_MISMATCH, headerMismatch));
                return;
            }

            // Which revision is this request speaking? Everything downstream branches on it.
            String protocolVersion = resolveProtocolVersion(exchange, request);
            if (!isSupportedProtocolVersion(protocolVersion)) {
                sendJsonRpc(exchange, StatusCodes.OK, JsonRpcResponse.error(
                        request.getId(), Constants.JSONRPC_UNSUPPORTED_PROTOCOL_VERSION,
                        "Unsupported protocol version: " + protocolVersion,
                        Map.of("supported", Constants.MCP_PROTOCOL_VERSIONS_SUPPORTED)));
                return;
            }

            switch (method) {
                case "server/discover":
                    handleServerDiscover(exchange, request, protocolVersion);
                    break;
                case "initialize":
                    handleInitialize(exchange, request, protocolVersion);
                    break;
                case "tools/list":
                    handleToolsList(exchange, request, protocolVersion);
                    break;
                case "tools/call":
                    handleToolsCall(exchange, request, protocolVersion);
                    break;
                case "resources/list":
                    handleResourcesList(exchange, request, protocolVersion);
                    break;
                case "resources/read":
                    handleResourcesRead(exchange, request, protocolVersion);
                    break;
                case "prompts/list":
                    handlePromptsList(exchange, request, protocolVersion);
                    break;
                case "prompts/get":
                    handlePromptsGet(exchange, request, protocolVersion);
                    break;
                case "ping":
                    // Removed in 2026-07-28; still answered for handshake-based clients.
                    handlePing(exchange, request, protocolVersion);
                    break;
                default:
                    sendJsonRpc(exchange, StatusCodes.OK,
                            JsonRpcResponse.error(request.getId(), Constants.JSONRPC_METHOD_NOT_FOUND, "Method not found: " + method));
            }
        } catch (Exception e) {
            log.error("Error handling MCP request", e);
            sendJsonRpc(exchange, StatusCodes.INTERNAL_SERVER_ERROR,
                    JsonRpcResponse.error(null, Constants.JSONRPC_INTERNAL_ERROR, "Internal error"));
        }
    }

    /**
     * {@code server/discover} — mandatory from 2026-07-28. Lets a client learn our supported
     * revisions, capabilities and identity in one call, before committing to a version. It is
     * deliberately unauthenticated and stateless: it advertises nothing a caller could not
     * infer from a 401, and requiring a token here would break version discovery for clients
     * that have not yet obtained one.
     */
    private void handleServerDiscover(HttpServerExchange exchange, JsonRpcRequest request, String protocolVersion) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("protocolVersions", Constants.MCP_PROTOCOL_VERSIONS_SUPPORTED);
        result.put("capabilities", buildCapabilities());
        result.put("serverInfo", Map.of("name", Constants.MCP_SERVER_NAME, "version", configuration.getVersion()));
        sendJsonRpc(exchange, StatusCodes.OK,
                JsonRpcResponse.success(request.getId(), decorateResult(result, protocolVersion)));
    }

    /** Capability block shared by {@code initialize} and {@code server/discover}. */
    private Map<String, Object> buildCapabilities() {
        Map<String, Object> capabilities = new LinkedHashMap<>();
        capabilities.put("tools", Map.of("listChanged", false));
        if (resourceRegistry != null) {
            capabilities.put("resources", Map.of("listChanged", false, "subscribe", false));
        }
        if (promptRegistry != null) {
            capabilities.put("prompts", Map.of("listChanged", false));
        }
        return capabilities;
    }

    private void handleInitialize(HttpServerExchange exchange, JsonRpcRequest request, String protocolVersion) {
        Span span = (mcpTracer != null)
                ? mcpTracer.startServerSpan(exchange, Constants.GEN_AI_OPERATION_INITIALIZE)
                : null;
        Scope scope = (span != null) ? span.makeCurrent() : null;
        try {
            if (mcpTracer != null) mcpTracer.setToolCallId(span, request.getId());

            String accessToken = null;
            if (configuration.getOauth2() != null && configuration.getOauth2().isEnabled()) {
                try {
                    accessToken = httpUtils.processAuthorizationAccessToken(exchange);
                } catch (AuthorizationException e) {
                    if (mcpTracer != null) {
                        mcpTracer.setOutcome(span, Constants.CAPI_OUTCOME_UNAUTHORIZED);
                        mcpTracer.setHttpStatus(span, StatusCodes.UNAUTHORIZED);
                    }
                    exchange.setStatusCode(StatusCodes.UNAUTHORIZED);
                    sendJsonRpc(exchange, StatusCodes.UNAUTHORIZED,
                            JsonRpcResponse.error(request.getId(), -32000, "Invalid authorization"));
                    return;
                }
                if (accessToken == null) {
                    if (mcpTracer != null) {
                        mcpTracer.setOutcome(span, Constants.CAPI_OUTCOME_UNAUTHORIZED);
                        mcpTracer.setHttpStatus(span, StatusCodes.UNAUTHORIZED);
                    }
                    sendJsonRpc(exchange, StatusCodes.UNAUTHORIZED,
                            JsonRpcResponse.error(request.getId(), -32000, "Authorization required"));
                    return;
                }
                // Extracting a token is not verifying it. Without this, any non-empty bearer string
                // minted a session (CAPI-01).
                if (!isVerified(accessToken)) {
                    if (mcpTracer != null) {
                        mcpTracer.setOutcome(span, Constants.CAPI_OUTCOME_UNAUTHORIZED);
                        mcpTracer.setHttpStatus(span, StatusCodes.UNAUTHORIZED);
                    }
                    sendJsonRpc(exchange, StatusCodes.UNAUTHORIZED,
                            JsonRpcResponse.error(request.getId(), -32000, "Invalid authentication"));
                    return;
                }
            }

            int maxSessions = configuration.getMcp().getMaxSessions();
            if (maxSessions > 0 && sessionStore.size() >= maxSessions) {
                // Sessions live for sessionTtl, so without this a client can mint them faster than
                // they expire. Refusing initialize is recoverable; running out of heap is not.
                log.warn("MCP session limit reached ({}); refusing initialize", maxSessions);
                sendJsonRpc(exchange, StatusCodes.SERVICE_UNAVAILABLE,
                        JsonRpcResponse.error(request.getId(), Constants.JSONRPC_INTERNAL_ERROR,
                                "Session limit reached, try again later"));
                return;
            }

            String sessionId = UUID.randomUUID().toString();
            String clientIdentity = clientIdentityOf(accessToken);
            long ttl = configuration.getMcp().getSessionTtl();

            McpSession session = new McpSession(sessionId, clientIdentity, ttl);
            sessionStore.put(sessionId, session);

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("protocolVersion", Constants.MCP_PROTOCOL_VERSION);
            result.put("capabilities", buildCapabilities());
            result.put("serverInfo", Map.of("name", Constants.MCP_SERVER_NAME, "version", configuration.getVersion()));

            exchange.getResponseHeaders().put(MCP_SESSION_ID_HEADER, sessionId);

            if (mcpTracer != null) {
                mcpTracer.setSession(span, sessionId, Constants.MCP_PROTOCOL_VERSION);
                mcpTracer.setOutcome(span, Constants.CAPI_OUTCOME_SUCCESS);
                mcpTracer.setHttpStatus(span, StatusCodes.OK);
            }
            sendJsonRpc(exchange, StatusCodes.OK,
                    JsonRpcResponse.success(request.getId(), decorateResult(result, protocolVersion)));
        } catch (RuntimeException t) {
            if (mcpTracer != null) {
                mcpTracer.recordError(span, t);
                mcpTracer.setOutcome(span, Constants.CAPI_OUTCOME_ERROR);
            }
            throw t;
        } finally {
            if (scope != null) scope.close();
            if (span != null) span.end();
        }
    }

    private void handleToolsList(HttpServerExchange exchange, JsonRpcRequest request, String protocolVersion) {
        Span span = (mcpTracer != null)
                ? mcpTracer.startServerSpan(exchange, Constants.GEN_AI_OPERATION_LIST_TOOLS)
                : null;
        Scope scope = (span != null) ? span.makeCurrent() : null;
        try {
            if (mcpTracer != null) mcpTracer.setToolCallId(span, request.getId());

            McpSession session = authorizeRequest(exchange, request, protocolVersion);
            if (session == null) {
                if (mcpTracer != null) {
                    mcpTracer.setOutcome(span, Constants.CAPI_OUTCOME_INVALID_REQUEST);
                    mcpTracer.setHttpStatus(span, StatusCodes.OK);
                }
                return;
            }

            // Deterministic order: the spec asks for it so clients can cache the listing and
            // LLM prompt caches stay warm across calls.
            List<McpTool> tools = new ArrayList<>(toolRegistry.getAllTools());
            tools.sort(Comparator.comparing(McpTool::getName, Comparator.nullsLast(Comparator.naturalOrder())));
            List<Map<String, Object>> toolList = new ArrayList<>();
            // One decision per service and kind of tool, not per tool: a service exposing many tools
            // is verified at most twice (its anonymous and its secured operations).
            Map<String, Boolean> visible = new HashMap<>();
            int filtered = 0;
            for (McpTool tool : tools) {
                // Per-service OPA visibility filter. A tool whose service declares an
                // opaRego is only listed when the rego allows the caller's token. With
                // no Bearer header but a rego attached, we fail closed — visibility
                // must not leak inventory to unidentified callers. Services without a
                // rego are unaffected.
                McpToolRegistry.McpToolResolution resolution = toolRegistry.resolveToolByName(tool.getName());
                if (resolution != null && !visible.computeIfAbsent(visibilityKey(resolution),
                        key -> authorizeTool(exchange, resolution.getService(), resolution.getTool(), null, null).allowed())) {
                    filtered++;
                    continue;
                }
                Map<String, Object> toolMap = new LinkedHashMap<>();
                toolMap.put("name", tool.getName());
                toolMap.put("description", tool.getDescription());
                try {
                    toolMap.put("inputSchema", objectMapper.readValue(tool.getInputSchema(), Object.class));
                } catch (JsonProcessingException e) {
                    toolMap.put("inputSchema", Map.of("type", "object"));
                }
                if (tool.getOutputSchema() != null && !tool.getOutputSchema().isBlank()) {
                    try {
                        toolMap.put("outputSchema", objectMapper.readValue(tool.getOutputSchema(), Object.class));
                    } catch (JsonProcessingException e) {
                        log.warn("Tool '{}' has an unparseable outputSchema; omitting it", tool.getName());
                    }
                }
                toolList.add(toolMap);
            }

            if (span != null) {
                span.setAttribute("mcp.tools.count", toolList.size());
                if (filtered > 0) span.setAttribute("mcp.tools.filtered", filtered);
            }
            if (mcpTracer != null) {
                mcpTracer.setOutcome(span, Constants.CAPI_OUTCOME_SUCCESS);
                mcpTracer.setHttpStatus(span, StatusCodes.OK);
            }
            sendJsonRpc(exchange, StatusCodes.OK,
                    JsonRpcResponse.success(request.getId(),
                            decorateCacheable(new LinkedHashMap<>(Map.of("tools", toolList)), protocolVersion)));
        } catch (RuntimeException t) {
            if (mcpTracer != null) {
                mcpTracer.recordError(span, t);
                mcpTracer.setOutcome(span, Constants.CAPI_OUTCOME_ERROR);
            }
            throw t;
        } finally {
            if (scope != null) scope.close();
            if (span != null) span.end();
        }
    }

    @SuppressWarnings("unchecked")
    private void handleToolsCall(HttpServerExchange exchange, JsonRpcRequest request, String protocolVersion) {
        Span span = (mcpTracer != null)
                ? mcpTracer.startServerSpan(exchange, Constants.GEN_AI_OPERATION_EXECUTE_TOOL)
                : null;
        Scope scope = (span != null) ? span.makeCurrent() : null;
        try {
            if (mcpTracer != null) mcpTracer.setToolCallId(span, request.getId());

            McpSession session = authorizeRequest(exchange, request, protocolVersion);
            if (session == null) {
                if (mcpTracer != null) mcpTracer.setOutcome(span, Constants.CAPI_OUTCOME_INVALID_REQUEST);
                return;
            }

            Map<String, Object> params = extractToolCallParams(request);
            if (params == null) {
                if (mcpTracer != null) mcpTracer.setOutcome(span, Constants.CAPI_OUTCOME_INVALID_REQUEST);
                sendJsonRpc(exchange, StatusCodes.OK,
                        JsonRpcResponse.error(request.getId(), Constants.JSONRPC_INVALID_PARAMS, "Invalid or missing params"));
                return;
            }

            String toolName = (String) params.get("name");
            if (toolName == null) {
                if (mcpTracer != null) mcpTracer.setOutcome(span, Constants.CAPI_OUTCOME_INVALID_REQUEST);
                sendJsonRpc(exchange, StatusCodes.OK,
                        JsonRpcResponse.error(request.getId(), Constants.JSONRPC_INVALID_PARAMS, "Missing tool name"));
                return;
            }

            if (mcpTracer != null) mcpTracer.setToolName(span, toolName);
            if (span != null) span.updateName(Constants.GEN_AI_OPERATION_EXECUTE_TOOL + " " + toolName);

            McpToolRegistry.McpToolResolution resolution = toolRegistry.resolveToolByName(toolName);
            if (resolution == null) {
                if (mcpTracer != null) mcpTracer.setOutcome(span, Constants.CAPI_OUTCOME_TOOL_NOT_FOUND);
                sendJsonRpc(exchange, StatusCodes.OK,
                        JsonRpcResponse.error(request.getId(), Constants.JSONRPC_INVALID_PARAMS, "Tool not found: " + toolName));
                return;
            }

            McpTool tool = resolution.getTool();
            Service service = resolution.getService();
            if (mcpTracer != null) mcpTracer.setToolType(span, tool.isMcpServer());

            // For a promoted tool, OPA sees the call as REST would: the operation's method and the
            // REST path it maps to, so a policy written for the REST route decides the tool the same
            // way. An unbuildable path is left to the dispatch below to report, after authorization.
            String opaMethod = null;
            String opaPath = null;
            if (tool.isOpenApiPromoted()) {
                opaMethod = tool.getHttpMethod();
                opaPath = restPathOf(service, tool, params.get("arguments"));
            }
            // Answered like an unknown tool, as REST answers a blocked path like an unknown route.
            String blockedBy = opaPath == null ? null : pathBlocklist.match(opaPath);
            if (blockedBy != null) {
                log.debug("MCP tool {} blocked by capi.blockedPaths rule {}", toolName, blockedBy);
                if (mcpTracer != null) mcpTracer.setOutcome(span, Constants.CAPI_OUTCOME_TOOL_NOT_FOUND);
                sendJsonRpc(exchange, StatusCodes.OK,
                        JsonRpcResponse.error(request.getId(), Constants.JSONRPC_INVALID_PARAMS, "Tool not found: " + toolName));
                return;
            }
            AccessGate.Decision access = authorizeTool(exchange, service, tool, opaMethod, opaPath);
            if (!access.allowed()) {
                if (mcpTracer != null) mcpTracer.setOutcome(span, Constants.CAPI_OUTCOME_POLICY_DENIED);
                if (access.outcome() == AccessGate.Outcome.UNAUTHENTICATED) {
                    sendUnauthorized(exchange, request, access.message());
                } else {
                    sendJsonRpc(exchange, StatusCodes.OK,
                            JsonRpcResponse.error(request.getId(), -32000, access.message()));
                }
                return;
            }

            List<String> backendUrls = loadBalancer.getOrderedBackendUrls(service);
            if (backendUrls.isEmpty()) {
                if (mcpTracer != null) mcpTracer.setOutcome(span, Constants.CAPI_OUTCOME_NO_BACKEND);
                sendJsonRpc(exchange, StatusCodes.OK,
                        JsonRpcResponse.error(request.getId(), Constants.JSONRPC_INTERNAL_ERROR, "No backend available for tool: " + toolName));
                return;
            }

            Object arguments = params.get("arguments");
            if (tool.isMcpServer() && mcpServerClient != null) {
                handleMcpServerToolCall(exchange, request, tool, service, arguments, span, protocolVersion);
            } else if (tool.isOpenApiPromoted()) {
                handleOpenApiToolCall(exchange, request, backendUrls, tool, arguments, span, protocolVersion);
            } else if (isStreamingRequest(tool, exchange)) {
                handleStreamingToolCall(exchange, request, backendUrls.get(0), tool, arguments, span, protocolVersion);
            } else {
                handleSyncToolCallWithFailover(exchange, request, backendUrls, tool, arguments, span, protocolVersion);
            }
        } catch (RuntimeException t) {
            if (mcpTracer != null) {
                mcpTracer.recordError(span, t);
                mcpTracer.setOutcome(span, Constants.CAPI_OUTCOME_ERROR);
            }
            throw t;
        } finally {
            if (scope != null) scope.close();
            if (span != null) span.end();
        }
    }

    private void handleMcpServerToolCall(HttpServerExchange exchange, JsonRpcRequest request,
                                          McpTool tool, Service service, Object arguments, Span parentSpan, String protocolVersion) {
        int timeout = tool.getTimeout() > 0 ? tool.getTimeout() : configuration.getMcp().getToolCallTimeout();
        String forwardedAuth = extractForwardedAuth(exchange);
        try {
            Object result = mcpServerClient.forwardToolCall(service, tool.getName(), arguments, timeout, forwardedAuth);
            if (mcpTracer != null) mcpTracer.setOutcome(parentSpan, Constants.CAPI_OUTCOME_SUCCESS);
            sendJsonRpc(exchange, StatusCodes.OK,
                    JsonRpcResponse.success(request.getId(), decorateResult(result, protocolVersion)));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (mcpTracer != null) {
                mcpTracer.recordError(parentSpan, e);
                mcpTracer.setOutcome(parentSpan, Constants.CAPI_OUTCOME_INTERRUPTED);
            }
            sendJsonRpc(exchange, StatusCodes.OK,
                    JsonRpcResponse.error(request.getId(), Constants.JSONRPC_INTERNAL_ERROR, "MCP Server tool call interrupted"));
        } catch (Exception e) {
            log.error("MCP Server tool call failed for {}: {}", tool.getName(), e.getMessage());
            if (mcpTracer != null) {
                mcpTracer.recordError(parentSpan, e);
                mcpTracer.setOutcome(parentSpan, Constants.CAPI_OUTCOME_BACKEND_FAILED);
            }
            sendJsonRpc(exchange, StatusCodes.OK,
                    JsonRpcResponse.error(request.getId(), Constants.JSONRPC_INTERNAL_ERROR,
                            "MCP Server tool call failed"));
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> extractToolCallParams(JsonRpcRequest request) {
        try {
            Map<String, Object> params = (Map<String, Object>) request.getParams();
            return params != null ? params : null;
        } catch (ClassCastException e) {
            return null;
        }
    }

    /** A decision for services that declare no authorization rule. */
    private static final AccessGate.Decision OPEN = new AccessGate.Decision(AccessGate.Outcome.ALLOWED, null, null);

    /**
     * A service that REST protects with an API key alone ({@code api-key-enabled}, not {@code secured}).
     * The MCP listener does not take API keys, so its tools are neither listed nor callable here.
     */
    static final AccessGate.Decision API_KEY_ONLY = new AccessGate.Decision(AccessGate.Outcome.FORBIDDEN,
            "This service requires an API key, which the MCP gateway does not accept", null);

    /**
     * Whether this request may use the service: the shared {@link AccessGate}, so the MCP gateway
     * applies exactly the rules of REST, WebSocket and gRPC — {@code secured} needs a
     * {@code subscription-group} or an {@code opa-rego}, the token is verified before any policy
     * sees its claims, and a policy with no engine to evaluate it is a refusal.
     *
     * <p>This replaced a bespoke OPA check that handed the <em>unverified</em> token to OPA and
     * allowed the call when no OPA engine was configured (CAPI-01). A missing token is still a
     * refusal for a governed service: the session-based revision authorizes later requests by
     * {@code Mcp-Session-Id} alone, so the token must be presented again for every call that needs it.
     */
    private AccessGate.Decision authorizeService(HttpServerExchange exchange, Service service) {
        return authorizeTool(exchange, service, null, null, null);
    }

    /** {@code <rest contextPath>/<service>/<group>/<resolved operation path>}, or null when it cannot be built. */
    @SuppressWarnings("unchecked")
    private @Nullable String restPathOf(Service service, McpTool tool, Object arguments) {
        Map<String, Object> argMap = arguments instanceof Map ? (Map<String, Object>) arguments : Map.of();
        try {
            String resolved = OpenApiCallBuilder.resolvePath(tool.getHttpPathTemplate(), argMap);
            String contextPath = configuration.getRest() == null ? null : configuration.getRest().getContextPath();
            if (contextPath == null || contextPath.equals("/")) {
                contextPath = "";
            }
            String serviceContext = service.getContext() == null ? "" : service.getContext();
            return contextPath + serviceContext + (resolved.startsWith("/") ? resolved : "/" + resolved);
        } catch (OpenApiCallBuilder.OpenApiCallException e) {
            return null;
        }
    }

    /**
     * {@link #authorizeService} for one tool. A tool promoted from an OpenAPI operation is decided
     * like that operation on REST: with {@code secured: false}, an operation whose spec requires
     * security needs authorizing and an anonymous one does not. Before, every promoted tool was
     * judged at service level, so an operation REST refuses to anonymous callers was served
     * anonymously over MCP.
     */
    private AccessGate.Decision authorizeTool(HttpServerExchange exchange, Service service, @Nullable McpTool tool,
                                              @Nullable String method, @Nullable String path) {
        ServiceMeta meta = service.getServiceMeta();
        // Before anything else: on REST such a service answers 403 "API key required" to every call
        // without a key, and the access gate below would find no rule and let the call through.
        if (meta.isApiKeyEnabled() && !meta.isSecured()) {
            return API_KEY_ONLY;
        }
        String opaRego = meta.getOpaRego() == null || meta.getOpaRego().isBlank() ? null : meta.getOpaRego();
        boolean fromSpec = tool != null && tool.isOpenApiPromoted();
        boolean operationSecured = fromSpec && tool.isOperationSecured();
        if (!AccessGate.requiresAuthorization(meta.isSecured(), fromSpec, operationSecured, opaRego)) {
            return OPEN;
        }
        String accessToken = null;
        if (httpUtils != null) {
            try {
                accessToken = httpUtils.processAuthorizationAccessToken(exchange);
            } catch (AuthorizationException e) {
                // unusable credential: the gate answers UNAUTHENTICATED
            }
        }
        AccessGate.Decision decision = accessGate.authorize(service.getId(), meta.getSubscriptionGroup(), opaRego, accessToken,
                method, path, io.surisoft.capi.utils.ClientAddress.describe(exchange));
        if (!decision.allowed()) {
            log.debug("MCP access to {} refused: {}", service.getId(), decision.message());
        }
        return decision;
    }

    /** Tools sharing a key get the same decision from {@link #authorizeTool}. */
    private static String visibilityKey(McpToolRegistry.McpToolResolution resolution) {
        McpTool tool = resolution.getTool();
        String kind = !tool.isOpenApiPromoted() ? "service" : tool.isOperationSecured() ? "secured-op" : "anonymous-op";
        return resolution.getService().getId() + "|" + kind;
    }

    /**
     * {@link #authorizeService} for a single-item request; writes the refusal and returns false.
     * Same answers as {@code tools/call}: 401 when the caller is not authenticated, otherwise the
     * gate's reason as a JSON-RPC error.
     */
    private boolean requireServiceAccess(HttpServerExchange exchange, JsonRpcRequest request, Service service) {
        AccessGate.Decision access = authorizeService(exchange, service);
        if (access.allowed()) {
            return true;
        }
        if (access.outcome() == AccessGate.Outcome.UNAUTHENTICATED) {
            sendUnauthorized(exchange, request, access.message());
        } else {
            sendJsonRpc(exchange, StatusCodes.OK, JsonRpcResponse.error(request.getId(), -32000, access.message()));
        }
        return false;
    }

    /** Signature, expiry and the configured JWT processors — not just "a token is present". */
    private boolean isVerified(String accessToken) {
        return accessToken != null && !accessToken.isBlank() && httpUtils != null && httpUtils.isTokenValid(accessToken);
    }

    private boolean isStreamingRequest(McpTool tool, HttpServerExchange exchange) {
        return tool.isStreaming()
                && exchange.getRequestHeaders().contains(ACCEPT_HEADER)
                && exchange.getRequestHeaders().get(ACCEPT_HEADER).contains(TEXT_EVENT_STREAM);
    }

    private static String extractForwardedAuth(HttpServerExchange exchange) {
        return exchange.getRequestHeaders().contains(Headers.AUTHORIZATION)
                ? exchange.getRequestHeaders().get(Headers.AUTHORIZATION).getFirst()
                : null;
    }

    private void handleSyncToolCallWithFailover(HttpServerExchange exchange, JsonRpcRequest request,
                                                List<String> backendUrls, McpTool tool, Object arguments, Span parentSpan, String protocolVersion) {
        int timeout = tool.getTimeout() > 0 ? tool.getTimeout() : configuration.getMcp().getToolCallTimeout();
        String forwardedAuth = extractForwardedAuth(exchange);
        String requestBody;
        try {
            requestBody = arguments != null ? objectMapper.writeValueAsString(arguments) : "{}";
        } catch (JsonProcessingException e) {
            if (mcpTracer != null) {
                mcpTracer.recordError(parentSpan, e);
                mcpTracer.setOutcome(parentSpan, Constants.CAPI_OUTCOME_ERROR);
            }
            sendJsonRpc(exchange, StatusCodes.OK,
                    JsonRpcResponse.error(request.getId(), Constants.JSONRPC_INTERNAL_ERROR, "Failed to serialize arguments"));
            return;
        }

        Exception lastException = null;
        int attempt = 0;
        for (String backendUrl : backendUrls) {
            attempt++;
            Span attemptSpan = (mcpTracer != null)
                    ? mcpTracer.startUpstreamSpan(parentSpan, backendUrl, tool.getName(), attempt)
                    : null;
            Scope attemptScope = (attemptSpan != null) ? attemptSpan.makeCurrent() : null;
            try {
                HttpRequest.Builder builder = HttpRequest.newBuilder()
                        .uri(new URI(backendUrl))
                        .header("Content-Type", APPLICATION_JSON)
                        .timeout(Duration.ofMillis(timeout))
                        .POST(HttpRequest.BodyPublishers.ofString(requestBody));
                if (forwardedAuth != null) builder.header("Authorization", forwardedAuth);
                if (mcpTracer != null) mcpTracer.injectContext(attemptSpan, builder);
                HttpRequest backendRequest = builder.build();

                HttpResponse<String> backendResponse = httpClient.send(backendRequest, HttpResponse.BodyHandlers.ofString());
                loadBalancer.reportSuccess(backendUrl);

                if (mcpTracer != null) mcpTracer.setHttpStatus(attemptSpan, backendResponse.statusCode());

                if (backendResponse.statusCode() >= 200 && backendResponse.statusCode() < 300) {
                    Object content = buildToolResult(tool, backendResponse.body(), protocolVersion);
                    if (mcpTracer != null) mcpTracer.setOutcome(parentSpan, Constants.CAPI_OUTCOME_SUCCESS);
                    sendJsonRpc(exchange, StatusCodes.OK, JsonRpcResponse.success(request.getId(), content));
                } else {
                    if (mcpTracer != null) mcpTracer.setOutcome(parentSpan, Constants.CAPI_OUTCOME_BACKEND_FAILED);
                    sendJsonRpc(exchange, StatusCodes.OK,
                            JsonRpcResponse.error(request.getId(), Constants.JSONRPC_INTERNAL_ERROR,
                                    "Backend returned status " + backendResponse.statusCode(),
                                    Map.of("status", backendResponse.statusCode(), "body", backendResponse.body())));
                }
                return;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                if (mcpTracer != null) {
                    mcpTracer.recordError(attemptSpan, e);
                    mcpTracer.setOutcome(parentSpan, Constants.CAPI_OUTCOME_INTERRUPTED);
                }
                sendJsonRpc(exchange, StatusCodes.OK,
                        JsonRpcResponse.error(request.getId(), Constants.JSONRPC_INTERNAL_ERROR, "Tool call interrupted"));
                return;
            } catch (java.io.IOException e) {
                log.warn("Backend {} failed for tool {}: {}", backendUrl, tool.getName(), e.getMessage());
                loadBalancer.reportFailure(backendUrl);
                if (mcpTracer != null) mcpTracer.recordError(attemptSpan, e);
                lastException = e;
            } catch (Exception e) {
                log.error("Unexpected error calling backend {} for tool {}", backendUrl, tool.getName(), e);
                loadBalancer.reportFailure(backendUrl);
                if (mcpTracer != null) mcpTracer.recordError(attemptSpan, e);
                lastException = e;
            } finally {
                if (attemptScope != null) attemptScope.close();
                if (attemptSpan != null) attemptSpan.end();
            }
        }

        log.error("All backends failed for tool {}", tool.getName(), lastException);
        if (mcpTracer != null) mcpTracer.setOutcome(parentSpan, Constants.CAPI_OUTCOME_BACKEND_FAILED);
        sendJsonRpc(exchange, StatusCodes.OK,
                JsonRpcResponse.error(request.getId(), Constants.JSONRPC_INTERNAL_ERROR,
                        "All backends failed for tool: " + tool.getName()));
    }

    @SuppressWarnings("unchecked")
    private void handleOpenApiToolCall(HttpServerExchange exchange, JsonRpcRequest request,
                                       List<String> backendUrls, McpTool tool, Object arguments, Span parentSpan, String protocolVersion) {
        int timeout = tool.getTimeout() > 0 ? tool.getTimeout() : configuration.getMcp().getToolCallTimeout();

        Map<String, Object> argMap = arguments instanceof Map ? new LinkedHashMap<>((Map<String, Object>) arguments) : new LinkedHashMap<>();
        String forwardedAuth = extractForwardedAuth(exchange);

        Exception lastException = null;
        int attempt = 0;
        for (String backendUrl : backendUrls) {
            attempt++;
            Span attemptSpan = (mcpTracer != null)
                    ? mcpTracer.startUpstreamSpan(parentSpan, backendUrl, tool.getName(), attempt)
                    : null;
            Scope attemptScope = (attemptSpan != null) ? attemptSpan.makeCurrent() : null;
            try {
                OpenApiCallBuilder.Built built = openApiCallBuilder.build(
                        backendUrl, tool.getHttpMethod(), tool.getHttpPathTemplate(), argMap);

                HttpRequest.Builder builder = HttpRequest.newBuilder()
                        .uri(built.getUri())
                        .timeout(Duration.ofMillis(timeout))
                        .header("Accept", APPLICATION_JSON);

                if (built.hasBody()) {
                    builder.header("Content-Type", APPLICATION_JSON);
                    builder.method(built.getMethod(), HttpRequest.BodyPublishers.ofString(built.getBody()));
                } else {
                    builder.method(built.getMethod(), HttpRequest.BodyPublishers.noBody());
                }
                if (forwardedAuth != null) {
                    builder.header("Authorization", forwardedAuth);
                }
                if (mcpTracer != null) mcpTracer.injectContext(attemptSpan, builder);

                HttpResponse<String> backendResponse = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
                loadBalancer.reportSuccess(backendUrl);
                if (mcpTracer != null) mcpTracer.setHttpStatus(attemptSpan, backendResponse.statusCode());

                if (backendResponse.statusCode() >= 200 && backendResponse.statusCode() < 300) {
                    Object content = buildToolResult(tool, backendResponse.body(), protocolVersion);
                    if (mcpTracer != null) mcpTracer.setOutcome(parentSpan, Constants.CAPI_OUTCOME_SUCCESS);
                    sendJsonRpc(exchange, StatusCodes.OK, JsonRpcResponse.success(request.getId(), content));
                } else {
                    if (mcpTracer != null) mcpTracer.setOutcome(parentSpan, Constants.CAPI_OUTCOME_BACKEND_FAILED);
                    sendJsonRpc(exchange, StatusCodes.OK,
                            JsonRpcResponse.error(request.getId(), Constants.JSONRPC_INTERNAL_ERROR,
                                    "Backend returned status " + backendResponse.statusCode(),
                                    Map.of("status", backendResponse.statusCode(), "body", backendResponse.body())));
                }
                return;
            } catch (OpenApiCallBuilder.OpenApiCallException e) {
                // Bad caller input — fail fast, no failover.
                if (mcpTracer != null) {
                    mcpTracer.recordError(attemptSpan, e);
                    mcpTracer.setOutcome(parentSpan, Constants.CAPI_OUTCOME_INVALID_REQUEST);
                }
                sendJsonRpc(exchange, StatusCodes.OK,
                        JsonRpcResponse.error(request.getId(), Constants.JSONRPC_INVALID_PARAMS, e.getMessage()));
                return;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                if (mcpTracer != null) {
                    mcpTracer.recordError(attemptSpan, e);
                    mcpTracer.setOutcome(parentSpan, Constants.CAPI_OUTCOME_INTERRUPTED);
                }
                sendJsonRpc(exchange, StatusCodes.OK,
                        JsonRpcResponse.error(request.getId(), Constants.JSONRPC_INTERNAL_ERROR, "Tool call interrupted"));
                return;
            } catch (java.io.IOException e) {
                log.warn("Backend {} failed for promoted tool {}: {}", backendUrl, tool.getName(), e.getMessage());
                loadBalancer.reportFailure(backendUrl);
                if (mcpTracer != null) mcpTracer.recordError(attemptSpan, e);
                lastException = e;
            } catch (Exception e) {
                log.error("Unexpected error calling backend {} for promoted tool {}", backendUrl, tool.getName(), e);
                loadBalancer.reportFailure(backendUrl);
                if (mcpTracer != null) mcpTracer.recordError(attemptSpan, e);
                lastException = e;
            } finally {
                if (attemptScope != null) attemptScope.close();
                if (attemptSpan != null) attemptSpan.end();
            }
        }

        log.error("All backends failed for promoted tool {}", tool.getName(), lastException);
        if (mcpTracer != null) mcpTracer.setOutcome(parentSpan, Constants.CAPI_OUTCOME_BACKEND_FAILED);
        sendJsonRpc(exchange, StatusCodes.OK,
                JsonRpcResponse.error(request.getId(), Constants.JSONRPC_INTERNAL_ERROR,
                        "All backends failed for tool: " + tool.getName()));
    }

    private void handleStreamingToolCall(HttpServerExchange exchange, JsonRpcRequest request,
                                         String backendUrl, McpTool tool, Object arguments, Span parentSpan, String protocolVersion) {
        int timeout = tool.getTimeout() > 0 ? tool.getTimeout() : configuration.getMcp().getToolCallTimeout();
        Span attemptSpan = (mcpTracer != null)
                ? mcpTracer.startUpstreamSpan(parentSpan, backendUrl, tool.getName(), 1)
                : null;
        Scope attemptScope = (attemptSpan != null) ? attemptSpan.makeCurrent() : null;
        try {
            String requestBody = arguments != null ? objectMapper.writeValueAsString(arguments) : "{}";
            String forwardedAuth = extractForwardedAuth(exchange);
            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(new URI(backendUrl))
                    .header("Content-Type", APPLICATION_JSON)
                    .header(ACCEPT_HEADER, TEXT_EVENT_STREAM)
                    .timeout(Duration.ofMillis(timeout))
                    .POST(HttpRequest.BodyPublishers.ofString(requestBody));
            if (forwardedAuth != null) builder.header("Authorization", forwardedAuth);
            if (mcpTracer != null) mcpTracer.injectContext(attemptSpan, builder);
            HttpRequest backendRequest = builder.build();

            exchange.getResponseHeaders().put(Headers.CONTENT_TYPE, TEXT_EVENT_STREAM);
            exchange.getResponseHeaders().put(new HttpString("Cache-Control"), "no-cache");

            // One SSE stream holds one worker thread for as long as it runs: the exchange is in
            // blocking mode, so each send() blocks until flushed. Without a cap, enough concurrent
            // streams exhaust the worker pool and every other request on this listener queues —
            // including /health, so the pod is killed while reporting healthy.
            if (!sseStreamSlots.tryAcquire()) {
                log.warn("SSE stream slots exhausted ({}); refusing a streaming tool call", MAX_CONCURRENT_SSE_STREAMS);
                sendJsonRpc(exchange, StatusCodes.OK, JsonRpcResponse.error(
                        request.getId(), Constants.JSONRPC_INTERNAL_ERROR, "Too many concurrent streams, try again later"));
                return;
            }
            try {
                HttpResponse<java.util.stream.Stream<String>> backendResponse =
                        httpClient.send(backendRequest, HttpResponse.BodyHandlers.ofLines());

                if (mcpTracer != null) mcpTracer.setHttpStatus(attemptSpan, backendResponse.statusCode());

                // The HttpRequest timeout bounds the response HEADERS only; ofLines() keeps
                // streaming afterwards, so a backend that trickles forever would hold this thread
                // forever. This deadline is what actually bounds the stream.
                long deadline = System.currentTimeMillis() + timeout;
                try (java.util.stream.Stream<String> body = backendResponse.body()) {
                    java.util.Iterator<String> lines = body.iterator();
                    while (lines.hasNext()) {
                        if (System.currentTimeMillis() > deadline) {
                            log.warn("SSE stream for tool {} exceeded {}ms; closing", tool.getName(), timeout);
                            break;
                        }
                        exchange.getResponseSender().send("data: " + lines.next() + "\n\n");
                    }
                }
                exchange.endExchange();
            } finally {
                sseStreamSlots.release();
            }
            loadBalancer.reportSuccess(backendUrl);
            if (mcpTracer != null) mcpTracer.setOutcome(parentSpan, Constants.CAPI_OUTCOME_SUCCESS);

        } catch (java.net.http.HttpTimeoutException e) {
            loadBalancer.reportFailure(backendUrl);
            if (mcpTracer != null) {
                mcpTracer.recordError(attemptSpan, e);
                mcpTracer.setOutcome(parentSpan, Constants.CAPI_OUTCOME_TIMEOUT);
            }
            sendJsonRpc(exchange, StatusCodes.OK,
                    JsonRpcResponse.error(request.getId(), Constants.JSONRPC_INTERNAL_ERROR, "Streaming tool call timed out"));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (mcpTracer != null) {
                mcpTracer.recordError(attemptSpan, e);
                mcpTracer.setOutcome(parentSpan, Constants.CAPI_OUTCOME_INTERRUPTED);
            }
            sendJsonRpc(exchange, StatusCodes.OK,
                    JsonRpcResponse.error(request.getId(), Constants.JSONRPC_INTERNAL_ERROR, "Streaming tool call interrupted"));
        } catch (Exception e) {
            loadBalancer.reportFailure(backendUrl);
            log.error("Error streaming from backend for tool {}", tool.getName(), e);
            if (mcpTracer != null) {
                mcpTracer.recordError(attemptSpan, e);
                mcpTracer.setOutcome(parentSpan, Constants.CAPI_OUTCOME_BACKEND_FAILED);
            }
            sendJsonRpc(exchange, StatusCodes.OK,
                    JsonRpcResponse.error(request.getId(), Constants.JSONRPC_INTERNAL_ERROR, "Backend streaming failed"));
        } finally {
            if (attemptScope != null) attemptScope.close();
            if (attemptSpan != null) attemptSpan.end();
        }
    }

    private void handlePing(HttpServerExchange exchange, JsonRpcRequest request, String protocolVersion) {
        sendJsonRpc(exchange, StatusCodes.OK,
                JsonRpcResponse.success(request.getId(), decorateResult(new LinkedHashMap<>(), protocolVersion)));
    }

    // -----------------------------------------------------------------------
    // Resources / Prompts (passthrough to mcp-type=server backends only)
    // -----------------------------------------------------------------------

    private void handleResourcesList(HttpServerExchange exchange, JsonRpcRequest request, String protocolVersion) {
        Span span = (mcpTracer != null)
                ? mcpTracer.startServerSpan(exchange, Constants.GEN_AI_OPERATION_LIST_RESOURCES)
                : null;
        Scope scope = (span != null) ? span.makeCurrent() : null;
        try {
            if (mcpTracer != null) mcpTracer.setToolCallId(span, request.getId());
            McpSession session = authorizeRequest(exchange, request, protocolVersion);
            if (session == null) {
                if (mcpTracer != null) mcpTracer.setOutcome(span, Constants.CAPI_OUTCOME_INVALID_REQUEST);
                return;
            }
            if (resourceRegistry == null) {
                sendJsonRpc(exchange, StatusCodes.OK,
                        JsonRpcResponse.success(request.getId(),
                                decorateCacheable(new LinkedHashMap<>(Map.of("resources", List.of())), protocolVersion)));
                if (mcpTracer != null) mcpTracer.setOutcome(span, Constants.CAPI_OUTCOME_SUCCESS);
                return;
            }
            List<Map<String, Object>> resources = resourceRegistry.getAllResources(svc -> authorizeService(exchange, svc).allowed());
            if (span != null) span.setAttribute("mcp.resources.count", resources.size());
            if (mcpTracer != null) mcpTracer.setOutcome(span, Constants.CAPI_OUTCOME_SUCCESS);
            sendJsonRpc(exchange, StatusCodes.OK,
                    JsonRpcResponse.success(request.getId(),
                            decorateCacheable(new LinkedHashMap<>(Map.of("resources", resources)), protocolVersion)));
        } catch (RuntimeException t) {
            if (mcpTracer != null) {
                mcpTracer.recordError(span, t);
                mcpTracer.setOutcome(span, Constants.CAPI_OUTCOME_ERROR);
            }
            throw t;
        } finally {
            if (scope != null) scope.close();
            if (span != null) span.end();
        }
    }

    @SuppressWarnings("unchecked")
    private void handleResourcesRead(HttpServerExchange exchange, JsonRpcRequest request, String protocolVersion) {
        Span span = (mcpTracer != null)
                ? mcpTracer.startServerSpan(exchange, Constants.GEN_AI_OPERATION_READ_RESOURCE)
                : null;
        Scope scope = (span != null) ? span.makeCurrent() : null;
        try {
            if (mcpTracer != null) mcpTracer.setToolCallId(span, request.getId());
            McpSession session = authorizeRequest(exchange, request, protocolVersion);
            if (session == null) {
                if (mcpTracer != null) mcpTracer.setOutcome(span, Constants.CAPI_OUTCOME_INVALID_REQUEST);
                return;
            }
            if (resourceRegistry == null) {
                if (mcpTracer != null) mcpTracer.setOutcome(span, Constants.CAPI_OUTCOME_RESOURCE_NOT_FOUND);
                sendJsonRpc(exchange, StatusCodes.OK,
                        JsonRpcResponse.error(request.getId(), Constants.JSONRPC_INVALID_PARAMS, "Resources not enabled"));
                return;
            }
            Map<String, Object> params;
            try {
                params = (Map<String, Object>) request.getParams();
            } catch (ClassCastException e) {
                params = null;
            }
            String uri = params != null ? (String) params.get("uri") : null;
            if (uri == null || uri.isEmpty()) {
                if (mcpTracer != null) mcpTracer.setOutcome(span, Constants.CAPI_OUTCOME_INVALID_REQUEST);
                sendJsonRpc(exchange, StatusCodes.OK,
                        JsonRpcResponse.error(request.getId(), Constants.JSONRPC_INVALID_PARAMS, "Missing 'uri' param"));
                return;
            }
            if (span != null) span.setAttribute("mcp.resource.uri", uri);

            McpResourceRegistry.Resolved resolved = resourceRegistry.resolveResourceByUri(uri);
            if (resolved == null) {
                if (mcpTracer != null) mcpTracer.setOutcome(span, Constants.CAPI_OUTCOME_RESOURCE_NOT_FOUND);
                sendJsonRpc(exchange, StatusCodes.OK,
                        JsonRpcResponse.error(request.getId(), Constants.JSONRPC_INVALID_PARAMS, "Resource not found: " + uri));
                return;
            }
            if (!requireServiceAccess(exchange, request, resolved.getService())) {
                return;
            }
            int timeout = configuration.getMcp().getToolCallTimeout();
            try {
                Object result = resourceRegistry.readResource(resolved, timeout);
                if (mcpTracer != null) mcpTracer.setOutcome(span, Constants.CAPI_OUTCOME_SUCCESS);
                sendJsonRpc(exchange, StatusCodes.OK,
                        JsonRpcResponse.success(request.getId(), decorateCacheable(result, protocolVersion)));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                if (mcpTracer != null) {
                    mcpTracer.recordError(span, e);
                    mcpTracer.setOutcome(span, Constants.CAPI_OUTCOME_INTERRUPTED);
                }
                sendJsonRpc(exchange, StatusCodes.OK,
                        JsonRpcResponse.error(request.getId(), Constants.JSONRPC_INTERNAL_ERROR, "resources/read interrupted"));
            } catch (Exception e) {
                log.warn("resources/read failed for {}: {}", uri, e.getMessage());
                if (mcpTracer != null) {
                    mcpTracer.recordError(span, e);
                    mcpTracer.setOutcome(span, Constants.CAPI_OUTCOME_BACKEND_FAILED);
                }
                sendJsonRpc(exchange, StatusCodes.OK,
                        JsonRpcResponse.error(request.getId(), Constants.JSONRPC_INTERNAL_ERROR, "resources/read failed"));
            }
        } catch (RuntimeException t) {
            if (mcpTracer != null) {
                mcpTracer.recordError(span, t);
                mcpTracer.setOutcome(span, Constants.CAPI_OUTCOME_ERROR);
            }
            throw t;
        } finally {
            if (scope != null) scope.close();
            if (span != null) span.end();
        }
    }

    private void handlePromptsList(HttpServerExchange exchange, JsonRpcRequest request, String protocolVersion) {
        Span span = (mcpTracer != null)
                ? mcpTracer.startServerSpan(exchange, Constants.GEN_AI_OPERATION_LIST_PROMPTS)
                : null;
        Scope scope = (span != null) ? span.makeCurrent() : null;
        try {
            if (mcpTracer != null) mcpTracer.setToolCallId(span, request.getId());
            McpSession session = authorizeRequest(exchange, request, protocolVersion);
            if (session == null) {
                if (mcpTracer != null) mcpTracer.setOutcome(span, Constants.CAPI_OUTCOME_INVALID_REQUEST);
                return;
            }
            if (promptRegistry == null) {
                sendJsonRpc(exchange, StatusCodes.OK,
                        JsonRpcResponse.success(request.getId(),
                                decorateCacheable(new LinkedHashMap<>(Map.of("prompts", List.of())), protocolVersion)));
                if (mcpTracer != null) mcpTracer.setOutcome(span, Constants.CAPI_OUTCOME_SUCCESS);
                return;
            }
            List<Map<String, Object>> prompts = promptRegistry.getAllPrompts(svc -> authorizeService(exchange, svc).allowed());
            if (span != null) span.setAttribute("mcp.prompts.count", prompts.size());
            if (mcpTracer != null) mcpTracer.setOutcome(span, Constants.CAPI_OUTCOME_SUCCESS);
            sendJsonRpc(exchange, StatusCodes.OK,
                    JsonRpcResponse.success(request.getId(),
                            decorateCacheable(new LinkedHashMap<>(Map.of("prompts", prompts)), protocolVersion)));
        } catch (RuntimeException t) {
            if (mcpTracer != null) {
                mcpTracer.recordError(span, t);
                mcpTracer.setOutcome(span, Constants.CAPI_OUTCOME_ERROR);
            }
            throw t;
        } finally {
            if (scope != null) scope.close();
            if (span != null) span.end();
        }
    }

    @SuppressWarnings("unchecked")
    private void handlePromptsGet(HttpServerExchange exchange, JsonRpcRequest request, String protocolVersion) {
        Span span = (mcpTracer != null)
                ? mcpTracer.startServerSpan(exchange, Constants.GEN_AI_OPERATION_GET_PROMPT)
                : null;
        Scope scope = (span != null) ? span.makeCurrent() : null;
        try {
            if (mcpTracer != null) mcpTracer.setToolCallId(span, request.getId());
            McpSession session = authorizeRequest(exchange, request, protocolVersion);
            if (session == null) {
                if (mcpTracer != null) mcpTracer.setOutcome(span, Constants.CAPI_OUTCOME_INVALID_REQUEST);
                return;
            }
            if (promptRegistry == null) {
                if (mcpTracer != null) mcpTracer.setOutcome(span, Constants.CAPI_OUTCOME_PROMPT_NOT_FOUND);
                sendJsonRpc(exchange, StatusCodes.OK,
                        JsonRpcResponse.error(request.getId(), Constants.JSONRPC_INVALID_PARAMS, "Prompts not enabled"));
                return;
            }
            Map<String, Object> params;
            try {
                params = (Map<String, Object>) request.getParams();
            } catch (ClassCastException e) {
                params = null;
            }
            String name = params != null ? (String) params.get("name") : null;
            Object arguments = params != null ? params.get("arguments") : null;
            if (name == null || name.isEmpty()) {
                if (mcpTracer != null) mcpTracer.setOutcome(span, Constants.CAPI_OUTCOME_INVALID_REQUEST);
                sendJsonRpc(exchange, StatusCodes.OK,
                        JsonRpcResponse.error(request.getId(), Constants.JSONRPC_INVALID_PARAMS, "Missing 'name' param"));
                return;
            }
            if (span != null) span.setAttribute("mcp.prompt.name", name);

            McpPromptRegistry.Resolved resolved = promptRegistry.resolvePromptByName(name);
            if (resolved == null) {
                if (mcpTracer != null) mcpTracer.setOutcome(span, Constants.CAPI_OUTCOME_PROMPT_NOT_FOUND);
                sendJsonRpc(exchange, StatusCodes.OK,
                        JsonRpcResponse.error(request.getId(), Constants.JSONRPC_INVALID_PARAMS, "Prompt not found: " + name));
                return;
            }
            if (!requireServiceAccess(exchange, request, resolved.getService())) {
                return;
            }
            int timeout = configuration.getMcp().getToolCallTimeout();
            try {
                Object result = promptRegistry.getPrompt(resolved, arguments, timeout);
                if (mcpTracer != null) mcpTracer.setOutcome(span, Constants.CAPI_OUTCOME_SUCCESS);
                sendJsonRpc(exchange, StatusCodes.OK,
                        JsonRpcResponse.success(request.getId(), decorateCacheable(result, protocolVersion)));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                if (mcpTracer != null) {
                    mcpTracer.recordError(span, e);
                    mcpTracer.setOutcome(span, Constants.CAPI_OUTCOME_INTERRUPTED);
                }
                sendJsonRpc(exchange, StatusCodes.OK,
                        JsonRpcResponse.error(request.getId(), Constants.JSONRPC_INTERNAL_ERROR, "prompts/get interrupted"));
            } catch (Exception e) {
                log.warn("prompts/get failed for {}: {}", name, e.getMessage());
                if (mcpTracer != null) {
                    mcpTracer.recordError(span, e);
                    mcpTracer.setOutcome(span, Constants.CAPI_OUTCOME_BACKEND_FAILED);
                }
                sendJsonRpc(exchange, StatusCodes.OK,
                        JsonRpcResponse.error(request.getId(), Constants.JSONRPC_INTERNAL_ERROR, "prompts/get failed"));
            }
        } catch (RuntimeException t) {
            if (mcpTracer != null) {
                mcpTracer.recordError(span, t);
                mcpTracer.setOutcome(span, Constants.CAPI_OUTCOME_ERROR);
            }
            throw t;
        } finally {
            if (scope != null) scope.close();
            if (span != null) span.end();
        }
    }

    /**
     * Per-request gate. Which check applies depends on the revision the caller declared.
     *
     * <p><b>2025-03-26</b> — handshake-based: the caller must present a live {@code Mcp-Session-Id}
     * minted by {@code initialize}. The OAuth token was validated once, at {@code initialize}.
     *
     * <p><b>2026-07-28</b> — stateless: there is no session to present, so the bearer token is
     * validated on <em>every</em> request. That is strictly stronger than the handshake model,
     * which never re-checked the token after {@code initialize} for the life of the session.
     *
     * @return a session for the handshake path, a synthetic per-request one for the stateless
     *         path, or {@code null} when a response has already been written
     */
    private McpSession authorizeRequest(HttpServerExchange exchange, JsonRpcRequest request, String protocolVersion) {
        if (!isStateless(protocolVersion)) {
            return validateSession(exchange, request);
        }

        String clientIdentity = "anonymous";
        if (configuration.getOauth2() != null && configuration.getOauth2().isEnabled()) {
            String accessToken;
            try {
                accessToken = httpUtils.processAuthorizationAccessToken(exchange);
            } catch (AuthorizationException e) {
                sendUnauthorized(exchange, request, "Invalid authorization");
                return null;
            }
            if (accessToken == null) {
                sendUnauthorized(exchange, request, "Authorization required");
                return null;
            }
            if (!isVerified(accessToken)) {
                sendUnauthorized(exchange, request, "Invalid authentication");
                return null;
            }
            clientIdentity = clientIdentityOf(accessToken);
        }
        // Not stored: nothing outlives the request on this path. It exists only so the
        // downstream handlers keep one shape regardless of revision.
        return new McpSession(UUID.randomUUID().toString(), clientIdentity,
                configuration.getMcp().getSessionTtl());
    }

    /**
     * 401 with the RFC 9728 pointer, so a spec-compliant client can discover the authorization
     * server instead of guessing. Previously this was a bare JSON-RPC error with no hint.
     */
    private void sendUnauthorized(HttpServerExchange exchange, JsonRpcRequest request, String message) {
        exchange.getResponseHeaders().put(Headers.WWW_AUTHENTICATE,
                "Bearer resource_metadata=\"" + protectedResourceMetadataUrl(exchange) + "\"");
        sendJsonRpc(exchange, StatusCodes.UNAUTHORIZED,
                JsonRpcResponse.error(request.getId(), -32000, message));
    }

    /**
     * A stable, non-reversible handle for the caller behind a token, used to bind a session to the
     * identity it was issued to. Both the mint and the check must derive it identically, which is
     * why it lives in one place.
     */
    private static String clientIdentityOf(String accessToken) {
        if (accessToken == null) {
            return "anonymous";
        }
        return HttpUtils.hashApiKey(accessToken).substring(0, 32);
    }

    private McpSession validateSession(HttpServerExchange exchange, JsonRpcRequest request) {
        String sessionId = null;
        if (exchange.getRequestHeaders().contains(Constants.MCP_SESSION_HEADER)) {
            sessionId = exchange.getRequestHeaders().get(Constants.MCP_SESSION_HEADER).getFirst();
        }
        if (sessionId == null || sessionId.isEmpty()) {
            sendJsonRpc(exchange, StatusCodes.OK,
                    JsonRpcResponse.error(request.getId(), Constants.JSONRPC_INVALID_REQUEST, "Missing " + Constants.MCP_SESSION_HEADER + " header"));
            return null;
        }

        McpSession session = sessionStore.get(sessionId);
        if (session == null || session.isExpired()) {
            if (session != null) {
                sessionStore.remove(sessionId);
            }
            sendJsonRpc(exchange, StatusCodes.OK,
                    JsonRpcResponse.error(request.getId(), Constants.JSONRPC_INVALID_REQUEST, "Session expired or not found"));
            return null;
        }

        // The session id is a bearer credential: anyone who observes one could otherwise use it.
        // Re-check that the caller is still the identity the session was minted for, so a leaked id
        // is not on its own enough. Only enforced when oauth2 is on — with it off every session is
        // "anonymous" and there is nothing to compare.
        if (configuration.getOauth2() != null && configuration.getOauth2().isEnabled()) {
            String callerIdentity;
            try {
                callerIdentity = clientIdentityOf(httpUtils.processAuthorizationAccessToken(exchange));
            } catch (AuthorizationException e) {
                callerIdentity = null;
            }
            if (callerIdentity == null || !callerIdentity.equals(session.getClientIdentity())) {
                log.warn("MCP session {} presented by a different identity than it was issued to", sessionId);
                sendUnauthorized(exchange, request, "Session does not belong to this caller");
                return null;
            }
            // Same token as at initialize, but it may have expired since: a session never outlives
            // the credential it was minted from.
            String presented;
            try {
                presented = httpUtils.processAuthorizationAccessToken(exchange);
            } catch (AuthorizationException e) {
                presented = null;
            }
            if (!isVerified(presented)) {
                sendUnauthorized(exchange, request, "Invalid authentication");
                return null;
            }
        }

        session.touch();
        sessionStore.put(sessionId, session);
        return session;
    }

    // ---------------------------------------------------------------------
    // Protocol version negotiation (2026-07-28)
    //
    // CAPI serves two revisions at once. 2025-03-26 is handshake-based: initialize mints a
    // session and every later call carries Mcp-Session-Id. 2026-07-28 is stateless: there is no
    // handshake, and each request declares its own version and capabilities in _meta.
    //
    // Resolution order is most-specific first: the _meta key, then the transport header, then
    // the legacy default — so a client that says nothing keeps exactly today's behaviour.
    // ---------------------------------------------------------------------

    String resolveProtocolVersion(HttpServerExchange exchange, JsonRpcRequest request) {
        if (request != null && request.getMeta() != null) {
            Object declared = request.getMeta().get(Constants.MCP_META_KEY_PROTOCOL_VERSION);
            if (declared instanceof String v && !v.isBlank()) {
                return v.trim();
            }
        }
        if (exchange != null && exchange.getRequestHeaders().contains(Constants.MCP_PROTOCOL_VERSION_HEADER)) {
            String header = exchange.getRequestHeaders().get(Constants.MCP_PROTOCOL_VERSION_HEADER).getFirst();
            if (header != null && !header.isBlank()) {
                return header.trim();
            }
        }
        return Constants.MCP_PROTOCOL_VERSION;
    }

    static boolean isSupportedProtocolVersion(String version) {
        // List.of(...).contains(null) throws rather than returning false, so guard first.
        return version != null && Constants.MCP_PROTOCOL_VERSIONS_SUPPORTED.contains(version);
    }

    /** True when the revision has no handshake and no session — nothing to validate per call. */
    static boolean isStateless(String version) {
        return Constants.MCP_PROTOCOL_VERSION_CURRENT.equals(version);
    }

    /**
     * Adds the fields every 2026-07-28 result must carry. A no-op on 2025-03-26, so legacy
     * clients see byte-identical responses to before.
     */
    @SuppressWarnings("unchecked")
    private Object decorateResult(Object result, String version) {
        if (!isStateless(version)) {
            return result;
        }
        // Upstream MCP-server and resource/prompt passthroughs hand back whatever the backend
        // produced. Decorate only a mutable JSON object; anything else is passed through
        // untouched rather than reshaped behind the backend's back.
        if (!(result instanceof Map)) {
            return result;
        }
        Map<String, Object> decorated = new LinkedHashMap<>((Map<String, Object>) result);
        decorated.put(Constants.MCP_RESULT_TYPE, Constants.MCP_RESULT_TYPE_COMPLETE);
        decorated.put("_meta", Map.of(Constants.MCP_META_KEY_SERVER_INFO,
                Map.of("name", Constants.MCP_SERVER_NAME, "version", configuration.getVersion())));
        return decorated;
    }

    /**
     * Marks a list/read result cacheable. {@code cacheScope} is always {@code private}: these
     * listings are OPA-filtered per caller, so allowing a shared intermediary to cache them
     * would leak one caller's visible inventory to another.
     */
    @SuppressWarnings("unchecked")
    private Object decorateCacheable(Object result, String version) {
        if (!isStateless(version) || !(result instanceof Map)) {
            return result;
        }
        Map<String, Object> cacheable = new LinkedHashMap<>((Map<String, Object>) result);
        cacheable.put(Constants.MCP_CACHE_TTL_MS, cacheTtlMs());
        cacheable.put(Constants.MCP_CACHE_SCOPE, Constants.MCP_CACHE_SCOPE_PRIVATE);
        return decorateResult(cacheable, version);
    }

    /**
     * Freshness hint for list results. The registries re-derive from {@code serviceCache} on
     * every call, so this is bounded by how often discovery can change the answer.
     */
    private long cacheTtlMs() {
        long interval = configuration.getConsulCatalogDiscoverInterval();
        return interval > 0 ? interval : 30_000L;
    }

    /**
     * RFC 9728 protected-resource metadata. An MCP client that gets a 401 reads the
     * {@code resource_metadata} pointer in {@code WWW-Authenticate}, fetches this document, and
     * learns which authorization server to obtain a token from. Without it a client can only
     * guess, which is why CAPI's 401 was previously a dead end.
     */
    private void handleProtectedResourceMetadata(HttpServerExchange exchange) {
        exchange.getResponseHeaders().put(Headers.CONTENT_TYPE, APPLICATION_JSON);
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("resource", mcpResourceIdentifier(exchange));
        doc.put("authorization_servers", authorizationServers());
        doc.put("bearer_methods_supported", List.of("header"));
        try {
            exchange.setStatusCode(StatusCodes.OK);
            exchange.getResponseSender().send(objectMapper.writeValueAsString(doc));
        } catch (JsonProcessingException e) {
            log.error("Could not serialise protected-resource metadata", e);
            exchange.setStatusCode(StatusCodes.INTERNAL_SERVER_ERROR);
            exchange.getResponseSender().send("{}");
        }
    }

    /**
     * Issuers to advertise. Explicit config wins; otherwise derive from the configured JWKS URLs
     * by trimming the conventional suffixes. The derivation handles the common OIDC layouts
     * (Keycloak's {@code /protocol/openid-connect/certs}, plain {@code /.well-known/...}); set
     * {@code capi.mcp.authorizationServers} when a provider does something else.
     */
    private List<String> authorizationServers() {
        CAPIConfiguration.Mcp mcp = configuration.getMcp();
        if (mcp != null && mcp.getAuthorizationServers() != null && !mcp.getAuthorizationServers().isEmpty()) {
            return mcp.getAuthorizationServers();
        }
        if (configuration.getOauth2() == null || configuration.getOauth2().getKeys() == null) {
            return List.of();
        }
        List<String> issuers = new ArrayList<>();
        for (String jwksUrl : configuration.getOauth2().getKeys()) {
            String issuer = deriveIssuer(jwksUrl);
            if (issuer != null && !issuers.contains(issuer)) {
                issuers.add(issuer);
            }
        }
        return issuers;
    }

    static String deriveIssuer(String jwksUrl) {
        if (jwksUrl == null || jwksUrl.isBlank()) {
            return null;
        }
        String url = jwksUrl.trim();
        for (String suffix : List.of("/protocol/openid-connect/certs",
                                     "/.well-known/openid-configuration/jwks",
                                     "/.well-known/jwks.json",
                                     "/.well-known/jwks",
                                     "/oauth2/v1/keys",
                                     "/discovery/v2.0/keys",
                                     "/v1/keys",
                                     "/keys",
                                     "/jwks.json",
                                     "/jwks")) {
            if (url.endsWith(suffix)) {
                return url.substring(0, url.length() - suffix.length());
            }
        }
        return url;
    }

    /** Canonical identifier of this MCP resource, as the client sees it. */
    private String mcpResourceIdentifier(HttpServerExchange exchange) {
        return externalBaseUrl(exchange) + "/mcp";
    }

    private String protectedResourceMetadataUrl(HttpServerExchange exchange) {
        return externalBaseUrl(exchange) + Constants.MCP_PROTECTED_RESOURCE_PATH;
    }

    /**
     * Base URL as the caller reached us. Uses the request Host header so the advertised URLs are
     * reachable from wherever the client sits, rather than from CAPI's own point of view.
     */
    private String externalBaseUrl(HttpServerExchange exchange) {
        String scheme = sslContext != null ? "https" : "http";
        String host = exchange.getRequestHeaders().contains(Headers.HOST)
                ? exchange.getRequestHeaders().get(Headers.HOST).getFirst()
                : exchange.getHostAndPort();
        return scheme + "://" + host;
    }

    /**
     * Result of a successful tool call.
     *
     * <p>{@code content} (the human/LLM-readable text block) is always present — that is what
     * every revision expects and what existing clients read. When the tool declares an
     * {@code outputSchema} and the backend actually returned JSON, the parsed value is attached
     * as {@code structuredContent} as well, so a client can consume the result programmatically
     * instead of re-parsing the text block.
     *
     * <p>A non-JSON body is not an error: the tool simply gets no structured half.
     */
    private Object buildToolResult(McpTool tool, String body, String protocolVersion) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("content", List.of(Map.of("type", "text", "text", body)));
        if (tool != null && tool.getOutputSchema() != null && !tool.getOutputSchema().isBlank()
                && body != null && !body.isBlank()) {
            try {
                result.put("structuredContent", objectMapper.readValue(body, Object.class));
            } catch (JsonProcessingException e) {
                log.debug("Tool '{}' declares an outputSchema but the backend body is not JSON; " +
                        "returning text content only", tool.getName());
            }
        }
        return decorateResult(result, protocolVersion);
    }

    /**
     * Verifies {@code Mcp-Method} / {@code Mcp-Name} against the JSON-RPC body when the client
     * sends them. A mismatch means an intermediary routed on the header but the body says
     * something else — which is exactly the confusion the headers exist to prevent, so it is
     * refused rather than silently resolved in favour of one or the other.
     *
     * @return the error message, or {@code null} when consistent or absent
     */
    private String checkStandardHeaders(HttpServerExchange exchange, JsonRpcRequest request) {
        if (exchange.getRequestHeaders().contains(Constants.MCP_METHOD_HEADER)) {
            String declared = exchange.getRequestHeaders().get(Constants.MCP_METHOD_HEADER).getFirst();
            if (declared != null && !declared.equals(request.getMethod())) {
                return Constants.MCP_METHOD_HEADER + " is '" + declared
                        + "' but the request method is '" + request.getMethod() + "'";
            }
        }
        if (exchange.getRequestHeaders().contains(Constants.MCP_NAME_HEADER)
                && "tools/call".equals(request.getMethod())) {
            String declared = exchange.getRequestHeaders().get(Constants.MCP_NAME_HEADER).getFirst();
            String actual = toolNameOf(request);
            if (declared != null && actual != null && !declared.equals(actual)) {
                return Constants.MCP_NAME_HEADER + " is '" + declared + "' but the tool named in the body is '" + actual + "'";
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private String toolNameOf(JsonRpcRequest request) {
        if (request.getParams() instanceof Map<?, ?> params) {
            Object name = ((Map<String, Object>) params).get("name");
            return name instanceof String n ? n : null;
        }
        return null;
    }

    private String readBody(HttpServerExchange exchange) throws java.io.IOException {
        InputStream is = exchange.getInputStream();
        return new String(is.readAllBytes(), StandardCharsets.UTF_8);
    }

    private void sendJsonRpc(HttpServerExchange exchange, int statusCode, JsonRpcResponse response) {
        try {
            exchange.setStatusCode(statusCode);
            exchange.getResponseSender().send(objectMapper.writeValueAsString(response));
        } catch (JsonProcessingException e) {
            throw new RuntimeException(e);
        }
    }

    public McpToolRegistry getToolRegistry() {
        return toolRegistry;
    }

    public McpSessionStore getSessionStore() {
        return sessionStore;
    }
}
