# Go-live checklist: the tenant registry

In this order. The registry is internal: nothing here is reachable from the public gateway.

- [ ] **The registry's database users.** The registry's database is its own; no other service has a user on it. Both users
      exist (README, "The database bootstrap (I5) and roles"): the owner (the migrate job only) and the runtime user. Their
      passwords are in the secret store as `registry-db-owner` and `registry-db-runtime`; the connection uses TLS
      (`sslmode=verify-full` in `REGISTRY_DB_URL`).
- [ ] **`tenant_provisioner` in every context database.** Per database that holds a bounded context: plan 1's `bootstrap.sql`
      has run (a DBA, as a superuser, once), then `docker/context-db-bootstrap.sql` with `-v DBNAME=<database>`. Its password is
      in the secret store, one Secret per database (`registry-tenant-provisioner-<alias>`), named in `k8s/configmap.yaml` as
      `REGISTRY_<ALIAS>_DB_PASSWORD` and in `k8s/deployment.yaml`. Only the registry holds this login; no service does. Each
      database of the config file has its `url`, `username` and `password`; each context names its default database and its
      services.
- [ ] **The Keycloak admin account.** One account in the **master** realm for the registry, with the realm role
      `create-realm` (tenant realms are made by the overlay's `--create-realm`) and the role `realm-admin` of the shared realm
      (organizations, API clients and first admins in the shared realm). Nothing more: not `admin` of the master realm. Its
      password is in the secret store as `registry-keycloak-admin`, and `keycloak.admin-user` names it.
- [ ] **The shared secrets.** The gateway client has one secret in every tenant realm: generate it once (32 random bytes), put
      it in the secret store as `registry-gateway-client` and give the same value to the gateway. The audit console's client
      has one too (`registry-audit-console-client`, shared with the audit service) when the audit console is set up.
      Rotation: the registry sets these secrets in a tenant's realm when it provisions the tenant (the `identity` step), and has
      no call that changes them later. To rotate, put the new value in the secret store, set it as the secret of the
      gateway client (and the audit console's) in every tenant realm with Keycloak's admin console or API, then restart the
      registry (so new tenants get it), the gateway and the audit service together; a sign-in in a tenant realm fails
      until the last of them has restarted.
- [ ] **The `REGISTRY_CONSOLE_*` overlay values.** The overlay has run for the platform realm with `TENANCY=shared-realm`,
      `REGISTRY_CONSOLE_CLIENT_ID` and `REGISTRY_CONSOLE_BASE_URL` (`platform/keycloak/README.md`): the client, the realm role
      `platform-admin` and the audience scope. The client's secret is in the secret store as `registry-console-client`;
      `REGISTRY_OIDC_ISSUER_URI` is the platform realm's issuer; `REGISTRY_COOKIE_SECURE` stays `true`.
      `REGISTRY_JWT_AUDIENCE` equals the overlay's `SYSTEM_AUDIENCE` (a token whose `aud` lacks it is refused).
      The realm role `platform-admin` is given to **named people only**: they create tenants, issue credentials and remove
      data. Never to a group that grows by itself, and not to a service account.
- [ ] **Topics and users.** `platform/kafka/strimzi` is applied: `platform.tenant.v1`, `platform.tenant-migration.v1`,
      `platform.tenant-command.v1`, `platform.tenant-command-result.v1`, and the `tenant-registry` user (write on the first
      and third, read on the second and fourth, group `tenant-registry`). Only the registry may write
      `platform.tenant-command.v1`. Copy the user's Secret (`tenant-registry`, key `sasl.jaas.config`) and the cluster CA into the
      registry's namespace (`platform/kafka/GO-LIVE.md`).
- [ ] **The flags tenant token.** The flags server's `FLAGS_TENANT_TOKENS` holds the registry's token; the same value is in the
      secret store as `registry-flags-token`, and `flags.url` names the server. Without a flags server, leave `flags.url` blank.
- [ ] **The export bucket.** One destination for the whole system (`ELIOO_EXPORT_DESTINATION` for the services,
      `AUDIT_TENANT_EXPORT_DESTINATION` for the audit service), `s3://bucket/prefix`. It is writable by each service's writer
      only (no credential of the registry's, and none for a person), readable by the people who hand an export over. The
      registry never reads it.
- [ ] **The migrate job, then one replica.** `kubectl apply -f k8s/migrate-job.yaml`, wait for it to complete (exit 0), and run
      it again before every release that changes the schema. Then `kubectl apply -f k8s/configmap.yaml -f k8s/deployment.yaml
      -f k8s/service.yaml -f k8s/ingress-internal.yaml -f k8s/networkpolicy.yaml`. One replica, `Recreate`. Check it is Ready,
      and that it carries no owner credentials: `kubectl get deploy tenant-registry -o yaml | grep -c REGISTRY_DB_MIGRATION`
      prints `0`.
- [ ] **Internal ingress only.** `ingress-internal.yaml` uses the internal ingress class, and `networkpolicy.yaml` admits only the
      internal ingress controller's namespace and lets the pod reach only its databases, Kafka, Keycloak and the flags server. The
      public gateway's routes and the public ingress classes do not name it.
- [ ] **The Keycloak egress rule.** The URLs in `configmap.yaml` and `deployment.yaml` (`keycloak.url`, `REGISTRY_JWT_ISSUER_URI`,
      `REGISTRY_OIDC_ISSUER_URI`) are a public-style host (`https://auth.example.org`, port 443), and the pod reaches it by the
      route that name really takes. `networkpolicy.yaml` carries two Keycloak rules: (a) the ingress controller's namespace on
      443, for a public host resolved to the controller, and (b) the identity namespace on 8080/8443, for Keycloak's in-cluster
      service. Keep exactly the one that matches the route and delete the other: a rule for the wrong route lets nothing through
      (the admin calls and the overlay fail with a timeout), and a rule for both opens a path the pod does not use. If you keep
      (b), change the three URLs to the in-cluster address together: the token's issuer must equal `REGISTRY_JWT_ISSUER_URI`.
- [ ] **A first tenant.** Create a tenant through the API (README, "The API"), watch its steps reach `activate`, issue its
      credential, read the token's `tenant_id`, then offboard it with `exportRequired=false` and `graceDays=0`. The
      smoke (`bash scripts/build-tenant-registry.sh --up`) does the same on a throw-away stack.
- [ ] **Alerts.** A step `failed` for longer than a person's response time; `registry.reports.invalid` growing; a `migrate` step
      `waiting` past `migration-timeout`; the relay's unsent rows growing; consumer-group lag of `tenant-registry`.
