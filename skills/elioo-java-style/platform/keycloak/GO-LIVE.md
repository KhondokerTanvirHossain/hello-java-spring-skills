# Go-live: a system's first Keycloak environment

The checklist, in order. Do it once per environment (dev, staging, prod). The details are in
`README.md`.

One realm serves one system. The overlay's realm settings (roles, token lifespan, refresh
rotation, brute-force detection) apply to every client in the realm, so the realm must be the
system's alone.

- [ ] **1. Ask the Keycloak team for:**
  - an instance and a realm for the system;
  - an admin account scoped to that realm (the `realm-admin` role of its `realm-management`
    client), not the master admin;
  - a hostname that the gateway and the users can reach.
- [ ] **2. Run the overlay.** Fill in `overlay.env`, put the admin credentials in the environment,
  and run `./apply-overlay.sh --env overlay.env`. In dev and staging, add `--test-client` (with
  `TEST_USER_PASSWORD` in the environment). A second run must print `overlay: 0 changes`.
- [ ] **3. Put the gateway client's secret in the gateway's secret store.** Read it where the
  overlay's `secret:` line says. It never goes into a file in git.
- [ ] **3a. Audit console (only if the system runs the audit service's console).** Set
  `AUDIT_CONSOLE_CLIENT_ID` and `AUDIT_CONSOLE_BASE_URL` in `overlay.env` before step 2 (both or
  neither). Put the console client's secret in the audit service's secret store as
  `AUDIT_CONSOLE_CLIENT_SECRET`. Ask the Keycloak team to give the realm role `auditor` to the
  support staff and the regulator's liaison who may read the audit trail, and to nobody else.
  With a realm per tenant, the client in each tenant realm has the redirect URI
  `<AUDIT_CONSOLE_BASE_URL>/login/oauth2/code/tenant-<slug>`; run `conformance.sh --each-tenant-realm`, and run
  the overlay once on each realm it names with `FAIL audit-client` (README, "Tenancy").
- [ ] **3b. Service role.** Ask the Keycloak team to create the realm role `internal-service` and give
  it to the service-account clients that call other services; their calls then keep the user's
  `userId` baggage (P42). No overlay change.
- [ ] **3c. The registry's admin account (only for the system that runs the tenant registry).** Set
  `REGISTRY_CONSOLE_CLIENT_ID` and `REGISTRY_CONSOLE_BASE_URL` in `overlay.env` before step 2 (both or
  neither); put the console client's secret in the registry's secret store as
  `REGISTRY_CONSOLE_CLIENT_SECRET`. Ask the Keycloak team to give the realm role `platform-admin` to the
  platform operators who may create tenants, and to nobody else. The registry itself signs in to Keycloak
  with its own admin account: a master-realm account that may create realms and manage organizations,
  kept in the registry's secret store, never in `overlay.env`.
- [ ] **4. Set the four values on every service, and the provider on the gateway:**
  - `spring.security.oauth2.resourceserver.jwt.issuer-uri`: `https://auth.example/realms/<realm>`;
  - `spring.security.oauth2.resourceserver.jwt.jwk-set-uri`: the internal
    `http://keycloak:8080/realms/<realm>/protocol/openid-connect/certs`;
  - `JWT_AUDIENCE`: `SYSTEM_AUDIENCE`;
  - `elioo.security.roles-claim`: `realm_access.roles`;
  - the gateway: provider `keycloak`, the issuer, the gateway client's id and secret, and
    Keycloak's internal token and introspection URLs.
- [ ] **5. Run the conformance check.** `./conformance.sh --env overlay.env` in every environment.
  Before prod, also run `./conformance.sh --env overlay.env --tokens` in dev or staging. All
  checks must pass.
- [ ] **6. Remove the test client before prod.** `./apply-overlay.sh --env overlay.env
  --remove-test-client` deletes the test client and the test user.
- [ ] **7. Export the realm** and keep the export in the system's repository as the record. Check
  that no client secret is in it.
- [ ] **8. Ask the Keycloak team to put Keycloak's public host behind the gateway** as the auth host
  (`auth.example`), and to run Keycloak with `hostname-backchannel-dynamic=true`, so it answers
  back-channel calls on its internal address.
- [ ] **9. Confirm the gateway routes only the auth-host allowlist** to Keycloak:
  `/realms/<realm>/protocol/openid-connect/{auth,token,logout,certs,userinfo}`,
  `/realms/<realm>/.well-known/openid-configuration`, `/realms/<realm>/login-actions/**`,
  `/realms/<realm>/broker/**` and `/resources/**`. Never `/admin`, the introspection endpoint
  (`.../token/introspect`) or `/clients-registrations`: those must answer 404 on the auth host.
- [ ] **10. Confirm the gateway client has no back-channel logout URL.** The gateway introspects
  every request, so a session ended in Keycloak stops the next call without one.
