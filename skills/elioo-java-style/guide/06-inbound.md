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
        description = "Records a reading for the authenticated patient. Blood pressure needs both values; "
            + "a wrong shape returns 400 with code VITAL_VALUE_SHAPE_INVALID."
    )
    @PostMapping
    public Mono<ResponseEntity<ApiResponse<VitalSignResponseDto>>> recordOwn(
            @Parameter(hidden = true) Caller caller,
            @Valid @RequestBody RecordVitalSignRequestDto request) {

        log.debug("POST /patient/vitals");

        return useCase.recordOwn(caller, request)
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
            @RequestParam("type") VitalType type) {

        log.debug("GET /patient/vitals");

        return useCase.listOwn(caller, type)
            .collectList()
            .map(readings -> ResponseEntity.ok(
                ApiResponse.ok(readings, "Vital signs retrieved successfully", PaginationMeta.single(readings.size()))));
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
   `/api/*/*/doctor/**` needs `hasRole("DOCTOR")`, the token's `roles` claim holding `DOCTOR`.
   `/api/*/*/public/**` needs no token. **Everything else is denied** (403), so a route under a
   role nobody listed cannot be reached by accident; and `RouteRoleCheck` refuses to **start** a
   service with such a route, naming it, so it never gets that far. A public route takes no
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
  `spring.security.oauth2.resourceserver.jwt.issuer-uri` and `.audiences` (`JWT_AUDIENCE`). In
  `standard` and `strict` the app **refuses to start without an audience**: without it, a token the
  same issuer minted for any other service would pass. Locally the mock issuer puts `default` in
  `aud`, and `application-local.properties` expects it. Roles come from the `roles` claim
  (`elioo.security.roles-claim`).
- A token must name its caller: one without a `sub` is 401. The subject is the `userId` on every
  log line and the auditor of every write.
- Refusals answer in the envelope: 401 `AUTH_REQUIRED` (no token, bad signature, expired, wrong
  issuer or audience, no subject, revoked), 403 `AUTH_FORBIDDEN`, and 503 `DOWNSTREAM_UNAVAILABLE`
  when the issuer or the revocation store cannot be reached (the token may be fine; a 401 would
  send a client into a re-login loop). Nothing in the security chain answers with Boot's own error
  body or logs the request's query string.
- Origin or CORS checks are not security for an API: browsers enforce them, Postman and scripts
  do not. mTLS proves the caller is one of our services, not who the user is; it is
  infrastructure (a service mesh), not application code.

**Your day as a developer**

| Activity | How | Needs a server? |
|---|---|---|
| Unit tests | Use cases take a `Caller`; the test builds one: `new Caller("user-a", Set.of("PATIENT"))` | no |
| Controller tests | a mock JWT on the request, no issuer; how, per stack: `### Reactive`, `### Servlet` below | no |
| Integration tests | Real signed tokens: `headers.setBearerAuth(TestJwts.token("user-a", "DOCTOR"))`; `TestSecurityConfig` verifies them with the test key | the Postgres container only |
| Running locally | `docker compose up` starts Postgres and **mock-oauth2-server**, a real OIDC issuer that signs a token for any subject; `application-local.properties` points the issuer at it | the mock, in Docker |
| Postman, curl, debugging | fetch a token from the mock (below), send it as `Authorization: Bearer …`; breakpoints work as before | the mock |

```bash
curl -s -X POST localhost:8090/default/token \
  -d grant_type=client_credentials -d client_id=user-a -d client_secret=any -d role=PATIENT \
  | jq -r .access_token      # role= puts "roles": ["PATIENT"] in the token (the compose file's JSON_CONFIG)
```

Kit, on both stacks: `core/security/` (`SecurityConfig`, `SecurityMode`, `SecurityProperties`, `Caller`,
`CallerArgumentResolver`, `CallerWebConfig`, `SecurityErrorWriter`, `TokenRevocationCheck`,
`TrustGatewayAuthenticationConverter`, `RouteRoleCheck`); tests `SecurityIntegrationTest`,
`RouteRoleCheckIntegrationTest`, `RouteRoleCheckTest`,
`StrictModeIntegrationTest`, `TrustGatewayModeIntegrationTest`, `IssuerDownIntegrationTest`,
`JwtValidationIntegrationTest` (Boot's own decoder against a key set served by WireMock: wrong
audience and wrong issuer are 401), `StrictModeStartupTest`.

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
| C13 | Roles and accounts managed outside the services | Keycloak admin console | the role tool (§5.7) |

**Firebase relaxations, in one place.** The guide lists C6, C7, C8, C11 and C12 as relaxed on
Firebase, with what each costs: a stolen token works up to an hour unless the user is revoked;
anything in the browser can read the token (XSS); lockout is Google's, not ours; a plain sign-out
leaves the last token valid until it expires. The rule in the guide:
**if a system cannot accept these, it uses Keycloak.**

**What the engineer sets, per system and environment:**

| Setting | Where | Keycloak | Firebase |
|---|---|---|---|
| `spring.security.oauth2.resourceserver.jwt.issuer-uri` | every service | `https://<kc-host>/realms/<realm>` | `https://securetoken.google.com/<project>` |
| `spring.security.oauth2.resourceserver.jwt.jwk-set-uri` | every service | Keycloak's internal key-set URL, so keys are fetched inside the cluster while `iss` is checked against the public issuer (gateway design §5.2) | not set |
| `JWT_AUDIENCE` | every service | the system's audience | the project id |
| `elioo.security.roles-claim` | every service | `realm_access.roles` | `roles` (the default) |
| provider and its credentials | the gateway (gateway design) | `keycloak`: issuer, client id, client secret | `firebase`: project id, service-account key |

Setting up: Keycloak is set up with the overlay and proven with conformance, as `platform/keycloak/README.md` and `platform/keycloak/GO-LIVE.md` describe; Firebase is set up as `platform/firebase/README.md` describes, which also covers the role tool.

### In a functional repo

When the repo already routes functionally, a slice gets a router and a handler instead of a
controller:

- `adapter/in/router/{{Feature}}Router.java`: a `@Configuration` with one
  `RouterFunction<ServerResponse>` bean. Paths come from `RouteNames` constants. Literal
  paths are registered before `{variable}` paths (`/vitals/latest` before `/vitals/{id}`),
  or the variable route captures them. Group checks go in `.before(…)`.
- `adapter/in/handler/{{Feature}}Handler.java`: binds the request, validates through an
  injected `jakarta.validation.Validator`, calls the use case, wraps the result in
  `ApiResponse`. No per-handler `onErrorResume`.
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
| Controller tests | `@WebFluxTest` + `webTestClient.mutateWith(mockJwt().jwt(j -> j.subject("user-a")).authorities(new SimpleGrantedAuthority("ROLE_PATIENT")))` (`spring-boot-starter-security-test`) | no |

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
- **Its own filters are not beans.** `CallerContextFilter` (§7) is added right after the
  authentication filter (`BearerTokenAuthenticationFilter`, or trust-gateway's
  `AuthenticationFilter` over `TrustGatewayAuthenticationConverter`), and strict mode's revocation
  check right after it, so the refusals' log lines carry `userId` too. As beans, the servlet
  container would run them a second time, outside the chain.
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
`FIELD_INVALID` (§9). The DEBUG lines are the same as on the reactive stack (§7).

```java
@PostMapping
public ResponseEntity<ApiResponse<VitalSignResponseDto>> recordOwn(
        @Parameter(hidden = true) Caller caller,
        @Valid @RequestBody RecordVitalSignRequestDto request) {

    log.debug("POST /patient/vitals");

    try {
        ResponseEntity<ApiResponse<VitalSignResponseDto>> response = ResponseEntity
            .status(HttpStatus.CREATED)
            .body(ApiResponse.created(useCase.recordOwn(caller, request), "Vital sign recorded successfully"));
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
        @RequestParam("type") VitalType type,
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
- **Convention** No health data or personal data in a URL: not in the path, not in the query string. Ids only; values go in the body. A URL reaches access logs, browser history and, since D17's amendment, stack traces. (accepted: P33)
- **Enforced (kit)** Every request except health, info, API docs and `public` routes needs a caller; in `standard` and `strict` the service verifies the JWT itself (`SecurityIntegrationTest`). (decided: D4)
- **Enforced (kit)** A route under a role segment needs that role; anything else is denied (`SecurityIntegrationTest`: a patient token on a doctor route is 403). (accepted: P20)
- **Enforced (kit)** The service does not start with a route under a role segment `elioo.security.roles` does not list (`RouteRoleCheck`; violation fixture `route_role_not_configured`). (accepted: P20)
- **Convention** Someone else's record is 404, not 403: the owner is in the query, and each endpoint that takes an id has the "another user's id gives 404" test in both directions (the templates carry it). The owner in the query is enforced (§9, P21); answering 404 rather than 403 is not. (decided: D4)
- **Convention** The caller is a `Caller` (controller parameter, or `CallerArgumentResolver.from(request)` in a functional handler), passed to the use case; identity never comes from a path, body or client-set header. (decided: D4)
- **Convention** `elioo.security.mode` is `standard` in production, `strict` where revocation must be immediate, `trust-gateway` only for demos and PoCs. (decided: D4).
- **Convention** Every request body is `@Valid`; every response is an `ApiResponse` inside `ResponseEntity`.
- **Convention** `@Tag`, `@Operation`, `@Parameter` and `@Schema` document every endpoint.
- **Convention** Controllers log at DEBUG only (entry, outcome, `ErrorCodes.of(e)` on failure) and hold no business rule.
- **Enforced (kit)** [servlet] The security chain answers every refusal itself, in the envelope, with reactive's status and code: a path the firewall rejects is 400 `HTTP_400`, never a forward to `/error`; an unreachable issuer or revocation store is 503 `DOWNSTREAM_UNAVAILABLE`, never a rethrown 500; and an anonymous caller is 401 `AUTH_REQUIRED`, never a `Caller` (`SecurityIntegrationTest`, `IssuerDownIntegrationTest`, `StrictModeIntegrationTest`, `CallerArgumentResolverTest`). (decided: D4)
- **Enforced (kit)** [servlet] No functional router: every route is an annotated controller method, the only kind `RouteRoleCheck` reads; a `RouterFunction` bean refuses the start (`RouteRoleCheckTest`; violation fixture `no_functional_router`).
- **Convention** [reactive] Functional repos: `adapter/in/router` + `adapter/in/handler`, `RouteNames` constants, literal paths before `{variable}` paths, group checks in `.before(…)`, an injected `Validator`, errors through `GlobalExceptionHandler` (signalled, never thrown), docs in `@RouterOperations`.
- **Convention** The auth provider is chosen when a system starts: Keycloak, or Firebase only for a system that accepts its relaxations (C6, C7, C8, C11, C12); one that cannot uses Keycloak. (accepted: P48)
- **Convention** One Keycloak realm serves one system; it is set up with platform/keycloak/apply-overlay.sh and proven with conformance.sh before go-live, and the realm export is the record. (accepted: P48)
- **Convention** A call made for a user forwards that user's token; no client credentials or other machine identity between services, and work with no user behind it goes through event messaging. (accepted: P48)
- **Convention** No secret (client secret, admin password, service-account key) in git, in overlay.env or in a realm export. (accepted: P48)
