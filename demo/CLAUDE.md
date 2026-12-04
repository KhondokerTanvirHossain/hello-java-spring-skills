# elioo demo: appointment service (reactive)

elioo stack: reactive

The appointment service built with the elioo-java-style skill on the reactive stack: Spring
WebFlux, R2DBC, `WebClient`. `demo-servlet/` is the same service on the servlet stack.

The service reads its feature flags from the flags server (`skills/elioo-java-style/platform/flags-server`, run by `docker compose --profile app up -d`); its smoke test, from the repository root: `bash scripts/build-flags-server.sh --demo demo`.
The flags server's image, `elioo-flags-server:local`, must exist first: build it from the repository root with `bash scripts/build-flags-server.sh --up`.
