# elioo demo: appointment service (servlet)

elioo stack: servlet

The appointment service of `demo/` on the servlet stack: Spring MVC on virtual threads, Spring Data
JDBC + `JdbcClient`, built with the elioo-java-style skill from `kit/common` + `kit/servlet` and
`templates/common` + `templates/servlet`. Same endpoints, error codes, changesets and test
scenarios as the reactive `demo/`.

The service reads its feature flags from the flags server (`skills/elioo-java-style/platform/flags-server`, run by `docker compose --profile app up -d`); its smoke test, from the repository root: `bash scripts/build-flags-server.sh --demo demo-servlet`.
The flags server's image, `elioo-flags-server:local`, must exist first: build it from the repository root with `bash scripts/build-flags-server.sh --up`.
