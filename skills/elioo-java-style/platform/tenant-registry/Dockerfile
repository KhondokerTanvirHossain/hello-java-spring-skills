# syntax=docker/dockerfile:1
# GUIDE §12, §17, §18 (decided: D14). The tenant registry's two stages: Gradle builds the jar; a layered copy runs on
# the JRE as a non-root user. The run stage adds what the registry runs as subprocesses: bash and jq (the Keycloak overlay's
# interpreter and its JSON tool), the overlay's two scripts, and Keycloak's own kcadm.sh with its client libraries,
# copied from the same Keycloak image the overlay targets. Build context: this directory with the Gradle wrapper added
# (gradlew and gradle/wrapper/ are not kept in the repository: scripts/build-tenant-registry.sh puts them into its copy
# under build/tenant-registry/).

# --- build ---------------------------------------------------------------------------------
# The project's own wrapper picks the Gradle version (gradle/wrapper/gradle-wrapper.properties),
# so the image and the build never disagree about it.
FROM eclipse-temurin:25-jdk AS builder
WORKDIR /workspace

# Build files first: dependency resolution is cached until one of them changes.
# The Gradle cache is sharing=locked: images built side by side (compose) take turns on it
# instead of timing out on Gradle's lock.
COPY gradlew settings.gradle build.gradle ./
COPY gradle ./gradle
COPY config ./config
RUN --mount=type=cache,target=/root/.gradle,sharing=locked \
    ./gradlew dependencies --no-daemon -q > /dev/null

COPY src ./src
RUN --mount=type=cache,target=/root/.gradle,sharing=locked \
    ./gradlew bootJar -x test --no-daemon -q

# Spring Boot's own layering: dependencies change rarely, the application often.
RUN java -Djarmode=tools -jar build/libs/tenant-registry.jar extract --layers --destination extracted

# --- run -----------------------------------------------------------------------------------
FROM eclipse-temurin:25-jre
WORKDIR /app

# jq for the overlay (bash is in the base image).
RUN apt-get update \
    && apt-get install -y --no-install-recommends jq \
    && rm -rf /var/lib/apt/lists/*

# A non-root user.
RUN groupadd --system --gid 10001 app \
    && useradd --system --uid 10001 --gid app --no-create-home app

# kcadm.sh needs its whole client folder: the admin-cli jar and lib/*.jar (its crypto providers). Same Keycloak version
# as the one the overlay is proven against (scripts/build-keycloak-overlay.sh).
COPY --from=quay.io/keycloak/keycloak:26.8.2 /opt/keycloak/bin/kcadm.sh /opt/kcadm/bin/
COPY --from=quay.io/keycloak/keycloak:26.8.2 /opt/keycloak/bin/client/ /opt/kcadm/bin/client/
COPY overlay/ /opt/overlay/

COPY --from=builder /workspace/extracted/dependencies/ ./
COPY --from=builder /workspace/extracted/spring-boot-loader/ ./
COPY --from=builder /workspace/extracted/snapshot-dependencies/ ./
COPY --from=builder /workspace/extracted/application/ ./

# The registry's settings that belong to the image: the overlay scripts are in /opt/overlay and kcadm.sh is the copy above.
# The rest (databases, contexts, Keycloak's address, the admin account) is the mounted config file (REGISTRY_CONFIG).
ENV KCADM=/opt/kcadm/bin/kcadm.sh \
    ELIOO_TENANT_REGISTRY_KEYCLOAK_OVERLAY_DIR=/opt/overlay

USER 10001
EXPOSE 8080

# No secrets or env files baked in: configuration comes from the environment and the mounted config file. A run mode is the
# image's argument: `--elioo.tenant-registry.migrate`; with none it serves.
# No HEALTHCHECK: the JRE image has no curl; the orchestrator probes /actuator/health over HTTP.
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "tenant-registry.jar"]
