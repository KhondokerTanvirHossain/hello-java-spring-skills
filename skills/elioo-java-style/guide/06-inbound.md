## 6. Inbound: controllers and functional repos

### Which style

- **New service or new slice: `@RestController`** in `adapter/in/controller`. `@Valid` runs
  the custom constraints, one `GlobalExceptionHandler` covers every controller, and
  springdoc reads `@Operation`.
- **One style per service.** A repo that is already functional (router + handler) stays
  functional, and new endpoints there follow it. Never convert a repo just for style.
- Functional fits a route table that is the product itself: a gateway, a proxy, routes built
  at runtime, per-group filter chains.

### A controller

- Path: `/api/v<n>/<service>/<role>/<resource>`, for example
  `/api/v2/health-record/patient/vitals`. `<role>` is who calls it (`patient`, `doctor`,
  `admin`), and the service checks it: a route under `doctor` needs the `DOCTOR` role (see
  "Security" below). An endpoint anyone may call without a token, such as registration, goes under
  `public`: `/api/v1/user/public/register`. A resource two roles use gets a path under each.
- The caller is a `Caller` parameter (`@Parameter(hidden = true) Caller caller`): the verified
  token's subject and roles, resolved by the kit (see "Security" below). It is passed to the
  use case. Identity never comes from a path, a body or a header the client sets.
- A create endpoint also takes `@Parameter(hidden = true) IdempotencyKey key` and passes
  `key.withCommand(request)` to the use case: a retry then answers the first record instead of
  making a second ("Idempotent endpoints" below).
- `@Valid @RequestBody` on every body; `@RequestParam`/`@PathVariable` typed (enums, not
  strings).
- The result is wrapped in `ApiResponse` (`created`, `ok`, with `PaginationMeta` for
  lists) and returned as `ResponseEntity<ApiResponse<T>>` (§8): inside a `Mono` on the reactive
  stack, plain on the servlet stack.
- `@Tag` on the class, `@Operation` on every method, `@Parameter` on headers, `@Schema` on
  DTO record components.
- Class Javadoc lists the endpoints and says the caller is the verified token's subject.
- Log: entry at DEBUG, outcome at DEBUG, failure at DEBUG with `ErrorCodes.of(e)`. The
  request filter already logs every request at INFO (§7).
- No business rule, no repository, no entity.

On the reactive stack (the servlet controller is under `### Servlet` below):

```java
@RestController
@RequestMapping("/api/v2/health-record/patient/vitals")
@Tag(name = "Patient Vitals", description = "Record and list a patient's own vital signs")
@RequiredArgsConstructor
@Slf4j
public class VitalSignController {

    private final VitalSignUseCase useCase;

    @Operation(
        summary = "Record a vital sign",
        description = "Records a reading for the authenticated patient. A value its type does not allow "
            + "returns 400 with code VITAL_SIGN_VALUE_INVALID.",
        parameters = @Parameter(in = ParameterIn.HEADER, name = "Idempotency-Key", required = true,
            description = "A UUID per user action; resend the same one on a retry")
    )
    @PostMapping
    public Mono<ResponseEntity<ApiResponse<VitalSignResponseDto>>> recordOwn(
            @Parameter(hidden = true) Caller caller,
            @Parameter(hidden = true) IdempotencyKey key,
            @Valid @RequestBody RecordVitalSignRequestDto request) {

        log.debug("POST /patient/vitals");

        return useCase.recordOwn(caller, request, key.withCommand(request))
            .map(created -> ResponseEntity
                .status(HttpStatus.CREATED)
                .body(ApiResponse.created(created, "Vital sign recorded successfully")))
            .doOnSuccess(response -> log.debug("POST /patient/vitals done: status={}", response.getStatusCode()))
            .doOnError(e -> log.debug("POST /patient/vitals failed: error={}", ErrorCodes.of(e)));
    }

    @Operation(summary = "List the caller's vital signs",
        description = "Live readings of one type, newest first. Always enveloped with meta.pagination.")
    @GetMapping
    public Mono<ResponseEntity<ApiResponse<List<VitalSignResponseDto>>>> listOwn(
            @Parameter(hidden = true) Caller caller,
            @RequestParam("type") VitalSignType type) {

        log.debug("GET /patient/vitals");

        return useCase.listOwn(caller, type)
            .collectList()
            .map(readings -> ResponseEntity.ok(
                ApiResponse.ok(readings, "Vital signs retrieved successfully", PaginationMeta.single(readings.size()))))
            .doOnSuccess(response -> log.debug("GET /patient/vitals done: status={}", response.getStatusCode()))
            .doOnError(e -> log.debug("GET /patient/vitals failed: error={}", ErrorCodes.of(e)));
    }
}
```

Template: `templates/<stack>/main/adapter/in/controller/{{Feature}}Controller.java`.

### Security

Three questions, all answered in every service (decided: D4, accepted: P20):

1. **Who are you?** The service verifies the JWT itself: Spring's resource server checks the
   signature against the issuer's public keys (fetched once and cached), the expiry, the issuer
   and the audiences. No call to the auth server per request: that is the point of a JWT.
2. **May you touch this record?** Verifying the token says nothing here. Broken object level
   authorization (another user's id in the path) is number one in the OWASP API Top 10, and the
   most important check for health data. It is the service's job, on every read and write:
   - identity comes from the token, never from the path or body for one's own data
     (`/patients/me/profile`, not `/patients/{userId}/profile`);
   - every query that serves a caller includes the owner (`findLiveByIdAndOwner(id,
     patientId)`), instead of fetching first and checking after; an owned entity's repository
     has no way to read or update by id alone (§9, accepted: P21);
   - someone else's record answers **404, not 403**, so its existence is not revealed;
   - every endpoint that takes an id has a test "another user's id gives 404", in both
     directions (the template's `otherCallerGets404ForTheSameId` and `ownerReadsOwnRecord`).
   Product rules (who may edit a patient's name) are product decisions, applied in one policy
   method per aggregate.
3. **May your role call this route?** The service checks it, in its own security chain, before
   any controller runs; a gateway may check as well, as a second layer. `elioo.security.roles`
   lists the role segments the service's routes use (`patient,doctor`). Each becomes a matcher:
   `/api/*/*/doctor/**` needs `hasRole("DOCTOR")`, the roles from `elioo.security.roles-claim` (a claim name, or a
   dotted path such as `realm_access.roles`) holding `DOCTOR`, matched regardless of case.
   `/api/*/*/public/**` needs no token. **Everything else is denied** (403), so a route under a
   role nobody listed cannot be reached by accident; and `RouteRoleCheck` refuses to **start** a
   service with such a route, naming it, so it never gets that far (a functional route is read
   with its nesting, every branch of a path `or` included). A public route takes no
   `Caller`: there is none.

`core/security/SecurityConfig` builds the one chain from `elioo.security.mode`:

| `elioo.security.mode` | For | What runs |
|---|---|---|
| `standard` (default) | production | JWT verified locally; record-level checks; access tokens short (5 minutes) |
| `strict` | payments, admin actions, health record exports | `standard` plus a `TokenRevocationCheck` bean on every request; the app refuses to start without one |
| `trust-gateway` | demos and PoCs on a network nobody else can reach | the gateway's identity header (`elioo.security.identity-header`, default `x-identity`) and roles header (`elioo.security.roles-header`, default `x-roles`, comma-separated); a WARN at startup |

```properties
elioo.security.roles=patient,doctor      # every role segment the routes use; "public" is implied
```

- Health, info, the API docs and `public` routes are open; a role route needs its role; every
  other request is denied.
- The issuer and the audience are Spring Boot's own properties, from the environment:
  `spring.security.oauth2.resourceserver.jwt.issuer-uri` and `.audiences` (`JWT_AUDIENCE`). The
  `aud` names **the system** (for example `health-api`), not the service: one user token is
  forwarded from service to service, so every service of the system accepts it, while the check
  still refuses a token the same issuer made for another system. In `standard` and `strict` the
  app **refuses to start without an audience**: without it, a token the same issuer minted for any
  other system would pass. Locally the mock issuer puts `default` in `aud`, and
  `application-local.properties` expects it. Roles come from `elioo.security.roles-claim`
  (`roles` by default).
- Roles the service does not know (`offline_access`, `default-roles-<realm>`) are harmless: they
  match no route.
- A token must name its caller: one without a `sub` is 401. The subject is the `userId` on every
  log line and the auditor of every write.
- Refusals answer in the envelope: 401 `AUTH_REQUIRED` (no token, bad signature, expired, wrong
  issuer or audience, no subject, revoked), 403 `AUTH_FORBIDDEN`, and 503 `DOWNSTREAM_UNAVAILABLE`
  when the issuer or the revocation store cannot be reached (the token may be fine; a 401 would
  send a client into a re-login loop). Nothing in the security chain answers with Boot's own error
  body or logs the request's query string.
- **One order after authentication, on both stacks.** `CallerContextFilter`, the chain's filter right
  after authentication, runs: (1) the token's own `userId` and `tenantId` into the log context, so every
  line after authentication carries them, a refusal's included; (2) in `strict` mode the
  `TokenRevocationCheck`: a revoked token is 401 `AUTH_REQUIRED` whatever its other headers (a
  malformed `X-Subject-Ref` included), the check failing is 503; (3) `X-Subject-Ref` (§18): a malformed
  one is 400 `FIELD_INVALID`, logged with the client's own `userId`; (4) the rest of the chain, with the
  recorded caller's `userId` (`ref:<value>` when the header applied); a layer's filters (the tenant
  admission) come after it (`StrictModeIntegrationTest`, `SubjectRefIntegrationTest`).
- Origin or CORS checks are not security for an API: browsers enforce them, Postman and scripts
  do not. mTLS proves the caller is one of our services, not who the user is; it is
  infrastructure (a service mesh), not application code.

**Per system and environment.** Set on every service of the system:

| Setting | Value |
|---|---|
| `spring.security.oauth2.resourceserver.jwt.issuer-uri` | the identity provider's public issuer |
| `spring.security.oauth2.resourceserver.jwt.jwk-set-uri` | the provider's internal key-set URL, so keys are fetched inside the cluster while `iss` is checked against the public issuer; not set when the provider has one public URL. With tenant realms (§18) it serves the shared issuer only |
| `elioo.tenancy.internal-issuer-base` | with tenant realms only (§18): the internal address of the realms, ending in `/realms/`, so each realm's keys are fetched inside the cluster too; not set when the provider has one public URL |
| `JWT_AUDIENCE` | the system's audience |
| `elioo.security.roles-claim` | `roles` by default, or the provider's path (`realm_access.roles`); every dot separates names, so a claim whose own name holds a dot (a URL-style name) is read as a path and cannot be named |

**Your day as a developer**

| Activity | How | Needs a server? |
|---|---|---|
| Unit tests | Use cases take a `Caller`; the test builds one: `new Caller("user-a", Set.of("PATIENT"))` | no |
| Controller tests | a mock JWT on the request, no issuer; how, per stack: `### Reactive`, `### Servlet` below | no |
| Integration tests | Real signed tokens: `headers.setBearerAuth(TestJwts.token("user-a", "DOCTOR"))`; `TestSecurityConfig` verifies them with the test key | the Postgres container only |
| Running locally | `docker compose up` starts Postgres and **mock-oauth2-server**, a real OIDC issuer that signs a token for any subject; `application-local.properties` points the issuer at it. A system on the Keycloak overlay runs Keycloak locally instead, behind the gateway, as the demos do | the mock (or Keycloak), in Docker |
| Postman, curl, debugging | fetch a token from the mock (below), send it as `Authorization: Bearer …`; breakpoints work as before | the mock |

```bash
curl -s -X POST localhost:8090/default/token \
  -d grant_type=client_credentials -d client_id=user-a -d client_secret=any -d role=PATIENT \
  | jq -r .access_token      # role= puts "roles": ["PATIENT"] in the token (the compose file's JSON_CONFIG)
```

Kit, on both stacks: `core/security/` (`SecurityConfig`, `SecurityMode`, `SecurityProperties`, `Caller`,
`CallerArgumentResolver`, `CallerWebConfig`, `SecurityErrorWriter`, `TokenRevocationCheck`,
`TrustGatewayAuthenticationConverter`, `RouteRoleCheck`, `RolesClaim`); tests `RolesClaimTest`, `RolesClaimPathIntegrationTest`, `SecurityIntegrationTest`,
`RouteRoleCheckIntegrationTest`, `RouteRoleCheckTest`,
`StrictModeIntegrationTest`, `TrustGatewayModeIntegrationTest`, `IssuerDownIntegrationTest`,
`JwtValidationIntegrationTest` (Boot's own decoder against a key set served by WireMock: wrong
audience and wrong issuer are 401), `StrictModeStartupTest`.

### Idempotent endpoints

A phone that loses the network after the server saved a booking retries, and without protection
the patient has two bookings. Only the service knows whether the first write committed, so the
protection lives in the service, in the same transaction as the write (accepted: P44; design:
`docs/superpowers/specs/2026-12-04-idempotency-design.md`).

- **Marking.** A controller method marks its endpoint idempotent by taking `IdempotencyKey key`
  (`@Parameter(hidden = true)`, like `Caller`) and passing `key.withCommand(request)` to the use
  case: the kit adds the request's fingerprint (the method, the route pattern, the resolved path
  variables and the body's canonical JSON, hashed). Marked means required. The kit's resolver
  reads the `Idempotency-Key` header: missing is 400 `FIELD_REQUIRED`
  (`Missing header: Idempotency-Key`); present but not 1–255 characters of `[A-Za-z0-9_-]` (an
  empty value included) is 400 `FIELD_INVALID` (`Invalid header: Idempotency-Key`). The gateway
  checks the same form. `@Operation(parameters = @Parameter(in = ParameterIn.HEADER, …))`
  documents the header, as in the sample above. A functional handler takes the
  key from `IdempotencyKeyArgumentResolver.from(request)`, zipped with the caller and the body.
- **The header contract, for clients.** A UUID per user action (one tap on "Book"), made before
  the first attempt; the same UUID, with the same body, on every retry of that action; retries
  within minutes (a key is kept 24 hours, `elioo.idempotency.ttl`, then forgotten). A retry
  answers what the first attempt answered: the same status and the same id, with the record as it
  is now. The same key with another body, or under another path variable, is 422
  `IDEMPOTENCY_KEY_REUSED`. A retry while the first attempt still runs waits for it up to 5 s,
  then is 409 `IDEMPOTENCY_IN_PROGRESS`: retry later. Keys belong to the caller: two users never
  share one. A first attempt that failed is not remembered, so its retry runs again.
- **Which endpoints may be marked.** Only one whose result is one resource identified by an id: a
  create, or an action that returns the resource it changed. Every create (`POST`) endpoint is
  marked unless its slice states why not (the templates mark theirs). An endpoint that returns a
  list, a batch or no body stays unmarked, its reason stated in the controller's Javadoc. `PUT`,
  `DELETE` and reads are idempotent by nature and stay unmarked.
- **Public routes are never marked.** A `public` route has no caller, so a key would be shared by
  everyone and a replay would read a resource nobody owns: a `public` controller route whose method
  takes `IdempotencyKey` refuses the service's start, naming it (`IdempotencyRouteCheck`). On the
  reactive stack a functional route is not checked at start (its handler's parameters are not
  visible): one that resolves the key with no caller answers 401 `AUTH_REQUIRED` at runtime instead.
- What the use case does with the key (claim first, complete last, the replay) is §9,
  "Idempotency: the claim inside the transaction"; the codes are in §8's catalogue.

Kit, on both stacks: `core/idempotency/` (`IdempotencyKey`, `IdempotencyKeyArgumentResolver`,
`IdempotencyWebConfig`, `RequestFingerprint`, `IdempotencyRouteCheck`); tests `IdempotencyKeyTest`,
`RequestFingerprintTest`, `IdempotencyKeyArgumentResolverTest`, `IdempotencyRouteCheckTest`,
`IdempotencyIntegrationTest`. A controller test that reaches a marked route imports
`IdempotencyWebConfig` and sends the header.

### Auth providers: Keycloak or Firebase

One contract is what the gateway and every service rely on. The provider is chosen when a system starts: Keycloak for complicated systems, Firebase for simple ones and proofs of concept. No service code branches on it. A call made for a user forwards that user's token, with no client credentials. How the kit reads roles and what the `aud` names are is under Security above.

What any provider must give, and what the kit and the gateway assume:

| # | The contract | Keycloak | Firebase |
|---|---|---|---|
| C1 | OIDC discovery at `<issuer>/.well-known/openid-configuration` and a public key set | yes | yes (`https://securetoken.google.com/<project>`) |
| C2 | Signed JWT access tokens (RS256) | yes | the ID token is the access token |
| C3 | `sub` on every token: the user's stable id | yes | the Firebase uid |
| C4 | `aud` contains the **system's** audience | audience mapper (overlay) | the project id: one project per system and environment |
| C5 | Roles at a configured claim path | `realm_access.roles`, realm roles | top-level `roles`, a custom claim |
| C6 | Access tokens live ≤ 5 minutes | 300 s | **1 hour (relaxed)** |
| C7 | The gateway can ask, per request, whether a token is still good | RFC 7662 introspection with the gateway's client | **Admin SDK verify with revocation check (relaxed: not RFC 7662)** |
| C8 | Web sign-in through the gateway (authorization code, confidential client, BFF) | gateway client (overlay) | **none: web uses bearer (relaxed)** |
| C9 | Mobile sign-in: authorization code + PKCE (S256), public client, refresh tokens | mobile client (overlay) | Firebase SDK |
| C10 | Refresh tokens used once (rotation) | realm setting (overlay) | Firebase's own |
| C11 | Lockout after repeated failed sign-ins | brute-force detection (overlay) | **Firebase's own abuse limits (relaxed: not configurable)** |
| C12 | Sign-out ends the session, and C7 then says "inactive" | RP-initiated logout; session end | **sign-out does not revoke; revoking a user does (relaxed)** |
| C13 | Roles and accounts managed outside the services | Keycloak admin console | the role tool (`platform/firebase/README.md`) |

**Firebase relaxations, in one place.** The guide lists C6, C7, C8, C11 and C12 as relaxed on
Firebase, with what each costs: a stolen token works up to an hour unless the user is revoked;
anything in the browser can read the token (XSS); lockout is Google's, not ours; a plain sign-out
leaves the last token valid until it expires. The rule in the guide:
**if a system cannot accept these, it uses Keycloak.**

**What the engineer sets, per system and environment:**

| Setting | Where | Keycloak | Firebase |
|---|---|---|---|
| `spring.security.oauth2.resourceserver.jwt.issuer-uri` | every service | `https://<kc-host>/realms/<realm>` | `https://securetoken.google.com/<project>` |
| `spring.security.oauth2.resourceserver.jwt.jwk-set-uri` | every service | Keycloak's internal key-set URL, so keys are fetched inside the cluster while `iss` is checked against the public issuer (gateway design §5.2); with tenant realms, the shared realm's | not set |
| `elioo.tenancy.internal-issuer-base` | a service with tenant realms (§18) | Keycloak's internal `…/realms/` address, so each tenant realm's keys are fetched inside the cluster too | not set |
| `JWT_AUDIENCE` | every service | the system's audience | the project id |
| `elioo.security.roles-claim` | every service | `realm_access.roles` | `roles` (the default) |
| provider and its credentials | the gateway (gateway design) | `keycloak`: issuer, client id, client secret | `firebase`: project id, service-account key |

**Machine identities: the two exceptions.** No service acts as a machine of its own; a call made
for a user carries the user's token. There are two exceptions, and only two. A trusted internal
service's own client-credentials token holding `elioo.security.service-role` (`internal-service`)
may call another service and relays the `userId` baggage it was sent (§7, P42 option b); with tenancy
it carries no tenant and reaches platform routes only. And with tenancy, a tenant's own system calls
with an `api-client` token, a client-credentials token whose `tenant_id` its client sets: it is that
tenant's caller, on tenant routes, and may name the person it acts for in `X-Subject-Ref` (Tenants,
below; §18, P51).

Setting up: Keycloak is set up with the overlay and proven with conformance, as `platform/keycloak/README.md` and `platform/keycloak/GO-LIVE.md` describe; Firebase is set up as `platform/firebase/README.md` describes, which also covers the role tool.

### Behind the gateway

Nothing reaches a service except through the gateway (`platform/gateway/`, accepted: P49). No ingress, NodePort or route sends outside traffic to a service; its Kubernetes Service is `ClusterIP`. The gateway checks the token on every request, so a service behind it sees a request that was good a moment ago, and still verifies it.

What a service sees:

- `Authorization: Bearer <token>`, unchanged. In `standard` the service verifies the JWT again; the gateway's check does not replace it. On the web path the gateway puts the session's token here, so a service cannot tell a browser from a mobile app.
- Never `x-identity` or `x-roles`: the gateway sets neither and strips both from every request. They count only in `trust-gateway` mode.
- Never `Cookie`: the gateway removes it, and a `Set-Cookie` coming back from a service.
- `client-request-id`, the client's own `trace-id` when it is letters, digits and dashes (64 at most); `X-Forwarded-For`, rewritten from trusted values; and an `Idempotency-Key` the gateway has already checked (1 to 255 characters of `[A-Za-z0-9_-]`, else 400 `FIELD_INVALID` at the gateway). The service checks it again (§6 Idempotent endpoints).
- `traceparent` and `baggage` from the gateway only. The gateway starts every trace, and sets `baggage: userId=<sub>` after an active verdict.

A `public` route (`/api/v<n>/<service>/public/...`) arrives without `Authorization`, and the service treats it as anonymous as before.

A client can get these refusals from the gateway, all in the envelope (§8):

| Code | Status | Meaning |
|---|---|---|
| `RATE_LIMITED` | 429 | too many requests, with `Retry-After` |
| `PAYLOAD_TOO_LARGE` | 413 | the body is over the route's limit |
| `UPSTREAM_UNREACHABLE` | 502 | the service could not be reached |
| `SERVICE_UNAVAILABLE` | 503 | the service's breaker is open, with `Retry-After: 10` |
| `UPSTREAM_TIMEOUT` | 504 | the service did not answer in time |
| `TENANT_NOT_READY` | 503 | the tenant is new, or the gateway has not yet read the tenant registry to the end since it started; retry, with `Retry-After: 5` |
| `TENANT_SUSPENDED` | 403 | the tenant is suspended or being offboarded |
| `TENANT_MODE_MISMATCH` | 403 | the token's mode does not fit the route group's mode |

`AUTH_REQUIRED` (401) and `DOWNSTREAM_UNAVAILABLE` (503) also come from the gateway. The 503 means the auth server could not be asked, so the gateway cannot say whether the token is good: it never means "sign in again", and a client waits and retries after `Retry-After` (10 seconds). Only `AUTH_REQUIRED` means the token is no good. A header block over 16 KB and a request line over 8 KB are answered by the web server with a plain 431 and 414, outside the envelope.

#### Tenancy at the gateway

With tenancy on (`ELIOO_TENANCY_ENABLED=true`, off by default and then nothing below applies; §18, accepted: P51) the gateway tells tenants apart at the door, from an in-memory copy of the registry topic `platform.tenant.v1`. It holds no database and mints no token.

- **Route groups, one mode each.** Every non-public route belongs to one group, and a group names one mode: `realm`, `organization` or `api-client` (or is a platform group, which binds no tenant). A request belongs to the first group, in the order written, whose host side and path side match. An unknown host, or a non-public route in no group, is 404 with no token check; on an unknown host so are sign-in start, the sign-in callback and logout.
- **How each mode finds the tenant.** The token is introspected on every request as before; the answer carries `tenant_id` and `tenant_mode`. `realm`: the realm of the token's issuer. `organization`: the id of the one organization in the introspected `organization` claim, which must come from the shared realm. `api-client`: the client id. The tenant found must match `tenant_id`, the group's mode and the host.
- **Stale or doubtful identities.** A token whose realm or organization belongs to a removed tenant is 401 before introspection. An identity claimed by two tenants resolves to nobody (401, one ERROR per conflict), never "the last record wins".
- **The token travels unchanged.** The gateway adds no tenant header; each service reads the tenant from the verified token (see Tenants below).
- **What a service sees.** Never `X-Tenant` or any caller's tenant header (the gateway strips them, in any letter case), and no tenant baggage. `X-Subject-Ref` arrives only on an `api-client` group from a client token, once and valid; there, twice or malformed it is 400 `FIELD_INVALID`. From a user token, or on any other group, it is dropped.
- **Refusals.** The three tenant codes in the table above, plus `AUTH_REQUIRED` for a tenant route with no tenant, an unknown tenant or a removed one. A refusal by the tenant gate never ends the web session.
- **Rate limits.** A tenant layer joins the others, in the order `ip`, `signin`, `tenant`, `user`, `route`; a tenant's `limits.requestsPerSecond` sets its rate. With a tenant, the user and route layers count the user within the tenant, as a subject reference (`ref:<id>`) is unique only there: two partners naming the same reference never share a bucket.
- **Readiness.** The gateway is not ready until `platform.tenant.v1` has been read to the end once (health indicator `tenantRegistry`), and never serves a tenant from an empty copy. Until then no host is known to be a tenant's, so every route that needs a token, on any host, is 503 `TENANT_NOT_READY` with `Retry-After: 5` before its token is checked, and so is a sign-in start (but the shared realm's on a host the settings name). A Kafka outage after that keeps the copy.
- **Web sign-in.** Per host: a realm tenant's host signs in to that tenant's realm; any other host to the shared realm, asking for the organization where a group uses that mode. Where no host belongs to one tenant, a tenant-code page (`GET /sign-in`) asks for the code and answers the same for any code it cannot use. Its sign-in returns to the shared host and the session lives there, so it needs the shared host's redirect and post-logout URIs on every realm tenant's gateway client, and a `realm` group on the shared host (the gateway README, `## Tenancy`, has the details).

The settings, the groups and the provisioning the gateway needs are in `platform/gateway/README.md`, section `## Tenancy`; the tenant model is §18.

A service behind the gateway sets `jwk-set-uri` to Keycloak's internal address, and `issuer-uri` to the public one, so keys are fetched inside the cluster while `iss` is still checked against the public issuer (the table under Auth providers). A service with tenant realms also sets `elioo.tenancy.internal-issuer-base` to Keycloak's internal `…/realms/` address, so each realm's keys are fetched inside the cluster as well (§18).

How the gateway is built, its settings, routes, limits and Kubernetes manifests are in `platform/gateway/README.md`.

### Tenants

A service that serves tenants (§18, accepted: P51) reads the tenant from the verified token, as it
reads the subject, and from nowhere else:

- **`Caller.tenantId`.** `Caller` is `Caller(userId, roles, tenantId)`: the token's `tenant_id` claim
  (a slug), or `null` without tenancy. A header, path, query, body or baggage never sets it. Unit tests
  build one: `new Caller("user-a", Set.of("PATIENT"), "alpha")`.
- **Tenant routes and platform routes.** Every `/api` route is one or the other:
  `elioo.tenancy.tenant-routes` (default `/api/**`) need a caller with a tenant, and
  `elioo.tenancy.platform-routes` serve shared data or operations and never bind one. `RouteRoleCheck`
  refuses the start when a route is neither or both, a `public` route is a tenant route, or a platform
  pattern matches no route. A service token (P42) is 401 on a tenant route.
- **The modes, as a service sees them.** The token's `tenant_mode` is `realm` (the tenant's own realm
  issued it: `elioo.tenancy.issuer-base`, §18), `organization` (the shared realm, the active
  organisation) or `api-client` (the tenant's own system). The service admits a mode only when the
  tenant's record lists it: otherwise 403 `TENANT_MODE_MISMATCH`. An unknown tenant is 503
  `TENANT_NOT_READY` with `Retry-After: 5`, a suspended one 403 `TENANT_SUSPENDED`.
- **`X-Subject-Ref`.** With an `api-client` token, the header (`[A-Za-z0-9._-]{1,128}`) names the
  person the client acts for: `userId` becomes `ref:<value>`, roles and tenant stay the token's; a
  malformed one is 400 `FIELD_INVALID`. From any other token it is ignored with one WARN. A valid value
  is the caller's subject: `userId=ref:<value>` is on every log line and in the baggage, like any
  subject, not hashed (P30). So the client sends an opaque id, never a name or an email. A malformed
  or ignored value is never logged.

### In a functional repo

When the repo already routes functionally, a slice gets a router and a handler instead of a
controller:

- `adapter/in/router/{{Feature}}Router.java`: a `@Configuration` with one
  `RouterFunction<ServerResponse>` bean. Paths come from `RouteNames` constants. Literal
  paths are registered before `{variable}` paths (`/vitals/latest` before `/vitals/{id}`),
  or the variable route captures them. Group checks go in `.before(…)`.
- `adapter/in/handler/{{Feature}}Handler.java`: binds the request, validates through an
  injected `jakarta.validation.Validator`, calls the use case, wraps the result in
  `ApiResponse`. No per-handler `onErrorResume`. A bad request gets the codes a controller's
  binding gets (§8): a missing body, or a missing or unparsable parameter, is `REQUEST_INVALID`; a
  body that breaks its constraints is `FIELD_INVALID` with `Invalid fields: …` naming every such
  field, never its value.
- Errors go through the same `GlobalExceptionHandler` as in a controller repo: the
  `@RestControllerAdvice` handles an error a handler *signals* in its `Mono` (seen on Boot 3.4
  and 4.1). An exception **thrown** before the `Mono` exists skips it, and Boot answers 500 with
  its own body: parse path variables and query parameters inside the chain
  (`Mono.fromCallable(() -> parseId(request.pathVariable("id")))`), never before it.
- API docs go in `@RouterOperations` on the router bean.
- Identity, logging and envelope rules are the same as for a controller.

Templates: `templates/reactive/functional/adapter/in/router/{{Feature}}Router.java`,
`templates/reactive/functional/adapter/in/handler/{{Feature}}Handler.java`.

### Reactive

`SecurityConfig` builds a `SecurityWebFilterChain` on `ServerHttpSecurity`. A functional handler
takes its caller from `CallerArgumentResolver.from(request)`. `TokenRevocationCheck.isRevoked`
returns `Mono<Boolean>`.

| Activity | How | Needs a server? |
|---|---|---|
| Controller tests | `@WebFluxTest` + `webTestClient.mutateWith(mockJwt().jwt(j -> j.subject("user-a")).authorities(new SimpleGrantedAuthority("ROLE_PATIENT")))` (`spring-boot-starter-security-test`). `@WebFluxTest` does not load the kit's security chain either: the test imports it, `@Import({SecurityConfig.class, SecurityErrorWriter.class, CallerWebConfig.class, GlobalExceptionHandler.class, ClockConfig.class, LoggingConfig.class})` (§11) | no |

A controller taking `Pageable` gets the kit's `CappedPageableArgumentResolver` (registered by
`PageableConfig`): a `size` above 100 is 400 `FIELD_INVALID`, and the resolver's own cap of 100 stays
as a second net. A functional handler that reads `size` itself calls `PageSizeRule.check`.

Kit: `kit/reactive/src/main/java/{{rootPath}}/core/security/`.

### Servlet

`SecurityConfig` is a `SecurityFilterChain` bean on `HttpSecurity`, with the same three modes, the
same open paths and the same route rule: one matcher per configured role, `public` open, and
everything else denied.

```java
http.authorizeHttpRequests(requests -> {
    requests.requestMatchers(OPEN_PATHS).permitAll();
    requests.requestMatchers(rolePath(SecurityProperties.PUBLIC_SEGMENT)).permitAll();   // /api/*/*/public/**
    for (String role : properties.roles()) {
        requests.requestMatchers(rolePath(role)).hasRole(SecurityProperties.authorityOf(role));   // /api/*/*/doctor/** needs DOCTOR
    }
    // Deny by default: a route whose role segment is no configured role is refused.
    requests.anyRequest().denyAll();
});
```

`standard` and `strict` refuse to start without an audience, and `strict` without a
`TokenRevocationCheck` bean, as on the reactive stack. A refusal answers the same status and code
as there. Where the servlet chain differs:

- **Stateless.** `SessionCreationPolicy.STATELESS`: no session and no saved request; every request
  authenticates itself.
- **Its own filter is not a bean.** `CallerContextFilter` (§7) is added right after the
  authentication filter (`BearerTokenAuthenticationFilter`, or trust-gateway's
  `AuthenticationFilter` over `TrustGatewayAuthenticationConverter`), and runs strict mode's
  revocation check itself, in the order above. As a bean, the servlet container would run it a
  second time, outside the chain. `CallerBaggageFilter` is the exception,
  on purpose: registered right after the chain, it opens the caller's `userId` baggage there (§7).
- **An anonymous caller is no caller.** The servlet chain marks a request without a token as
  anonymous, and Spring counts that as authenticated. `CallerArgumentResolver`, a
  `HandlerMethodArgumentResolver` that reads `SecurityContextHolder` (registered by
  `CallerWebConfig`), answers it 401 `AUTH_REQUIRED`, never a `Caller` named `anonymousUser`.
- **The issuer unreachable is still 503.** Spring's servlet resource server rethrows an
  `AuthenticationServiceException` (keys that cannot be fetched), and Boot's issuer-uri decoder
  wraps a failed issuer lookup in an exception nothing translates; either would leave the chain as
  a 500. `SecurityConfig` answers both 503 `DOWNSTREAM_UNAVAILABLE`.
- **Nothing reaches `/error`.** Every refusal is written where it happens, and `/error`, like
  every unlisted path, is denied (fail closed): a forward there would turn any status into 401 or
  403. Spring's firewall refuses a path that is not normalised (a `;` parameter, a `//`) before
  the chain runs; its default handler forwards to `/error`. The kit's `RequestRejectedHandler`
  bean answers 400 `HTTP_400` in the envelope instead, as on the reactive stack, and its log line
  names no path.
- **Revocation is blocking.** `TokenRevocationCheck.isRevoked(Jwt)` returns `boolean`; a failure
  is thrown, logged once with its stack trace, and answered 503.
- **Controllers only.** `RouteRoleCheck` reads the `RequestMappingHandlerMapping` patterns,
  class-level prefixes included. The servlet stack has no functional router, and `RouteRoleCheck`
  refuses to start a service that declares one (a `RouterFunction` bean puts its routes in a
  `RouterFunctionMapping`, which the check cannot read): `A functional router is registered: …
  (GUIDE §6: no functional router on the servlet stack)`.
- `SecurityErrorWriter` writes the envelope to the `HttpServletResponse`; the last-resort handler
  for filter errors (§8) writes through it too.

A controller, with plain return types: the request runs on its own virtual thread, and a failure
is thrown to `GlobalExceptionHandler`. A list takes Spring Data's `Pageable` (`page`, `size`,
`sort` from the query; `@PageableDefault` for the defaults) and answers one page with
`PaginationMeta.of(page, size, total)`; a sort property the record does not map is 400
`FIELD_INVALID` (§9), and so is a `size` above 100: `PageSizeInterceptor` runs `PageSizeRule.check`
before the controller, and `spring.data.web.pageable.max-page-size=100` stays as the second net. The DEBUG lines are the same as on the reactive stack (§7).

```java
@PostMapping
public ResponseEntity<ApiResponse<VitalSignResponseDto>> recordOwn(
        @Parameter(hidden = true) Caller caller,
        @Parameter(hidden = true) IdempotencyKey key,
        @Valid @RequestBody RecordVitalSignRequestDto request) {

    log.debug("POST /patient/vitals");

    try {
        ResponseEntity<ApiResponse<VitalSignResponseDto>> response = ResponseEntity
            .status(HttpStatus.CREATED)
            .body(ApiResponse.created(useCase.recordOwn(caller, request, key.withCommand(request)),
                "Vital sign recorded successfully"));
        log.debug("POST /patient/vitals done: status={}", response.getStatusCode());
        return response;
    } catch (RuntimeException e) {
        log.debug("POST /patient/vitals failed: error={}", ErrorCodes.of(e));
        throw e;
    }
}

@GetMapping
public ResponseEntity<ApiResponse<List<VitalSignResponseDto>>> listOwn(
        @Parameter(hidden = true) Caller caller,
        @RequestParam("type") VitalSignType type,
        @PageableDefault(size = 20, sort = "measuredAt", direction = Sort.Direction.DESC) Pageable pageable) {

    log.debug("GET /patient/vitals");

    try {
        Page<VitalSignResponseDto> page = useCase.listOwn(caller, type, pageable);
        ResponseEntity<ApiResponse<List<VitalSignResponseDto>>> response = ResponseEntity.ok(
            ApiResponse.ok(page.getContent(), "Vital signs retrieved successfully",
                PaginationMeta.of(page.getNumber(), page.getSize(), page.getTotalElements())));
        log.debug("GET /patient/vitals done: status={}", response.getStatusCode());
        return response;
    } catch (RuntimeException e) {
        log.debug("GET /patient/vitals failed: error={}", ErrorCodes.of(e));
        throw e;
    }
}
```


| Activity | How | Needs a server? |
|---|---|---|
| Controller tests | `@WebMvcTest` + `MockMvcTester`, the request built with the `jwt()` post-processor: `mvc.get().uri(…).with(jwt().jwt(j -> j.subject("user-a")).authorities(new SimpleGrantedAuthority("ROLE_PATIENT")))` (`spring-boot-starter-security-test`). `@WebMvcTest` does not load the kit's security chain: the test imports it, `@Import({SecurityConfig.class, SecurityErrorWriter.class, CallerWebConfig.class, GlobalExceptionHandler.class, ClockConfig.class, LoggingConfig.class})` (§11) | no |

Kit: `kit/servlet/src/main/java/{{rootPath}}/core/security/`; the same tests, `WhoAmIRoute` a
`@RestController`, and `CallerArgumentResolverTest` (the anonymous caller).

### Rules

- **Enforced** `*Controller` classes live only in `adapter.in.controller` (ArchitectureTest).
- **Convention** New services and slices use `@RestController`; One style per service, and a functional repo stays functional.
- **Convention** Paths are `/api/v<n>/<service>/<role>/<resource>`; endpoints without a token go under `public`.
- **Convention** No health data or personal data in a URL: not in the path, not in the query string. Ids only; values go in the body. A filter that picks a kind of record (an enum such as `type`) may be a query parameter; values about the person (readings, names, diagnoses, severity) may not. A URL reaches access logs, browser history and, since D17's amendment, stack traces. (accepted: P33)
- **Enforced (kit)** Every request except health, info, API docs and `public` routes needs a caller; in `standard` and `strict` the service verifies the JWT itself (`SecurityIntegrationTest`). (decided: D4)
- **Enforced (kit)** A route under a role segment needs that role; anything else is denied (`SecurityIntegrationTest`: a patient token on a doctor route is 403). (accepted: P20)
- **Enforced (kit)** Roles come from `elioo.security.roles-claim`, a claim name or a dotted path (`realm_access.roles`); a missing path or a non-list value means no roles, never an error; role names match regardless of case, from a token or the trust-gateway roles header (`RolesClaimPathIntegrationTest`, `TrustGatewayModeIntegrationTest`). (decided: D4)
- **Convention** A token's audience names the system, not the service (`JWT_AUDIENCE`); every service of the system checks it. (decided: D4)
- **Enforced (kit)** The service does not start with a route under a role segment `elioo.security.roles` does not list (`RouteRoleCheck`; violation fixture `route_role_not_configured`). (accepted: P20)
- **Convention** Someone else's record is 404, not 403: the owner is in the query, and each endpoint that takes an id has the "another user's id gives 404" test in both directions (the templates carry it). The owner in the query is enforced (§9, P21); answering 404 rather than 403 is not. (decided: D4)
- **Convention** The caller is a `Caller` (controller parameter, or `CallerArgumentResolver.from(request)` in a functional handler), passed to the use case; identity never comes from a path, body or client-set header. (decided: D4)
- **Convention** `elioo.security.mode` is `standard` in production, `strict` where revocation must be immediate, `trust-gateway` only for demos and PoCs. (decided: D4).
- **Convention** Every request body is `@Valid`; every response is an `ApiResponse` inside `ResponseEntity`.
- **Convention** A create endpoint takes `IdempotencyKey` unless its slice states why not; only an endpoint whose result is one resource identified by an id may (a list, a batch or no body is unmarked with its reason). (accepted: P44)
- **Enforced (kit)** A marked endpoint without `Idempotency-Key` is 400 `FIELD_REQUIRED`; a key that is not 1–255 characters of `[A-Za-z0-9_-]` is 400 `FIELD_INVALID`; a `public` controller route that takes `IdempotencyKey` refuses the start, while a reactive functional route is not checked at start and answers 401 at runtime instead (`IdempotencyIntegrationTest`, `IdempotencyRouteCheckTest`). (accepted: P44)
- **Convention** `@Tag`, `@Operation`, `@Parameter` and `@Schema` document every endpoint.
- **Convention** Controllers log at DEBUG only (entry, outcome, `ErrorCodes.of(e)` on failure) and hold no business rule.
- **Enforced (kit)** [servlet] The security chain answers every refusal itself, in the envelope, with reactive's status and code: a path the firewall rejects is 400 `HTTP_400`, never a forward to `/error`; an unreachable issuer or revocation store is 503 `DOWNSTREAM_UNAVAILABLE`, never a rethrown 500; and an anonymous caller is 401 `AUTH_REQUIRED`, never a `Caller` (`SecurityIntegrationTest`, `IssuerDownIntegrationTest`, `StrictModeIntegrationTest`, `CallerArgumentResolverTest`). (decided: D4)
- **Enforced (kit)** [servlet] No functional router: every route is an annotated controller method, the only kind `RouteRoleCheck` reads; a `RouterFunction` bean refuses the start (`RouteRoleCheckTest`; violation fixture `no_functional_router`).
- **Enforced (kit)** A page `size` above 100 answers 400 `FIELD_INVALID` naming `size`, never a silent clamp, whatever form the resolver would read as that number (`+500`, digits of another script); the resolver's own cap of 100 stays as a second net (`PageSizeRuleTest`, `PageSizeIntegrationTest`). (accepted: P39)
- **Convention** [reactive] A functional handler that reads `size` itself calls `PageSizeRule.check` before building its `Pageable`. (accepted: P39)
- **Convention** [reactive] Functional repos: `adapter/in/router` + `adapter/in/handler`, `RouteNames` constants, literal paths before `{variable}` paths, group checks in `.before(…)`, an injected `Validator`, errors through `GlobalExceptionHandler` (signalled, never thrown), docs in `@RouterOperations`.
- **Convention** The auth provider is chosen when a system starts: Keycloak, or Firebase only for a system that accepts its relaxations (C6, C7, C8, C11, C12); one that cannot uses Keycloak. (accepted: P48)
- **Convention** One Keycloak realm serves one system; it is set up with platform/keycloak/apply-overlay.sh and proven with conformance.sh before go-live, and the realm export is the record. (accepted: P48)
- **Convention** A call made for a user forwards that user's token; the one machine identity between services is a trusted internal service's own client-credentials token holding the `internal-service` role, which relays the `userId` it was sent (§7, P42 option b), and with tenancy the one other is a tenant's `api-client` token (§18, P51); work with no user behind it goes through event messaging. (accepted: P48, P42, P51)
- **Convention** No secret (client secret, admin password, service-account key) in git, in overlay.env or in a realm export. (accepted: P48)
- **Convention** A service is reached only through the gateway; no ingress, NodePort or route sends outside traffic to it directly. (accepted: P49)
- **Convention** `x-identity` and `x-roles` are trusted only in `trust-gateway` mode; the gateway never sets them and strips them from every request. (accepted: P49)
- **Convention** With tenancy on, every non-public route the gateway serves belongs to one route group, and each group names one mode: realm, organization or api-client; a request in no group is 404. (accepted: P51)
- **Convention** The gateway takes the tenant only from the introspected token and its copy of the registry; it strips X-Tenant, tenant baggage and X-Subject-Ref from every request, and passes X-Subject-Ref on only on an api-client group from a client token. (accepted: P51)
