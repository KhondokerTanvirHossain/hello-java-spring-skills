# Go-live checklist: the tenant registry

In this order. The registry is internal: nothing here is reachable from the public gateway.

- [ ] **The registry's database users.** The registry's database is its own; no other service has a user on it. Both users
      exist, provisioned as `compose/init-users.sql` does (README, "The database bootstrap (I5) and roles") with your own
      passwords: the owner (the migrate job only), which owns the database, and the runtime user with `CONNECT`. Their
      passwords are in the secret store as `registry-db-owner` and `registry-db-runtime`; the connection uses TLS
      (`sslmode=verify-full` in `REGISTRY_DB_URL`), and the database's CA is mounted in the pod and named in the URL with
      `sslrootcert=<path>`, in the Deployment and the migrate Job alike: without it the driver looks for
      `~/.postgresql/root.crt`, which the image does not have.
- [ ] **`tenant_provisioner` in every context database.** Per database that holds a bounded context: plan 1's `bootstrap.sql`
      has run (a DBA, as a superuser, once), then `docker/context-db-bootstrap.sql`, connected to that database, with
      `-v PROVISIONER_PASSWORD=<the Secret's value>`. The password is generated into the secret store first, one Secret per
      database (`registry-tenant-provisioner-<alias>`), and the DBA passes that value: the script holds none and stops
      without it. Databases on one server share the role, so their Secrets hold the same value (the script leaves an existing
      role's password as it is). The config file in `k8s/configmap.yaml` names the variable
      `REGISTRY_<ALIAS>_DB_PASSWORD`, and `k8s/deployment.yaml` fills it from the Secret. Only the registry holds this login; no service does. Each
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
      registry never reads it, and never deletes from it.
- [ ] **The export bucket expires what it holds.** An export is a copy of a removed tenant's personal data; keeping it after the
      tenant has its copy defeats the removal (T§2: no tenant's data outlives its offboarding). Set a lifecycle rule on the
      export prefix (`<destination>/`, which holds every `<slug>/<commandId>/…`) that deletes an object a fixed time after it
      was written, longer than the hand-over window: the time from the export to the confirmed hand-over, plus the time the
      recipient needs to copy the files out. The suggested default is the hand-over window plus 30 days; the operator chooses
      and writes the value down here. The same rule deletes the extra objects a crash or a retry leaves under another
      `commandId`. Tell every recipient that the files expire and must be copied out (the console says so beside the list). A
      `file:/dir` destination needs the same as a scheduled job.
- [ ] **Skipping a failed export.** When an export fails on every retry (a service that never answers, or always answers
      `failed`), the tenant stays offboarding with all its data. A platform admin can skip it (README, "Skipping a failed
      export"; `POST /api/tenants/{id}/export/skip` with a reason, or the console's button): the history records who and why,
      and the removal goes on without a hand-over. Only when the tenant agreed to leave without its copy, or the failing
      service's owners confirm it cannot export; never for a temporary outage (that is a `retry`).
- [ ] **The migrate job, then one replica.** `kubectl apply -f k8s/migrate-job.yaml`, wait for it to complete (exit 0), and run
      it again before every release that changes the schema: the Job keeps its name for a day after it ends, and a second
      apply then runs nothing (or is refused for a new image), so delete it first,
      `kubectl delete job tenant-registry-migrate --ignore-not-found && kubectl apply -f k8s/migrate-job.yaml`. Then `kubectl apply -f k8s/configmap.yaml -f k8s/deployment.yaml
      -f k8s/service.yaml -f k8s/ingress-internal.yaml -f k8s/networkpolicy.yaml`. One replica, `Recreate`. Check it is Ready,
      and that it carries no owner credentials: `kubectl get deploy tenant-registry -o yaml | grep -c REGISTRY_DB_MIGRATION`
      prints `0`.
- [ ] **Internal ingress only.** `ingress-internal.yaml` uses the internal ingress class and the TLS Secret `tenant-registry-tls`
      (create it in the registry's namespace for the internal host), and `networkpolicy.yaml` admits only the
      internal ingress controller's namespace and lets the pod reach only its databases, Kafka, Keycloak, the flags server,
      the telemetry collector and DNS. The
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
- [ ] **Alerts.** A step `failed` for longer than a person's response time; `registry.reports.invalid` or
      `registry.results.invalid` growing; `registry.listener.skipped` above zero (a report or result the registry could not
      store and skipped; its log line names the offset); a `migrate` step `waiting` past `migration-timeout`; the relay's
      unsent rows growing; consumer-group lag of `tenant-registry` (it grows while a listener waits for its database).
