# Service Registration and Consul Metadata

This guide walks through registering a service with CAPI via Consul, from the simplest case to advanced configurations.

## How CAPI Discovers Services

CAPI polls the Consul catalog at a configurable interval (`consulCatalogDiscoverInterval`, default 60s). For each service it finds, it reads the service metadata (`ServiceMeta`) and automatically creates, updates, or removes routes.

Services do **not** need any CAPI-specific code. CAPI reads metadata from Consul and builds routes accordingly.

Two service names are reserved and never routed: `consul` and `capi-admin` (the registrations of
CAPI's own nodes for the [Admin MCP server](admin-mcp.md)). A backend registered under either name
is ignored.

## User Journey

### 1. Register a Simple REST Service

The only mandatory metadata CAPI needs is `group`. Optionally, set `root-context` to specify the backend path prefix (defaults to `/`).

Register a service in Consul via the HTTP API:

```bash
curl -X PUT http://localhost:8500/v1/agent/service/register \
  -H "Content-Type: application/json" \
  -d '{
    "Name": "order-service",
    "Port": 8080,
    "Address": "10.0.0.10",
    "Meta": {
      "group": "v1",
      "root-context": "/orders",
      "scheme": "http"
    }
  }'
```

CAPI creates a route at:
```
GET http://<capi-host>:8380/api/order-service/v1/orders/**
```

The route ID becomes `order-service:v1`. Requests to CAPI are proxied to `http://10.0.0.10:8080/orders/**`.

Verify the route was created:

```bash
curl http://localhost:8381/info/routes
```

### 2. Add Multiple Instances (Load Balancing)

Register more instances of the same service with the same `Name` and `group`:

```bash
curl -X PUT http://localhost:8500/v1/agent/service/register \
  -H "Content-Type: application/json" \
  -d '{
    "ID": "order-service-2",
    "Name": "order-service",
    "Port": 8080,
    "Address": "10.0.0.11",
    "Meta": {
      "group": "v1",
      "root-context": "/orders",
      "scheme": "http"
    }
  }'
```

CAPI automatically enables **Round Robin load balancing** and **Failover** when more than one instance is registered.

### 3. Secure with OAuth2

Add `secured: true` to require authorization on every request, and `subscription-group` to say who
is authorized — the token's `subscriptions` claim must contain it:

```bash
curl -X PUT http://localhost:8500/v1/agent/service/register \
  -H "Content-Type: application/json" \
  -d '{
    "Name": "order-service",
    "Port": 8080,
    "Address": "10.0.0.10",
    "Meta": {
      "group": "v1",
      "root-context": "/orders",
      "scheme": "http",
      "secured": "true",
      "subscription-group": "orders-consumers"
    }
  }'
```

CAPI validates the token against the JWKS endpoints configured in `capi.oauth2.keys`, then checks the
group. **A `secured` service needs a `subscription-group`, an `opa-rego`, or both** — with neither,
every call is refused with `403`, because there is nothing to authorize the caller against. See
[Security — Authorization rules](security.md#authorization-rules) for the full table, including how an
OpenAPI spec makes individual operations anonymous on a service that is not `secured`.

Test the secured endpoint:

```bash
# Without token - returns 401
curl -i http://localhost:8380/api/order-service/v1/orders

# With a token outside the group - returns 403

# With a token in the group - proxied to backend
curl -H "Authorization: Bearer <token>" \
  http://localhost:8380/api/order-service/v1/orders
```

### 4. Add OPA Authorization

For fine-grained authorization (e.g. role-based access), add an OPA Rego policy:

```bash
curl -X PUT http://localhost:8500/v1/agent/service/register \
  -H "Content-Type: application/json" \
  -d '{
    "Name": "order-service",
    "Port": 8080,
    "Address": "10.0.0.10",
    "Meta": {
      "group": "v1",
      "root-context": "/orders",
      "scheme": "http",
      "secured": "true",
      "opa-rego": "capi/order_policy"
    }
  }'
```

CAPI evaluates the policy in-process and enforces the decision. `opa-rego` protects the service even
without `secured: true`; with a `subscription-group` as well, the caller must pass both. See
[Security](security.md) for policy details.

### 5. Enable Throttling

Rate-limit a service by declaring throttle metadata:

```bash
curl -X PUT http://localhost:8500/v1/agent/service/register \
  -H "Content-Type: application/json" \
  -d '{
    "Name": "order-service",
    "Port": 8080,
    "Address": "10.0.0.10",
    "Meta": {
      "group": "v1",
      "root-context": "/orders",
      "scheme": "http",
      "throttle": "true",
      "throttleTotalCalls": "100",
      "throttleDuration": "60000"
    }
  }'
```

This allows 100 calls per 60 seconds. Throttle state is distributed across all CAPI instances via Hazelcast. CAPI must have `capi.throttle.enabled: true` in its configuration.

### 6. Expose OpenAPI Spec

If your service has an OpenAPI endpoint, CAPI can fetch it at registration time and re-publish it to API consumers:

```bash
curl -X PUT http://localhost:8500/v1/agent/service/register \
  -H "Content-Type: application/json" \
  -d '{
    "Name": "order-service",
    "Port": 8080,
    "Address": "10.0.0.10",
    "Meta": {
      "group": "v1",
      "root-context": "/orders",
      "scheme": "http",
      "open-api": "http://10.0.0.10:8080/v3/api-docs",
      "expose-open-api-definition": "true"
    }
  }'
```

Consumers retrieve the spec on the main gateway port (default `8380`), outside the configured `contextPath`:

```bash
curl http://localhost:8380/definitions/openapi/order-service:v1
```

CAPI returns the upstream spec with `servers[0].url` rewritten to point at the gateway and `info.title` / `info.description` replaced with CAPI-generated values. Without `expose-open-api-definition: "true"`, the endpoint returns `404`.

Add `"secure-open-api-definition": "true"` to require a Bearer token whose claims include the service's `subscription-group`. Missing or unauthorized tokens also return `404` (the endpoint is silent about whether the service exists when secured).

> Operators can also inspect any cached spec — regardless of the opt-in flag — via the admin-port endpoint at `http://localhost:8381/info/openapi/<service-id>`. That endpoint is unauthenticated and intended for diagnostics, not for client traffic.

### 7. Register a WebSocket Service

```bash
curl -X PUT http://localhost:8500/v1/agent/service/register \
  -H "Content-Type: application/json" \
  -d '{
    "Name": "chat-service",
    "Port": 9090,
    "Address": "10.0.0.20",
    "Meta": {
      "group": "v1",
      "root-context": "/chat",
      "scheme": "ws",
      "type": "websocket"
    }
  }'
```

CAPI routes WebSocket connections through the WebSocket port (default 8382). CAPI must have `capi.websocket.enabled: true`.

### 8. Register an SSE Service

```bash
curl -X PUT http://localhost:8500/v1/agent/service/register \
  -H "Content-Type: application/json" \
  -d '{
    "Name": "notifications",
    "Port": 9091,
    "Address": "10.0.0.30",
    "Meta": {
      "group": "v1",
      "root-context": "/events",
      "scheme": "http",
      "type": "sse"
    }
  }'
```

SSE services are handled on the WebSocket port. CAPI must have `capi.websocket.enabled: true` and `runningMode` set to `full` or `sse`.

### 9. Target a Specific CAPI Instance

When running multiple CAPI instances with different `instanceName` values, target a service to a specific instance:

```bash
curl -X PUT http://localhost:8500/v1/agent/service/register \
  -H "Content-Type: application/json" \
  -d '{
    "Name": "order-service",
    "Port": 8080,
    "Address": "10.0.0.10",
    "Meta": {
      "group": "v1",
      "root-context": "/orders",
      "scheme": "http",
      "capi-instance": "production"
    }
  }'
```

Only the CAPI instance with `instanceName: production` will create a route for this service.

`strictToInstanceName` (default `false`) decides what happens to services that declare **no** instance metadata at all: `false` means every CAPI instance routes them, `true` means none do. It has no effect once a service declares `capi-instance` or any `capi-instance-*` key.

#### Multi-Instance Targeting

A single registration can target several CAPI instances and give each one different settings.
The overrides are **flat metadata keys**, one per property:

```
capi-instance-<instanceName>-<property>
```

```bash
curl -X PUT http://localhost:8500/v1/agent/service/register \
  -H "Content-Type: application/json" \
  -d '{
    "Name": "order-service",
    "Port": 8080,
    "Address": "10.0.0.10",
    "Meta": {
      "group": "v1",
      "root-context": "/orders",
      "scheme": "http",
      "capi-instance-production-secured": "true",
      "capi-instance-staging-secured": "false"
    }
  }'
```

Both instances route the service; `production` requires a token, `staging` does not.

**Supported properties**

| Property | Example key | Effect |
|---|---|---|
| `secured` | `capi-instance-production-secured` | OAuth2 requirement for this instance only. |
| `scheme` | `capi-instance-production-scheme` | Protocol used to reach the backend. |
| `open-api` | `capi-instance-production-open-api` | A different OpenAPI spec URL for this instance. |

> The endpoint is validated before CAPI fetches it: link-local (cloud metadata) is always refused,
> and loopback unless `capi.openApi.allowLocalSpecEndpoints` is set. Private addresses are allowed.
> See [Security — OpenAPI spec endpoints](security.md#openapi-spec-endpoints).

| `ignore-open-api` | `capi-instance-staging-ignore-open-api` | Drop the spec entirely for this instance. |
| `route-group-first` | `capi-instance-production-route-group-first` | Path order for this instance only. |
| `ingress` | `capi-instance-internal-ingress` | Point this instance at a **different backend**, e.g. an internal vs. external hostname. Port is derived from the scheme (`http`→80, `https`→443); arbitrary ports are not supported here. |
| `opa-rego` | `capi-instance-external-opa-rego` | The OPA policy this instance applies, replacing the top-level `opa-rego`. An empty value removes the policy on this instance. Since 2.25.2. |

Any other property name is **silently ignored** — there is no error and no log line. Note the
spelling is kebab-case (`route-group-first`, not `routeGroupFirst`).

**Rules worth knowing**

- **Declaring any `capi-instance-*` key acts as a whitelist.** Only the instances named in the keys
  route the service. A third CAPI instance not mentioned anywhere will not pick it up, regardless of
  `strictToInstanceName`.
- **A block only overrides the properties it names.** Anything it omits is inherited from the
  service's top-level metadata. `capi-instance-production-scheme: https` on its own leaves
  `secured` exactly as the top-level `secured` field declares it.
- **An instance with no block at all inherits everything.** In the combination
  `"capi-instance": "production"` plus `"capi-instance-staging-secured": "true"`, both instances
  route the service — but `production` has no block, so it uses the plain top-level `secured` value
  rather than any override.
- **Keep every registration of a service consistent.** When a service has multiple instances
  (several pods), declare the same `capi-instance-*` keys on all of them. The instance *filter* is
  evaluated per registration, but the override *values* are read from a single registration, so
  divergent metadata gives order-dependent results.

> ⚠️ **CAPI instance names must not contain a hyphen.**
> The key is split at the **first** hyphen after the `capi-instance-` prefix, so with an
> `instanceName` such as `order-prod` the key `capi-instance-order-prod-secured` is read as
> instance `order`, property `prod-secured` — which matches no known property and is **discarded
> without any error**. Every override for that instance silently does nothing.

> ⚠️ **Every `capi-instance-*` key must include a property suffix.**
> A bare `capi-instance-production` (with no `-<property>`) — for example an attempt to pass a JSON
> object as the value — cannot be parsed. Since 2.25.4 it is ignored and the service is listed
> under [`/info/invalid-services`](admin-api.md#invalid-services) as `CONSUL_INVALID_REGISTRATION`.
> The key still counts as a `capi-instance-*` key, so it still restricts the service to the
> instances named by **well-formed** keys: a service whose only such key is malformed is routed on
> no instance. Before 2.25.4 it raised an error that failed the service's lookup on every node,
> kept the nodes' health DOWN and stopped route cleanup. Earlier versions of this page documented
> such a JSON form; it was never supported. Use the flat keys shown above, or `capi-instance: <name>`
> to route on one instance only.

### 10. Control Route Path Order

By default, the route path is `/<service-name>/<group>`. To reverse it to `/<group>/<service-name>`:

```bash
curl -X PUT http://localhost:8500/v1/agent/service/register \
  -H "Content-Type: application/json" \
  -d '{
    "Name": "order-service",
    "Port": 8080,
    "Address": "10.0.0.10",
    "Meta": {
      "group": "v1",
      "root-context": "/orders",
      "scheme": "http",
      "route-group-first": "true"
    }
  }'
```

This creates a route at `/api/v1/order-service/orders/**` instead of `/api/order-service/v1/orders/**`.

### 11. Deregister a Service

```bash
curl -X PUT http://localhost:8500/v1/agent/service/deregister/order-service
```

CAPI automatically detects the removal on the next discovery cycle and removes the route.

### 12. Guard Against Stale Specs During a Rolling Deploy

**The problem.** Your service releases a new version and Helm rolls the pods one at a time:

1. The first new pod comes up and registers with `"version":"2.0.1"`.
2. CAPI sees the bump and re-fetches the OpenAPI spec.
3. But `open-api` points at a load-balanced URL, and most pods are still running the **old**
   release — so the fetch can be answered by one of them and return the **previous** spec.
4. CAPI caches that spec against version `2.0.1` and never tries again, because the version it
   recorded already matches what Consul advertises.

The result is a gateway serving `2.0.1` routes validated against the `2.0.0` definition, with
nothing in the logs to say so.

**The guard.** Set `match-openapi-version` and CAPI will additionally require the fetched spec's
`info.version` to equal the `version` metadata:

```bash
curl -X PUT http://localhost:8500/v1/agent/service/register \
  -d '{
    "Name": "order-service",
    "Address": "order-service.default.svc.cluster.local",
    "Port": 8080,
    "Meta": {
      "group": "v1",
      "open-api": "http://order-service.default.svc.cluster.local:8080/openapi.json",
      "version": "2.0.1",
      "match-openapi-version": "true"
    }
  }'
```

When the versions disagree, CAPI **keeps the previous spec and keeps routing** — it does not
take the service out of service. It simply declines to cache the mismatched definition and
retries on the next discovery cycle. Once every pod serves the new release, the fetch matches
and the spec updates. The rollout converges on its own.

**The contract you are accepting.** Your OpenAPI document's `info.version` must be kept in step
with the `version` metadata on every release:

```json
{ "openapi": "3.0.1", "info": { "title": "Order Service", "version": "2.0.1" } }
```

If the two drift apart, the service is **frozen on its current spec** — re-fetching, never
applying — until you correct one of them. This is why the flag is off by default: most services
never change `info.version`, and enabling it there would freeze them immediately.

**Watching it.** `GET /info/invalid-services` reports the mismatch with both values and how long
it has been failing:

```json
{
  "serviceId": "order-service:v1",
  "reason": "OPENAPI_VERSION_MISMATCH",
  "detail": "meta version 2.0.1, spec info.version 2.0.0 — keeping the previous spec, failing for 47s over 2 attempt(s)"
}
```

Read the age, not just the presence:

| Failing for | Meaning | Action |
|---|---|---|
| Seconds to a few minutes | A rolling deploy is in flight | None — it will converge |
| Hours | `match-openapi-version` is set but `info.version` is not maintained | Fix the spec or unset the flag |

After three consecutive mismatches CAPI backs the re-fetch off to once every five minutes, so a
misconfigured service does not keep hammering its own backend.

**When the check is skipped.** If `version` is not set, or the spec declares no `info.version`,
CAPI logs a warning and accepts the spec rather than freezing the service — a missing value is
treated as a configuration mistake, not as evidence of staleness.

## Complete Metadata Reference

### Required Fields

| Key | Description | Example |
|-----|-------------|---------|
| `group` | **(Mandatory)** Route group identifier. Combined with service name to form the route ID and route path (e.g. `order-service:v1`). Services registered without a `group` are ignored by CAPI. | `v1` |

### Routing

| Key | Default | Description |
|-----|---------|-------------|
| `root-context` | `/` | Backend path prefix. Requests are forwarded to this path on the upstream service. If not specified, CAPI forwards to `/`. |
| `scheme` | `http` | Protocol to use when connecting to the upstream service (`http`, `https`, `ws`, `wss`). |
| `type` | `rest` | Service type: `rest`, `websocket`, `sse`, `grpc`, or `webdav`. Each non-REST type is served on its own listener and must be enabled in configuration. |
| `webdav-host` | — | **WebDAV only.** Hostname that selects this service in host-routing mode. Absent means path routing. See [WebDAV Gateway](webdav-gateway.md). |
| `webdav-shared-state` | `false` | **WebDAV only.** Owner's assertion that every instance shares both storage and the lock database. **Required above one instance** — without it the service is not published and appears at `/info/invalid-services`. |
| `webdav-read-only` | `false` | **WebDAV only.** Accept only `GET`, `HEAD`, `OPTIONS` and `PROPFIND`; every other verb gets `403`. An allow-list since 2.26, so extension verbs that write (`ACL`, `BIND`, `MKCALENDAR`, …) are refused too. |
| `route-group-first` | `false` | When `true`, route path becomes `/<group>/<service>` instead of `/<service>/<group>`. |
| `keep-group` | `false` | When `true`, preserves the group segment in the path forwarded to the backend. |
| `state` | `PUBLISHED` | Service state. Only `PUBLISHED` services are routed. Set to other values to disable without deregistering. |
| `version` | — | **The explicit "reload me" signal.** Bump it and CAPI rebuilds this service's routes and re-fetches its OpenAPI spec, even when nothing else changed. Without a bump, CAPI keeps the cached definition — a same-URL spec change is *not* picked up on its own. |
| `last-update` | — | **A second "reload me" signal, independent of `version`.** When its value changes, CAPI reloads the service exactly as for a `version` bump: it rebuilds the routes, applies the new metadata and re-fetches the OpenAPI spec. Use it to push a metadata change (for example `allowed-origins`) when `version` must stay as it is, such as when `match-openapi-version` ties it to the spec's `info.version`. The value is opaque; CAPI only checks whether it changed. **It must be the same on every instance of the service:** set it once per deploy, from the pipeline, never per pod. CAPI reads metadata from the first instance Consul lists, so instances with different values would reload the service whenever that order changes. |

### Security

| Key | Default | Description |
|-----|---------|-------------|
| `secured` | `false` | When `true`, every call must be authorized: a valid OAuth2/OIDC Bearer token plus the service's `subscription-group` and/or `opa-rego`. With neither, every call is refused. When `false`, an OpenAPI spec decides per operation. See [Authorization rules](security.md#authorization-rules). |
| `subscription-group` | — | The token's `subscriptions` claim must contain this group (comma-separated for several). Applies on REST, WebSocket and gRPC. |
| `opa-rego` | — | OPA Rego policy path for fine-grained authorization (e.g. `capi/order_policy`). Protects the service even when `secured` is `false`. |
| `allowed-origins` | — | Comma-separated CORS origins for **this service only**. Replaces the gateway-wide `capi.allowedOrigins` for this service rather than adding to it; omit to inherit that list. Exact match on scheme+host+port. Requires `capi.corsEnabled: true` — the master switch overrides per-service origins. |

> **Read since 2.23.** This key was parsed off the service metadata but never consulted by any CORS
> logic, so registrations that set it had no effect. It is now enforced. Remember that a change to it
> only takes effect once the `version` (or `last-update`) meta changes, like any other metadata change.

### Throttling

| Key | Default | Description |
|-----|---------|-------------|
| `throttle` | `false` | Enable rate limiting for this service. |
| `throttleTotalCalls` | `-1` | Maximum number of calls allowed in the time window. |
| `throttleDuration` | `-1` | Time window in milliseconds. |
| `throttleGlobal` | `false` | When `true`, throttle state is shared across all CAPI instances. |
| `rateLimit` | `false` | Enable rate limiting flag. |

### OpenAPI

| Key | Default | Description |
|-----|---------|-------------|
| `open-api` | — | URL of the service's OpenAPI spec endpoint. Fetched at registration time, parsed, and cached in memory. |
| `expose-open-api-definition` | `false` | When `true`, the cached spec is published to consumers at `GET /definitions/openapi/<service-id>` on the main gateway port (outside `contextPath`). When `false`, that endpoint returns `404`. |
| `secure-open-api-definition` | `false` | When `true`, the public endpoint above requires a Bearer token whose claims include this service's `subscription-group`. Unauthorized requests get `404`, not `401`. |
| `match-openapi-version` | `false` | When `true`, a fetched spec is accepted only if its `info.version` equals the `version` metadata. Guards against caching a stale spec during a rolling deploy — see [Guarding against stale specs](#12-guard-against-stale-specs-during-a-rolling-deploy). **Opt-in: enabling it commits you to keeping `info.version` in step with `version`.** |

### MCP

| Key | Default | Description |
|-----|---------|-------------|
| `mcp-enabled` | `false` | Expose the service as an MCP tool provider via tag-defined tools (`mcp-tools`). |
| `mcp-tools` | — | Comma-separated list of tool names (used with `mcp-enabled`). |
| `mcp-tools-{name}-description` | — | Human-readable description for the tool, surfaced to LLM clients. |
| `mcp-tools-{name}-inputSchema` | `{"type":"object"}` | JSON Schema describing the tool's input. |
| `mcp-tools-{name}-timeout` | — | Per-tool override of the global `mcp-timeout`. |
| `mcp-toolPrefix` | — | Prefix applied to all exposed tool names from this service. |
| `mcp-streaming` | — | Comma-separated list of tool names that may emit SSE events. |
| `mcp-category` | — | Semantic classification, used as input to OPA policy. |
| `mcp-timeout` | — | Default tool execution timeout (ms) for this service. |
| `mcp-type` | `rest` | `rest` for synthetic tools or `server` to passthrough to an upstream MCP server. |
| `mcp-from-openapi` | `false` | When `true`, every operation in the service's `open-api` spec is auto-promoted to an MCP tool. Can be combined with `mcp-enabled` to selectively override entries. |
| `mcp-promote-include` | — | Comma-separated `operationId`s to include when auto-promoting. Empty means all. |
| `mcp-promote-exclude` | — | Comma-separated `operationId`s to exclude when auto-promoting. Applied after `mcp-promote-include`. |
| `mcp-tools-{name}-signature` | — | Base64-encoded signature over the canonical manifest of this tool. Verified against the public key identified by `mcp-tools-{name}-keyid`. Only consulted when `capi.mcp.signing.mode` is `warn` or `enforce`. |
| `mcp-tools-{name}-keyid` | — | Identifier of the signing public key (matches a Consul KV entry under `capi-mcp-trust-keys/<keyid>`). |
| `mcp-required-signed` | `false` | When `true` (and signing is in `enforce` mode), unsigned tools from this service are dropped. In `warn` mode they pass with a log line. |

See [MCP Gateway](mcp-gateway.md) for the full design, the `tools/list` / `tools/call` wire protocol, and worked examples (including OpenAPI auto-promotion and signed manifests).

### Instance Targeting

| Key | Default | Description |
|-----|---------|-------------|
| `capi-instance` | — | Target a specific CAPI instance by `instanceName`. |
| `namespace` | — | Parsed but **not used for instance targeting**. Only `capi-instance` (and the `capi-instance-<name>-<property>` keys) select a CAPI instance. |
| `capi-instance-<name>-<property>` | — | Per-instance override. One flat key per property — **not** a JSON object. See [Multi-Instance Targeting](#multi-instance-targeting) for the supported properties and the naming rules. |

### Timeouts

| Key | Default | Description |
|-----|---------|-------------|
| `response-timeout` | `-1` (uses global) | Maximum time in milliseconds to wait for the backend service to respond. When set to a value greater than `0`, overrides the global `rest.responseTimeout` from CAPI configuration. Use this to set shorter timeouts on fast services or longer timeouts on services that are expected to be slow. |

### Observability

| Key | Default | Description |
|-----|---------|-------------|
| `X-B3-TraceId` | `false` | When `true`, includes B3 trace IDs in error responses. |
| `ingress` | — | Ingress metadata (informational). |

### WebSocket / SSE

| Key | Default | Description |
|-----|---------|-------------|
| `allow-subscriptions` | `false` | Enable subscription functionality. |
