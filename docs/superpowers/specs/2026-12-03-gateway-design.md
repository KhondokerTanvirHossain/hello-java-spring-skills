# The gateway — design

Status: approved by Tanvir, 2026-12-04 (build after all four platform designs are confirmed)
Part of: platform pieces the skill provides — flags server, auth, gateway, event messaging
(designed in that order; built after all four designs are confirmed).
Depends on: the auth design (approved 2026-12-03: one contract, Keycloak or Firebase), guide §6
(security), §7 (logging), §8 (envelope); decisions P42 (the gateway starts traces) and P43 (OTLP to
a Collector), both accepted and built with the gateway.

## 1. Intent

Web front ends and mobile apps reach a system's services today however each deployment arranges
it. The skill wants one door: **nothing enters the system's network except through the gateway**
(Tanvir, 2026-12-03). The gateway does the edge's jobs and nothing else: it routes, asks the auth
server about every request's token, signs web users in so the browser never holds a token, limits
rates and sizes, protects services from each other's failures, starts the trace, and refuses in
the skill's error envelope.

Why now: the auth design gives it a contract to check against; P42 and P43 wait for it; the flags
server and the demos need a real front door to be shown end to end.

What success looks like: a browser user signs in through the gateway and calls
`/api/v2/appointment/patient/bookings`; the gateway asks Keycloak whether the session's token is
still good, relays it, and the service answers. An admin ends the user's session in Keycloak and
the very next call is 401. The appointment service hangs; after a handful of slow calls the
gateway answers its routes 503 at once with `Retry-After`, while every other service keeps
working. The trace that started at the gateway shows every hop with `userId` on each service's
log lines.

## 2. Goals, non-goals, anti-goals

Goals (all decided with Tanvir, 2026-12-03)
- Edge concerns only: no business logic, no database of its own.
- Every request's token checked against the auth server, no cache, fail closed.
- Web: BFF sign-in (on Keycloak). Mobile: bearer tokens. Firebase systems: bearer for both.
- Rate limits in four layers, size limits, timeouts, a circuit breaker per downstream service.
- The trust boundary for tracing (P42) and the first OTLP emitter (P43).
- Routes in configuration per environment; Kubernetes first, Swarm and compose too.

Non-goals (now)
- Role or permission checks. Services own authorization (§6, D4).
- Caching responses or introspection results (Tanvir: no cache).
- Response aggregation, transformation, GraphQL, websockets.
- Retrying writes, or idempotency storage (P44 is the service's; the gateway passes the header).
- Activity records (P46: designed after messaging; the gateway's emitter comes then).
- A service registry or discovery: routes point at DNS names.
- TLS termination: the load balancer or ingress does it.
- Shared circuit-breaker state across gateway instances.

Anti-goals (a failure even if it works)
- A request reaches a service without passing the gateway's token check (except `public` routes).
- A token reaches the browser on the BFF path.
- The auth server's admin console, introspection or client-registration endpoints, or the flags
  server, reachable through the gateway.
- A client sets `x-identity`, `x-roles`, `traceparent`, `baggage` or the session cookie and a
  service sees it.
- Redis down stops mobile traffic (rate limits fail open; only web sessions need it).
- The gateway retries a POST, PUT, PATCH or DELETE.

## 3. Decided with Tanvir (2026-12-03)

| Topic | Decision |
|---|---|
| Scope | edge concerns only; no per-route role checks |
| Token check | introspection (RFC 7662) on every request, no cache; a port with provider adapters |
| Auth server down | fail closed: 503, not 401; tight timeouts, own breaker, sized pool |
| Gateway's identity at the auth server | its own client credentials (the confidential client of the auth design) |
| Clients | web (BFF sign-in, CSRF, logout) and mobile (bearer); the gateway is the only way in |
| Auth paths | the auth server's sign-in paths pass through as public, rate limited; introspection and admin never exposed (they now live on the auth host, §5.2) |
| Public routes | the skill's `public` path segment, plus the auth host's allowlist |
| Spoofable headers | stripped; the session cookie never reaches a service |
| Redis | for BFF sessions and rate-limit counters only |
| Rate limits | per IP before the token check (generous); strict per IP on sign-in to the auth server; per user (`sub`) after it; per route where costly; token bucket; 429 `RATE_LIMITED` + `Retry-After`; fails open if Redis is down; account lockout is the auth server's |
| Circuit breaker | Resilience4j, one per downstream service (own breaker for slow routes and each version deployment); failures are connect errors, timeouts, slow calls, 502 and 504, never 4xx, 500 or 503; open → 503 `SERVICE_UNAVAILABLE` + `Retry-After`, no fallback data; GET and HEAD retried once on connection failure only; the auth server has its own breaker; state per instance |
| Tracing | P42 as accepted |
| Telemetry | P43 as accepted; the Collector and backends belong to the observability skill |
| Platform | Spring Cloud Gateway on the reactive stack; routes in configuration; TLS at the ingress; Kubernetes, Swarm or compose with DNS names |
| Delivery | a finished service the skill ships, like the flags server; refusals in the envelope |
| Idempotency-Key | passed through, checked for length and characters (P44) |

## 4. Approaches considered

- **A. Spring Cloud Gateway (reactive), our filters around it — chosen** (Tanvir). Routing, the
  rate limiter, the circuit-breaker and retry filters and token relay exist; we add the token
  check, header hygiene, tracing and the envelope. Fits the reactive kit.
- B. An off-the-shelf gateway (Kong, Envoy, Traefik) with plugins. Strong at routing, but the
  token-check port, BFF sign-in, the envelope and P42 would live in plugin languages outside the
  skill.
- C. Our own WebFlux proxy. Everything ours, and every proxying edge case too.

## 5. The design

### 5.1 Shape

A service in `skills/elioo-java-style/platform/gateway/`, built on the reactive kit's common
pieces (logging, `IWebFilter`, the envelope writer, `ErrorCode`) with its own security; no
persistence (no R2DBC, no Liquibase), `core/flags` off. Spring Cloud `2026.0.0`
(`spring-cloud-starter-gateway-server-webflux` 5.1.0); the first task proves it on Boot 4.1.3 and
Java 25 before anything else.

Packages, by concern: `route/` (route building from configuration), `auth/` (the token-check port,
adapters, the web sign-in), `limit/` (rate and size limits), `resilience/` (breakers, retries,
timeouts), `edge/` (header hygiene, security headers, CORS), `trace/` (P42), `error/` (refusals in
the envelope).

Two or more replicas; stateless apart from Redis; readiness does not depend on Redis or the auth
server (either being down must not take every gateway out of the load balancer).

### 5.2 Routes

Configuration, per environment (`application-<env>.yml` or environment variables):

```yaml
elioo:
  gateway:
    services:
      appointment:
        uri: http://appointment:8080            # Kubernetes service DNS name
        versions:
          v1: http://appointment-v1:8080        # only when a version runs as its own deployment
        slow-routes:                             # own timeout and own breaker
          - GET /api/v2/appointment/admin/reports/**
        response-timeout: 10s                    # default for the service
        rate-limit:                              # per route, where costly (optional)
          POST /api/v2/appointment/patient/bookings: { per-user-per-minute: 10 }
      health-record:
        uri: http://health-record:8080
```

- A request `/api/v<n>/<service>/<role>/<resource>` goes to `<service>`'s version URI if one is
  configured for `v<n>`, else to `uri`, with the path unchanged.
- An unknown service or a path not of that shape: 404 `HTTP_404` in the envelope, without a call.
- `<role> = public`: no token needed; every other request needs one (§5.3). The gateway does not
  check which role; the service does.
- **The auth host** (Keycloak systems only). The gateway serves two hosts: the **app host**
  (`app.example`: the API, the web sign-in, the web app's paths) and the **auth host**
  (`auth.example`: Keycloak). The ingress sends both to the gateway, so Keycloak is still reached
  only through it, while Keycloak keeps a host of its own: its hostname setting, its cookies, the
  Google redirect URIs and the tokens' `iss` (`https://auth.example/realms/<realm>`) stay as the
  Keycloak team already runs them, and no path rewriting is needed. On the auth host the gateway
  routes an **allowlist** to Keycloak, paths unchanged:
  `/realms/<realm>/protocol/openid-connect/{auth,token,logout,certs,userinfo}`,
  `/realms/<realm>/.well-known/openid-configuration`, `/realms/<realm>/login-actions/**`,
  `/realms/<realm>/broker/**` (Google and other sign-in options), `/resources/**` (login-page
  assets). Everything else on the auth host is 404, so `/admin`, `.../token/introspect` and
  `/clients-registrations` are unreachable. On the auth host the gateway passes `Cookie` and
  `Set-Cookie` through (they are Keycloak's own), runs no CSRF and no session (the app host's
  cookies are host-only and never sent there), and adds none of the API security headers (§5.7).
- **Inside the cluster nobody goes through the gateway to reach Keycloak.** Services keep
  `issuer-uri` set to the public issuer for the `iss` check and add
  `spring.security.oauth2.resourceserver.jwt.jwk-set-uri` pointing at Keycloak's internal address
  (`http://keycloak:8080/realms/<realm>/protocol/openid-connect/certs`); Boot then fetches keys
  from the internal address and still checks `iss` against the public one, with no discovery call.
  The gateway is configured with Keycloak's internal token and introspection URLs. Keycloak runs
  with `hostname-backchannel-dynamic=true` so it answers back-channel calls on its internal address;
  `GO-LIVE.md` (auth design) lists this for the Keycloak team.
- Health, info and metrics of services are not routed. The flags server is not routed.

### 5.3 The token check

A port, `TokenCheck`, answering one of: **active** (with `sub`), **inactive**, or **unavailable**.

- `Rfc7662TokenCheck` (Keycloak, any RFC 7662 server): POST to the introspection endpoint with the
  gateway's confidential client (internal URL, §5.2). A 200 with `active: true` and a `sub` is
  active; a 200 with `active: false` is inactive; **any other answer — a 4xx or 5xx (a wrong or
  rotated client secret included), a timeout, a connection error — is unavailable**, logged at
  ERROR, never inactive.
  Before calling, a JWT is checked locally for signature (the realm's key set, cached as Spring
  caches it) and expiry, so garbage and expired tokens never reach the auth server; the local check
  never replaces the call.
- `FirebaseTokenCheck`: the Admin SDK's `verifyIdToken(token, true)` (signature, expiry, audience
  and the revocation check, which calls Google), on a bounded scheduler because the SDK blocks.
- Selected by `elioo.gateway.auth.provider = keycloak | firebase`.
- **Inactive → 401 `AUTH_REQUIRED`**; on the web path the session is also ended.
  **Unavailable → 503 `DOWNSTREAM_UNAVAILABLE`** with `Retry-After` (fail closed, never 401, so
  clients do not loop into sign-in).
- Introspection's own budget: connect 300 ms, response 1 s, a dedicated connection pool
  (200 connections, pending-acquire timeout 500 ms), its own breaker (`auth-server`) that counts
  every unavailable answer (5xx, 4xx, timeouts, connection errors) as a failure — unlike the
  services' breakers; an open breaker answers 503 at once.
- No result is cached anywhere (Tanvir's rule).
- **On the web path the token is fetched before it is checked**: the check takes the session's
  access token through Spring's authorized-client manager, which refreshes an expired one first
  (§5.4); only then is it pre-checked and introspected, and the same token is relayed. A session
  with no authorized client is 401 at once; nothing is ever forwarded without a token on a route
  that needs one.
- After an active verdict: `userId=<sub>` goes into baggage (P42) and the per-user rate limit runs.
- The request goes on with the token as `Authorization: Bearer` (mobile: as received; web: the
  session's access token, §5.4). Services verify it again themselves (`standard` mode, §6). The
  gateway never sets `x-identity` or `x-roles`.

### 5.4 Web sign-in (Keycloak systems)

- Spring Security `oauth2Login` against the realm, client registration `keycloak`, the gateway's
  confidential client, PKCE on. Paths: `/oauth2/authorization/keycloak` (start),
  `/login/oauth2/code/keycloak` (callback), `POST /logout`.
- Sessions in Redis (Spring Session, reactive). Cookie `SESSION`: `HttpOnly`, `Secure`,
  `SameSite=Lax` (Strict would drop the cookie on the return from Keycloak's sign-in page), idle
  timeout 30 minutes, path `/`.
- The access token stays in the session and is relayed as the bearer (§5.3). An expired one is
  refreshed with the refresh token (5-minute tokens, so this is routine). **Refreshes are
  single-flight per session across all replicas**: refresh tokens are single-use (auth design), so
  two parallel requests must not both spend it. A short Redis lock per session id (a few seconds'
  expiry) lets one request refresh; the others wait for it and re-read the session. A refresh that
  fails is followed by one re-read of the session (another request may have refreshed it); only if
  that holds no usable token is the session ended: 401. The lock lives in the same Redis as the
  sessions, so it adds no new failure: without Redis there are no web sessions anyway, and mobile
  never touches it. Mobile apps refresh on the device; their README note: one refresh at a time.
- Every request on a session is still introspected (§5.3): ending the session in Keycloak stops the
  next call.
- CSRF: on session requests with unsafe methods, a token from a readable cookie `XSRF-TOKEN`
  echoed in the `X-XSRF-TOKEN` header (the pattern SPAs support out of the box); requests carrying
  `Authorization: Bearer` and no session cookie are exempt.
- Logout: the web app submits a top-level form `POST /logout` (a navigation, not `fetch`, with the
  CSRF token); the gateway ends its session and redirects the browser to Keycloak's end-session
  endpoint (RP-initiated), which returns to `/`. The README shows the snippet.
- **No back-channel logout.** Spring's OIDC session registry is per instance, so with two or more
  replicas a back-channel call would usually miss. It is not needed: a session ended in Keycloak
  makes the next introspection inactive, the gateway then ends its own session, and the refresh
  token in Redis is dead at Keycloak. The leftover gateway session expires after its idle time.
- The web app is served from the **same site** as the gateway (the ingress sends `/api`,
  `/oauth2`, `/login`, `/logout` to the gateway and the rest to the web host), so the session cookie
  is first-party and no CORS is needed for it.
- On Firebase systems all of this is off; the web app sends bearer tokens.

### 5.5 Rate and size limits

Spring Cloud Gateway's Redis token-bucket limiter, wrapped so a refusal is 429 `RATE_LIMITED` in
the envelope with `Retry-After`, and so a Redis error lets the request through (and counts it).

| Layer | Key | Default |
|---|---|---|
| 1. Before the token check, every route | client IP | 50/s, burst 100 |
| 2. Credential submissions on the auth host: `POST /realms/<realm>/login-actions/**` | client IP | 60/min, burst 60 |
| 3. After the token check | `sub` | 20/s, burst 40 |
| 4. Per route, where configured | `sub` (or IP on public routes) | as configured |

- The client IP is the right-most address in `X-Forwarded-For` that is not a configured trusted
  proxy (`elioo.gateway.trusted-proxies`, the ingress's ranges); a request not coming from a trusted
  proxy uses its own remote address. A client cannot pick its IP by sending the header.
- Login-page assets and the token endpoint (mobile refreshes every few minutes, many users behind
  one hospital or carrier NAT) get layer 1 only; guessing passwords is also stopped by Keycloak's
  own lockout (auth design).
- Body size: 1 MB by default, per-route override (uploads). Checked on `Content-Length` and, for
  chunked bodies, by counting bytes as they stream: over the limit is 413 `PAYLOAD_TOO_LARGE` in the
  envelope, before any token check.
- Header and request-line size: 16 KB of headers and 8 KB of URI, enforced by Reactor Netty's
  decoder before any Spring code runs, so these refusals are Netty's plain 431 and 414, **not** in
  the envelope. Documented as the one exception.

### 5.6 Timeouts, breakers, retries

- Connect timeout 1 s; response timeout 10 s per service by default, per slow route as configured.
  Timeout → 504 `UPSTREAM_TIMEOUT`; connect failure → 502 `UPSTREAM_UNREACHABLE`; both in the
  envelope.
- One Resilience4j breaker per downstream service, per version deployment, per slow route; named
  `appointment`, `appointment-v1`, `appointment:GET /api/v2/appointment/admin/reports/**`.
- Counted as failures: connect errors, timeouts, slow calls (slower than 80 % of the route's
  timeout), and upstream 502 and 504. Not counted: 4xx, 500, 503 (a service's own
  `FEATURE_DISABLED` or `DOWNSTREAM_UNAVAILABLE` must not open its breaker).
- Defaults: a sliding window of the last 20 calls, at least 10 calls before it judges; opens at
  50 % failures or 80 % slow calls; stays open 10 s; then 5 trial calls.
- Open → 503 `SERVICE_UNAVAILABLE` with `Retry-After: 10` (the configured open duration; a
  remaining-time value would need state tracking for little gain), in the envelope; no fallback
  data.
- Spring Cloud CircuitBreaker wraps each call in a Resilience4j `TimeLimiter` that defaults to 1 s.
  Every breaker's time limiter is set to its route's response timeout (or disabled, the response
  timeout doing the job), so the 10 s default and slow-route timeouts hold.
- Retries: GET and HEAD, once, only when the connection could not be made (nothing was sent). No
  other retry.
- Per gateway instance; nothing shared.

### 5.7 Headers in and out

Removed from every incoming request on the app host before routing: `x-identity`, `x-roles` (the
`trust-gateway` headers), `traceparent`, `tracestate`, `baggage`, `Cookie` (services use no
cookies; the session and XSRF cookies are the gateway's), and `Forwarded` / `X-Forwarded-*` from
untrusted sources (the gateway writes its own from the trusted ones). On the auth host only the
first five go; Keycloak's cookies pass (§5.2).

Kept and checked: a client's `trace-id` header is forwarded to services as `client-request-id`
when it is letters, digits and dashes, 64 at most, otherwise dropped; **no `trace-id` header
travels downstream** — services read the trace from `traceparent` (§5.9); `Idempotency-Key` passes when it is 1–255 characters from
`[A-Za-z0-9_-]`, otherwise 400 `FIELD_INVALID`.

On every response: `Trace-Id` (the W3C trace id); `X-Content-Type-Options: nosniff`;
`Referrer-Policy: no-referrer`; `Strict-Transport-Security: max-age=31536000`; and on API
responses `X-Frame-Options: DENY` and `Content-Security-Policy: default-src 'none';
frame-ancestors 'none'`. Responses on routes that needed a token get `Cache-Control: no-store`.
`Set-Cookie` from a service is removed. Auth-host responses keep Keycloak's own headers and
cookies.

CORS: off by default (same-site web, §5.4). On Firebase systems, or when a web app must live on
another origin, an allowlist `elioo.gateway.cors.allowed-origins` per environment; credentials
not allowed with bearer-only origins.

### 5.8 Tracing and telemetry at the gateway (P42, P43)

- Outside `traceparent`, `tracestate` and `baggage` are **never extracted**: WebFlux's server
  observation reads them before any WebFilter runs, so removing the headers is not enough. The
  gateway's propagator injects W3C context and baggage on outbound calls but extracts nothing from
  incoming requests; the headers are then also removed (§5.7). Every request starts a new trace;
  the gateway samples every request, and the Collector decides what is kept (P43's tail sampling).
- `Trace-Id` response header and the envelope's `meta.requestId` are the W3C trace id.
- After the token check, `userId=<sub>` in baggage; the gateway is the only one that sets it.
- One access line per request (the kit's `IWebFilter` response line, extended): method, route id,
  status, duration, `userId`, `traceId`, `client-request-id`, client IP. The client IP is in the
  log line only, never in a metric tag or a span attribute.
- Metrics: Micrometer's `http.server.requests` and Spring Cloud Gateway's route metrics with the
  route id as a tag, latency histograms on; breaker states and rate-limit refusals as metrics.
- Export: OTLP to `OTEL_EXPORTER_OTLP_ENDPOINT`; JSON logs on stdout (P43's contract).

### 5.9 Changes every service gets, built with the gateway (P42, P43)

Both kit stacks, with tests, as the accepted entries say:
- **P42**: `userId` becomes a baggage remote field and a correlation field (reaches the MDC and
  every outbound call); `Trace-Id` (log field and response header) is the current W3C trace id,
  continued from `traceparent`; an incoming `client-request-id` (from the gateway) or, with no
  gateway in front, an incoming `trace-id` (from a client) is validated and logged as
  `client-request-id`, never used as `Trace-Id`. This is how P42's "`trace-id` is the W3C trace
  id" holds: one value everywhere, carried by `traceparent`, not by a second header; a baggage `userId` that differs from
  the token's `sub` logs a WARN and the token wins.
- **P43**: the Zipkin reporter goes; Micrometer stays the API with the OpenTelemetry bridge;
  traces and metrics over OTLP by an asynchronous batching exporter; JSON logs on stdout with the
  contract's fields; `service.name`, `service.version`, `deployment.environment` on every signal.
  `--up` runs a Collector and one all-in-one development backend.
- The demos (`demo/`, `demo-servlet/`) run behind the gateway: compose brings up the gateway,
  Redis, Keycloak with the overlay (auth design), the flags server, the services, Postgres and the
  Collector; the services run in `standard` mode against the demo realm.

### 5.10 Refusals in the envelope

New codes in the gateway's catalogue: `RATE_LIMITED` (429), `PAYLOAD_TOO_LARGE` (413),
`UPSTREAM_UNREACHABLE` (502), `SERVICE_UNAVAILABLE` (503),
`UPSTREAM_TIMEOUT` (504); reused: `AUTH_REQUIRED`, `DOWNSTREAM_UNAVAILABLE`, `FIELD_INVALID`,
`HTTP_404`. A service's own response, error or not, passes through untouched. Netty's 431 and 414
(§5.5) are the only refusals outside the envelope.

## 6. Security notes

- The gateway's client secret and the Firebase service-account key come from the secret store.
- Redis holds sessions with access and refresh tokens: password-protected, not reachable outside
  the cluster, TLS where the platform offers it; sessions expire after 30 idle minutes.
- The auth-host allowlist is the only path to Keycloak from outside; adding a path is a reviewed
  config change.
- The gateway never logs header values, query strings or bodies (§7).

## 7. Testing and delivery

- `platform/gateway/` with a README (routes, providers, every setting) and
  `scripts/build-gateway.sh`; `--up` starts the full demo topology and runs a smoke.
- `platform/gateway/k8s/`: plain manifests, no Helm — Deployment (2 replicas, probes, resources),
  Service, PodDisruptionBudget, a ConfigMap for routes, a Secret reference for the client secret,
  and an example Ingress showing the app-host split (§5.4) and the auth host (§5.2), with the
  ingress's ranges as `trusted-proxies`. Compose (demo) covers Swarm-style setups.
- Tests (WireMock services and introspection, Testcontainers Redis, a real Keycloak in the smoke):
  token active/inactive/unavailable (200/401/503, no call downstream on 401 and 503); introspection
  answering 401, 500 or timing out is 503, never 401; an expired session token is refreshed before
  the check, and two parallel requests refresh once; outside `traceparent` and `baggage` do not
  reach the downstream call or the gateway's own span; a chunked body over the limit is 413; a
  breaker's time limiter does not cut a 10 s route at 1 s; no cache (two
  requests, two introspections); local pre-check spares the auth server for an expired JWT; BFF
  sign-in, relay, refresh, CSRF refusal, logout; the auth-host allowlist (admin, introspection,
  client registration 404) and Keycloak's cookies passing on the auth host only; headers removed and kept as §5.7; IP from trusted
  proxies only; each rate layer 429 with `Retry-After`, and Redis down lets traffic through;
  breaker opens on timeouts and 502/504 and not on 500/503/4xx, answers 503 with `Retry-After`,
  closes after trial calls; GET retried once on connect failure, POST never; version routing;
  slow-route breaker separate; sizes 413/431; P42 headers and baggage end to end.
- The smoke (`--up`): a scripted sign-in through the demo realm's login page (stock theme) and a
  call through the BFF; a bearer call with the conformance user's token; the session ended in
  Keycloak then 401; a route switched off in the flags server answers 503 `FEATURE_DISABLED`
  through the gateway; a stopped service gives 503 `SERVICE_UNAVAILABLE` after the breaker opens.
- `decisions.md`: **P49 The gateway** (P47 flags server, P48 auth); guide: a new section for the
  gateway in §6 (the contract a service sees behind it) and §7 (P42, P43); `SKILL.md` names the
  trigger; `RULES.md` the conventions (a service is reached only through the gateway; never trust
  `x-identity` outside `trust-gateway`).

## 8. Failure modes

| Failure | What happens |
|---|---|
| Auth server slow or down | 503 `DOWNSTREAM_UNAVAILABLE` after ≤ 1 s, then at once while its breaker is open |
| Redis down | rate limits let traffic through (counted); web sessions cannot be read → web requests 503 `DOWNSTREAM_UNAVAILABLE`; mobile unaffected |
| A service down or hanging | its breaker opens; its routes 503 at once; others unaffected |
| A service answers 500 | passed through; breaker unaffected |
| Keycloak key rotation | the local pre-check refetches keys as Spring does; introspection decides anyway |
| A gateway instance restarts | breakers start closed; sessions survive in Redis |
| Refresh token rejected | one re-read of the session; then session ended, 401; the web app restarts sign-in |
| Gateway's client secret wrong or rotated | introspection 401 → unavailable → 503 for everyone, ERROR logs, `auth-server` breaker opens; never mass 401 and lost sessions |
| Session ended in Keycloak | the next request's introspection is inactive → gateway session ended, 401 |

## 9. Left to the builder

- Filter ordering, as long as this holds: body-size check, IP limit and header hygiene run as
  WebFilters **ahead of** Spring Security's chain (which loads sessions and checks CSRF as
  WebFilters before any gateway filter); then the security chain (session, CSRF, token fetch and
  refresh, token check); then, as gateway filters, the user limit, the route limit, breaker and
  timeout, and relay.
- How the rate limiter is wrapped for the envelope and fail-open counting.
- The exact Spring Session and Spring Cloud property names for Boot 4.1.
- The all-in-one development backend image for `--up`.
- Metric names beyond Micrometer's and Spring Cloud Gateway's own.

## 10. My calls (for Tanvir to check)

1. **A local JWT pre-check before introspection** (signature and expiry), so garbage never reaches
   the auth server; it never replaces the call.
2. **Keycloak gets its own host through the gateway** (`auth.example`), with an allowlist, instead
   of an `/auth` path: Keycloak's hostname, cookies, Google redirect URIs and `iss` stay as the
   Keycloak team runs them; inside the cluster services fetch keys and the gateway introspects on
   Keycloak's internal address (`jwk-set-uri`, `hostname-backchannel-dynamic`).
3. **Session cookie `SameSite=Lax`**, not Strict, because Strict drops it on the return from the
   sign-in page; CSRF tokens cover what Lax does not.
4. **The web app on the same site as the gateway**, split by the ingress, so no CORS for web.
5. **The gateway forwards the token and never sets identity headers**; services stay in
   `standard` mode.
6. **The rate-limit numbers in §5.5** (50/s per IP, 60/min on credential submissions, 20/s per user) as defaults.
7. **The breaker numbers in §5.6** (20-call window, 50 % failures or 80 % slow, 10 s open).
8. **New codes** `UPSTREAM_UNREACHABLE` (502) and `UPSTREAM_TIMEOUT` (504) besides
   `SERVICE_UNAVAILABLE` (503, breaker open).
9. **`Cookie` and `Set-Cookie` removed entirely** between the gateway and services.
10. **The client IP is logged in the access line**, never in metrics or traces.
11. **The gateway samples everything**; the Collector's tail sampling decides what is kept.
12. **Readiness ignores Redis and the auth server**, so their outage never empties the load
    balancer.
13. **P42 and P43 kit changes ship in this build**, and the demos move behind the gateway with
    Keycloak.
14. **Decision id P49.**
15. **Web refreshes are single-flight per session** through a short Redis lock, with one re-read
    before a session is ended, because refresh tokens are single-use.
16. **No back-channel logout**: per-instance session registries miss across replicas, and
    introspection already stops the next call.
17. **Logout is a top-level form POST**, not `fetch`.
18. **The strict auth limit covers credential submissions only** (60/min per IP); assets and the
    token endpoint get the general IP limit, for NATs.
19. **Introspection answering anything but 200 is "unavailable" (503)**, never 401, and the
    `auth-server` breaker counts it.
20. **Netty's 431 and 414 are outside the envelope**; body size is also enforced on chunked bodies.
21. **`Retry-After` on an open breaker is the configured open time (10 s)**; breaker time limiters
    follow the route timeouts.
22. **Plain Kubernetes manifests** ship with the gateway, no Helm.
23. **No `trace-id` header travels downstream**: services take `Trace-Id` from `traceparent`; a
    client's id travels as `client-request-id`.
