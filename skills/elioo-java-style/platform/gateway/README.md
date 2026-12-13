# The gateway (P49)

The one door into the system: every browser, mobile and API request comes in here and nowhere else. It does edge
concerns only: it checks the token, limits the rate and the size, applies timeouts and breakers, cleans headers,
starts the trace and records activity. It holds **no business logic and no database**: Redis is its only state
(web sessions, refresh locks, rate-limit counters). Run two replicas or more.

Build and prove it with `bash scripts/build-gateway.sh` (tests, Checkstyle, Spotless, coverage, the manifests and the
image, which must run as uid 10001). `kit-files.txt` lists the kit files it copies; `scripts/check-skill.sh platform`
fails if one drifts.

## The one-door rule

- The gateway's token check is the only one in front of the services. A service is never exposed by an ingress of its
  own; its Service is `ClusterIP`.
- **Never routed:** the flags server, the audit console, Keycloak's admin console and actuator (the gateway's own
  management port, 8081, and every service's). A path that is not `/api/v<n>/<service>/<role>/...` is 404 `HTTP_404`.
- The gateway never sets `x-identity` or `x-roles`. After an active verdict it sends `baggage: userId=<sub>` to the
  service, and nothing else about the caller.

## Hosts and the ingress split

Two hosts reach the same pods (`k8s/ingress.yaml` is an example, TLS ends at the ingress):

| Host | Ingress sends to the gateway | Everything else |
|---|---|---|
| app (`app.example`) | `/api`, `/oauth2`, `/login`, `/logout`; and `/sign-in` with `TENANT_CODE_PAGE=true` (Tenancy) | `/` to the web app |
| auth (`auth.example`), Keycloak systems only | everything | n/a |

On the auth host the gateway passes an allowlist to Keycloak, paths unchanged: the sign-in, token, logout, key and
user-info endpoints of the one realm, its discovery document, `login-actions/**`, `broker/**` and `/resources/**`. Every
other path (admin console, introspection, another realm, `..`, `%2F`, `;`, a backslash) is 404 without a call to
Keycloak. Keycloak's own cookies and headers pass untouched; the app host's cookies are host-only and never go there.

**The auth host has a breaker** (`auth-host`) like any other target. Keycloak slowness or failure therefore answers
503 `SERVICE_UNAVAILABLE` with `Retry-After: 10` on login paths for 10 seconds once it opens. It is left out of the
per-service metrics below on purpose.

## Providers and settings

`GATEWAY_AUTH_PROVIDER` is `keycloak` (default) or `firebase`; one contract either way. Every setting is an environment
variable with the default shown; the Kubernetes example keeps the plain ones in `gateway-env` and secrets in
`gateway-secrets`.

| Variable | Default | Meaning |
|---|---|---|
| `GATEWAY_AUTH_PROVIDER` | `keycloak` | `keycloak` or `firebase` |
| `KEYCLOAK_PUBLIC_ISSUER` | required (Keycloak) | the realm as the browser sees it, `https://auth.example/realms/<realm>` |
| `KEYCLOAK_INTERNAL_URL` | required (Keycloak) | Keycloak's address for the gateway (introspection, token, keys) |
| `GATEWAY_CLIENT_ID` | required (Keycloak) | the gateway's client. **Must equal the overlay's gateway client**: its id is in the token's `aud`, and introspection refuses a caller that is not, so a wrong id means 401 for everyone |
| `GATEWAY_CLIENT_SECRET` | required (Keycloak) | the client's secret (Secret) |
| `GATEWAY_BASE_URL` | required (Keycloak) | the app host's public URL, for the sign-in redirect |
| `FIREBASE_PROJECT_ID` | empty | Firebase systems: the project whose ID tokens are accepted. **A Firebase system needs only this and application default credentials** (`GOOGLE_APPLICATION_CREDENTIALS` or workload identity); none of the Keycloak values |
| `REDIS_HOST`, `REDIS_PORT`, `REDIS_PASSWORD`, `REDIS_SSL` | `localhost`, `6379`, empty, `false` | Redis; connect and command timeout 500 ms |
| `SESSION_IDLE_TIMEOUT` | `30m` | web session idle time |
| `SESSION_COOKIE_SECURE` | `true` | `false` only for local http |
| `TRUSTED_PROXIES` | empty | CIDR blocks whose `X-Forwarded-For` is believed (the ingress's range); none means the remote address is the client |
| `CORS_ALLOWED_ORIGINS` | empty | CORS is off while empty, and never allows credentials |
| `GATEWAY_CONNECT_TIMEOUT_MS`, `GATEWAY_RESPONSE_TIMEOUT` | `1000`, `10s` | upstream connect timeout (every route), and the response timeout of a service with no `response-timeout` of its own and of the auth host (`elioo.gateway.connect-timeout`, `elioo.gateway.default-response-timeout`) |
| `GATEWAY_UPSTREAM_MAX_CONNECTIONS`, `GATEWAY_UPSTREAM_ACQUIRE_TIMEOUT_MS` | `500`, `1000` | the upstream pool |
| `INTROSPECTION_CONNECT_TIMEOUT`, `INTROSPECTION_RESPONSE_TIMEOUT` | `300ms`, `1s` | introspection budget |
| `INTROSPECTION_MAX_CONNECTIONS`, `INTROSPECTION_ACQUIRE_TIMEOUT`, `INTROSPECTION_ACQUIRE_MAX_PENDING` | `200`, `500ms`, `1000` | pool `elioo-auth-server` |
| `TOKEN_ENDPOINT_*` | see `application.properties` | the sign-in's calls (code exchange, the ID token's key set, userinfo) and refreshes, pool `elioo-auth-token`; Keycloak down at the callback is 503 `DOWNSTREAM_UNAVAILABLE` |
| `KAFKA_BOOTSTRAP_SERVERS` | empty | required while activity is on |
| `ACTIVITY_ENABLED`, `ACTIVITY_TOPIC`, `ACTIVITY_QUEUE_CAPACITY` | `true`, `gateway.activity.v1`, `10000` | activity records |
| `OTEL_EXPORTER_OTLP_ENDPOINT` | `http://localhost:4318` | traces and metrics over OTLP |
| `SERVICE_VERSION`, `DEPLOYMENT_ENVIRONMENT` | `unknown` | resource attributes |
| `APP_LOG_LEVEL` | `INFO` | the gateway's log level |
| `SERVER_PORT`, `MANAGEMENT_PORT` | `8080`, `8081` | traffic and management |
| `SHUTDOWN_PHASE_TIMEOUT` | `30s` | how long a stopping pod lets requests in flight finish (graceful shutdown); keep it, plus 12 s, under the pod's termination grace (60 s) |

The route table, the rate limits and the breaker shape are structured (`elioo.gateway.*`), so they live in
`application-<env>.yml` (`k8s/configmap.yaml`), not in single variables.

## Routes

```yaml
elioo:
  gateway:
    services:
      appointment:
        uri: http://appointment:8080          # a Kubernetes Service name
        versions:
          v1: http://appointment-v1:8080      # only when a version runs as its own deployment
        response-timeout: 10s
        slow-routes:
          "[GET /api/v2/appointment/admin/reports/**]": 30s
        rate-limit:
          "[POST /api/v2/appointment/patient/bookings]": { per-user-per-minute: 10 }
        body-limits:
          "[POST /api/v2/appointment/patient/documents]": 10MB
```

- `/api/v<n>/<service>/<role>/<rest>` goes to the service's `v<n>` URI if one is set, else to `uri`, with the path
  unchanged. `<role> = public` needs no token; any other role needs one. The gateway does not check which role: the
  service does.
- A route key is `<METHOD> <ant pattern>`. A bad key stops the gateway at startup.
- **Slow routes are a map, not a list.** The design's first sketch (spec 5.2) shows a list of keys; a timeout has to live
  beside its route, so the key maps to its timeout. In YAML and properties the key needs **bracket notation**
  (`"[GET /api/v2/x/**]": 30s`), because it holds spaces and slashes.
- **Write the version out.** A wildcard over a versioned path (`/api/*/...`) matches the base deployment, not a version's
  own; use literal `/api/v1/...` or `/api/v2/...`.
- A slow route, a version deployment and a service each have a breaker of their own, named `appointment`,
  `appointment-v1` and `appointment:GET /api/v2/appointment/admin/reports/**`.
- Body limit: 1 MB by default, `body-limits` per route; over it is 413 `PAYLOAD_TOO_LARGE` before any token check,
  checked on `Content-Length` and on chunked bodies as they stream. Keep the ingress's own body cap above the largest
  route limit (`k8s/ingress.yaml`).

## The four rate layers

| Layer | What | Default |
|---|---|---|
| 1 | per IP, every route | 50/s, burst 100 |
| 2 | per IP, `POST /realms/<realm>/login-actions/**` on the auth host | 60/min, burst 60 |
| 3 | per `sub` (with a tenant, per tenant and `sub`) | 20/s, burst 40 |
| 4 | per route where configured, keyed by `sub` (by IP on a public route; with a tenant, by tenant and `sub`) | as configured |

With tenancy on, a tenant layer sits between layers 2 and 3 (see Tenancy). Layers 1 to 3 are `elioo.gateway.rate-limits.{ip,sign-in,user}.{replenish-rate,burst-capacity,requested-tokens}`. A refusal
is 429 `RATE_LIMITED` with `Retry-After`. If Redis fails or is slow, the request goes through and is counted
(`gateway.ratelimit.failopen`); with Redis **paused** (hanging, not down) each layer waits up to 200 ms before it gives
up, so a request can lose up to 200 ms per layer, and mobile traffic otherwise carries on.

## Breakers, timeouts, retries

- Connect 1 s; response 10 s per service, or the slow route's own. A timeout is 504 `UPSTREAM_TIMEOUT`, a connect failure
  502 `UPSTREAM_UNREACHABLE`.
- **Counted as failures:** connect errors, timeouts, slow calls (over 80 % of the route's timeout), and an upstream 502
  or 504. Never 4xx, 500 or 503.
- Window: the last 20 calls, judged after 10. Opens at 50 % failures or 80 % slow calls, stays open 10 s, then allows 5
  trial calls. Open is 503 `SERVICE_UNAVAILABLE` with `Retry-After: 10`, with no fallback data.
- The time limiter is the route's timeout plus 1 s, never the 1 s default: a download whose headers come fast is not cut.
- **The edge must buffer request bodies.** The route's timeout and its breaker call start before the request body is sent
  on, so a body trickled through to the gateway would spend the service's timeout and count against its breaker. The
  ingress reads the whole body first (`proxy-request-buffering: "on"` in `k8s/ingress.yaml`, ingress-nginx's default,
  pinned); a slow upload then meets the ingress's body-read timeout, never the service's. Never expose the gateway
  directly or behind a proxy that streams request bodies.
- Retries: GET and HEAD only, once, and only when no connection was made. State lives per replica.

## Token check

- Every request on a non-public route is checked at the auth server on every request: no cache, failing closed.
  **Active** (with `sub`) is relayed; **inactive** is 401 `AUTH_REQUIRED` (on the web path the session is also ended);
  **unavailable** is 503 `DOWNSTREAM_UNAVAILABLE` with `Retry-After: 10`, never 401.
- Introspection budget: connect 300 ms, response 1 s, pool `elioo-auth-server` of 200 connections with 500 ms to get one,
  and a breaker `auth-server`. Any answer other than a 200 with `active` is unavailable and logged at ERROR (a wrong
  client secret included). The breaker counts the auth server being down or slow (connection errors, timeouts, 5xx,
  an unreadable answer), not a 4xx to the gateway's own call (its introspection or a realm's key set): a 4xx means the
  auth server is up and refuses this client or realm. It is still 503, but under tenancy one tenant realm that is
  missing or set up wrongly cannot open the one breaker for every realm.
- **Web sign-in (Keycloak systems):** `/oauth2/authorization/keycloak`, `/login/oauth2/code/keycloak` and
  `POST /logout`. Cookie `SESSION` (`HttpOnly`, `Secure`, `SameSite=Lax`, path `/`) with the session in Redis.
  CSRF: the readable cookie `XSRF-TOKEN` is echoed in `X-XSRF-TOKEN` on every unsafe method; a request with
  `Authorization: Bearer` and no `SESSION` cookie is exempt. A request with both still needs the token.
- **Mobile apps: one refresh at a time.** The gateway does not refresh a mobile token; the app asks the auth server and
  must never run two refreshes in parallel (the refresh token is single-use). Web refreshes are single-flight per session
  behind a Redis lock of 5 s; a failed refresh is followed by one re-read of the session and only then is it 401.
- Logout is a top-level form post, so the browser follows its redirect to the auth host:

```html
<form method="post" action="/logout">
  <input type="hidden" name="_csrf" value="">   <!-- set from the XSRF-TOKEN cookie before the form is shown -->
  <button type="submit">Sign out</button>
</form>
```

## Headers

- **Removed from every request** on both hosts: `x-identity`, `x-roles`, `traceparent`, `tracestate`, `baggage` and an
  incoming `client-request-id`; on the app host also `Cookie` (and a service's `Set-Cookie` coming back); `Forwarded` and
  `X-Forwarded-*` are rewritten from trusted values.
- **Kept after a check:** a client `trace-id` matching `[A-Za-z0-9-]{1,64}` travels as `client-request-id`, otherwise it is
  dropped (no `trace-id` header travels). `Idempotency-Key` is 1 to 255 characters of `[A-Za-z0-9_-]`, else 400
  `FIELD_INVALID`.
- **On every response:** `Trace-Id`. On the app host also `X-Content-Type-Options: nosniff`, `Referrer-Policy: no-referrer`,
  `Strict-Transport-Security: max-age=31536000`, `X-Frame-Options: DENY` and
  `Content-Security-Policy: default-src 'none'; frame-ancestors 'none'`, and `Cache-Control: no-store` on a route that
  needed a token. A service's own response, error or not, passes through untouched.
- **The two refusals outside the envelope:** a header block over 16 KB and a request line over 8 KB are answered by
  Netty with a plain 431 and 414.
- Every request starts a new, sampled trace; nothing from outside is extracted. `meta.requestId` in a refusal is the
  trace id.

## Access line and activity

- One access line per request (JSON, stdout): method, route id, masked path, status, duration, `userId`, `traceId`,
  `client-request-id` and client IP. Never header values, query strings or bodies. A client that left before any status was
  sent is logged with status 0 (and recorded in activity as 499).
- One activity record per request, refused ones included, after the response completes: `time`, `userId`, `method`,
  `route` (every UUID or all-digit segment as `{id}`, capped at 512 characters, no query), `status`, `durationMs`,
  `traceId`, `clientIp`, `appVersion`, `platform`, `gatewayInstance`. They go through a bounded queue of 10 000 and one
  sender thread; a full queue or a failed send drops the record and counts it (`activity.dropped`). No Kafka call ever runs
  on a request thread.
- The client IP appears only in the access line and in activity records: never in a metric tag or a span attribute.

## Health and metrics

- Management is port 8081: `/actuator/health/liveness` and `/actuator/health/readiness` (and `info`). It is not in the
  Service, the Ingress or any route; on the traffic port `/actuator/...` is a 404 envelope.
- **Readiness depends on neither Redis nor the auth server.** Their outage is handled per request (a web request 503, a
  token check 503), not by emptying the load balancer.
- Metrics leave over OTLP; there is no scrape endpoint. Per route: `spring.cloud.gateway.requests` (tag `routeId`);
  per service, version and slow route: `resilience4j.circuitbreaker.*` (tag `name`, one of the route ids above; the
  `auth-host` and `auth-server` breakers are separate and not part of the per-service list); `gateway.ratelimit.refused` and
  `gateway.ratelimit.failopen` (tag `layer`); `gateway.tokencheck` (tag `verdict`); `activity.sent` and `activity.dropped`.

## Tenancy

Opt-in. With `ELIOO_TENANCY_ENABLED=false` (the default) the gateway is the one described above, byte for byte: same
beans, headers, access line and activity JSON. With it `true` the gateway tells tenants apart at the door, from a copy of
the tenant registry it keeps in memory. It still holds no database and mints no token: it relays the caller's own token
and **never adds a tenant header**; each service finds the tenant in the token itself.

- Tenancy needs the Keycloak provider. The gateway refuses to start when: `elioo.gateway.tenancy.groups` is set with the
  switch off; the switch is on with the Firebase provider; the switch is on with no groups; or the feed is on and
  `KAFKA_BOOTSTRAP_SERVERS` is blank. A group with a bad name, mode, host side or path is refused too, naming the group and
  the setting.
- The registry's contract (topic `platform.tenant.v1`, compacted, key = slug) is in the tenancy contract; the gateway reads
  `id`, `modes`, `identity`, `hosts`, `status` and `limits.requestsPerSecond`.

### Route groups

A group says which paths are tenant routes, on which hosts, and how its callers name their tenant. They live in
`elioo.gateway.tenancy.groups` (`k8s/configmap.yaml` has a commented example):

| Setting | Meaning |
|---|---|
| `name` | lower-kebab-case, unique |
| `mode` | `realm`, `organization` or `api-client`; absent exactly when `platform: true` |
| `platform` | a platform route: no tenant is resolved or bound, and the tenant rate layer is skipped |
| `tenant-hosts` | `true`: the hosts the registry lists for the tenants |
| `hosts` | host names (compared without case or port), or `"*"` for any host; a group needs `tenant-hosts` or `hosts` |
| `paths` | path patterns, each starting `/api/` |

- A request belongs to the **first group, in the order written**, whose host side and path side both match.
- **Unknown host** (no tenant's host, no group's host, not the base URL's host) is 404 with no token check, and so are
  sign-in start, the callback (`/login/oauth2/code/*`) and `/logout` on it. A **non-public route in no group** is 404 too,
  with no token check. Public routes need no group.
- **The auth host serves the shared realm plus every directory realm that is not removed**; any other realm is 404 as before.

### How each mode finds the tenant

The token is introspected on every request as before. The answer must carry `tenant_id` (the slug) and `tenant_mode`; the
gateway then looks the tenant up by the group's mode:

| Mode | Looked up by |
|---|---|
| `realm` | the realm of the token's issuer |
| `organization` | the id of the one organization in the token's introspected `organization` claim (`{"<alias>": {"id": "<organization id>"}}`), which must come from the shared realm |
| `api-client` | the client id (shared realm), or the client id inside the tenant's own realm |

Also checked: the record's id equals `tenant_id`, the tenant's host (if the request is on one) is the same tenant, the
tenant has the group's mode, and its status allows the call.

**An identity claimed twice resolves to nobody.** If two tenant records claim the same realm, host, organization id or
client id, nobody resolves through it: 401, one ERROR log per conflict, counted in `gateway.tenant.conflicts`. It is never
"the last record wins".

### Refusals

| Answer | When |
|---|---|
| 503 `TENANT_NOT_READY`, `Retry-After: 5` | the copy has not caught up (any route that needs a token, on any host, before its token is checked), or the tenant is `provisioning` |
| 403 `TENANT_SUSPENDED` | the tenant is `suspended` or `offboarding` |
| 403 `TENANT_MODE_MISMATCH` | the token's mode, or the tenant's modes, do not fit the group's mode |
| 401 `AUTH_REQUIRED` | no or invalid claims, unknown tenant, tenant mismatch, tenant `removed`, host mismatch, identity claimed twice |
| 400 `FIELD_INVALID` | `X-Subject-Ref` twice or malformed, only from a client token on an `api-client` group (anywhere else it is dropped) |

A `removed` tenant's realm that Keycloak still serves is 401 before any introspection call, and so is a token whose own
`organization` claim names a `removed` tenant's organization (the registry deletes it, and Keycloak then answers its
introspection with a 400, which would otherwise read as the auth server being down). **A gate refusal never ends
the web session**: the user is not signed out, the call is only refused. Refusals are counted in `gateway.tenant.refused`
(tag `reason`).

### Headers

- **Removed from every request**, compared without regard to case: `X-Tenant`, `X-Tenant-Id`, `Tenant-Id`, `tenantId`,
  `X-Tenant-Code`, `X-Organization`, `X-Organization-Id`, `X-Org-Id` and `X-Subject-Ref`.
- `X-Subject-Ref` (`[A-Za-z0-9._-]{1,128}`, the opaque id of a client's own end user, `ref:<id>`) is relayed **only** for a
  client token on an `api-client` group, and then exactly once and valid. With a user token, or on another group, it is
  dropped and counted (`gateway.subjectref.dropped`).

### Feed and readiness

- The gateway reads `platform.tenant.v1` (`TENANT_TOPIC`) from the start on every pod: no consumer group, no offsets
  kept. It never blocks start.
- **Not ready** until the topic has been read to the end once: the health indicator `tenantRegistry` is in the readiness
  group. Until then it never serves a tenant from an empty or partly read copy, and as no host is known to be a tenant's
  yet: every route that needs a token, every sign-in start (but the shared realm's on the base URL's host or a host a
  group names) and the tenant-code page answer 503 `TENANT_NOT_READY` with `Retry-After: 5`, on any host and before any
  token check. Public routes are served on the hosts the settings know; on any other host they are 503 too.
- The topic's **partitions are read as they are at catch-up**: a partition added to `platform.tenant.v1` later is read
  only after the gateway restarts (the registry's topic is created with its partitions and not grown).
- A Kafka outage **after** it has caught up keeps the copy and keeps readiness; changes resume when Kafka returns.
- SASL for the feed goes in `ELIOO_GATEWAY_TENANCY_KAFKA_<CONSUMER_PROPERTY>` (as for activity). Its user may only
  `Read` and `Describe` `platform.tenant.v1`, with no group ACL (`platform/kafka/strimzi/users/gateway.yaml`).

### Rate limits

Five layers now, in this order: `ip`, `signin`, `tenant`, `user`, `route`. The tenant layer counts every request of a
tenant against one bucket, whoever the user, keyed on the tenant. A tenant whose record has `limits.requestsPerSecond: n`
gets replenish `n` and burst `2n`; otherwise `RATE_LIMIT_TENANT_RPS` and `RATE_LIMIT_TENANT_BURST`. Platform routes and
requests with no tenant skip it. Redis down fails open, as for the others (`gateway.ratelimit.failopen`, tag `layer`).

With a tenant, the user and route layers key the user **within the tenant** (`user:<slug>:<user>`,
`route:<route>:<limit>:<slug>:<user>`): a subject reference (`ref:<id>`) is unique only inside its tenant, so two partners
that both send `X-Subject-Ref: dr-001` have a bucket each. The user id itself (`ref:dr-001`, baggage, the access line) is
unchanged. Without a tenant the keys are as before.

### Web sign-in

- On a **realm tenant's host**, `/oauth2/authorization/keycloak` goes to that tenant's realm (registration
  `tenant-<slug>`, redirect `/login/oauth2/code/tenant-<slug>`).
- On any other host it goes to the shared realm, with scope `openid organization` when some group is in organization mode,
  so that Keycloak asks which organization.
- **Tenant-code page** (`TENANT_CODE_PAGE=true`, for systems with no host per tenant): `GET /sign-in` asks for the tenant
  code (the slug). The ingress must send `/sign-in` on the app host to the gateway (commented in `k8s/ingress.yaml`). An active realm tenant is sent to its sign-in; anything else gets the same page with one alert, so the
  page cannot be used to find tenants. The sign-in then comes back to the **shared host**
  (`<scheme>://<shared host>/login/oauth2/code/tenant-<slug>`) and the session lives there, so the page works only when:
  (a) every realm tenant's gateway client also holds the shared host's redirect URI and post-logout URI `<scheme>://<shared
  host>/` (the registry registers only the tenant's own hosts today; see below), and (b) a group in `realm` mode covers the
  shared host's paths. With only an `organization` group there, as in the example, the session's calls are 403
  `TENANT_MODE_MISMATCH`.
- A sign-in start on a **non-active tenant's host** is refused: `provisioning` 503 `TENANT_NOT_READY`, `suspended` or
  `offboarding` 403 `TENANT_SUSPENDED`, `removed` 404. The callback and logout are never refused for the tenant's status
  (only on an unknown host, 404): a suspended tenant's sessions still refresh and sign out.

### What the tenant registry's provisioning must give the gateway

- **The gateway client in every tenant realm**: client id `GATEWAY_CLIENT_ID`, with the same secret
  `GATEWAY_CLIENT_SECRET` as in the shared realm.
- On it, for **each of the tenant's hosts**: the redirect URI `<scheme>://<host>/login/oauth2/code/tenant-<slug>` and the
  post-logout URI `<scheme>://<host>/`, registered **exactly, never with wildcards**. The gateway builds them from the
  request host, so Keycloak's exact match is a guard, above all when a group lists `"*"` as a host.
- **Introspection answers** that carry `tenant_id`, `tenant_mode` and, in the shared realm, `organization` (alias to
  `{"id": "<organization id>"}`).
- **With the tenant-code page on** (handoff, not yet done by the registry): on every realm tenant's gateway client, also
  the shared host's redirect URI `<scheme>://<shared host>/login/oauth2/code/tenant-<slug>` and post-logout URI
  `<scheme>://<shared host>/`, exactly. The registry's identity step registers the tenant's own hosts only, so today the
  page's sign-in ends at Keycloak's "invalid redirect URI".

### Activity

With a tenant resolved, the activity record has the field `tenantId` (the slug; absent without a tenant, so tenancy off
changes nothing), the Kafka header `tenant-id`, and the key `<tenant>:<user or IP>`.

### Settings

| Variable | Default | Meaning |
|---|---|---|
| `ELIOO_TENANCY_ENABLED` | `false` | the switch |
| `TENANT_TOPIC` | `platform.tenant.v1` | the registry topic |
| `TENANT_CODE_PAGE` | `false` | the tenant-code page (`GET /sign-in`) |
| `RATE_LIMIT_TENANT_RPS` | `100` | the tenant layer's replenish rate for a tenant with no limit of its own |
| `RATE_LIMIT_TENANT_BURST` | `200` | its burst |

`KAFKA_BOOTSTRAP_SERVERS` is required while the switch is on. The groups are in `application-<env>.yml`.

## Redis

Redis holds sessions with access and refresh tokens, so: a password (`REDIS_PASSWORD`), not reachable outside the
cluster (a NetworkPolicy that admits the gateway only), TLS where the platform offers it (`REDIS_SSL=true`), and sessions
that expire after 30 idle minutes. No other service reads this Redis.

## Kubernetes

Plain manifests in `k8s/` (no Helm): `deployment.yaml` (2 replicas, probes on 8081, requests 250m and 512Mi, memory limit
768Mi), `service.yaml` (80 to 8080), `pdb.yaml` (`minAvailable: 1`), `configmap.yaml` and `ingress.yaml` (an example).

```sh
kubectl create secret generic gateway-secrets \
  --from-literal=client-secret='<the gateway client secret from the Keycloak overlay>' \
  --from-literal=redis-password='<the Redis password>'
```

- Kafka: apply the `gateway.activity.v1` `KafkaTopic` (3 days, 6 partitions, keyed by `userId`, or the client IP when
  there is none) and a `KafkaUser` named `gateway` that may write to it (`platform/kafka/GO-LIVE.md`). Strimzi creates
  the user's Secret `gateway` (`sasl.jaas.config`); copy it and the cluster CA Secret `elioo-kafka-cluster-ca-cert` into the
  gateway's namespace. The deployment reads them by reference. Producer extras go in
  `ELIOO_GATEWAY_ACTIVITY_KAFKA_<PRODUCER_PROPERTY>`.
- A Firebase system sets `GATEWAY_AUTH_PROVIDER=firebase` and `FIREBASE_PROJECT_ID`, and gives the pod a service account
  with workload identity; there is no `client-secret`, so leave that Secret key out and the variable in the deployment off.
