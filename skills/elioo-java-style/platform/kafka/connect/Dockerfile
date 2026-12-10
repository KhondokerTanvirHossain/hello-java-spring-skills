# Kafka Connect for the analytics pipeline (P52): the Strimzi Kafka image (the same Kafka version as the
# brokers) plus the Debezium Postgres source and JDBC sink plugins and the platform's SMT jar.
# One image serves compose (connect-distributed.properties) and Strimzi (KafkaConnect.spec.image).
# Build with scripts/build-connect-image.sh, which stages elioo-analytics-smt.jar next to this file.
FROM quay.io/strimzi/kafka:1.3.1-kafka-4.2.2

USER root

ARG DEBEZIUM_VERSION=3.7.1.Final
ARG POSTGRES_PLUGIN_SHA256=0b2ec2bb5b84dacf4501773aca754bba05c299ca2ae278985f1af260460af955
ARG JDBC_PLUGIN_SHA256=d34a4d21e0c27900d05349fb64f04308f9c626b59e85b8315cd271b93d94cff3

# The plugin archives come from Maven Central; the SHA-256 sums were recorded in decisions P52.
RUN set -eu; \
    mkdir -p /opt/kafka/plugins /tmp/plugins; \
    base=https://repo1.maven.org/maven2/io/debezium; \
    curl -fsSL -o /tmp/plugins/postgres.tar.gz \
      "$base/debezium-connector-postgres/$DEBEZIUM_VERSION/debezium-connector-postgres-$DEBEZIUM_VERSION-plugin.tar.gz"; \
    curl -fsSL -o /tmp/plugins/jdbc.tar.gz \
      "$base/debezium-connector-jdbc/$DEBEZIUM_VERSION/debezium-connector-jdbc-$DEBEZIUM_VERSION-plugin.tar.gz"; \
    printf '%s  %s\n%s  %s\n' \
      "$POSTGRES_PLUGIN_SHA256" /tmp/plugins/postgres.tar.gz \
      "$JDBC_PLUGIN_SHA256" /tmp/plugins/jdbc.tar.gz | sha256sum -c -; \
    tar -xzf /tmp/plugins/postgres.tar.gz -C /opt/kafka/plugins; \
    tar -xzf /tmp/plugins/jdbc.tar.gz -C /opt/kafka/plugins; \
    rm -rf /tmp/plugins

COPY elioo-analytics-smt.jar /opt/kafka/plugins/elioo-analytics-smt/elioo-analytics-smt.jar

# The compose healthcheck needs curl; the one-shot that registers the connectors (register-connectors.sh) needs jq.
# The base ships curl; jq is not guaranteed, so it is installed (microdnf is the base's package tool) and checked.
RUN command -v curl
RUN microdnf install -y jq && microdnf clean all
RUN command -v jq

USER 1001
