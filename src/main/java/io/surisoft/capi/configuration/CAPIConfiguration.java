package io.surisoft.capi.configuration;

import io.surisoft.capi.undertow.CAPILoadBalancerProxyClient;
import java.util.List;

public class CAPIConfiguration {

    private String version;
    private String instanceName;
    private boolean strictToInstanceName;
    private String runningMode;
    private TrustStore trustStore;
    private int consulCatalogDiscoverInterval;
    private List<HostConfig> consulHosts;
    private Oauth2 oauth2;
    private Traces traces;
    private int adminPort;
    private boolean corsEnabled;
    private List<String> allowedHeaders;
    private List<String> allowedOrigins;
    private Ssl ssl;
    private Rest rest;
    private Websocket websocket;
    private String publicEndpoint;
    private String reverseProxyHost;
    private ConsulStore consulStore;
    private Opa opa;
    private LoggingTraces loggingTraces;
    private AccessLogs accessLogs;
    private Throttle throttle;
    private Mcp mcp;
    private Grpc grpc;
    private WebDav webdav;
    private ApiKeyStore apiKeyStore;
    private Observability observability = new Observability();
    private Admin admin = new Admin();
    private MatchOpenApiSpec matchOpenApiSpec = new MatchOpenApiSpec();
    private OpenApi openApi = new OpenApi();
    /**
     * Emergency path blocklist: requests whose path contains one of these segment sequences get 404 on
     * the REST, WebSocket and WebDAV listeners. Optional, empty by default, read once at startup.
     * See {@link io.surisoft.capi.utils.PathBlocklist}.
     */
    private List<String> blockedPaths;

    public String getVersion() {
        return version;
    }
    public void setVersion(String version) {
        this.version = version;
    }

    public String getInstanceName() {
        return instanceName;
    }
    public void setInstanceName(String instanceName) {
        this.instanceName = instanceName;
    }

    public boolean isStrictToInstanceName() {
        return strictToInstanceName;
    }
    public void setStrictToInstanceName(boolean strictToInstanceName) {
        this.strictToInstanceName = strictToInstanceName;
    }

    public String getRunningMode() {
        return runningMode;
    }
    public void setRunningMode(String runningMode) {
        this.runningMode = runningMode;
    }

    public int getConsulCatalogDiscoverInterval() {
        return consulCatalogDiscoverInterval;
    }
    public void setConsulCatalogDiscoverInterval(int consulCatalogDiscoverInterval) {
        this.consulCatalogDiscoverInterval = consulCatalogDiscoverInterval;
    }

    public String getReverseProxyHost() {
        return reverseProxyHost;
    }
    public void setReverseProxyHost(String reverseProxyHost) {
        this.reverseProxyHost = reverseProxyHost;
    }


    public static class Traces {
        private boolean enabled;
        private String serviceName;
        private String endpoint;
        private String extraMetadataPrefix;
        /** Deployment environment (dev/acc/prod). Emitted as the deployment.environment resource attribute. */
        private String appEnvironment;
        /**
         * Record the token's {@code sub} on the span ({@code capi.token.requester.subject}), only for a
         * request whose token an authorization gate verified. Off by default: it identifies a person.
         */
        private boolean traceSubject;

        public boolean isTraceSubject() {
            return traceSubject;
        }
        public void setTraceSubject(boolean traceSubject) {
            this.traceSubject = traceSubject;
        }

        public boolean isEnabled() {
            return enabled;
        }
        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }
        public String getEndpoint() {
            return endpoint;
        }
        public void setEndpoint(String endpoint) {
            this.endpoint = endpoint;
        }
        public String getExtraMetadataPrefix() {
            return extraMetadataPrefix;
        }
        public void setExtraMetadataPrefix(String extraMetadataPrefix) {
            this.extraMetadataPrefix = extraMetadataPrefix;
        }
        public String getServiceName() {
            return serviceName;
        }
        public void setServiceName(String serviceName) {
            this.serviceName = serviceName;
        }
        public String getAppEnvironment() {
            return appEnvironment;
        }
        public void setAppEnvironment(String appEnvironment) {
            this.appEnvironment = appEnvironment;
        }
    }

    public static class Oauth2 {
        private boolean enabled;
        /**
         * Accept {@code ?access_token=} as a token source. On by default — the clients relying on it
         * cannot be enumerated from configuration, only from traffic, so switch it off once
         * {@code capi_query_token_requests_total} shows nobody is using it.
         *
         * <p>Regardless of this setting, the parameter is stripped before the request is forwarded,
         * so it never reaches a backend's access log.
         */
        private boolean allowQueryParameterToken = true;
        private String cookieName;
        private List<String> keys;
        /** How often the JWKS keys are re-fetched, in ms; 0 fetches them once at startup only. */
        private long keysRefreshInterval = io.surisoft.capi.oidc.Oauth2Provider.DEFAULT_REFRESH_INTERVAL_MS;
        /** Accepted {@code iss} values; empty accepts any issuer whose key is in {@code keys}. */
        private List<String> issuers;
        /** Accepted {@code aud} values (a token needs one of them); empty accepts any audience. */
        private List<String> audiences;

        public long getKeysRefreshInterval() {
            return keysRefreshInterval;
        }

        public void setKeysRefreshInterval(long keysRefreshInterval) {
            this.keysRefreshInterval = keysRefreshInterval;
        }

        public List<String> getIssuers() {
            return issuers;
        }

        public void setIssuers(List<String> issuers) {
            this.issuers = issuers;
        }

        public List<String> getAudiences() {
            return audiences;
        }

        public void setAudiences(List<String> audiences) {
            this.audiences = audiences;
        }

        public boolean isEnabled() {
            return enabled;
        }

        public boolean isAllowQueryParameterToken() {
            return allowQueryParameterToken;
        }

        public void setAllowQueryParameterToken(boolean allowQueryParameterToken) {
            this.allowQueryParameterToken = allowQueryParameterToken;
        }
        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }
        public String getCookieName() {
            return cookieName;
        }
        public void setCookieName(String cookieName) {
            this.cookieName = cookieName;
        }

        public List<String> getKeys() {
            return keys;
        }
        public void setKeys(List<String> keys) {
            this.keys = keys;
        }
    }

    public static class TrustStore {
        private boolean enabled;
        private String path;
        private String encoded;
        private String password;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getPath() {
            return path;
        }

        public void setPath(String path) {
            this.path = path;
        }

        public String getEncoded() {
            return encoded;
        }

        public void setEncoded(String encoded) {
            this.encoded = encoded;
        }

        public String getPassword() {
            return password;
        }

        public void setPassword(String password) {
            this.password = password;
        }
    }

    public static class HostConfig {
        private String endpoint;
        private String token;

        public String getEndpoint() {
            return endpoint;
        }

        public void setEndpoint(String endpoint) {
            this.endpoint = endpoint;
        }

        public String getToken() {
            return token;
        }

        public void setToken(String token) {
            this.token = token;
        }
    }

    public static class Ssl {
        private boolean enabled;
        private String keyStoreType;
        private String path;
        private String password;

        public boolean isEnabled() {
            return enabled;
        }
        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }
        public String getKeyStoreType() {
            return keyStoreType;
        }
        public void setKeyStoreType(String keyStoreType) {
            this.keyStoreType = keyStoreType;
        }
        public String getPath() {
            return path;
        }
        public void setPath(String path) {
            this.path = path;
        }
        public String getPassword() {
            return password;
        }
        public void setPassword(String password) {
            this.password = password;
        }
    }

    public static class Rest {
        private boolean enabled;
        /**
         * Largest request body accepted on this listener, in bytes. {@code -1} means unlimited.
         *
         * <p>Explicitly set, and defaulted to unlimited, because Undertow changed
         * {@code DEFAULT_MAX_ENTITY_SIZE} from {@code -1} to 2 MiB in 2.3.21. CAPI never set the
         * option, so the 2.23 dependency bump silently started rejecting every upload over 2 MiB with
         * {@code 400 Bad Request} — including proxied, streamed bodies. Pinning it here restores the
         * pre-2.23 behaviour and makes CAPI immune to the default moving again.
         */
        private long maxRequestSize = -1L;

        public long getMaxRequestSize() {
            return maxRequestSize;
        }
        public void setMaxRequestSize(long maxRequestSize) {
            this.maxRequestSize = maxRequestSize;
        }

        /**
         * Refuse a request whose path contains a {@code .} or {@code ..} segment with 400.
         *
         * <p>Off by default. While off the guard only counts what it sees
         * ({@code capi_dot_segment_requests_total{action="observed"}}), because refusing a request an
         * existing deployment currently forwards is a behaviour change. Watch the counter on real
         * traffic, then turn it on.
         */
        private boolean rejectDotSegments = false;
        /**
         * Refuse a request whose path does not start with {@code contextPath} with the 404 of an
         * unknown route. Off by default: without it {@code /orders/v1/x} reaches the same backend as
         * {@code /api/orders/v1/x}, and existing callers may rely on that. Calls that use the
         * unprefixed form are counted either way ({@code capi_context_path_total}).
         */
        private boolean requireContextPath = false;
        private int port;
        private String listeningAddress;
        private String contextPath;
        private int ioThreads = Math.max(2, Runtime.getRuntime().availableProcessors());
        private int connectionRequestTimeout;
        private int requestTimeout;
        private int responseTimeout;
        private int proxyPoolSize = 200;
        private int proxyMaxPoolSize = 500;
        /** How long a backend connection may sit unused in the pool before it is closed. Must stay
         *  below the shortest idle timeout on the path (firewall/NAT/LB), otherwise a silently
         *  dropped flow can be leased out again and the request stalls until responseTimeout. */
        private int connectionIdleTimeout = 30000;
        /** Bound on acquiring a backend connection (TCP connect + TLS handshake, or waiting for a
         *  free pooled connection). An unreachable host never fails on its own — its SYN is simply
         *  dropped — so without this a request stalls until responseTimeout and returns 504 instead
         *  of failing over to a healthy instance. 0 disables the watchdog. */
        private int connectTimeout = CAPILoadBalancerProxyClient.PoolSettings.DEFAULT_CONNECT_TIMEOUT_MS;

        public int getConnectTimeout() {
            return connectTimeout;
        }
        public void setConnectTimeout(int connectTimeout) {
            this.connectTimeout = connectTimeout;
        }

        public boolean isEnabled() {
            return enabled;
        }
        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public boolean isRequireContextPath() {
            return requireContextPath;
        }

        public void setRequireContextPath(boolean requireContextPath) {
            this.requireContextPath = requireContextPath;
        }

        public boolean isRejectDotSegments() {
            return rejectDotSegments;
        }

        public void setRejectDotSegments(boolean rejectDotSegments) {
            this.rejectDotSegments = rejectDotSegments;
        }
        public int getPort() {
            return port;
        }
        public void setPort(int port) {
            this.port = port;
        }
        public String getListeningAddress() {
            return listeningAddress;
        }
        public void setListeningAddress(String listeningAddress) {
            this.listeningAddress = listeningAddress;
        }
        public String getContextPath() {
            return contextPath;
        }
        public void setContextPath(String contextPath) {
            this.contextPath = contextPath;
        }

        public int getConnectionRequestTimeout() {
            return connectionRequestTimeout;
        }
        public void setConnectionRequestTimeout(int connectionRequestTimeout) {
            this.connectionRequestTimeout = connectionRequestTimeout;
        }
        public int getRequestTimeout() {
            return requestTimeout;
        }
        public void setRequestTimeout(int requestTimeout) {
            this.requestTimeout = requestTimeout;
        }
        public int getResponseTimeout() {
            return responseTimeout;
        }
        public void setResponseTimeout(int responseTimeout) {
            this.responseTimeout = responseTimeout;
        }
        public int getIoThreads() {
            return ioThreads;
        }
        public void setIoThreads(int ioThreads) {
            this.ioThreads = ioThreads;
        }
        public int getProxyPoolSize() {
            return proxyPoolSize;
        }
        public void setProxyPoolSize(int proxyPoolSize) {
            this.proxyPoolSize = proxyPoolSize;
        }
        public int getProxyMaxPoolSize() {
            return proxyMaxPoolSize;
        }
        public void setProxyMaxPoolSize(int proxyMaxPoolSize) {
            this.proxyMaxPoolSize = proxyMaxPoolSize;
        }
        public int getConnectionIdleTimeout() {
            return connectionIdleTimeout;
        }
        public void setConnectionIdleTimeout(int connectionIdleTimeout) {
            this.connectionIdleTimeout = connectionIdleTimeout;
        }

    }

    public static class Websocket {
        /**
         * Refuse a WebSocket upgrade whose {@code Origin} is not allowlisted.
         *
         * <p>Off by default. While off the connection is established as before and only counted, via
         * {@code capi_websocket_origin_total{action="observed"}} — refusing an upgrade breaks a
         * client outright, so it is opted into once the counter shows which origins really connect.
         *
         * <p>A request with <strong>no</strong> {@code Origin} is always allowed: browsers always
         * send one on a handshake, so its absence means a non-browser client, which is not what
         * cross-site hijacking uses. The allowlist is the same one CORS uses — {@code allowedOrigins}
         * plus the per-service {@code allowed-origins} metadata.
         */
        private boolean enforceOriginCheck = false;

        public boolean isEnforceOriginCheck() {
            return enforceOriginCheck;
        }

        public void setEnforceOriginCheck(boolean enforceOriginCheck) {
            this.enforceOriginCheck = enforceOriginCheck;
        }

        private boolean enabled;
        private int port;
        private String listeningAddress;
        private String contextPath;
        private int ioThreads = Math.max(2, Runtime.getRuntime().availableProcessors() * 2);
        private int responseTimeout = 180000;

        public boolean isEnabled() {
            return enabled;
        }
        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }
        public int getPort() {
            return port;
        }
        public void setPort(int port) {
            this.port = port;
        }
        public String getListeningAddress() {
            return listeningAddress;
        }
        public void setListeningAddress(String listeningAddress) {
            this.listeningAddress = listeningAddress;
        }
        public String getContextPath() {
            return contextPath;
        }
        public void setContextPath(String contextPath) {
            this.contextPath = contextPath;
        }
        public int getIoThreads() {
            return ioThreads;
        }
        public void setIoThreads(int ioThreads) {
            this.ioThreads = ioThreads;
        }
        public int getResponseTimeout() {
            return responseTimeout;
        }
        public void setResponseTimeout(int responseTimeout) {
            this.responseTimeout = responseTimeout;
        }
    }

    public static class ConsulStore {
        private boolean enabled;
        private String endpoint;
        private String token;

        public boolean isEnabled() {
            return enabled;
        }
        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }
        public String getEndpoint() {
            return endpoint;
        }
        public void setEndpoint(String endpoint) {
            this.endpoint = endpoint;
        }
        public String getToken() {
            return token;
        }
        public void setToken(String token) {
            this.token = token;
        }
    }

    public static class OpenApi {
        /**
         * Allow a spec endpoint that resolves to loopback. Off by default: the {@code open-api}
         * endpoint is owner-supplied and CAPI fetches it itself, so loopback means CAPI's own admin
         * port or a co-located Consul agent. Link-local (cloud metadata) is blocked regardless.
         */
        private boolean allowLocalSpecEndpoints = false;

        public boolean isAllowLocalSpecEndpoints() {
            return allowLocalSpecEndpoints;
        }

        public void setAllowLocalSpecEndpoints(boolean allowLocalSpecEndpoints) {
            this.allowLocalSpecEndpoints = allowLocalSpecEndpoints;
        }
    }

    public static class Opa {
        private boolean enabled;
        private String wasmBundleUrl;
        private String wasmBundleToken;
        private int wasmBundlePollIntervalSeconds = 60;
        private int wasmPoolSize = 10;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public String getWasmBundleUrl() { return wasmBundleUrl; }
        public void setWasmBundleUrl(String wasmBundleUrl) { this.wasmBundleUrl = wasmBundleUrl; }
        public String getWasmBundleToken() { return wasmBundleToken; }
        public void setWasmBundleToken(String wasmBundleToken) { this.wasmBundleToken = wasmBundleToken; }
        public int getWasmBundlePollIntervalSeconds() { return wasmBundlePollIntervalSeconds; }
        public void setWasmBundlePollIntervalSeconds(int v) { this.wasmBundlePollIntervalSeconds = v; }
        public int getWasmPoolSize() { return wasmPoolSize; }
        public void setWasmPoolSize(int wasmPoolSize) { this.wasmPoolSize = wasmPoolSize; }
    }

    public static class LoggingTraces {
        private boolean enabled;
        private String tenant;
        private String appName;
        private String appEnvironment;
        private String destination;
        private String filePath;

        public boolean isEnabled() {
            return enabled;
        }
        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }
        public String getTenant() {
            return tenant;
        }
        public void setTenant(String tenant) {
            this.tenant = tenant;
        }
        public String getAppName() {
            return appName;
        }
        public void setAppName(String appName) {
            this.appName = appName;
        }
        public String getAppEnvironment() {
            return appEnvironment;
        }
        public void setAppEnvironment(String appEnvironment) {
            this.appEnvironment = appEnvironment;
        }
        public String getDestination() {
            return destination;
        }
        public void setDestination(String destination) {
            this.destination = destination;
        }
        public String getFilePath() {
            return filePath;
        }
        public void setFilePath(String filePath) {
            this.filePath = filePath;
        }
    }

    public static class AccessLogs {
        private boolean enabled;
        private String tenant;
        private String service;
        private String destination;
        private String filePath;
        /**
         * Add the token's {@code sub} to each REST access-log entry as {@code user_subject}, only for a
         * request whose token an authorization gate verified. Off by default: it identifies a person.
         */
        private boolean logSubject;

        public boolean isLogSubject() {
            return logSubject;
        }
        public void setLogSubject(boolean logSubject) {
            this.logSubject = logSubject;
        }

        public boolean isEnabled() {
            return enabled;
        }
        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }
        public String getTenant() {
            return tenant;
        }
        public void setTenant(String tenant) {
            this.tenant = tenant;
        }
        public String getService() {
            return service;
        }
        public void setService(String service) {
            this.service = service;
        }
        public String getDestination() {
            return destination;
        }
        public void setDestination(String destination) {
            this.destination = destination;
        }
        public String getFilePath() {
            return filePath;
        }
        public void setFilePath(String filePath) {
            this.filePath = filePath;
        }
    }



    public TrustStore getTrustStore() {
        return trustStore;
    }

    public void setTrustStore(TrustStore trustStore) {
        this.trustStore = trustStore;
    }

    public List<HostConfig> getConsulHosts() {
        return consulHosts;
    }

    public void setConsulHosts(List<HostConfig> consulHosts) {
        this.consulHosts = consulHosts;
    }

    public Oauth2 getOauth2() {
        return oauth2;
    }
    public void setOauth2(Oauth2 oauth2) {
        this.oauth2 = oauth2;
    }
    public Traces getTraces() {
        return traces;
    }
    public void setTraces(Traces traces) {
        this.traces = traces;
    }

    public int getAdminPort() {
        return adminPort;
    }
    public void setAdminPort(int adminPort) {
        this.adminPort = adminPort;
    }

    public boolean isCorsEnabled() {
        return corsEnabled;
    }
    public void setCorsEnabled(boolean corsEnabled) {
        this.corsEnabled = corsEnabled;
    }

    /**
     * Browser origins that may receive CORS headers. Empty or absent denies every origin; a single
     * {@code "*"} entry sends the literal wildcard without credentials. See {@link io.surisoft.capi.utils.CorsPolicy}.
     */
    public List<String> getAllowedOrigins() {
        return allowedOrigins;
    }

    public void setAllowedOrigins(List<String> allowedOrigins) {
        this.allowedOrigins = allowedOrigins;
    }

    public List<String> getAllowedHeaders() {
        return allowedHeaders;
    }
    public void setAllowedHeaders(List<String> allowedHeaders) {
        this.allowedHeaders = allowedHeaders;
    }


    public Ssl getSsl() {
        return ssl;
    }

    public void setSsl(Ssl ssl) {
        this.ssl = ssl;
    }

    public Rest getRest() {
        return rest;
    }
    public void setRest(Rest rest) {
        this.rest = rest;
    }

    public Websocket getWebsocket() {
        return websocket;
    }
    public void setWebsocket(Websocket websocket) {
        this.websocket = websocket;
    }
    public String getPublicEndpoint() {
        return publicEndpoint;
    }
    public void setPublicEndpoint(String publicEndpoint) {
        this.publicEndpoint = publicEndpoint;
    }

    public ConsulStore getConsulStore() {
        return consulStore;
    }
    public void setConsulStore(ConsulStore consulKVStore) {
        this.consulStore = consulKVStore;
    }

    public Opa getOpa() {
        return opa;
    }
    public void setOpa(Opa opa) {
        this.opa = opa;
    }
    public LoggingTraces getLoggingTraces() {
        return loggingTraces;
    }
    public void setLoggingTraces(LoggingTraces loggingTraces) {
        this.loggingTraces = loggingTraces;
    }
    public AccessLogs getAccessLogs() {
        return accessLogs;
    }
    public void setAccessLogs(AccessLogs accessLogs) {
        this.accessLogs = accessLogs;
    }

    public Throttle getThrottle() {
        return throttle;
    }
    public void setThrottle(Throttle throttle) {
        this.throttle = throttle;
    }

    public WebDav getWebdav() {
        return webdav;
    }

    public void setWebdav(WebDav webdav) {
        this.webdav = webdav;
    }

    public Mcp getMcp() {
        return mcp;
    }
    public void setMcp(Mcp mcp) {
        this.mcp = mcp;
    }

    public Grpc getGrpc() {
        return grpc;
    }
    public void setGrpc(Grpc grpc) {
        this.grpc = grpc;
    }

    public ApiKeyStore getApiKeyStore() {
        return apiKeyStore;
    }
    public void setApiKeyStore(ApiKeyStore apiKeyStore) {
        this.apiKeyStore = apiKeyStore;
    }

    public Observability getObservability() {
        return observability;
    }
    public void setObservability(Observability observability) {
        this.observability = observability;
    }

    public List<String> getBlockedPaths() {
        return blockedPaths;
    }
    public void setBlockedPaths(List<String> blockedPaths) {
        this.blockedPaths = blockedPaths;
    }

    public OpenApi getOpenApi() {
        return openApi;
    }

    public void setOpenApi(OpenApi openApi) {
        this.openApi = openApi;
    }

    public MatchOpenApiSpec getMatchOpenApiSpec() {
        return matchOpenApiSpec;
    }

    public void setMatchOpenApiSpec(MatchOpenApiSpec matchOpenApiSpec) {
        this.matchOpenApiSpec = matchOpenApiSpec;
    }

    public Admin getAdmin() {
        return admin;
    }
    public void setAdmin(Admin admin) {
        this.admin = admin;
    }

    /**
     * Authorization on the admin listener ({@code adminPort}).
     *
     * <p>When on, every admin endpoint except the health probe requires a bearer token whose
     * subscription claim contains {@code group}; the token is validated by the same OAuth2 key set
     * the data plane uses, so {@code oauth2.enabled} must be true for the check to ever pass.
     *
     * <p>{@code protected} is deliberately a nullable {@link Boolean} so that "absent from the
     * config" is distinguishable from "explicitly false". An absent value keeps the pre-2.22
     * behaviour — unprotected, with a warning — because failing startup on every config that never
     * opted in would crash-loop existing deployments on upgrade. An explicit {@code true} with no
     * {@code group} is contradictory and does fail startup.
     *
     * <p>Either way the trust-store mutation endpoints stay closed on an unprotected listener (see
     * {@code AdminGateway#requireProtectedListener}), so the fleet-wide MITM path is shut
     * regardless of what this says. What an unprotected listener still exposes is read access.
     */
    public static class Admin {
        private Boolean protectedEndpoint;
        private String group;

        // Named getProtected/setProtected so the YAML key is "protected" — the field cannot carry
        // that name because it is a Java keyword. Must be get* rather than is*: JavaBeans
        // introspection, which SnakeYAML relies on, only accepts is* for the primitive boolean.
        public Boolean getProtected() {
            return protectedEndpoint;
        }
        public void setProtected(Boolean protectedEndpoint) {
            this.protectedEndpoint = protectedEndpoint;
        }

        /** True only when the operator explicitly asked for protection. */
        public boolean isProtectedEnabled() {
            return Boolean.TRUE.equals(protectedEndpoint);
        }

        /** True when the config says nothing at all about admin protection. */
        public boolean isUnset() {
            return protectedEndpoint == null;
        }

        public String getGroup() {
            return group;
        }
        public void setGroup(String group) {
            this.group = group;
        }

        private AdminMcp mcp = new AdminMcp();

        public AdminMcp getMcp() {
            return mcp;
        }
        public void setMcp(AdminMcp mcp) {
            this.mcp = mcp;
        }
    }

    /**
     * The Consul the admin MCP registers in, plus extra metadata for the {@code capi-admin}
     * registration — e.g. the {@code group} and owner fields a validating proxy in front of Consul
     * requires. Both YAML shapes are accepted:
     * <pre>
     * meta:                 meta:
     *   group: ops            - group: ops
     *   owner: platform       - owner: platform
     * </pre>
     * Keys CAPI sets itself ({@code capi-cluster}, {@code capi-version}, {@code admin-scheme},
     * {@code mcp-port}) cannot be overridden; a clash fails startup.
     */
    public static class AdminConsul extends HostConfig {
        /** Raw YAML (a map, or a list of single-entry maps); read through {@link #metaAsMap()}. */
        private Object meta;

        public Object getMeta() {
            return meta;
        }
        public void setMeta(Object meta) {
            this.meta = meta;
        }

        /** The extra metadata, in declaration order; empty when none is configured. */
        public java.util.Map<String, String> metaAsMap() {
            java.util.Map<String, String> result = new java.util.LinkedHashMap<>();
            if (meta instanceof java.util.Map<?, ?> map) {
                map.forEach((k, v) -> put(result, k, v));
            } else if (meta instanceof List<?> list) {
                for (Object item : list) {
                    if (!(item instanceof java.util.Map<?, ?> entry)) {
                        throw new IllegalStateException("admin.mcp.consul.meta list items must be 'key: value', got: " + item);
                    }
                    entry.forEach((k, v) -> put(result, k, v));
                }
            } else if (meta != null) {
                throw new IllegalStateException("admin.mcp.consul.meta must be a map or a list of 'key: value' entries");
            }
            return result;
        }

        private static void put(java.util.Map<String, String> result, Object key, Object value) {
            if (key == null || String.valueOf(key).isBlank()) {
                throw new IllegalStateException("admin.mcp.consul.meta has an empty key");
            }
            String k = String.valueOf(key).trim();
            if (result.containsKey(k)) {
                throw new IllegalStateException("admin.mcp.consul.meta declares '" + k + "' twice");
            }
            // Consul meta values are strings; a YAML number or boolean is kept as its text.
            result.put(k, value == null ? "" : String.valueOf(value));
        }
    }

    /**
     * Read-only MCP server over CAPI's own admin API, cluster-wide: the node an agent connects to
     * fans out to every peer registered in Consul under {@code capi-admin}. Uses the admin auth
     * ({@code admin.protected} + {@code admin.group}) and refuses to start without it.
     * See ADMIN-MCP-DESIGN.md.
     */
    public static class AdminMcp {
        private boolean enabled;
        private int port = 8390;
        /**
         * Address peers use to reach this node's admin port. Empty means this host's resolved
         * address, which is right for a pod IP and wrong behind NAT or a docker port map.
         */
        private String advertiseAddress;
        private long nodeTimeoutMs = 5000;
        /** Concurrent {@code tools/call} per node; past it the call is refused, not queued. */
        private int maxConcurrentCalls = 4;
        /**
         * The ONE issuer that authorizes agents on the admin MCP, e.g.
         * {@code https://idp.example.com/realms/ops}. CAPI may trust many issuers ({@code oauth2.keys});
         * this narrows the admin MCP to one. When set it is the only entry advertised in the RFC 9728
         * metadata, AND a token's {@code iss} must equal it — so another trusted issuer cannot mint a
         * token carrying the admin group. It must be the issuer as it appears IN the token (the URL
         * agents fetch tokens from), not CAPI's internal route to the IdP.
         * Unset: issuers derived from {@code oauth2.keys}, any trusted issuer accepted (startup warns).
         */
        private String authorizationServer;
        /**
         * The DNS name in the admin certificate's SANs that every node's admin listener serves, e.g.
         * {@code capi-admin.example.internal}. Peers are dialled by IP, which standard HTTPS identity
         * checking can only match against an IP SAN for that exact IP — impossible with pod IPs. When
         * set, the fan-out validates the chain against CAPI's trust store as usual and then requires
         * this name in the certificate, during the handshake, before any token is sent. Only used
         * when the admin listener is HTTPS.
         */
        private String peerTlsName;
        /** Per-node metrics history that the metrics tools read (see MetricsHistory). */
        private History history = new History();

        public History getHistory() {
            return history;
        }
        public void setHistory(History history) {
            this.history = history;
        }

        /**
         * How each node samples its own meters for the admin MCP: every {@code intervalSeconds},
         * keeping {@code retentionMinutes}. In memory only — a restart starts a fresh history.
         */
        public static class History {
            private int intervalSeconds = 15;
            private int retentionMinutes = 60;

            public int getIntervalSeconds() {
                return intervalSeconds;
            }
            public void setIntervalSeconds(int intervalSeconds) {
                this.intervalSeconds = intervalSeconds;
            }
            public int getRetentionMinutes() {
                return retentionMinutes;
            }
            public void setRetentionMinutes(int retentionMinutes) {
                this.retentionMinutes = retentionMinutes;
            }
        }

        public String getPeerTlsName() {
            return peerTlsName;
        }
        public void setPeerTlsName(String peerTlsName) {
            this.peerTlsName = peerTlsName;
        }

        public String getAuthorizationServer() {
            return authorizationServer;
        }
        public void setAuthorizationServer(String authorizationServer) {
            this.authorizationServer = authorizationServer;
        }

        /**
         * The ONE Consul this node registers in as {@code capi-admin} and finds its peers in.
         * Deliberately separate from {@code consulHosts}: CAPI may read several catalogs it does not
         * own and must not write into them, so it cannot pick one. The token needs only
         * {@code service:write} on {@code capi-admin} (and read on it). Required when enabled.
         */
        private AdminConsul consul;

        public AdminConsul getConsul() {
            return consul;
        }
        public void setConsul(AdminConsul consul) {
            this.consul = consul;
        }

        public boolean isEnabled() {
            return enabled;
        }
        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public int getPort() {
            return port;
        }
        public void setPort(int port) {
            this.port = port;
        }

        public String getAdvertiseAddress() {
            return advertiseAddress;
        }
        public void setAdvertiseAddress(String advertiseAddress) {
            this.advertiseAddress = advertiseAddress;
        }

        public long getNodeTimeoutMs() {
            return nodeTimeoutMs;
        }
        public void setNodeTimeoutMs(long nodeTimeoutMs) {
            this.nodeTimeoutMs = nodeTimeoutMs;
        }

        public int getMaxConcurrentCalls() {
            return maxConcurrentCalls;
        }
        public void setMaxConcurrentCalls(int maxConcurrentCalls) {
            this.maxConcurrentCalls = maxConcurrentCalls;
        }
    }

    /**
     * Governance check binding a fetched OpenAPI spec to the service that declared it: the spec's
     * {@code info.title} must equal the Consul service name, and {@code info.version} must be set.
     *
     * <p>Off by default. The verdict is computed on every cycle regardless, and published at
     * {@code /info/spec-compliance}, so an estate can be measured before the switch is flipped —
     * turning it on blind would strand every service whose spec predates the convention. Nothing is
     * logged while it is off, so enabling the report cannot make an existing deployment noisier.
     *
     * <p>{@code exempt} names services that stay routable even while enforcing. It is operator
     * config on purpose: an exemption a service owner could grant themselves is not governance, and
     * without one the last unowned service keeps the switch off for everyone else.
     */
    public static class MatchOpenApiSpec {
        private boolean enabled = false;
        private List<String> exempt;

        public boolean isEnabled() {
            return enabled;
        }
        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        /** Consul service names (not name:group) exempt from enforcement. */
        public List<String> getExempt() {
            return exempt;
        }
        public void setExempt(List<String> exempt) {
            this.exempt = exempt;
        }
    }

    /** Top-level observability config — currently just JVM-level (JFR). */
    public static class Observability {
        private Jvm jvm = new Jvm();

        public Jvm getJvm() { return jvm; }
        public void setJvm(Jvm jvm) { this.jvm = jvm; }

        /** In-memory JFR aggregators exposed via /info/jvm/*. Opt-in. */
        public static class Jvm {
            private boolean enabled = false;
            private int sampleIntervalMs = 20;
            private int retentionSamples = 15_000;

            public boolean isEnabled() { return enabled; }
            public void setEnabled(boolean enabled) { this.enabled = enabled; }

            public int getSampleIntervalMs() { return sampleIntervalMs; }
            public void setSampleIntervalMs(int sampleIntervalMs) { this.sampleIntervalMs = sampleIntervalMs; }

            public int getRetentionSamples() { return retentionSamples; }
            public void setRetentionSamples(int retentionSamples) { this.retentionSamples = retentionSamples; }
        }
    }

    public static class Grpc {
        private boolean enabled;
        private int port = 8384;

        /**
         * Largest request body accepted on this listener, in bytes. {@code -1} means unlimited.
         *
         * <p>Explicitly set, and defaulted to unlimited, because Undertow changed
         * {@code DEFAULT_MAX_ENTITY_SIZE} from {@code -1} to 2 MiB in 2.3.21. CAPI never set the
         * option, so the 2.23 dependency bump silently started rejecting every upload over 2 MiB with
         * {@code 400 Bad Request} — including proxied, streamed bodies. Pinning it here restores the
         * pre-2.23 behaviour and makes CAPI immune to the default moving again.
         */
        private long maxRequestSize = -1L;

        public long getMaxRequestSize() {
            return maxRequestSize;
        }
        public void setMaxRequestSize(long maxRequestSize) {
            this.maxRequestSize = maxRequestSize;
        }


        public boolean isEnabled() {
            return enabled;
        }
        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }
        public int getPort() {
            return port;
        }
        public void setPort(int port) {
            this.port = port;
        }
    }

    /**
     * WebDAV (RFC 4918) transport. Its own listener, sharing nothing with the REST gateway beyond the
     * proxy plumbing. See WEBDAV-DESIGN.md for the full design and the decisions behind it.
     */
    /**
     * WebDAV (RFC 4918) transport. Its own listener, sharing nothing with the REST gateway beyond the
     * proxy plumbing. See WEBDAV-DESIGN.md.
     *
     * <p>Authentication is a session id carried in the URL <em>path</em>, minted at
     * {@code ticket.path}. That is deliberately the only supported mechanism: a document is opened by
     * handing the client a URL and nothing else, and a WebDAV client addresses a parent collection by
     * truncating the filename — discarding any query string with it. A path segment survives that;
     * nothing else did. Cookies, {@code X-MS-CookieUri}, and bearer/forms challenges were all tried
     * against a real Office client and none of them worked.
     */
    public static class WebDav {
        private boolean enabled;
        private int port = 8385;
        /**
         * {@code host} resolves a service by its {@code webdav-host} metadata, {@code path} by
         * {@code /{service}/{group}}, {@code both} tries host first.
         */
        private String routing = "both";
        /**
         * Largest {@code Depth} accepted. Observed only while {@code enforceMaxDepth} is false.
         *
         * <p>{@code Depth: infinity} is an amplification lever — one small request, unbounded backend
         * work and an unbounded response — but some sync clients use it legitimately, so this ships
         * observing rather than enforcing.
         */
        private int maxDepth = 1;
        private boolean enforceMaxDepth = false;
        /**
         * Wall-clock budget for a WebDAV exchange. Far larger than the REST default because a large
         * PUT or GET is the normal case here; a REST-scale timeout would kill an upload mid-flight.
         */
        private long maxRequestTime = 3_600_000L;
        /**
         * Largest request body, in bytes; {@code -1} means unlimited, which is the default because a
         * large {@code PUT} is normal for WebDAV. Pinned rather than inherited: Undertow changed its
         * own default to 2 MiB in 2.3.21.
         */
        private long maxRequestSize = -1L;
        /**
         * Path segment carrying a session id, e.g. {@code /s/} in
         * {@code /s/<id>/service/group/file.docx}. Blank disables it.
         *
         * <p>This is the mechanism. A query string reaches only the request whose URL the caller
         * authored; the path prefix survives the client deriving a parent-collection URL, so every
         * following request stays authenticated with no cookie jar and no client-side auth flow.
         */
        private String sessionPathPrefix = "/s/";
        /** Lifetime of a session, in seconds. Keep it at or below the access token's own lifetime. */
        private long sessionTtlSeconds = 3600;
        /** Concurrent sessions held. Cluster-wide when {@code distributedSessions} is on. */
        private int maxSessions = 10_000;
        /**
         * Share tickets and sessions across the cluster via Hazelcast instead of holding them in this
         * process.
         *
         * <p>Required with more than one CAPI behind a load balancer: a ticket is minted by the web
         * application and redeemed by the document client — two callers with no shared affinity — so
         * with a local store they land on different nodes and the ticket is unknown. Uses the
         * Kubernetes discovery settings from {@code capi.throttle}, as the MCP session store does.
         */
        private boolean distributedSessions = false;
        private Ticket ticket = new Ticket();

        /**
         * The endpoint that mints a session. {@code POST} only, authenticated with an ordinary bearer
         * token, which is validated before anything is issued.
         */
        public static class Ticket {
            private boolean enabled = false;
            /** Seconds. Short on purpose: a ticket only has to survive the handoff to the client. */
            private long ttlSeconds = 60;
            private int maxOutstanding = 10_000;
            /** Reserved path on the WebDAV listener. Shadows a backend path in host-routing mode. */
            private String path = "/.capi/ticket";

            public boolean isEnabled() { return enabled; }
            public void setEnabled(boolean enabled) { this.enabled = enabled; }
            public long getTtlSeconds() { return ttlSeconds; }
            public void setTtlSeconds(long ttlSeconds) { this.ttlSeconds = ttlSeconds; }
            public int getMaxOutstanding() { return maxOutstanding; }
            public void setMaxOutstanding(int maxOutstanding) { this.maxOutstanding = maxOutstanding; }
            public String getPath() { return path; }
            public void setPath(String path) { this.path = path; }
        }

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }

        public int getPort() { return port; }
        public void setPort(int port) { this.port = port; }

        public String getRouting() { return routing; }
        public void setRouting(String routing) { this.routing = routing; }

        /** True when a service may be selected by its {@code webdav-host} metadata. */
        public boolean isHostRoutingEnabled() {
            return "host".equalsIgnoreCase(routing) || "both".equalsIgnoreCase(routing);
        }

        /** True when a service may be selected by {@code /{service}/{group}}. */
        public boolean isPathRoutingEnabled() {
            return "path".equalsIgnoreCase(routing) || "both".equalsIgnoreCase(routing);
        }

        public int getMaxDepth() { return maxDepth; }
        public void setMaxDepth(int maxDepth) { this.maxDepth = maxDepth; }

        public boolean isEnforceMaxDepth() { return enforceMaxDepth; }
        public void setEnforceMaxDepth(boolean enforceMaxDepth) { this.enforceMaxDepth = enforceMaxDepth; }

        public long getMaxRequestTime() { return maxRequestTime; }
        public void setMaxRequestTime(long maxRequestTime) { this.maxRequestTime = maxRequestTime; }

        public long getMaxRequestSize() { return maxRequestSize; }
        public void setMaxRequestSize(long maxRequestSize) { this.maxRequestSize = maxRequestSize; }

        public String getSessionPathPrefix() { return sessionPathPrefix; }
        public void setSessionPathPrefix(String sessionPathPrefix) { this.sessionPathPrefix = sessionPathPrefix; }

        public long getSessionTtlSeconds() { return sessionTtlSeconds; }
        public void setSessionTtlSeconds(long sessionTtlSeconds) { this.sessionTtlSeconds = sessionTtlSeconds; }

        public int getMaxSessions() { return maxSessions; }
        public void setMaxSessions(int maxSessions) { this.maxSessions = maxSessions; }

        public boolean isDistributedSessions() { return distributedSessions; }
        public void setDistributedSessions(boolean distributedSessions) { this.distributedSessions = distributedSessions; }

        public Ticket getTicket() { return ticket; }
        public void setTicket(Ticket ticket) { this.ticket = ticket; }
    }

    public static class Mcp {
        private boolean enabled;
        private int port = 8383;
        private long sessionTtl = 1800000;
        /**
         * Largest JSON-RPC request body accepted on the MCP listener, in bytes.
         *
         * <p>The body is buffered whole before the request is authenticated, so without a limit a
         * single unauthenticated POST can exhaust the heap. 1 MiB is far above any real JSON-RPC
         * call; raise it only if a tool genuinely takes large arguments.
         */
        private long maxRequestSize = 1_048_576L;
        /**
         * Largest number of concurrent sessions held. Sessions are created by {@code initialize} and
         * live for {@code sessionTtl}, so without a cap a client can mint them faster than they
         * expire. Past the cap, {@code initialize} is refused rather than the process failing.
         */
        private int maxSessions = 10_000;
        private int toolCallTimeout = 30000;
        private long circuitBreakerCooldownMs = 30000;
        private int mcpServerDiscoveryTimeoutMs = 10000;
        /**
         * Issuer URLs advertised as {@code authorization_servers} in the RFC 9728 protected-resource
         * metadata served on the MCP listener. Optional: when unset CAPI derives them from
         * {@code oauth2.keys} by trimming the usual JWKS suffixes, which covers the common
         * OIDC layouts but not every provider. Set explicitly if the derivation is wrong.
         */
        private java.util.List<String> authorizationServers;
        private Observability observability = new Observability();

        public java.util.List<String> getAuthorizationServers() {
            return authorizationServers;
        }

        public void setAuthorizationServers(java.util.List<String> authorizationServers) {
            this.authorizationServers = authorizationServers;
        }


        public boolean isEnabled() {
            return enabled;
        }
        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }
        public int getPort() {
            return port;
        }
        public void setPort(int port) {
            this.port = port;
        }
        public long getSessionTtl() {
            return sessionTtl;
        }

        public long getMaxRequestSize() {
            return maxRequestSize;
        }

        public void setMaxRequestSize(long maxRequestSize) {
            this.maxRequestSize = maxRequestSize;
        }

        public int getMaxSessions() {
            return maxSessions;
        }

        public void setMaxSessions(int maxSessions) {
            this.maxSessions = maxSessions;
        }
        public void setSessionTtl(long sessionTtl) {
            this.sessionTtl = sessionTtl;
        }
        public int getToolCallTimeout() {
            return toolCallTimeout;
        }
        public void setToolCallTimeout(int toolCallTimeout) {
            this.toolCallTimeout = toolCallTimeout;
        }
        public long getCircuitBreakerCooldownMs() {
            return circuitBreakerCooldownMs;
        }
        public void setCircuitBreakerCooldownMs(long circuitBreakerCooldownMs) {
            this.circuitBreakerCooldownMs = circuitBreakerCooldownMs;
        }
        public int getMcpServerDiscoveryTimeoutMs() {
            return mcpServerDiscoveryTimeoutMs;
        }
        public void setMcpServerDiscoveryTimeoutMs(int mcpServerDiscoveryTimeoutMs) {
            this.mcpServerDiscoveryTimeoutMs = mcpServerDiscoveryTimeoutMs;
        }
        public Observability getObservability() {
            return observability;
        }
        public void setObservability(Observability observability) {
            this.observability = observability;
        }

        public Signing getSigning() {
            return signing;
        }
        public void setSigning(Signing signing) {
            this.signing = signing;
        }

        private Signing signing = new Signing();

        public static class Signing {
            /** off | warn | enforce */
            private String mode = "off";

            public String getMode() {
                return mode;
            }
            public void setMode(String mode) {
                this.mode = mode;
            }
        }

        public static class Observability {
            private GenAi genAi = new GenAi();

            public GenAi getGenAi() {
                return genAi;
            }
            public void setGenAi(GenAi genAi) {
                this.genAi = genAi;
            }

            public static class GenAi {
                private boolean enabled = false;

                public boolean isEnabled() {
                    return enabled;
                }
                public void setEnabled(boolean enabled) {
                    this.enabled = enabled;
                }
            }
        }
    }

    public static class ApiKeyStore {
        private boolean enabled;

        public boolean isEnabled() {
            return enabled;
        }
        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }
    }

    public static class Throttle {
        private boolean enabled;
        private String kubernetesNamespace;
        private String kubernetesServiceName;

        public boolean isEnabled() {
            return enabled;
        }
        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }
        public String getKubernetesNamespace() {
            return kubernetesNamespace;
        }
        public void setKubernetesNamespace(String kubernetesNamespace) {
            this.kubernetesNamespace = kubernetesNamespace;
        }
        public String getKubernetesServiceName() {
            return kubernetesServiceName;
        }
        public void setKubernetesServiceName(String kubernetesServiceName) {
            this.kubernetesServiceName = kubernetesServiceName;
        }
    }
}
