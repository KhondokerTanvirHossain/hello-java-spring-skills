# elioo demo: appointment service (reactive)

elioo stack: reactive

The appointment service built with the elioo-java-style skill on the reactive stack: Spring
WebFlux, R2DBC, `WebClient`. `demo-servlet/` is the same service on the servlet stack.

## Audit

The service records an audit trail (GUIDE §17, accepted: P46): `elioo.audit.enabled=true` in the service's own
`messaging.properties`, which needs `elioo.messaging.enabled=true` (compose sets it). Events go to
`appointment.audit.v1`, written to the outbox in the use case's transaction by `AppointmentAuditAdapter`.

- `appointment`: every change (`CREATED`, `ACCEPTED`, `DECLINED`, `CANCELLED`), with the fields that changed. The
  data subject is the patient (`@AuditSubject` on `patientId`).
- Sensitive read: a doctor's read of one appointment by id (`getForDoctor`), `VIEWED` with the purpose `VIEW_RECORD`,
  recorded only once the appointment was found.

The service reads its feature flags from the flags server (`skills/elioo-java-style/platform/flags-server`, run by `docker compose --profile app up -d`); its smoke test, from the repository root: `bash scripts/build-flags-server.sh --demo demo`.
The flags server's image, `elioo-flags-server:local`, must exist first: build it from the repository root with `bash scripts/build-flags-server.sh --up`.
