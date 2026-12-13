# syntax=docker/dockerfile:1
# GUIDE §12, §17 (decided: D14). The kit's two stages for a single-module project: Gradle builds the jar;
# a layered copy runs on the JRE as a non-root user. Build context: this directory with the Gradle
# wrapper added (gradlew and gradle/wrapper/ are not kept in the repository: scripts/build-audit.sh puts
# them into its copy under build/audit/).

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
RUN java -Djarmode=tools -jar build/libs/audit.jar extract --layers --destination extracted

# --- run -----------------------------------------------------------------------------------
FROM eclipse-temurin:25-jre
WORKDIR /app

# A non-root user.
RUN groupadd --system --gid 10001 app \
    && useradd --system --uid 10001 --gid app --no-create-home app

COPY --from=builder /workspace/extracted/dependencies/ ./
COPY --from=builder /workspace/extracted/spring-boot-loader/ ./
COPY --from=builder /workspace/extracted/snapshot-dependencies/ ./
COPY --from=builder /workspace/extracted/application/ ./

USER 10001
EXPOSE 8080

# No secrets or env files baked in: configuration comes from the environment. A run mode is the image's
# argument (README, "Run modes"): `--elioo.audit.migrate`, `--elioo.audit.retention-run`,
# `--elioo.audit.verify --elioo.audit.operator=<id>`,
# `--elioo.audit.export=subject:<uuid>|entity:<type>:<uuid>|actor:<id> --elioo.audit.operator=<id>` (the file is
# `--elioo.audit.out=<file>`), `--elioo.audit.tenant-export=<slug> --elioo.audit.operator=<id>`; with none it serves.
# No HEALTHCHECK: the JRE image has no curl; the orchestrator probes /actuator/health over HTTP.
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "audit.jar"]
