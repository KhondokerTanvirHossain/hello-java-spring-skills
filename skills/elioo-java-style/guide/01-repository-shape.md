## 1. Repository shape

A repository holds either one service or a platform of shared modules plus services.

**Single module until two services share code.** A repo with one service and nothing to
share stays a single Gradle module, with its infrastructure in a `core/` package inside the
service (§4). This is the shape of the reference service today.

**Multi-module once two services need the same code.** Then the repo becomes:

```
health-platform/
├── settings.gradle               includes every module below
├── build.gradle                  allprojects{} + subprojects{}: toolchain, BOM, Lombok, gates (§2)
├── gradle/libs.versions.toml     one version per library (§2)
├── config/checkstyle/checkstyle.xml
├── shared/                       infrastructure only, never business logic (§3)
│   ├── core-commons/             ApiResponse, ErrorCode, AppException, PiiMasker
│   ├── web-starter/              IWebFilter, request-context propagation, GlobalExceptionHandler, security
│   ├── observability-starter/    logback-spring.xml, tracing
│   ├── db-starter/               database config (R2DBC or JDBC), BaseRepositoryCustomImpl, criteria
│   └── llm-client/               a vendor wrapper: thin SDK adapter + properties
└── services/
    └── health-record/            one deployable: features only, no core/ copy
        ├── build.gradle
        └── src/…
```

```groovy
// settings.gradle
rootProject.name = 'health-platform'

// shared: real Spring Boot starters, published to the package registry.
// Include a module only once its directory exists: Gradle 9 refuses a missing project directory.
include 'shared:core-commons'
include 'shared:web-starter'
include 'shared:observability-starter'
include 'shared:db-starter'

// services: deployables
include 'services:health-record'
```

- `shared/` is split by concern, one module per concern. A shared module never depends on a
  service. Gradle refuses only a cycle (the service also depending on that module), not the
  dependency itself, so review catches it.
- `services/` holds deployables only. A service in a multi-module repo has no `core/` copy:
  its infrastructure comes from `shared/`.
- Moving from single to multi-module: the service's `core/` package moves into `shared/`
  as it is (§3), and the service keeps its slices.
- Each service has its own `Dockerfile`, built with the repository root as context because it
  needs the root build files (§12); with several services, name them `Dockerfile.<service>`.

Kit: `kit/common/gradle/settings.gradle`. It ships with the `shared:` lines commented out: a new
project has no `shared/` modules yet, and Gradle 9 fails the build for an included project whose
directory does not exist. Uncomment a line when its module is created.

### Rules

- **Convention** A repo with one service and nothing to share is a single module with a `core/` package; it becomes multi-module only when a second service needs the same code.
- **Convention** Multi-module layout is `shared/<module>/` for infrastructure and `services/<service>/` for deployables, with one root `settings.gradle`, `build.gradle`, `gradle/libs.versions.toml` and `config/checkstyle/`.
- **Convention** `shared/` never depends on `services/`; Gradle refuses only a project cycle, not the dependency itself.
- **Convention** Nothing in `shared/` holds business logic; a retry policy for one partner's API is service code.
- **Convention** A service in a multi-module repo has no copy of `core/`.
