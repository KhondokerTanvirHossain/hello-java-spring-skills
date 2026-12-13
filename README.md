# hello-java-spring-skills

Tanvir's Java Spring skills: Claude Code skills that make Claude write Java and Spring Boot
code the way Tanvir does, and change that way only through proposals he accepts.

## Skills

| Skill | Path | What it does |
|---|---|---|
| `elioo-java-style` | [skills/elioo-java-style/](skills/elioo-java-style/) | Writes, changes and reviews Java / Spring Boot code (hexagonal slices) by one complete guide on one of two stacks, reactive or servlet; anything beyond the guide is proposed, never applied. |

### Two stacks, one per repository

| Stack | What it is |
|---|---|
| reactive | Spring WebFlux, R2DBC, `WebClient`, Java 25 |
| servlet | Spring MVC on Tomcat with virtual threads, Spring Data JDBC + `JdbcClient` (no JPA), `RestClient` on Reactor Netty, Java 25 |

A repository (a single service or a whole multi-module platform) has one stack, recorded in its
root `CLAUDE.md` as `elioo stack: reactive` or `elioo stack: servlet`. For a new service the skill
asks which stack before it writes anything; an existing repo's stack is read from that line or
detected from its build (a repo with JPA, or a mixed build, stays under the stack guard). Why
two: the benchmark in [docs/evidence/2026-11-30-reactive-vs-virtual-threads/](docs/evidence/2026-11-30-reactive-vs-virtual-threads/README.md).

## Layout

```
hello-java-spring-skills/
├── README.md
├── scripts/
│   ├── check-skill.sh                 content check: the test suite for the skill's files
│   ├── build-sample.sh                proof harness: renders kit + templates into a real service and builds it
│   ├── build-flags-server.sh          builds and tests the flags server; --up runs its image and smoke test
│   ├── build-audit.sh                 builds and tests the audit service; --up runs it beside a demo and the smoke test
│   ├── build-connect-image.sh         builds the Kafka Connect image of the analytics pipeline (Debezium, JDBC sink, the SMT jar)
│   ├── build-demo-images.sh           builds every image a demo's one `docker compose up` needs
│   ├── build-gateway.sh               builds and tests the gateway; --up runs the demo platform behind it and the smoke test
│   ├── build-keycloak-overlay.sh      integration test: the Keycloak overlay and conformance against a local Keycloak
│   ├── build-tenant-registry.sh       builds and tests the tenant registry; --up runs its compose smoke test
│   ├── measure-keycloak-realms.sh     measures one Keycloak at growing tenant-realm counts: the realm ceiling §18 states
│   ├── rules-index.py                 generates RULES.md from the guide
│   └── sync-demo-copies.py            re-renders the demos' copies of kit files from the kit; --check reports drift
├── demo/                              the appointment service built with the skill, reactive stack, `reporting`, which keeps a copy of its appointments, and `analytics`, the analytics service (§19); `docker-compose.tenancy.yml` adds the tenancy overlay
├── demo-servlet/                      the same services on the servlet stack (same endpoints, codes, tests; its own `docker-compose.tenancy.yml`)
├── skills/
│   └── elioo-java-style/
│       ├── SKILL.md                   what Claude loads: first steps, the stack choice, the four jobs, the proposal protocol
│       ├── RULES.md                   every rule, one line each (generated)
│       ├── guide/                     the guide, one file per section, §0–§19; per-stack parts under ### Reactive / ### Servlet
│       ├── decisions.md               every proposal and verdict (P1–P52), and the fixed defects
│       ├── templates/                 one file per kind of file the skill writes ({{placeholders}}): common/, reactive/, servlet/
│       ├── kit/                       files a new project copies on day one: common/, reactive/, servlet/
│       └── platform/                  what a system runs beside its services, or copies whole: flags-server/ (the flags server, §15, P47), kafka/ (Strimzi manifests, compose, the dead-letter replay script, the Kafka Connect image and register script in connect/, check-manifests.sh, go-live, §16), keycloak/ (overlay, conformance, compose, go-live), firebase/ (README, role tool), audit/ (the audit service and its console, §17), gateway/ (the gateway, §6 and §7, P49), tenant-registry/ (the tenant registry and its console, §18, P51), analytics/ (the analytics pipeline's connector rendering, allowlist pull and go-live, §19, P52)
├── tests/
│   ├── behaviour/                     scenarios, pass criteria and results of fresh-agent runs
│   ├── fixtures/                      the small repos those runs work in
│   ├── analytics/                     the analytics smoke test (up.sh): a demo's pipeline end to end, --tenancy for tenant isolation and removal
│   ├── audit/                         the audit service's compose smoke test (up.sh)
│   ├── keycloak/                      realms and clients the Keycloak overlay tests use
│   ├── lib/                           shell helpers the smoke tests share (demo sign-in, the health check)
│   ├── messaging/                     the demos' messaging smoke test
│   ├── flags-server/                  the flags server's compose smoke test (up.sh) and a demo against it (demo-up.sh, build-flags-server.sh --demo)
│   ├── gateway/                       the gateway's compose smoke test (up.sh)
│   ├── tenancy/                       the tenancy compose smoke tests (isolation, placement, offboarding; run through the demos' docker-compose.tenancy.yml)
│   ├── tenant-registry/               the tenant registry's compose smoke test (up.sh)
│   └── sample/                        inputs of the proof harness, per stack, and its --up smoke test (up.sh)
└── docs/
    ├── evidence/                      the reactive-vs-virtual-threads benchmark: method, data, sources
    ├── page/house-java-style.html     source of the visual page
    ├── page/second-review-proposals.html  the second review's proposals, as a page
    └── superpowers/                   the design (specs/) and the build plan (plans/)
```

## Activate a skill

```bash
ln -s "$PWD/skills/elioo-java-style" ~/.claude/skills/elioo-java-style
```

Claude Code then loads it when a task involves Java or Spring Boot code.

## Check the content

```bash
bash scripts/check-skill.sh all          # or one part: names | decisions | guide | templates | kit | skill | hygiene | platform | changesets | selftest
                                         # (or one platform part: platform_gateway | platform_tenant_registry | platform_analytics | platform_audit_core)
bash scripts/check-skill.sh --strict all # the same, but a skipped check fails (CHECK_SKILL_STRICT=1 does the same)
```

A check whose tool is missing (PyYAML, jq, shellcheck, promtool) prints a `skip` line, its part ends `skipped`
instead of `ok`, and the run ends with `note: N check(s) skipped`. A plain run still passes; run `--strict`
wherever green must mean that every check ran.

`changesets` compares each applied changeset with the merge base of HEAD and `origin/main` (else `main`; set
`CHANGELOG_BASE_REF` to compare with another ref, which must exist). A clone without that ref or its history, such
as a shallow CI checkout, prints `skip changesets`, which `--strict` turns into a failure: fetch it first, e.g.
`git fetch --unshallow origin main` (or, where only the ref is missing, `git fetch origin main:refs/remotes/origin/main`). `selftest`
runs the guards' own test scripts in throwaway directories; its k8s test needs PyYAML, as that check does.

It checks the guide's fixed headings, the required phrases and badged rules per section,
the decisions log, that templates and kit exist and do not log `e.getMessage()` or header
values or call `findById`/`findAll`, and that no employer platform name appears anywhere. It also
checks that every stack-specific rule carries a `[reactive]` or `[servlet]` tag, that `common/`
holds nothing stack-specific, that the §2 build blocks match the kit files, and that `SKILL.md`
names every kit placeholder. `hygiene` covers `platform/` too, and also checks the Java import order and that
every compose port binds 127.0.0.1. `kit` requires a row in kit/README.md's table for every kit file, and `templates`
one in templates/README.md's placeholder table for every placeholder. The `platform` part checks the platform folders
(the Kafka manifests and topic rules, the auth scripts, the audit service and its core copy, the flags server's core copy,
the gateway's and the registry's kit copies, the analytics renders and goldens, the error codes, the demos' tenancy files). It also
holds the demos' copies of kit files to the kit (`scripts/sync-demo-copies.py --check`). After a kit change, `python3 scripts/sync-demo-copies.py` re-renders
the demo copies; it never deletes a demo file, and reports what it cannot write.

Behaviour is tested separately: see [tests/behaviour/README.md](tests/behaviour/README.md).

## Read more

- The guide: [skills/elioo-java-style/RULES.md](skills/elioo-java-style/RULES.md), then [skills/elioo-java-style/guide/](skills/elioo-java-style/guide/)
- Proposals and verdicts: [skills/elioo-java-style/decisions.md](skills/elioo-java-style/decisions.md)
- Visual page: https://claude.ai/artifact/9KxgLNvEkKF6bm1VpbY1q4
- Design: [docs/superpowers/specs/2026-11-18-elioo-java-style-design.md](docs/superpowers/specs/2026-11-18-elioo-java-style-design.md)
- Plan: [docs/superpowers/plans/2026-11-18-elioo-java-style.md](docs/superpowers/plans/2026-11-18-elioo-java-style.md)
- Servlet stack design: [docs/superpowers/specs/2026-12-01-servlet-stack-design.md](docs/superpowers/specs/2026-12-01-servlet-stack-design.md),
  plan: [docs/superpowers/plans/2026-12-01-servlet-stack.md](docs/superpowers/plans/2026-12-01-servlet-stack.md)
- Feature flags design: [docs/superpowers/specs/2026-12-02-feature-flags-client-design.md](docs/superpowers/specs/2026-12-02-feature-flags-client-design.md)
- Why two stacks: [docs/evidence/2026-11-30-reactive-vs-virtual-threads/README.md](docs/evidence/2026-11-30-reactive-vs-virtual-threads/README.md)
- Latest behaviour results: [tests/behaviour/results-2026-12-02.md](tests/behaviour/results-2026-12-02.md)

## Prove the kit and templates

```bash
bash scripts/build-sample.sh                  # kit + one slice: unit, ArchUnit, integration (Testcontainers), coverage, Checkstyle, Spotless
bash scripts/build-sample.sh --kit-only       # a new project on day one
bash scripts/build-sample.sh --functional     # the slice in router + handler style (reactive only)
bash scripts/build-sample.sh --violation <r>  # one deliberate violation; passes only if the build fails on that rule
bash scripts/build-sample.sh --up             # image, compose stack with Collector and development backend, real token, create and list, trace and metrics in the backend, JSON logs on stdout
bash scripts/build-sample.sh --messaging      # a modifier (default mode, --kit-only or --violation): the service also publishes and consumes, with the messaging kit and templates (§16)
bash scripts/build-sample.sh --audit          # a modifier (default mode; implies --messaging): the slice is audited, with the audit templates (§17)
bash scripts/build-sample.sh --tenancy        # a modifier: the service serves tenants, a schema per tenant (§18); --tenancy-rls for identity-only tenancy
bash scripts/build-sample.sh --analytics      # a modifier: the service publishes to analytics through CDC (§19)
bash scripts/build-sample.sh --analytics-service  # the analytics service kind instead of the slice (§19); with --tenancy, its identity-only tenancy
bash scripts/build-sample.sh --demo-messaging     # renders nothing: the stack's demo, the messaging smoke (§16)
bash scripts/build-sample.sh --demo-analytics     # renders nothing: the stack's demo, the analytics smoke (§19); with --tenancy on its tenancy overlay too
bash scripts/build-sample.sh --stack servlet  # the same modes (not --functional) on the servlet stack; default --stack reactive
```

Run a demo's whole platform (gateway, Keycloak, services, Kafka and reporting, analytics and
Kafka Connect, flags server, audit service and console, telemetry) with one compose; the demo's README walks the full cycle:

```bash
bash scripts/build-demo-images.sh demo-servlet && cd demo-servlet && docker compose up -d
```

Inputs live in [tests/sample/](tests/sample/) (fixtures and violations per stack); the rendered
project goes to `build/sample/`. Needs Java 25, Docker, perl (python3 for `--violation`, curl and
python3 for `--up`) and a Gradle 9 distribution in `~/.gradle/wrapper/dists` (used once, to make the wrapper).

## Status

- Guide, skill, decisions, templates and kit follow the team's decisions of 2026-11-21 (D1–D20,
  [the record](docs/superpowers/specs/2026-11-21-team-review-decisions.md)).
- Kit and templates are compiled and tested by `scripts/build-sample.sh` on Spring Boot 4.1.3,
  Gradle 9.9.2 and Java 25, for both stacks (`--stack reactive|servlet`); every Enforced rule
  added in the review has a violation fixture that fails the build.
- The servlet stack (P35) and the reactive kit on Java 25 (P34) were accepted on 2026-12-01; the
  design is [docs/superpowers/specs/2026-12-01-servlet-stack-design.md](docs/superpowers/specs/2026-12-01-servlet-stack-design.md).
- Feature flags (P41) were accepted on 2026-12-02: every service reads its flags from a central
  ff4j server into an in-memory snapshot, unreleased APIs (`@Unreleased`) answer as missing routes,
  a switched-off API answers 503 `FEATURE_DISABLED`, and a port can switch implementations at
  runtime; guide §15, `core/flags` in the kit, and the sample proves a switch and an unreleased
  endpoint on both stacks. The design is
  [docs/superpowers/specs/2026-12-02-feature-flags-client-design.md](docs/superpowers/specs/2026-12-02-feature-flags-client-design.md).
- The flags server (P47) was accepted on 2026-12-03: `platform/flags-server/` in the skill is the
  ff4j server every service reads, with ff4j's console behind local sign-in, an audit trail of
  every change, and create-only registration of each service's route flags and switches; guide
  §15 and the server's README. `bash scripts/build-flags-server.sh --up` builds its image and runs
  the smoke test. The design is
  [docs/superpowers/specs/2026-12-03-ff4j-server-design.md](docs/superpowers/specs/2026-12-03-ff4j-server-design.md).
- Defects found while building it are fixed under D20 (F10–F14 in `decisions.md`): three in the
  reactive base layer and one servlet outbound-error leak among them.
- P36 to P40 were accepted and built in the kit and templates on 2026-12-04: a pool rule for the reactive stack,
  `FIELD_INVALID` for a constrained parameter, `DATABASE_ERROR` when no connection can be had, a
  page-size cap of 100, and reads across owners.
- `Idempotency-Key` on a create (P44) and the cached outbound client (P45) were accepted: the
  designs are
  [docs/superpowers/specs/2026-12-04-idempotency-design.md](docs/superpowers/specs/2026-12-04-idempotency-design.md)
  and
  [docs/superpowers/specs/2026-12-04-cached-client-design.md](docs/superpowers/specs/2026-12-04-cached-client-design.md).
- `demo/` and `demo-servlet/` build green with `./gradlew build` in each, and booking an
  appointment is idempotent in both.
- Telemetry (P42, P43) is built in the kit and both demos: traces and metrics over OTLP to a
  Collector, JSON logs on stdout, `userId` as baggage; the gateway starts every trace and sets the `userId` baggage (P49).
- Event messaging on Kafka (P50) was accepted on 2026-12-04: a service publishes a data change
  through an outbox table written in the same transaction and relayed by one instance at a time, and
  a consumer keeps its own `*_view` copy with one version-conditional write; guide §16, the opt-in
  `messaging/` folders of the kit and templates, and `platform/kafka/` to run Kafka. The design is
  [docs/superpowers/specs/2026-12-04-messaging-design.md](docs/superpowers/specs/2026-12-04-messaging-design.md).
- An audit trail and activity records (P46) were accepted on 2026-12-04: a service records every change
  of an audited entity, and every read a use case marks sensitive, as an outbox row in the change's own
  transaction (the `core/audit` classes sit in the messaging layer); the gateway emits one activity record
  per request; the audit service in `platform/audit/` keeps both, with a console, export, verification and
  retention. Guide §17. The design is
  [docs/superpowers/specs/2026-12-04-audit-activity-design.md](docs/superpowers/specs/2026-12-04-audit-activity-design.md).
- The gateway (P49) was accepted on 2026-12-04: `platform/gateway/` is the one door into a system. It checks
  the token on every request, signs web users in (BFF), limits rate and size, applies timeouts and breakers, cleans
  headers, starts the trace and records activity. Both demos run behind it. Guide §6 "Behind the gateway" and §7
  "At the gateway". `bash scripts/build-gateway.sh` builds and tests it; `--up` runs the demo platform behind it.
- Multi-tenancy (P51) was accepted on 2026-12-08: a schema per tenant on shared databases (or a database of
  its own), three access modes mixed per route group, the tenant set on every transaction and carried through
  Kafka, the outbox, idempotency keys, caches, flags, audit and telemetry, and per-tenant offboarding.
  `platform/tenant-registry/` provisions and removes tenants; the opt-in `tenancy/` folders of the kit; guide
  §18. `bash scripts/build-tenant-registry.sh` builds and tests the registry; `build-sample.sh --tenancy`
  (or `--tenancy-rls`) proves the layer. The design is
  [docs/superpowers/specs/2026-12-08-multi-tenancy-design.md](docs/superpowers/specs/2026-12-08-multi-tenancy-design.md).
- Analytics through change data capture (P52) was accepted on 2026-12-08: Debezium streams each service's
  allowlisted columns through Kafka into a separate `analytics` Postgres, where an analytics service keeps
  report tables; ids are hashed on the way and, with tenancy, row-level security bounds every reader. Guide
  §19, the opt-in `analytics/` folders of the kit and templates, `platform/analytics/`, and the analytics
  service in both demos. `build-sample.sh --analytics` and `--analytics-service` prove the two halves,
  `scripts/build-connect-image.sh` the Connect image. The design is
  [docs/superpowers/specs/2026-12-08-analytics-cdc-design.md](docs/superpowers/specs/2026-12-08-analytics-cdc-design.md).
- `SafeRepository<E>` is still to be built, in `elioo-java-template`.
