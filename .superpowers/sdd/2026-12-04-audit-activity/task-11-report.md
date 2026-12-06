# Task 11 report: console security and self-audit

## Implemented (skills/elioo-java-style/platform/audit/)
- `console/ConsoleAuditor`: bean in every mode (declared in `config/AuditConfig`). `record(...)` is NOT transactional; loops up to 3 tries calling `AuditEventStore.append` through its proxy (a fresh transaction per try); rethrows the last `StreamForkedException`; any other failure propagates at once (the action fails). One `Ids.newId()` (UUIDv7) per record call (a rolled-back try leaves nothing, so the same id is safe across tries). Row: service `audit`, entity_type `console`, entity_id null, subject_id, action = enum name, actor_type `AUDITOR`, changes `{"query":{"before":null,"after":{params}}}`, trace_id from MDC `Trace-Id`. Logs ids/action names only.
- `console/RealmRolesMapper` (`realm_access.roles` of the ID token to `ROLE_<UPPER>`; keeps incoming authorities; wrong shapes add nothing).
- `console/ConsoleSecurityConfig`: oauth2Login (registration `keycloak`, `loginPage=/oauth2/authorization/keycloak`), everything but `/actuator/health` needs `ROLE_AUDITOR`, CSRF on, frame deny, nosniff, referrer no-referrer, CSP `default-src 'none'; script-src 'self'; style-src 'self'; ...` (no inline), OIDC RP-initiated logout, bare 401 on sign-in failure (no loop, no detail). `RefusedHandler`: authenticated user without the role gets 403 `refused.html` and one `SIGN_IN_REFUSED` row per session (session attribute, so clicking around adds no rows); a CSRF 403 is bare and no refusal. Console off: second chain, CSRF off, every path but `/actuator/health` is 404.
- `console/KeycloakRegistrations`: the `ClientRegistrationRepository`, resolved on first sign-in (issuer discovery, or explicit authorization-uri/token-uri/jwk-set-uri), never at start; failure not cached. A bean in every mode.
- `console/SignInAuditListener`: `AuthenticationSuccessEvent` of an auditor to one `SIGN_IN` row (write inside the event; failure fails the sign-in). A non-auditor adds nothing there; the refusal row comes at the first request.
- `console/ConsoleActors`: subject and roles (`auditor`) from an `Authentication` (for Task 12 too).
- Templates `layout.html` (fragment `page(title, content)`, no inline script/style) and `refused.html`.
- `application.properties`: session cookie HttpOnly / Secure from `AUDIT_COOKIE_SECURE` / SameSite lax / idle timeout from `AUDIT_SESSION_IDLE`; explicit-endpoint documentation next to the oauth2 lines; `spring.autoconfigure.exclude` of Boot's two OAuth2 client auto-configurations.
- `build.gradle`: starters security, security-oauth2-client, thymeleaf; test `spring-security-test`. `integration-test-suite.gradle`: `starter-webmvc-test`, `spring-security-test`.

## Decisions to review
- Boot's OAuth2 client auto-config (servlet and reactive) built the registration at start from the inert properties and broke every run mode (reactive one even in WebApplicationType.NONE; first IT run: 15 failures `reactiveClientRegistrationRepository`). Excluded both and supplied our own lazy repository. Side benefit: an IdP that is down never blocks ingest or start; `compose.yml` needs no issuer to start.
- README (where the explicit-URI properties are "documented") does not exist yet; the documentation is a comment block in application.properties, the README (Task 15) should repeat it.
- Refusal row once per session, not per request (my reading; brief says "a SIGN_IN_REFUSED row").

## TDD
- RED: `bash scripts/build-audit.sh` after writing tests only: `FAIL audit: build failed`, `ConsoleSecurityIntegrationTest.java:31: error: package org.springframework.security.oauth2.client.authentication does not exist` (and `cannot find symbol` for ConsoleAuditor etc.). Expected: no classes, no security dependency.
- Intermediate: Boot OAuth2 auto-config failure above; one test assertion fixed (`redirectedUrl` is relative); the fork test used `new AuditEventStore(null,..)` (NPE), replaced by a Mockito mock delegating to the real store; spotlessApply for formatting.
- GREEN: `bash scripts/build-audit.sh` -> `ok   audit build (unit tests 247, integration tests 68, Checkstyle checked 85 files)` (was 237 / 57: +10 unit, +11 IT; ConsoleSecurityIntegrationTest 11/11).
- `bash scripts/check-skill.sh all`: ok kit, skill, hygiene, platform (shellcheck absent: note only).

## Tests added
RealmRolesMapperTest (4), ConsoleAuditorTest (6: row shape, empty query, fresh UUIDv7 ids, retry x3, give up after 3, other failure no retry). ConsoleSecurityIntegrationTest (11): anonymousRedirectedToLogin, consoleRefusesUserWithoutAuditor, refusalIsAuditedOncePerSession, auditorReachesConsole, healthIsOpen, signInIsAudited, postWithoutCsrfRefused, securityHeadersSet, sessionCookieSettings (property values), forkedFirstAttemptStoresOneRow (real DB, one row after a forked first try), consoleDisabledAnswers404. A test-only `ConsoleProbe` controller (on only with `elioo.test.console-probe=true`) gives MockMvc a page.

## Concerns
- Not exercised against a real Keycloak (Task 14 overlay territory): the real code-exchange, `sessionCookieSettings` checks property values not the actual Set-Cookie, and the lazy discovery path is untested (explicit-URI path is what the tests configure).
- `refused.html` renders through `ThymeleafViewResolver` from the access-denied handler; verified in MockMvc only.
- Docker: container `serene_darwin` was already running and is not from this run; Ryuk running.

## Fix round 1
1. Issuer on the explicit-URI path: `KeycloakRegistrations` now requires `issuer-uri` there and sets `.issuerUri(...)` and `.providerConfigurationMetadata(Map.of("issuer", ...))`; the properties comment says to keep the issuer. Tests (unit `KeycloakRegistrationsTest`, 3): wrong `iss` rejected by `OidcIdTokenValidator`, right one accepted; explicit endpoints with no issuer refused; unknown registration id is null.
2. Real cookie: IT `sessionCookieFlags` (real HTTP GET to `/oauth2/authorization/keycloak`, 302, `Set-Cookie: JSESSIONID` has HttpOnly, Secure, SameSite=Lax); `sessionCookieSecureFollowsSetting` (`AUDIT_COOKIE_SECURE=false` drops Secure only); the old property-reading test is replaced by `sessionIdleTimeout`.
3. Refusal flag now holds the refused subject, under `WebUtils.getSessionMutex(session)`: once per session per subject; IT `refusalPerSubject`.
4. `ConsoleAuditor.record` throws IllegalStateException inside an active transaction; unit test `refusesInsideATransaction`.
- Command: `bash scripts/build-audit.sh` -> `ok   audit build (unit tests 251, integration tests 71, Checkstyle checked 85 files)` (was 247 / 68).
