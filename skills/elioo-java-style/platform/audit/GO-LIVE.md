# Go-live checklist: the audit service

In this order.

- [ ] The database volume is encrypted by the platform, and the connection to it uses TLS (`sslmode=verify-full`
      in `AUDIT_DB_URL`), and the database's CA is mounted in the pod and named in the URL with `sslrootcert=<path>`,
      in the Deployment, the migrate Job and the retention CronJob alike: without it the driver looks for
      `~/.postgresql/root.crt`, which the image does not have. The database is the audit service's own; no other
      service has a user on it.
- [ ] Both users exist (README, "The database users"): the owner (migrate and retention only) and the runtime
      user. They are in the secret store as `audit-db-owner` (keys `username`, `password`) and `audit-db-runtime`
      (keys `url`, `username`, `password`; the migrate Job and the retention CronJob read its `url` too).
- [ ] The migrate job has run: `kubectl apply -f k8s/migrate-job.yaml`, then wait for it to complete (exit 0). Run
      it again before every release that changes the schema, before the new Deployment rolls out: the Job keeps its
      name for a day after it ends, and a second apply then runs nothing (or is refused for a new image), so delete it
      first, `kubectl delete job audit-migrate --ignore-not-found && kubectl apply -f k8s/migrate-job.yaml`.
- [ ] The digest key is in the secret store (`audit-digest`, key `key`): at least 32 random bytes, generated once
      and kept. A lost key leaves earlier digests unverifiable; a changed one needs the old key kept for verifying.
- [ ] An object-locked bucket for digests (required for an `s3://` destination: every digest is written with a
      compliance-mode retention, which a bucket without object lock refuses): object lock on, retention at least
      `AUDIT_RETENTION`, a credential for the service (AWS default chain) with exactly `s3:PutObject`,
      `s3:PutObjectRetention`, `s3:GetObject` and `s3:ListBucket` on the digest prefix (the list condition is
      `StringLike` on `s3:prefix` = `<prefix>/audit-heads-*`; README, "The digest bucket's
      credential"): no `s3:DeleteObject`, no `s3:BypassGovernanceRetention`. `AUDIT_DIGEST_DESTINATION` is
      `s3://bucket/prefix` in the `audit-digest` Secret. A `file:/dir` destination or MinIO is for tests and local only.
- [ ] Topics and users applied: `platform/kafka/strimzi` (`appointment.audit.v1`, `gateway.activity.v1`, the `audit`
      user and each audited service's user). Copy the `audit` user's Secret and the cluster CA into the audit
      namespace (`platform/kafka/GO-LIVE.md`). `AUDIT_TOPICS` lists every audit topic.
      The console's activity tab fills once the gateway runs with messaging on (its `KafkaUser` `gateway`, with
      write on `gateway.activity.v1`, is in `platform/kafka/strimzi`).
- [ ] The Keycloak overlay has run with `AUDIT_CONSOLE_CLIENT_ID` and `AUDIT_CONSOLE_BASE_URL`
      (`platform/keycloak/README.md`, step 6). Its client secret is in the secret store as `audit-console-client`;
      `AUDIT_OIDC_ISSUER_URI` is the realm's issuer. The realm role `auditor` is assigned to named people only (support
      and the regulator's liaison), never to a group that grows by itself. A Firebase system sets
      `AUDIT_CONSOLE_ENABLED=false` instead.
- [ ] The retentions are set once, in `k8s/retention-configmap.yaml` (`audit-retention`, `activity-retention`: a
      period such as `7y` or `180d`, months are `m`), applied before the Deployment and the CronJob, which both read
      `AUDIT_RETENTION` and `ACTIVITY_RETENTION` from it and never set their own. The audit retention is what the law
      of the system's jurisdiction requires, at least a year and at most 100 years; the activity retention at least 31
      days and at most 2 years (outside either range the service refuses to start, naming the property). The digest
      bucket's object lock is at least the audit one. On an upgrade: `ACTIVITY_RETENTION` was a duration before, and a
      value written as one (`4320h`, `PT4320H`) now refuses the start; write it as a period (`180d`).
- [ ] The Deployment is applied: one replica, `Recreate`. Check it is Ready, and that it carries no owner
      credentials: `kubectl get deploy audit -o yaml | grep -c AUDIT_DB_MIGRATION` prints `0`.
- [ ] Internal ingress only: `ingress-internal.yaml` uses the internal ingress class, and `networkpolicy.yaml` admits
      only the internal ingress controller's namespace. The console is never routed by the public gateway; check
      the gateway's routes and the public ingress classes do not name it.
- [ ] The retention CronJob is scheduled (`k8s/retention-cronjob.yaml`, 03:30, `concurrencyPolicy: Forbid`,
      owner credentials only: no digest destination or key, for the retention run signs and checks no digest). It
      must not overlap the verify run (03:00, `AUDIT_VERIFY_CRON`): retention's 10 s `lock_timeout` fails a run that
      meets a long verify (exit 1, retried the next day). If verification takes longer than 30 minutes, move one of
      them.
- [ ] Alerts: `audit.quarantine.records > 0`; `audit.chain.intact != 1` after the first verification (broken, or
      the verification failed: `audit.verify.failures`); a stale `audit.digest.last-written`;
      `elioo.messaging.retries{kind=poison}` growing (a stuck activity batch); consumer-group lag of `audit` and
      `audit-activity` above 0 for more than an hour (Kafka Exporter; the audit topics keep 7 days); a failed
      retention or migrate Job.
- [ ] The smoke: sign in to the console as a named auditor (a user without `auditor` is refused); search for a
      record of a service that audits; export it to CSV; run verify and see every stream intact (or `NO PROBLEM, n
      REMOVED` where a tenant was removed); confirm the four actions appear as rows with actor type `AUDITOR`; confirm
      a digest file appears in the bucket the next morning.
- [ ] Multi-tenant systems only (README, "Tenants" and "Tenant export"): `AUDIT_TENANCY_ENABLED=true`, on the
      Deployment and on the migrate Job alike (the migrate grants the tenant removal only then), with
      `AUDIT_TENANT_ISSUER_BASE_URI` (the base of the tenant realms' issuers, ending in `/`) and
      `AUDIT_TENANT_EXPORT_DESTINATION` (a bucket and prefix for the exports, with `s3:PutObject` only, never delete;
      or `file:/dir` for local runs; in the Secret `audit-tenant-export`, key `destination`). The Kafka `audit` user may
      read `platform.tenant-command.v1` and write `platform.tenant-command-result.v1` (`platform/kafka/strimzi`). The
      audit client in every tenant realm has the redirect URI `<console base>/login/oauth2/code/tenant-<slug>`. The
      overlay adds it with `TENANCY=tenant-realm`, so every realm the registry makes has it. A realm made before
      that lacks it: `conformance.sh --each-tenant-realm` names each one (`FAIL audit-client`), and running the overlay
      on it once adds the URI (`platform/keycloak/README.md`, "Tenancy"). The client also has a `tenant_id` mapper,
      and the realm role `auditor` is given to named people of that tenant only; `platform-auditor` to named people of
      the platform realm only (with `TENANCY=shared-realm` the overlay creates the role; on a tenant-realm system create
      `platform-auditor` in the platform realm by hand, then assign it). Smoke: sign in as a tenant's auditor and see that tenant only; ask for another with `?tenant=` and
      get 403; export a tenant and compare the answer's `sha256` with the zip's.
