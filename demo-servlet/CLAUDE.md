# elioo demo: appointment service (servlet)

elioo stack: servlet

The appointment service of `demo/` on the servlet stack: Spring MVC on virtual threads, Spring Data
JDBC + `JdbcClient`, built with the elioo-java-style skill from `kit/common` + `kit/servlet` and
`templates/common` + `templates/servlet`. Same endpoints, error codes, changesets and test
scenarios as the reactive `demo/`.

## Audit

The service records an audit trail (GUIDE §17, accepted: P46): `elioo.audit.enabled=true` in the service's own
`messaging.properties`, which needs `elioo.messaging.enabled=true` (compose sets it). Events go to
`appointment.audit.v1`, written to the outbox in the use case's transaction by `AppointmentAuditAdapter`.

- `appointment`: every change (`CREATED`, `ACCEPTED`, `DECLINED`, `CANCELLED`), with the fields that changed. The
  data subject is the patient (`@AuditSubject` on `patientId`).
- Sensitive read: a doctor's read of one appointment by id (`getForDoctor`), `VIEWED` with the purpose `VIEW_RECORD`,
  recorded only once the appointment was found.
