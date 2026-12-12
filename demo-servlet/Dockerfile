# syntax=docker/dockerfile:1
# GUIDE §12 (decided: D14). Two stages: Gradle builds the jar; a layered copy runs on the JRE as
# a non-root user. Build context: the repository root.
# One Dockerfile for every service: --build-arg SERVICE=<name> picks it (services/<name>, <name>.jar).
# Single-module repo: drop the ARG, "services/${SERVICE}/" from the paths and ":services:${SERVICE}" from the tasks.

# --- build ---------------------------------------------------------------------------------
# The project's own wrapper picks the Gradle version (gradle/wrapper/gradle-wrapper.properties),
# so the image and the build never disagree about it.
FROM eclipse-temurin:25-jdk AS builder
ARG SERVICE=appointment
WORKDIR /workspace

# Build files first: dependency resolution is cached until one of them changes.
# The Gradle cache is sharing=locked: images built side by side (compose) take turns on it
# instead of timing out on Gradle's lock.
COPY gradlew settings.gradle build.gradle ./
COPY gradle ./gradle
COPY config ./config
# Every service's build file, not only this one's: settings.gradle includes them all, and Gradle 9
# refuses a project whose directory is missing. A new service adds its line here.
COPY services/appointment/build.gradle services/appointment/build.gradle
COPY services/reporting/build.gradle services/reporting/build.gradle
COPY services/analytics/build.gradle services/analytics/build.gradle
RUN --mount=type=cache,target=/root/.gradle,sharing=locked \
    ./gradlew :services:${SERVICE}:dependencies --no-daemon -q > /dev/null

COPY services/${SERVICE}/src services/${SERVICE}/src
RUN --mount=type=cache,target=/root/.gradle,sharing=locked \
    ./gradlew :services:${SERVICE}:bootJar -x test --no-daemon -q

# Spring Boot's own layering: dependencies change rarely, the application often.
RUN java -Djarmode=tools -jar services/${SERVICE}/build/libs/${SERVICE}.jar extract --layers --destination extracted

# --- run -----------------------------------------------------------------------------------
FROM eclipse-temurin:25-jre
ARG SERVICE=appointment
# The jar's name at run time: an exec-form ENTRYPOINT expands no variable, so a shell starts it.
ENV SERVICE=${SERVICE}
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

# No secrets or env files baked in: configuration comes from the environment.
# No HEALTHCHECK: the JRE image has no curl; the orchestrator probes /actuator/health over HTTP.
# exec: java replaces the shell as PID 1 and receives the stop signal; "$@" passes the run's arguments
# (--elioo.messaging.republish=<topic>) to the application.
ENTRYPOINT ["sh", "-c", "exec java -XX:MaxRAMPercentage=75 -jar \"${SERVICE}.jar\" \"$@\"", "sh"]
