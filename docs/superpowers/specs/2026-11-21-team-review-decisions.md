# Team review of elioo-java-style: decisions (2026-11-21)

The team of three developers reviewed the skill. The inputs were their six issues, a second
reviewer's critique and a meeting held on 2026-11-19. They decided twenty questions, D1–D20,
on 2026-11-21. The full reasoning, with options, pros and cons, is on the decision page
https://claude.ai/artifact/H2MLMDaus3WJJjNVrz3Vy9. This file is the snapshot the rebuild plan
argued from.

> **Snapshot, 2026-11-21.** Since P27 (accepted 2026-11-24) the binding record is
> `skills/elioo-java-style/decisions.md`; where this file differs, that one wins. D17 was
> amended there on 2026-11-24 (stack traces keep their exception messages).

Design this amends: [2026-11-18-elioo-java-style-design.md](2026-11-18-elioo-java-style-design.md).

## Verdicts

| Id | Verdict | What it means in the skill |
|---|---|---|
| D1 | Keep today's envelope | Errors stay inside `ApiResponse.error` as a problem detail (`type`, `title`, `status`, `detail`, `instance`, `code`, `timestamp`), `Content-Type: application/json`. Comments cite RFC 9457 instead of 7807. Spring's own errors (404 no route, 405, 415, bad input) keep their status and come back in the envelope. |
| D2 | A: type per job | Moments `Instant` / `timestamptz`; calendar dates `LocalDate` / `date`; times of day `LocalTime` / `time`; `LocalDateTime` only with a `ZoneId` stored beside it. JSON is ISO-8601 (`2026-11-21T08:20:00Z`). "Now" comes from an injected `Clock`; ArchUnit bans the no-argument `now()` (P16 accepted). |
| D3 | Lean | Shared libraries are published with ten steps and a team policy. Services change library behaviour through properties and extension points. Replacing a library bean is a dated escape hatch with a ticket to add the property. |
| D4 | Lean | `elioo.security.mode`: `standard` is the default (the JWT is verified locally, plus record-level checks); `strict` adds a token revocation check; `trust-gateway` is for demos and PoCs. There is no `local-trust` mode. Locally, docker compose runs a mock OAuth2 issuer; tests use `mockJwt()` or tokens signed with a test key. Record-level checks (owner equals caller, 404 for someone else's record) are always on. |
| D5 | B, by layer | The domain is a final class with a validating factory and no setters. DTOs are records. Entities keep Lombok. A domain type holding personal data prints only its id in `toString()`. Enforced by ArchUnit (no public setters, no public no-argument constructor) and Checkstyle (no `@Data`, `@Setter` or `@NoArgsConstructor` in `domain/` or `dto/`). |
| D6 | Lean | "Always valid" (L1) is mandatory. Behaviour moves into the domain wherever a rule exists (L2). Full DDD (L3) is opt-in. |
| D7 | C | DTOs live in `application/port/in/dto`. ArchUnit bans web types (`org.springframework.web..`, `org.springframework.http..`) in `application`. |
| D8 | Lean | `@Transactional` on application services; the ban is lifted. |
| D9 | Lean | MapStruct replaces ModelMapper, with `unmappedTargetPolicy = ERROR`. |
| D10 | B | New tables use a `uuid` column with UUIDv7 ids; existing tables stay as they are. |
| D11 | A | Spring Data auditing (`@CreatedDate`, `@LastModifiedDate`, `@CreatedBy`, `@LastModifiedBy`). Audit columns are NOT NULL with no database default. |
| D12 | Lean | No `IF NOT EXISTS` on tables or indexes. P13 accepted: formatted SQL with a `--changeset` header and a `--rollback` per changeset. The app runs migrations at startup for now. The folder stays `db/changelog/`. |
| D13 | A: files | Logs go to rotated JSON files plus the console, as today. Heavy logging stays. The logs folder is a mounted volume. |
| D14 | A | Fixed Dockerfile: multi-stage, dependency layer cached, `-Djarmode=tools` layered extract, non-root `USER 10001`, `-XX:MaxRAMPercentage=75`. |
| D15 | New services only | The kit is rebuilt and proven on Spring Boot 4. Existing services are not migrated by this work. |
| D16 | B | Use cases return DTOs across slices. ArchUnit stops one slice importing another slice's `domain`. A domain value enum lives in its slice's `domain`; technical enums live in `core` (later, the platform library). |
| D17 | Full mask, errors included | No personal data in any log line, error logs and stack traces included, and none in API errors. `PiiMasker` masks fully by default; the visible-character count is a property (default 0). Adapters log constraint names, not driver messages (P17 accepted). The caller's user id is on every log line. |
| D18 | Best practice | `HooksConfig` and the hand-written MDC code are removed. Boot's context propagation (`spring.reactor.context-propagation=auto`) and Micrometer Tracing put trace ids in the MDC on every thread. A client-sent trace id is accepted only if it is letters, digits and dashes, 64 characters at most. P15 is superseded. |
| D19 | Lean | SKILL.md gets a stack guard: in a servlet or JPA repo, apply only the stack-independent sections and never introduce `Mono` or R2DBC. |
| D20 | Lean | Confirmed defects are fixed at once, with a failing test first, and logged in `decisions.md`. They don't wait in the proposal queue. |
| P14 | Accepted | ArchUnit bans calls to `findById`, `findAll` and `deleteById` on Spring Data repositories outside `core.base`. |
| P18 | Accepted | The rolling log files have a total size cap, 1 GB by default, set by a property. |

## Calls made in applying the verdicts

These were stated to Tanvir on 2026-11-21 when the verdicts were recorded.

1. **D1 + D2:** the error's `timestamp` is an `Instant` (`…Z`), not a Dhaka offset. The kit
   is for new services only, so no existing client sees the change.
2. **D13:** files survive a container restart only on a mounted volume. The kit's compose
   file mounts one.
3. **D17:** the last-resort handler still logs the stack trace (P9), but every stack trace,
   from any logger, is printed without exception messages: class names, frames and the trace
   id remain. Driver messages carry row values (`Key (mobile)=(017…)`).

## Calls made while planning (new; listed in the plan's handoff for Tanvir to check)

4. **D15 version:** Boot 4.2.0 was released after the page was written. The kit pins
   **4.1.3**, the newest patch of the 4.1 line the page proposed. A move to 4.2 is a later
   bump in the catalog. Gradle **9.9.2**, Java 21.
5. **D2 ban scope:** the `now()` ban does not apply in `core.response`. The envelope's display
   timestamp is not a business rule, and passing a `Clock` into every `ApiResponse.ok(...)`
   would touch every controller.
6. **D12 scope:** `CREATE SCHEMA IF NOT EXISTS` stays. A schema has no shape to drift, and it
   may be created ahead of the app by whoever provisions the database. `IF NOT EXISTS` is
   gone from tables and indexes.
7. **D17 user id:** the page said "Micrometer baggage". The kit instead registers a Micrometer
   context-propagation `ThreadLocalAccessor` for the MDC keys `userId` and `Trace-Id`. The
   effect is the same (on every line, on every thread), without sending the user id to
   downstream services as baggage.
8. **D4 strict:** the kit ships the `TokenRevocationCheck` extension point, not a Redis
   client. In `strict` mode the app refuses to start without a bean implementing it.
9. **D14 health check:** no `HEALTHCHECK` in the image, because the JRE image has no curl. The
   orchestrator probes `/actuator/health` over HTTP.
10. **Proof:** the kit and templates stop being "not compiled". A script renders them into a
    sample service and builds it (unit, architecture, integration with Testcontainers,
    image, compose smoke test). Every new Enforced rule gets a violation fixture that must
    fail the build with that rule's name. This takes over the first job planned for
    `elioo-java-template`. That project still builds `SafeRepository<E>`.

## Fixes that need no decision (D20 fast lane)

- `PiiMasker.username` shows a 6-character value in full. This goes away with D17's full mask.
- A new project's build is red on day one:
  - the migration test expects tables before any slice exists;
  - coverage is 0% because `core/` ships no tests;
  - `settings.gradle` includes modules that don't exist.
- The guide's logging sample (§7) logs one failure twice.
- The blocking-call check catches `.block()` only. It must also catch `.block(Duration)`,
  `blockFirst`, `blockLast`, `blockOptional` and `toFuture().get()`.
- A client-sent trace id reaches the logs unchecked (fixed by D18).
- The forbidden-name check misses the reference service's hyphenated repo name. Every
  occurrence becomes "the reference service".
- §13 step 10 says "Postgres Testcontainers" explicitly.
