# Configuration Reference

CAPI is configured via a YAML file. Set the `CAPI_CONFIG_FILE` environment variable to point to it.

## Complete Configuration

```yaml
capi:
  version: 1.0.0
  instanceName: default
  strictToInstanceName: false
  publicEndpoint: http://localhost:8380/api/
  runningMode: full
  adminPort: 8381
  reverseProxyHost:
  blockedPaths: []        # emergency blocklist, e.g. [ /actuator ]

  admin:
    protected: true
    group: capi-admin
    mcp:                      # read-only, cluster-wide admin MCP server — see admin-mcp.md
      enabled: false
      port: 8390
      authorizationServer:
      consul:
        endpoint:
        token:
        meta: []
      advertiseAddress:
      peerTlsName:
      nodeTimeoutMs: 5000
      maxConcurrentCalls: 4
      history:
        intervalSeconds: 15
        retentionMinutes: 60

  matchOpenApiSpec:
    enabled: false
    exempt: []

  apiKeyStore:
    enabled: false

  rest:
    enabled: true
    port: 8380
    listeningAddress: 0.0.0.0
    contextPath: /api
    rejectDotSegments: false
    requireContextPath: false
    connectionRequestTimeout: 5000
    requestTimeout: 5000
    responseTimeout: 120000
    proxyPoolSize: 200
    proxyMaxPoolSize: 500

  websocket:
    enabled: false
    port: 8382
    listeningAddress: 0.0.0.0
    contextPath: /capi/*

  grpc:
    enabled: false
    port: 8384

  ssl:
    enabled: false
    keyStoreType: PKCS12
    path:
    password:

  trustStore:
    enabled: false
    path:
    encoded:
    password:

  consulCatalogDiscoverInterval: 60000
  consulHosts:
    - endpoint: http://localhost:8500
      token:
  consulStore:
    enabled: false
    endpoint: http://localhost:8500
    token:

  oauth2:
    enabled: false
    cookieName:
    keys:
      - http://localhost:8080/realms/capi/protocol/openid-connect/certs

  opa:
    enabled: false
    wasmBundleUrl:
    wasmBundleToken:
    wasmBundlePollIntervalSeconds: 60
    wasmPoolSize: 10

  traces:
    enabled: false
    serviceName: capi
    endpoint: http://localhost:4318
    extraMetadataPrefix:
    traceSubject: false

  corsEnabled: false
  allowedOrigins: []
  allowedHeaders:
    - Origin
    - Accept
    - X-Requested-With
    - Content-Type
    - Access-Control-Request-Method
    - Authorization

  loggingTraces:
    enabled: false
    tenant: capi
    appName: capi
    appEnvironment: dev
    destination: localhost:5444
    filePath: /var/log/capi/capi.log

  accessLogs:
    enabled: false
    tenant: capi
    service: capi
    destination: localhost:5444
    filePath: /var/log/capi/capi-access.log
    logSubject: false

  throttle:
    enabled: false
    kubernetesNamespace:
    kubernetesServiceName:
```

## Fields

### General

| Field | Default | Description |
|-------|---------|-------------|
| `version` | — | CAPI version identifier (informational). |
| `instanceName` | — (`default` in the shipped config) | Name of this CAPI instance, matched against the `capi-instance` service metadata. **Must not contain a hyphen** — per-instance override keys are split at the first hyphen, so a hyphenated name silently voids every `capi-instance-<name>-<property>` override. See [Consul metadata](consul-metadata.md#multi-instance-targeting). |
| `strictToInstanceName` | `false` | Controls services that declare **no** instance metadata: `true` ignores them, `false` routes them on every instance. Has no effect on services that declare `capi-instance` or a `capi-instance-<name>-<property>` key — those are always matched by name. |
| `publicEndpoint` | — | The externally-reachable URL of this gateway. Used for OpenAPI spec URL rewriting. |
| `runningMode` | `full` | Service types to proxy: `full` (REST + WebSocket + SSE), `websocket`, or `sse`. |
| `adminPort` | `8381` | Port for the Admin API (health, metrics, routes). Bound on `0.0.0.0`. See [Admin listener](#admin-listener) for authentication. |
| `reverseProxyHost` | — | Override the `X-Forwarded-Host` header sent to upstream services. |
| `blockedPaths` | `[]` | **Emergency blocklist.** Requests whose path contains one of these segment sequences get `404` on the REST, WebSocket and WebDAV listeners, before any other check. Case-insensitive, whole segments, anywhere in the path. Read at startup only, so a change needs a restart. See [Security — Emergency path blocklist](security.md#emergency-path-blocklist). |

### Admin listener

Authentication on the `adminPort` listener.

```yaml
capi:
  admin:
    protected: true
    group: capi-admin
```

| Field | Default | Description |
|-------|---------|-------------|
| `admin.protected` | *unset* | Require a bearer token on every admin endpoint except `/info/health`. |
| `admin.group` | — | Subscription group the token must carry. **Required when `protected: true`.** |

`protected` is a nullable boolean, so "absent" and "explicitly false" are different states:

| Config | Behaviour |
|---|---|
| no `admin:` block | Unprotected, with a startup `WARN`. Pre-2.23 behaviour, so an upgrade never crash-loops. |
| `protected: true` + `group` | Protected — token required. |
| `protected: true`, no `group` | **CAPI refuses to start**, naming `admin.group`. Serving the listener open would contradict the stated intent. |
| `protected: false` | Unprotected, with a startup `WARN`. |

- The token is validated by the same `oauth2` key set as the data plane, and checked against the
  **`subscriptions` claim** — roles / `realm_access` are not consulted. So `oauth2.enabled` must be
  true for the check to ever pass.
- `/info/health` is the only exempt path: a liveness probe cannot carry a token, and a 401 there
  would pull the instance out of rotation. **`/info/metrics` is not exempt** — a Prometheus scrape
  must send a token.
- Codes: **401** for a missing or unparseable token, **403** for a valid token in the wrong group.
- **Trust-store writes ignore the opt-out.** `PUT /info/truststore` and
  `DELETE /info/truststore/{alias}` return **403** on an unprotected listener whatever `protected`
  says: a certificate added there is pushed to Consul KV and reloaded by every instance in the
  cluster, so it is a fleet-wide MITM primitive. Reads are unaffected. See
  [Admin API — Truststore](admin-api.md#truststore).
- Enforced by one wrapper around the path handler, not per endpoint, so a new admin endpoint is
  protected by default.

### Admin MCP server

A read-only MCP server over the Admin API, cluster-wide: the node an agent connects to fans out to
every CAPI node with the same `instanceName`. Full guide: [Admin MCP Server](admin-mcp.md).

| Field | Default | Description |
|-------|---------|-------------|
| `admin.mcp.enabled` | `false` | Start the listener, register this node in Consul as `capi-admin` and keep the in-memory metrics history. Requires `admin.protected: true` + `admin.group` — **CAPI refuses to start otherwise.** |
| `admin.mcp.port` | `8390` | Listening port (`POST /mcp`, `GET /.well-known/oauth-protected-resource`). |
| `admin.mcp.authorizationServer` | — | The one issuer allowed to authorize agents: the token's `iss` must equal it, and it is the only issuer advertised in the RFC 9728 metadata. Unset = any issuer in `oauth2.keys` (startup warning). |
| `admin.mcp.consul.endpoint` | — | **Required when enabled.** The Consul this node registers in and finds its peers in. Never one of `consulHosts` implicitly. |
| `admin.mcp.consul.token` | — | ACL token with `service:write` on `capi-admin`. |
| `admin.mcp.consul.meta` | `[]` | Extra registration metadata — a map, or a list of `key: value` entries. `capi-cluster`, `capi-version`, `admin-scheme`, `mcp-port` are reserved. |
| `admin.mcp.advertiseAddress` | this host's address | Address peers use to reach this node's `adminPort`. Set it behind NAT or port mappings. |
| `admin.mcp.peerTlsName` | — | HTTPS admin only: the DNS name in the admin certificate, verified instead of the peer's IP. |
| `admin.mcp.nodeTimeoutMs` | `5000` | Per-node fan-out timeout. |
| `admin.mcp.maxConcurrentCalls` | `4` | `tools/call` in flight per node; excess calls are refused, not queued. |
| `admin.mcp.history.intervalSeconds` | `15` | Metrics sampling interval for the metrics tools and `/info/metrics/history`. |
| `admin.mcp.history.retentionMinutes` | `60` | Metrics history kept in memory per node. |

`capi-admin` is a **reserved Consul service name**: CAPI never routes it.

### OpenAPI spec identity

Governance check binding a fetched spec to the service that declared it.

```yaml
capi:
  matchOpenApiSpec:
    enabled: false
    exempt:
      - legacy-service
```

| Field | Default | Description |
|-------|---------|-------------|
| `matchOpenApiSpec.enabled` | `false` | Hold a service out of routing when its spec does not identify it. |
| `matchOpenApiSpec.exempt` | — | Consul service **names** that keep routing while enforcing. |

The rule: the fetched spec's `info.title` must equal the Consul service **name** exactly (trimmed, no
case or separator folding) and `info.version` must be non-blank. Matched on name rather than
`name:group`, since one spec legitimately describes an API registered into several groups.

**The verdict is computed on every discovery cycle whether or not `enabled` is true**, and published
at [`GET /info/spec-compliance`](admin-api.md#spec-compliance). That is the migration instrument:
watch `nonCompliant` reach zero (`safeToEnable: true`), then turn the switch on. Nothing is logged
while it is off, so enabling the report cannot make an existing deployment noisier.

While enforcing, a non-compliant service is listed in `/info/invalid-services` with reason
`OPENAPI_IDENTITY_MISMATCH` — the same handling as an unparseable spec. It is deliberately not routed
spec-less, which would silently disable its operation-security gate.

`exempt` is operator config rather than ServiceMeta on purpose: an exemption a service owner could
grant themselves is not governance. Exempt services stay listed with their mismatch, so the debt
remains visible, and they do not block `safeToEnable`.

Distinct from the per-service `match-openapi-version` metadata key, which guards the rolling-deploy
race (a new pod bumps `version` while the load balancer still serves the spec from an old pod). This
checks identity; that checks staleness. Both can be on.

### API key store

```yaml
capi:
  apiKeyStore:
    enabled: false
```

| Field | Default | Description |
|-------|---------|-------------|
| `apiKeyStore.enabled` | `false` | Enable the API-key gate, with keys held in Consul KV. Services opt in with the `api-key` metadata key. |

Keys are re-read from Consul KV every `consulCatalogDiscoverInterval`. Removing a service's entry revokes its keys,
including the last entry under the prefix (Consul then answers `404`, which before 2.25.8 left every
cached key valid until a restart). An entry that cannot be parsed keeps that service's previous keys
and is logged, without holding back the other services. A Consul error (`403`, `5xx`, unreachable)
keeps the cached keys, since it says nothing about them.

### REST

| Field | Default | Description |
|-------|---------|-------------|
| `rest.enabled` | `true` | Enable the REST gateway. |
| `rest.port` | `8380` | Listening port. |
| `rest.listeningAddress` | `0.0.0.0` | Bind address. |
| `rest.contextPath` | `/api` | Base path for all REST routes. |
| `rest.rejectDotSegments` | `false` | Refuse a request whose path contains a `.` or `..` **segment** (path parameters ignored, so `..;` counts) with `400`. While false the request is forwarded exactly as before and only counted, via `capi_dot_segment_requests_total{action="observed"}` — watch that stay at zero on real traffic, then turn it on. Segment-wise, so ordinary paths like `/range/1..10` or `/report..pdf` are unaffected. See [Security](security.md#path-handling). |
| `rest.requireContextPath` | `false` | Only route requests under `rest.contextPath`. While false, `/orders/v1/x` reaches the same backend as `/api/orders/v1/x`, so a rule in front of CAPI (NGINX, WAF) or a dashboard matching `/api/...` does not see that call; OPA always sees the `/api/...` form either way. When true, the unprefixed form gets the `404` of an unknown route (CORS preflights included). A call that reaches a route without the prefix is counted in `capi_context_path_total{action="observed"|"rejected"}`; unknown paths are not. `/health` is unaffected. |
| `rest.connectionRequestTimeout` | `5000` | Time (ms) to obtain a connection from the pool. |
| `rest.requestTimeout` | `5000` | Total request timeout (ms). |
| `rest.maxRequestSize` | `-1` | Largest request body, in bytes; `-1` means unlimited. **Pinned explicitly rather than inherited:** Undertow changed its own `DEFAULT_MAX_ENTITY_SIZE` from unlimited to 2 MiB in 2.3.21, so 2.23–2.23.3 silently rejected every body over 2 MiB with `400 Bad Request`, streamed proxy bodies included. The default restores pre-2.23 behaviour. If you set a bound, raise `rest.responseTimeout` to match what that size needs at your clients' real throughput — `maxRequestTime` is a wall-clock watchdog that covers the upload, so a large body on a slow link fails with `504` instead. |
| `rest.responseTimeout` | `120000` | Time (ms) to wait for a response from the backend. |
| `rest.proxyPoolSize` | `200` | Core size of the proxy connection pool. Controls how many concurrent backend connections can be maintained. |
| `rest.proxyMaxPoolSize` | `500` | Maximum proxy connection pool size. |

### WebSocket

| Field | Default | Description |
|-------|---------|-------------|
| `websocket.enabled` | `false` | Enable the WebSocket/SSE gateway. |
| `websocket.port` | `8382` | Listening port. |
| `websocket.listeningAddress` | `0.0.0.0` | Bind address. |
| `websocket.contextPath` | `/api/*` | Path pattern for WebSocket routes. |
| `websocket.enforceOriginCheck` | `false` | Refuse a WebSocket upgrade whose `Origin` is not allowlisted, guarding cross-site WebSocket hijacking. Shares the CORS allowlist (`allowedOrigins` + per-service `allowed-origins`). A request with **no** `Origin` is always allowed, since browsers always send one and its absence means a non-browser client. While false the upgrade proceeds and is only counted, via `capi_websocket_origin_total{action="observed"}`. See [Security](security.md#websocket-origins). |

### gRPC

| Field | Default | Description |
|-------|---------|-------------|
| `grpc.enabled` | `false` | Enable the gRPC Gateway (HTTP/2 reverse proxy). |
| `grpc.port` | `8384` | Listening port. |
| `grpc.maxRequestSize` | `-1` | Largest request body, in bytes; `-1` unlimited. Same Undertow default change as `rest.maxRequestSize`. |

See [gRPC Gateway](grpc-gateway.md) for details on header-based routing and service registration.

### WebDAV

| Field | Default | Description |
|-------|---------|-------------|
| `webdav.enabled` | `false` | Enable the WebDAV (RFC 4918) gateway. |
| `webdav.port` | `8385` | Listening port. No context path — requests go to `/{service}/{group}/...`. |
| `webdav.routing` | `both` | `host` resolves a service by its `webdav-host` metadata, `path` by `/{service}/{group}`, `both` tries host first. |
| `webdav.maxRequestSize` | `-1` | Largest body in bytes; `-1` unlimited, because a large `PUT` is the normal case for WebDAV. |
| `webdav.maxRequestTime` | `3600000` | Wall-clock budget (ms). Far larger than the REST default: a REST-scale timeout would kill a large upload mid-flight. |
| `webdav.maxDepth` | `1` | Largest `Depth` accepted. `Depth: infinity` is an amplification lever, but some sync clients use it legitimately, so this is **observed only** unless enforced — watch `capi_webdav_depth_total{action="observed"}` first. |
| `webdav.enforceMaxDepth` | `false` | Refuse a `Depth` above `maxDepth` with `403`. |
| `webdav.sessionPathPrefix` | `/s/` | Path segment carrying a session id — the only supported authentication. A query string reaches only the first request; a WebDAV client drops it when deriving a parent-collection URL, but keeps the path. |
| `webdav.sessionTtlSeconds` | `3600` | Session lifetime. Keep at or below the access token's own lifetime. |
| `webdav.maxSessions` | `10000` | Concurrent sessions; cluster-wide when distributed. |
| `webdav.distributedSessions` | `false` | Share tickets and sessions over Hazelcast. **Required with more than one node**: a ticket is minted by the web application and redeemed by the document client, so with local stores the halves land on different nodes. |
| `webdav.ticket.enabled` | `false` | Enable the minting endpoint (`POST` only, bearer-authenticated, token validated before issuing). |
| `webdav.ticket.path` | `/.capi/ticket` | Where sessions are minted. |

A missing credential returns `401` with a plain `WWW-Authenticate: Bearer`; an authenticated caller who
is not permitted gets `403`. Richer challenges were tried against a real Office client and made things
worse — see [WebDAV Gateway](webdav-gateway.md).

See [WebDAV Gateway](webdav-gateway.md) for routing modes, registration examples and the
multi-instance shared-state rule.

### SSL

| Field | Default | Description |
|-------|---------|-------------|
| `ssl.enabled` | `false` | Enable TLS termination on all listeners. |
| `ssl.keyStoreType` | `PKCS12` | Keystore format. |
| `ssl.path` | — | Path to the keystore file. |
| `ssl.password` | — | Keystore password. |

### Truststore

| Field | Default | Description |
|-------|---------|-------------|
| `trustStore.enabled` | `false` | Enable a custom truststore for upstream connections. |
| `trustStore.path` | — | Path to the truststore file. |
| `trustStore.encoded` | — | Base64-encoded truststore content (alternative to path). |
| `trustStore.password` | — | Truststore password. |

### Consul

| Field | Default | Description |
|-------|---------|-------------|
| `consulCatalogDiscoverInterval` | `60000` | Interval (ms) between Consul catalog polls. |
| `consulHosts[].endpoint` | — | Consul agent HTTP endpoint (e.g. `http://consul:8500`). Multiple hosts supported. |
| `consulHosts[].token` | — | Consul ACL token for this host. |
| `consulStore.enabled` | `false` | Enable Consul KV store integration. |
| `consulStore.endpoint` | — | Consul KV store endpoint. |
| `consulStore.token` | — | Consul KV store token. |

### OAuth2

| Field | Default | Description |
|-------|---------|-------------|
| `oauth2.enabled` | `false` | Enable OAuth2/OIDC token validation. |
| `oauth2.cookieName` | — | Cookie name to extract tokens from (for browser clients). |
| `oauth2.keys` | — | List of JWKS endpoint URLs. Multiple providers supported. |
| `oauth2.keysRefreshInterval` | `300000` | How often (ms) the keys are re-fetched in the background. A token naming a key id CAPI does not hold also triggers a refresh, at most once every 30 s per endpoint; that token is refused and the next one is accepted, since verification never waits on the identity provider. A failed fetch keeps the current keys. `0` fetches the keys once at startup only (the behaviour before 2.25.8, when a rotated key was refused and a removed one stayed trusted until a restart). |
| `oauth2.issuers` | — | Accepted `iss` values. Unset or empty accepts any token signed by a key in `oauth2.keys`. |
| `oauth2.audiences` | — | Accepted `aud` values: a token's `aud` must hold at least one. Unset or empty accepts any audience. Setting it refuses tokens issued for other clients and ID tokens; with Keycloak, add an audience mapper for CAPI's client id first. |

See [Security](security.md) for details.

### OPA

| Field | Default | Description |
|-------|---------|-------------|
| `opa.enabled` | `false` | Enable OPA authorization. |
| `opa.wasmBundleUrl` | — | URL of the `.tar.gz` Wasm policy bundle, re-fetched on ETag change. |
| `opa.wasmBundleToken` | — | Optional bearer token for the bundle server. |
| `opa.wasmBundlePollIntervalSeconds` | `60` | Bundle poll interval. |
| `opa.wasmPoolSize` | `10` | Size of the shared policy-instance pool. |

> **`opa.endpoint` does not exist.** This page previously listed it. CAPI evaluates Rego compiled to
> WebAssembly in-process and has no HTTP OPA mode; setting `endpoint` makes CAPI **fail to start**,
> because unknown configuration properties are rejected rather than ignored.

See [Security](security.md) for details.

### Tracing

| Field | Default | Description |
|-------|---------|-------------|
| `traces.enabled` | `false` | Enable OpenTelemetry distributed tracing. |
| `traces.serviceName` | `capi` | Service name reported in traces. |
| `traces.endpoint` | — | OTLP HTTP endpoint (e.g. `http://otel-collector:4318`). |
| `traces.extraMetadataPrefix` | — | Prefix for extracting extra service metadata from Consul into trace attributes. |
| `traces.traceSubject` | `false` | Record the token's `sub` on the REST span as `capi.token.requester.subject`. Only when an authorization gate **verified** the token for that request — never for an unsecured or API-key-only service or a refused request, so a forged token cannot put a name in a trace. Off by default because `sub` identifies a person: check that your trace retention allows it. |

Each REST span also records where the request came from, with the same values as the
access log: `client.address` (the leftmost `X-Forwarded-For` entry, else the connection address),
`network.peer.address` (the connection address),
`capi.incoming.request.forwarded_for` (the whole chain, as an array), `capi.incoming.request.original.ip`
(the leftmost entry, kept for existing dashboards), `user_agent.original`, `http.request.body.size` (the
declared `Content-Length`) and `http.response.body.size`.

CAPI sends the backend its span as the parent, in the W3C `traceparent` (and `tracestate`) header, so the
backend can log the same trace id as CAPI's access log (`trace_id`) and join the trace. When the caller
already sends a valid `traceparent`, CAPI's span continues that trace instead of starting a new one, and
the backend receives CAPI's span as its parent. With tracing off, CAPI does not touch these headers.

### CORS

| Field | Default | Description |
|-------|---------|-------------|
| `corsEnabled` | `false` | **Master switch.** While false CAPI sends no CORS header at all, and both `allowedOrigins` and any per-service `allowed-origins` metadata are ignored. |
| `allowedOrigins` | — (**deny all**) | Gateway-wide fallback list of origins allowed CORS headers. Exact match on scheme+host+port. `["*"]` sends the literal wildcard and never credentials. Applies only to services that declare no `allowed-origins` of their own. |
| `allowedHeaders` | — | List of allowed request headers (preflight `Access-Control-Allow-Headers`). |

> **Changed in 2.23.** `corsEnabled` was previously reporting-only — it appeared in `/info/capi` but
> gated nothing, so a config reading `corsEnabled: false` still served
> `Access-Control-Allow-Origin` reflecting whatever `Origin` the caller sent, together with
> `Access-Control-Allow-Credentials: true`. It is now enforced, and origins must be allowlisted.
> A browser client calling CAPI cross-origin will stop working until its origin is listed.

See [Security](security.md) for details.

### Logging

| Field | Default | Description |
|-------|---------|-------------|
| `loggingTraces.enabled` | `false` | Enable structured log forwarding. |
| `loggingTraces.tenant` | — | Tenant identifier in logs. |
| `loggingTraces.appName` | — | Application name in logs. |
| `loggingTraces.appEnvironment` | — | Environment label (dev, staging, prod). |
| `loggingTraces.destination` | — | Remote log destination (host:port). |
| `loggingTraces.filePath` | — | Path for rolling app log file (e.g. `/var/log/capi/capi.log`). Rotation: 100MB per file, 30 days, 3GB cap. |
| `accessLogs.enabled` | `false` | Enable access log forwarding. |
| `accessLogs.tenant` | — | Tenant identifier. |
| `accessLogs.service` | — | Service identifier. |
| `accessLogs.destination` | — | Remote log destination (host:port). |
| `accessLogs.filePath` | — | Path for rolling access log file (e.g. `/var/log/capi/capi-access.log`). Rotation: 100MB per file, 30 days, 3GB cap. |
| `accessLogs.logSubject` | `false` | Add the token's `sub` to each REST and WebSocket access-log entry as `user_subject`. Only when an authorization gate **verified** the token for that request, as for `traces.traceSubject`. Off by default because `sub` identifies a person: check that your log retention allows it. |

Each REST and WebSocket access-log entry keeps its plain-text line, `VERB PATH STATUS Nms IP`, with these fields:
`http_method`, `http_path`, `http_status`, `duration_ms` and `client_ip` (the leftmost `X-Forwarded-For`
entry, else the connection address). The JSON document also carries the following, each only when it has a value:

| Field | Content |
|-------|---------|
| `trace_id` | The OpenTelemetry trace id of the request, when tracing is on. |
| `user_agent` | The `User-Agent` header, cut at 512 characters. Set by the caller. |
| `forwarded_for` | The `X-Forwarded-For` chain as CAPI received it, oldest hop first, as one string (`a, b`). |
| `peer` | The address of the connection CAPI accepted: the last hop (load balancer, proxy) or the client when nothing is in between. |
| `request_bytes` | The declared `Content-Length`. Absent for a body sent without one (chunked). |
| `response_bytes` | Bytes CAPI sent to the client. |
| `user_subject` | The verified token's `sub`, with `logSubject` on. |

The query string is not logged.

### Throttling

| Field | Default | Description |
|-------|---------|-------------|
| `throttle.enabled` | `false` | Enable distributed rate limiting via Hazelcast. |
| `throttle.kubernetesServiceName` | — | Kubernetes Service name for Hazelcast pod discovery. If empty, multicast is used. |
| `throttle.kubernetesNamespace` | — | Kubernetes namespace for Hazelcast discovery. Defaults to the pod's own namespace. |

Per-service throttle settings are configured via Consul metadata. See [Service Registration](consul-metadata.md) for details.

### MCP

| Field | Default | Description |
|-------|---------|-------------|
| `mcp.enabled` | `false` | Enable the MCP Gateway. |
| `mcp.port` | `8383` | Listening port. |
| `mcp.sessionTtl` | `1800000` | MCP session TTL (ms). Sessions are evicted on inactivity. **Only applies to `2025-03-26` clients** — protocol revision `2026-07-28` is stateless and mints no sessions. |
| `mcp.maxRequestSize` | `1048576` | Largest JSON-RPC request body, in bytes. Enforced by Undertow before the handler runs. The body is buffered whole **before the request is authenticated**, so leaving it unbounded let a single unauthenticated POST exhaust the heap. |
| `mcp.maxSessions` | `10000` | Cap on concurrent sessions. Sessions live for `sessionTtl`, so without a cap a client can mint them faster than they expire; past the cap `initialize` returns `503`. |
| `mcp.toolCallTimeout` | `30000` | Per-tool-call backend timeout (ms). Overridable per tool via Consul metadata. |
| `mcp.circuitBreakerCooldownMs` | `30000` | Cooldown (ms) before re-trying a failed backend in the per-tool load balancer. |
| `mcp.mcpServerDiscoveryTimeoutMs` | `10000` | Timeout (ms) for the JSON-RPC `initialize` + `tools/list` probe used to discover tools from upstream MCP servers. |
| `mcp.authorizationServers` | — (derived) | Issuer URLs advertised as `authorization_servers` in the RFC 9728 protected-resource metadata served at `/.well-known/oauth-protected-resource` on the MCP port. When unset, derived from `oauth2.keys` by trimming the usual JWKS suffixes (covers Keycloak, Okta, Entra and plain `/.well-known/jwks.json`). Set explicitly if your provider uses a different layout. |
| `mcp.observability.genAi.enabled` | `false` | Emit OpenTelemetry GenAI semconv spans (`gen_ai.system=mcp`, `gen_ai.operation.name`, `gen_ai.tool.name`, `capi.outcome`, …) for every MCP request. Requires `traces.enabled: true`. See [MCP Gateway → Observability](mcp-gateway.md#observability-opentelemetry-genai) for the full attribute list and span model. |

See [MCP Gateway](mcp-gateway.md) for the full design, wire protocol and Consul metadata extensions.
Not to be confused with the [Admin MCP server](#admin-mcp-server) (`admin.mcp.*`), which exposes CAPI itself to operators.

## Ports Summary

| Port | Description | Config Key |
|------|-------------|------------|
| 8380 | REST gateway | `capi.rest.port` |
| 8381 | Admin API | `capi.adminPort` |
| 8382 | WebSocket/SSE gateway | `capi.websocket.port` |
| 8383 | MCP Gateway | `capi.mcp.port` |
| 8384 | gRPC Gateway | `capi.grpc.port` |
| 8385 | WebDAV Gateway | `capi.webdav.port` |
| 8390 | Admin MCP server | `capi.admin.mcp.port` |

## Reverse Proxy Headers

CAPI sets the following headers on proxied requests (REST, WebSocket, WebDAV and gRPC):

| Header | Value |
|--------|-------|
| `X-Forwarded-For` | The chain the request arrived with, with CAPI's direct peer appended: `client, proxy1, …, peer`. Without an inbound header, just the peer |
| `X-Forwarded-Proto` | The scheme of `publicEndpoint` when it is set, otherwise the scheme the request arrived with |
| `X-Forwarded-Host` | Original client host (or `reverseProxyHost` if configured) |
| `X-Forwarded-Prefix` | Service context path prefix, when `reverseProxyHost` is configured |

Inbound `X-Forwarded-Server` and `X-Forwarded-Port` are removed, not passed on.

The leftmost `X-Forwarded-For` entries are whatever the hops before CAPI wrote, and a client
calling CAPI directly can put any value there. A backend should take the client address from the
right: skip the entries added by proxies it trusts (CAPI, then your load balancer) and use the
next one.
