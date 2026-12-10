# elioo demo: appointment service (servlet)

elioo stack: servlet

The appointment service of `demo/` on the servlet stack: Spring MVC on virtual threads, Spring Data
JDBC + `JdbcClient`, built with the elioo-java-style skill from `kit/common` + `kit/servlet` and
`templates/common` + `templates/servlet`. Same endpoints, error codes, changesets and test
scenarios as the reactive `demo/`.

It runs with or without the tenancy layer (GUIDE §18, P51): off by default; `ELIOO_TENANCY_ENABLED=true`, which `docker-compose.tenancy.yml` sets (`docker compose -f docker-compose.yml -f docker-compose.tenancy.yml up -d`), turns it on.

## Audit

The service records an audit trail (GUIDE §17, accepted: P46): `elioo.audit.enabled=true` in the service's own
`messaging.properties`, which needs `elioo.messaging.enabled=true` (compose sets it). Events go to
`appointment.audit.v1`, written to the outbox in the use case's transaction by `AppointmentAuditAdapter`.

- `appointment`: every change (`CREATED`, `ACCEPTED`, `DECLINED`, `CANCELLED`), with the fields that changed. The
  data subject is the patient (`@AuditSubject` on `patientId`).
- Sensitive read: a doctor's read of one appointment by id (`getForDoctor`), `VIEWED` with the purpose `VIEW_RECORD`,
  recorded only once the appointment was found.

The demo runs behind the gateway (P49): `bash scripts/build-demo-images.sh demo-servlet` once, then `docker compose up -d` here brings up the whole platform (gateway, Keycloak, both services, Kafka, the flags server, the audit service, telemetry); README.md has the full cycle and `bash scripts/build-gateway.sh --up --demo servlet` is its smoke test.

The service reads its feature flags from the flags server (`skills/elioo-java-style/platform/flags-server`, started by that same `docker compose up`); its smoke test, from the repository root: `bash scripts/build-flags-server.sh --demo demo-servlet`.
