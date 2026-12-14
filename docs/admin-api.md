# Admin API

The Admin API runs on a dedicated port (default `8381`) and provides health checks, metrics, route inspection, and OpenAPI spec retrieval. It is separate from the main gateway traffic.

## Discovery Endpoint

```bash
curl http://localhost:8381/info
```

Returns links to all available admin endpoints:

```json
{
  "_links": {
    "metrics": { "href": "http://localhost:8381/info/metrics" },
    "metrics-history": { "href": "http://localhost:8381/info/metrics/history?minutes=15{&service}" },
    "health": { "href": "http://localhost:8381/info/health" },
    "capi": { "href": "http://localhost:8381/info/capi" },
    "routes": { "href": "http://localhost:8381/info/routes" },
    "invalid-services": { "href": "http://localhost:8381/info/invalid-services" },
    "openapi": { "href": "http://localhost:8381/info/openapi/{serviceId}" },
    "truststore": { "href": "http://localhost:8381/info/truststore" },
    "truststore-expired": { "href": "http://localhost:8381/info/truststore?expired=true" },
    "truststore-fetch": { "href": "http://localhost:8381/info/truststore/fetch", "method": "POST" },
    "spec-compliance": { "href": "http://localhost:8381/info/spec-compliance" },
    "wsroutes": { "href": "http://localhost:8381/info/wsroutes" },
    "mcp": { "href": "http://localhost:8381/info/mcp" },
    "mcp-tools": { "href": "http://localhost:8381/info/mcp/tools" },
    "mcp-sessions": { "href": "http://localhost:8381/info/mcp/sessions" }
  }
}
```

## Endpoints

### Health

```bash
curl http://localhost:8381/info/health
```

Returns `200` with `{"status":"UP"}` once the node has completed a discovery cycle in which every
Consul host's catalog was read and every service lookup could be made, or `503` with
`{"status":"DOWN"}` until then. It is a one-way latch: it does not go back to DOWN later. A service
whose registration CAPI cannot use does not keep the node DOWN; it is listed under
[`/info/invalid-services`](#invalid-services) instead.

Used as the Kubernetes **liveness probe** in the Helm chart.

There is also a readiness probe on the REST port:

```bash
curl http://localhost:8380/health
```

### Metrics

```bash
curl http://localhost:8381/info/metrics
```

Returns Prometheus-formatted metrics (`text/plain`). Configure your Prometheus scrape target to point at this endpoint.

CAPI tracks per-route request counters and standard JVM metrics, including GC pauses
(`jvm_gc_pause`), open and maximum file descriptors (`process_files_open_files`,
`process_files_max_files`) and process uptime.

> **Fixed in 2.25 — `jvm_gc_pause` was always empty.** The GC binder was closed right after being
> bound, which unregisters its listeners, so no pause was ever recorded. A GC dashboard that showed
> nothing before the upgrade was not showing a healthy GC.

| Metric | Labels | Meaning |
|---|---|---|
| `capi_requests_total` | `service`, `method`, `status`, `status_group` | Requests per route |
| `capi_request_duration` | `service`, `method` | Request latency |
| `capi_dot_segment_requests_total` | `service`, `action` | Requests whose path contained a `.`/`..` segment. `action` is `observed` (forwarded — `rest.rejectDotSegments` off) or `rejected` (400). See [Security — Path handling](security.md#path-handling). |

> **Changed in 2.23 — the `method` label is now bounded.** Undertow accepts arbitrary HTTP method
> tokens, and Micrometer keeps one time series per distinct label value for the life of the process,
> so tagging with the raw method let an unauthenticated caller grow the registry without limit. Any
> method outside `GET, POST, PUT, PATCH, DELETE, HEAD, OPTIONS, TRACE` is now recorded as `OTHER`.
> A dashboard or alert that filters on an unusual method label needs updating.

> Requests to a path that matches no route are answered `404` before they reach the metrics, so
> they do not appear in `capi_requests_total`. A service CAPI refused to route shows no traffic,
> not 404s — check [Invalid Services](#invalid-services).

### Metrics history

```bash
curl "http://localhost:8381/info/metrics/history?minutes=15"
curl "http://localhost:8381/info/metrics/history?minutes=60&service=order-service:v1"
```

This node's metrics over the last `minutes`, computed from a short **in-memory** history — what the
[Admin MCP server](admin-mcp.md#metrics-history)'s metrics tools read from every node. Available
only with `admin.mcp.enabled`; otherwise `404`.

| Query | Default | Meaning |
|---|---|---|
| `minutes` | `15` | Look-back window, `1` to `admin.mcp.history.retentionMinutes` |
| `service` | — | Narrow `services` and `series` to one service id |

```json
{
  "intervalSeconds": 15,
  "retentionMinutes": 60,
  "requestedMinutes": 15,
  "coveredSeconds": 900,
  "samples": 60,
  "totals":   { "requests": 5310, "requestsPerSecond": 5.9, "2xx": 5290, "3xx": 0, "4xx": 12, "5xx": 8,
                "errorRatio5xx": 0.0015, "avgLatencyMs": 21.4, "maxLatencyMsSampled": 310.0 },
  "services": [ { "service": "order-service:v1", "requests": 4100, "...": "..." } ],
  "series":   [ { "t": "2026-11-06T10:00:15Z", "requests": 92, "4xx": 0, "5xx": 1, "avgLatencyMs": 19.8 } ],
  "security": { "capi_dot_segment_requests_total{action=rejected}": 3 },
  "jvm": {
    "latest": { "heapUsedMb": 412, "heapMaxMb": 1024, "heapUsedPct": 40.2, "threads": 61, "peakThreads": 64,
                "processCpu": 0.07, "openFds": 188, "maxFds": 1048576 },
    "window": { "heapUsedPctMax": 55.1, "threadsMin": 60, "threadsMax": 64, "processCpuMax": 0.31,
                "openFdsFirst": 185, "openFdsLast": 188, "openFdsMax": 190, "threadsFirst": 60, "threadsLast": 61 }
  }
}
```

- The node samples its own registry every `admin.mcp.history.intervalSeconds` and keeps
  per-interval **deltas** for `retentionMinutes`; only services with traffic in an interval are
  stored. `coveredSeconds` says how much of the requested window the history actually covers.
- The history is empty after a restart, and the first sample is only a baseline: traffic from
  before it is never counted as one interval.
- Latency is the average over the window; `maxLatencyMsSampled` is the highest of the per-interval
  maxima, so a spike shorter than one interval may be under-reported.
- `security` holds the security counters (blocked paths, dot-segment requests, tokens in query
  strings, WebSocket origin checks, WebDAV depth), one entry per counter and `action`.

### CAPI Instance Info

```bash
curl http://localhost:8381/info/capi
```

Returns instance configuration and runtime information:
- CAPI version
- Instance name
- Uptime
- Number of active routes
- `invalidServiceCount` — services this instance could not register in the last discovery cycle (see [Invalid Services](#invalid-services))
- OAuth2 configuration (enabled, JWKS endpoints)
- Consul hosts
- Tracing configuration
- REST context path
- `jwksKeyIds` — per configured JWKS endpoint, the key ids **actually loaded** (empty when the fetch
  failed). Keys are loaded once at startup, so two nodes with the same configuration can differ
  after an identity-provider key rotation. Absent when OAuth2 is disabled.
- `serviceCount` — every service in the service cache, all transports
- `websocketRoutes`, `webdavRoutes` — route counts for those transports

### Routes

List all managed routes:

```bash
curl http://localhost:8381/info/routes
```

Get a specific route by service ID:

```bash
curl http://localhost:8381/info/routes/order-service:v1
```

Returns the full service object including mappings (upstream instances), metadata, load balancing configuration, and OpenAPI status.

### Invalid Services

Services CAPI discovered in Consul but could **not** register in the most recent discovery
cycle:

```bash
curl http://localhost:8381/info/invalid-services
```

```json
[
  {
    "serviceId": "order-service:v1",
    "group": "v1",
    "openApiEndpoint": "http://order-service:8080/openapi.json",
    "reason": "OPENAPI_VERSION_MISMATCH",
    "detail": "meta version 2.0.1, spec info.version 2.0.0 — keeping the previous spec, failing for 47s over 2 attempt(s)",
    "detectedAt": "2026-09-04T11:22:33Z"
  }
]
```

| `reason` | Meaning |
|---|---|
| `OPENAPI_FETCH_FAILED` | The spec could not be retrieved — timeout, connection refused, malformed URL. |
| `OPENAPI_INVALID_SPEC` | Retrieved, but not parseable as OpenAPI, or the endpoint returned a non-200. |
| `OPENAPI_VERSION_MISMATCH` | Parsed, but `info.version` did not match the `version` metadata on a service that set `match-openapi-version`. See [Consul metadata](consul-metadata.md#12-guard-against-stale-specs-during-a-rolling-deploy). |
| `CONSUL_INVALID_REGISTRATION` | Consul answered the lookup, but the registration cannot be used as registered: a meta value of the wrong type (`secured: yes`), a 4xx such as an ACL refusal, or a malformed `capi-instance-*` key (anything that is not `capi-instance-<instance>-<property>`). Keyed by service **name**, with no `group`. A malformed `capi-instance-*` key still restricts the service to the instances named by well-formed keys, so a service with only a malformed one is routed nowhere. `detectedAt` is the first detection. |

Two things to know when reading this list:

- **It is rebuilt every cycle.** The registry is cleared at the start of each discovery pass, so
  it always reflects the latest cycle — an entry that disappears has recovered.
- **Listed does not mean unrouted.** A service that previously registered successfully keeps
  serving its last good definition; the entry means *this cycle's update was not applied*.
  Services intentionally filtered out — not declared for this CAPI instance, or not in
  `PUBLISHED` state — are never listed here.

For `OPENAPI_VERSION_MISMATCH`, read the age in `detail`: seconds means a rolling deploy is in
flight and will converge on its own; hours means the flag is set but the spec's `info.version`
is not being maintained.

The count alone is available as `invalidServiceCount` on `GET /info/capi`, for dashboards.

### OpenAPI (diagnostics)

Inspect the OpenAPI spec CAPI has cached for a service:

```bash
curl http://localhost:8381/info/openapi/order-service:v1
```

Returns the JSON spec with `servers[0].url` rewritten to point at the gateway, or `404` if CAPI has no cached spec for that service ID.

This endpoint is **operator-facing**: it serves the spec regardless of `expose-open-api-definition` and does not authenticate the caller. Use it for diagnostics from inside the cluster.

For the consumer-facing variant — which respects `expose-open-api-definition`, optionally requires a Bearer token via `secure-open-api-definition`, and lives on the main gateway port — see [`GET /definitions/openapi/<service-id>`](consul-metadata.md#6-expose-openapi-spec).

### Spec compliance

```bash
curl http://localhost:8381/info/spec-compliance
```

Where every discovered service stands against the `capi.matchOpenApiSpec` rule (`info.title` must
equal the Consul service name; `info.version` must be set). Verdicts are computed on every discovery
cycle **whether or not enforcement is enabled**, so an estate can be measured before the switch is
turned on.

```json
{
  "summary": {
    "enforcing": false,
    "compliant": 38,
    "nonCompliant": 2,
    "exempt": 1,
    "notApplicable": 12,
    "safeToEnable": false
  },
  "compliant":     [ { "serviceId": "orders:v1", "serviceName": "orders", "group": "v1", "verdict": "COMPLIANT", "evaluatedAt": "..." } ],
  "nonCompliant":  [ { "serviceId": "billing:v1", "detail": "spec info.title 'Billing API' does not identify service 'billing'", "...": "..." } ],
  "exempt":        [ { "serviceId": "legacy:v1", "detail": "...", "...": "..." } ],
  "notApplicable": [ { "serviceId": "echo:v1", "verdict": "NOT_APPLICABLE", "...": "..." } ]
}
```

| Verdict | Meaning |
|---|---|
| `compliant` | spec identifies the service |
| `nonCompliant` | mismatch — **would be blocked** if `matchOpenApiSpec.enabled` were true |
| `exempt` | mismatch, but named in `matchOpenApiSpec.exempt`, so it keeps routing |
| `notApplicable` | no `open-api` meta; the rule does not apply |

`safeToEnable` is true when `nonCompliant` is empty — the signal that flipping the switch will not
strand anything. Exempt services deliberately do not block readiness.

Returns `404` when Consul discovery is not enabled. Once enforcing, blocked services also appear in
[`/info/invalid-services`](#invalid-services) with reason `OPENAPI_IDENTITY_MISMATCH`.

### Truststore

```bash
curl http://localhost:8381/info/truststore
```

Lists all certificates in the custom truststore — alias, subject DN, issuer DN, validity window,
DNS subject alternative names (`dnsNames`) and `addedAt`. Returns `404` if the truststore is not enabled.

`addedAt` is when the alias entered the trust store, not when the certificate was issued — use it
to tell whether a replacement for an expiring certificate has already been added. Only **JKS**
stores record it. A PKCS12 store has no such date (Java reports the load time instead), so for
PKCS12 `addedAt` is `null` rather than a misleading "today".

Filter by expiry with `expired`:

```bash
curl "http://localhost:8381/info/truststore?expired=true"    # notAfter already in the past
curl "http://localhost:8381/info/truststore?expired=false"   # not expired yet
```

| Query | Returns |
| --- | --- |
| *(none)* | every certificate |
| `?expired=true` | expired certificates only |
| `?expired=false` | certificates that have not expired (including any whose `notBefore` is still in the future) |
| any other value | `400` |

Same response shape, `[]` when nothing matches. An expired certificate can no longer validate a
backend, so each `expired=true` entry is a candidate for removal with `DELETE /info/truststore/{alias}`
below. The filter is a query parameter rather than a path because `/info/truststore/{alias}` is the
delete route.

Add a certificate (PEM in the request body):

```bash
curl -X PUT http://localhost:8381/info/truststore \
     --data-binary @my-backend.pem
```

The alias is derived from the certificate CN, lowercased, with anything outside `[a-z0-9._-]` replaced by `_`. Returns `409` if that alias is already present.

Remove a certificate by alias — use the `alias` exactly as `GET /info/truststore` reports it:

```bash
curl -X DELETE http://localhost:8381/info/truststore/my-backend
```

| Status | Meaning |
| --- | --- |
| `200` | Certificate removed |
| `404` | Truststore not enabled, Consul KV not configured, or no certificate with that alias |
| `500` | Truststore could not be pushed back to Consul KV |

Both verbs require an **authenticated** admin listener (`admin.protected: true`). On a listener left
unauthenticated they return `403` regardless of `trustStore.enabled`: adding a certificate here
changes what every CAPI instance in the cluster trusts for backend TLS, so it is not something an
unauthenticated caller may do. Reads (`GET /info/truststore`) are unaffected.

Both `PUT` and `DELETE` write the updated JKS to Consul KV (`capi-trust-store`). Every CAPI instance picks the change up on its next KV poll, which rebuilds the `SSLContext`, the `CapiTrustManager` and the REST/WebSocket/gRPC client handlers — so the change is cluster-wide, not local to the node you called. They require the Consul KV store to be configured; with `trustStore.enabled` off, or no KV store, both return `404`.

#### Fetch a certificate from an endpoint

When only the CAPI nodes can reach a backend, downloading its certificate by hand means going
through a node. `POST /info/truststore/fetch` lets the node do it: it connects to the endpoint,
reads the certificate chain from the TLS handshake (no HTTP request is sent) and, once you confirm
the certificate, adds it. It takes two calls.

**1. Preview.** Send the endpoint. Nothing is added.

```bash
curl -X POST http://localhost:8381/info/truststore/fetch \
     -H "Authorization: Bearer $TOKEN" \
     -d '{"url": "https://backend.internal.example:8443"}'
```

```json
{
  "host": "backend.internal.example",
  "port": 8443,
  "chain": [
    { "index": 0, "subject": "CN=backend.internal.example", "issuer": "CN=Example Issuing CA",
      "notBefore": "2026-06-01T00:00:00Z", "notAfter": "2027-06-01T00:00:00Z",
      "ca": false, "selfSigned": false, "sha256": "4F:1A:…", "alias": "backend.internal.example",
      "alreadyTrusted": false, "pem": "-----BEGIN CERTIFICATE-----\n…" },
    { "index": 1, "subject": "CN=Example Issuing CA", "issuer": "CN=Example Root CA",
      "ca": true, "sha256": "9F:3C:…", "alias": "example_issuing_ca", "alreadyTrusted": false, "…": "…" }
  ],
  "next": "Nothing was added. Check the fingerprint of the certificate to trust, then POST again with \"sha256\"."
}
```

`url` accepts `host`, `host:port` or an `https://` URL; the port defaults to `443`, and a path or
query is ignored. The chain is listed leaf first, as the endpoint sent it; endpoints rarely send
their root.

**2. Add.** Send the same `url` and the SHA-256 of the certificate to trust:

```bash
curl -X POST http://localhost:8381/info/truststore/fetch \
     -H "Authorization: Bearer $TOKEN" \
     -d '{"url": "https://backend.internal.example:8443", "sha256": "9F:3C:…"}'
```

CAPI fetches the chain again and adds the certificate with that fingerprint, if the endpoint still
presents it. The fingerprint is accepted with or without colons, in any case.

The fingerprint is what makes this safe. Trusting whatever an endpoint presents would also trust a
man-in-the-middle sitting between CAPI and the endpoint at that moment, on every node. **Check the
fingerprint against a source you trust** (the endpoint's owner, or the certificate as a browser on
another network sees it) before the second call.

It also picks which certificate is trusted:

- **The endpoint's own certificate** (`index` 0) trusts only that endpoint, and must be added again
  each time it is renewed.
- **An issuing CA** from the chain trusts every certificate that CA signs. That survives renewals,
  but avoid it for a public CA: CAPI would then trust any server it issued a certificate to.

| Status | Meaning |
| --- | --- |
| `200` | Preview returned, or certificate added |
| `400` | Body is not JSON, `url` is missing or not `https`, or `sha256` is not 64 hex digits |
| `403` | The admin listener is not authenticated (`admin.protected: false`) |
| `404` | Truststore not enabled, or Consul KV not configured |
| `409` | The endpoint does not present a certificate with that fingerprint now, or its alias is already in the truststore |
| `502` | The endpoint could not be reached or did not complete a TLS handshake (4 s connect and 4 s handshake timeouts) |
| `503` | Too many fetches already in progress on this node |

The call needs an authenticated admin listener, the preview included, because it makes the node
open a connection to an address the caller chooses. The node you call is the one that connects, so
call one that can reach the endpoint. The certificate is added through Consul KV like a `PUT`, so
every node picks it up.

`/info/truststore` accepts `GET` and `PUT` only, `/info/truststore/fetch` accepts `POST` only, and `/info/truststore/{alias}` accepts `DELETE` only; anything else returns `405` with an `Allow` header.

### WebSocket Routes

```bash
curl http://localhost:8381/info/wsroutes
```

Lists active WebSocket and SSE route connections. Returns `404` if the WebSocket gateway is not enabled.
