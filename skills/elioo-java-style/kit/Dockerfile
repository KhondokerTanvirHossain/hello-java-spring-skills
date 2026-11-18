# GUIDE §12. Two stages: Gradle builds the jar, then a layered copy runs on the JRE.
# Single-module repo: replace :services:{{service}}:bootJar with bootJar and the jar path with build/libs/{{service}}.jar.

# Builder stage
FROM gradle:8.12.1-jdk21 AS builder
WORKDIR /workspace
COPY . .
RUN --mount=type=cache,target=/root/.gradle gradle :services:{{service}}:bootJar -x test
RUN mkdir -p build/dependency && (cd build/dependency; jar -xf /workspace/services/{{service}}/build/libs/{{service}}.jar)

# Final stage: no secrets or env files baked in; configuration comes from the environment.
FROM eclipse-temurin:21-jre
WORKDIR /workspace
RUN mkdir -p /var/log/elioo/
ARG DEPENDENCY=/workspace/build/dependency
COPY --from=builder ${DEPENDENCY}/BOOT-INF/lib app/lib
COPY --from=builder ${DEPENDENCY}/META-INF app/META-INF
COPY --from=builder ${DEPENDENCY}/BOOT-INF/classes app
ENTRYPOINT ["java", "-cp", "app:app/lib/*", "{{root}}.{{Application}}"]
