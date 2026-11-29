# syntax=docker/dockerfile:1
# GUIDE §12 (decided: D14). Two stages: Gradle builds the jar; a layered copy runs on the JRE as
# a non-root user. Build context: the repository root.
# Single-module repo: drop "services/appointment/" from the paths and ":services:appointment" from the tasks.

# --- build ---------------------------------------------------------------------------------
# The project's own wrapper picks the Gradle version (gradle/wrapper/gradle-wrapper.properties),
# so the image and the build never disagree about it.
FROM eclipse-temurin:21-jdk AS builder
WORKDIR /workspace

# Build files first: dependency resolution is cached until one of them changes.
COPY gradlew settings.gradle build.gradle ./
COPY gradle ./gradle
COPY config ./config
COPY services/appointment/build.gradle services/appointment/build.gradle
RUN --mount=type=cache,target=/root/.gradle \
    ./gradlew :services:appointment:dependencies --no-daemon -q > /dev/null

COPY services/appointment/src services/appointment/src
RUN --mount=type=cache,target=/root/.gradle \
    ./gradlew :services:appointment:bootJar -x test --no-daemon -q

# Spring Boot's own layering: dependencies change rarely, the application often.
RUN java -Djarmode=tools -jar services/appointment/build/libs/appointment.jar extract --layers --destination extracted

# --- run -----------------------------------------------------------------------------------
FROM eclipse-temurin:21-jre
WORKDIR /app

# A non-root user. The log directory belongs to it, so a volume mounted there is writable.
RUN groupadd --system --gid 10001 app \
    && useradd --system --uid 10001 --gid app --no-create-home app \
    && mkdir -p /var/log/elioo \
    && chown 10001:10001 /var/log/elioo

COPY --from=builder /workspace/extracted/dependencies/ ./
COPY --from=builder /workspace/extracted/spring-boot-loader/ ./
COPY --from=builder /workspace/extracted/snapshot-dependencies/ ./
COPY --from=builder /workspace/extracted/application/ ./

USER 10001
EXPOSE 8080

# No secrets or env files baked in: configuration comes from the environment.
# No HEALTHCHECK: the JRE image has no curl; the orchestrator probes /actuator/health over HTTP.
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "appointment.jar"]
