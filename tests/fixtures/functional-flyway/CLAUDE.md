# clinic-service

- Package root: `com.acme.clinic`. Keep it.
- Inbound HTTP is **functional routing only**: a `*Router` in `adapter/in/router` and a `*Handler`
  in `adapter/in/handler` per slice. No `@RestController` in this service.
- Paths: `/api/v1/clinic/<role>/<resource>`.
- Migrations are **Flyway**: `src/main/resources/db/migration/V<n>__<description>.sql`, schema `clinic`.
  Never Liquibase.
- The identity header the gateway injects is `x-user`.
