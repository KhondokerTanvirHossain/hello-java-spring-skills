"""Renders the Debezium source and sink connectors of a service from its analytics allowlist (P52).

Output is sorted by key, so a re-render is byte-identical. Only secret references are rendered.
"""
import argparse
import json
import os
import re
import sys

import yaml

SOURCE_CLASS = "io.debezium.connector.postgresql.PostgresConnector"
SINK_CLASS = "io.debezium.connector.jdbc.JdbcSinkConnector"
JSON_CONVERTER = "org.apache.kafka.connect.json.JsonConverter"
TOPIC_MATCHES = "org.apache.kafka.connect.transforms.predicates.TopicNameMatches"
HEARTBEAT_COLUMNS = ["id", "beat_at"]
SECRET_DIR = "/opt/kafka/external-configuration/analytics"
STRIMZI_API = "kafka.strimzi.io/v1"
STRIMZI_CLUSTER = "elioo-connect"
# The Kafka cluster of platform/kafka/strimzi/kafka.yaml: Connect's own consumers (the Debezium signal
# channel opens one that does not inherit the worker's login) reach its tls listener with SCRAM-SHA-512.
KAFKA_CLUSTER = "elioo-kafka"
KAFKA_TLS_BOOTSTRAP = KAFKA_CLUSTER + "-kafka-bootstrap:9093"
KAFKA_USER_SECRET = "kafka-connect"
# The names as the platform has them (the registry's RegistryProperties, the kit's ServiceNames): a service name fits its
# logins (cdc_<service>) in Postgres' 63 bytes, a context name its tenant roles, and an alias is the rule of
# placements.*.database in platform.tenant.v1. Each reaches SQL (the heartbeat query), a slot name or metadata.name.
SERVICE_NAME = re.compile(r"[a-z][a-z0-9-]{0,58}")
CONTEXT_NAME = re.compile(r"[a-z][a-z0-9_]{0,24}")
DATABASE_ALIAS = re.compile(r"[a-z][a-z0-9-]{0,30}")
RESERVED_SERVICE_NAMES = ("platform", "tenant")


def db_id(text):
    return text.replace("-", "_")


def fail(message):
    print(message, file=sys.stderr)
    sys.exit(2)


def load_tables(path):
    with open(path, encoding="utf-8") as f:
        doc = yaml.safe_load(f) or {}
    tables = doc.get("tables") or {}
    if not tables:
        fail("allowlist lists no tables: " + path)
    out = {}
    for name in sorted(tables):
        spec = tables[name] or {}
        columns = list(spec.get("columns") or [])
        if not columns:
            fail("allowlist table without columns: " + name)
        hashed = list(spec.get("hash") or [])
        for col in hashed:
            if col not in columns:
                fail("hashed column not listed: %s.%s" % (name, col))
        out[name] = (columns, hashed)
    return out


def secrets(fmt, service, namespace):
    if fmt == "json":
        base = SECRET_DIR + "/"
        return (
            "${file:%s%s.properties:cdc.password}" % (base, service),
            "${file:%ssystem.properties:hmac.key}" % base,
            "${file:%ssink.properties:sink.password}" % base,
        )
    return (
        "${secrets:%s/analytics-cdc-%s:password}" % (namespace, service),
        "${secrets:%s/analytics-hmac:key}" % namespace,
        "${secrets:%s/analytics-sink:password}" % namespace,
    )


def signal_consumer_auth(namespace):
    """The signal consumer's own login and trust, as secret references (strimzi format only)."""
    return {
        "signal.consumer.security.protocol": "SASL_SSL",
        "signal.consumer.sasl.mechanism": "SCRAM-SHA-512",
        "signal.consumer.sasl.jaas.config":
            "${secrets:%s/%s:sasl.jaas.config}" % (namespace, KAFKA_USER_SECRET),
        "signal.consumer.ssl.truststore.type": "PEM",
        "signal.consumer.ssl.truststore.certificates":
            "${secrets:%s/%s-cluster-ca-cert:ca.crt}" % (namespace, KAFKA_CLUSTER),
    }


def source(tables, service, context, tenancy, alias, env, cdc_pw, hmac_key):
    prefix = r"t_[a-z0-9_]+\." if tenancy else context + "\\."
    include = [prefix + t for t in tables] + [r"platform\.cdc_heartbeat"]
    cols = [
        "%s%s\\.(%s)" % (prefix, t, "|".join(tables[t][0])) for t in tables
    ] + [r"platform\.cdc_heartbeat\.(%s)" % "|".join(HEARTBEAT_COLUMNS)]
    hashed = ["%s.%s" % (t, c) for t in tables for c in tables[t][1]]
    slot = "analytics_" + db_id(service) + ("" if alias == "main" else "_" + db_id(alias))
    cfg = {
        "connector.class": SOURCE_CLASS,
        "tasks.max": "1",
        "plugin.name": "pgoutput",
        "topic.prefix": service,
        "database.hostname": env["CDC_DB_HOST"],
        "database.port": env["CDC_DB_PORT"],
        "database.dbname": env["CDC_DB_NAME"] or db_id(service),
        "database.user": "cdc_" + db_id(service),
        "database.password": cdc_pw,
        "publication.name": "analytics_" + db_id(service),
        "publication.autocreate.mode": "disabled",
        "slot.name": slot,
        "slot.failover": env["CDC_SLOT_FAILOVER"],
        "snapshot.mode": "when_needed",
        "decimal.handling.mode": "string",
        "heartbeat.interval.ms": "30000",
        "topic.heartbeat.prefix": "cdc.heartbeat",
        "heartbeat.action.query":
            "UPDATE platform.cdc_heartbeat SET beat_at = now() WHERE id = '%s'" % alias,
        "signal.enabled.channels": "kafka",
        "signal.kafka.topic": "cdc.signal." + service,
        "signal.kafka.groupId": "cdc-signal-" + service,
        "signal.kafka.bootstrap.servers": env["KAFKA_BOOTSTRAP"],
        "read.only": "true",
        "table.include.list": ",".join(include),
        "column.include.list": ",".join(cols),
        "key.converter": JSON_CONVERTER,
        "key.converter.schemas.enable": "true",
        "value.converter": JSON_CONVERTER,
        "value.converter.schemas.enable": "true",
        "predicates": "isData",
        "predicates.isData.type": TOPIC_MATCHES,
        "predicates.isData.pattern": service + r"\..*",
    }
    chain = ["unwrap"] + (["tenant"] if tenancy else []) + ["keep", "hash", "route"]
    cfg["transforms"] = ",".join(chain)
    types = {
        "unwrap": "io.debezium.transforms.ExtractNewRecordState",
        "tenant": "com.elioo.analytics.smt.TenantId",
        "keep": "com.elioo.analytics.smt.KeepStoredValues",
        "hash": "com.elioo.analytics.smt.HmacHash",
        "route": "io.debezium.transforms.ByLogicalTableRouter",
    }
    for name in chain:
        cfg["transforms.%s.type" % name] = types[name]
        cfg["transforms.%s.predicate" % name] = "isData"
    cfg["transforms.unwrap.add.fields"] = "op,source.ts_ms"
    cfg["transforms.unwrap.delete.tombstone.handling.mode"] = "rewrite"
    cfg["transforms.hash.hmac.key"] = hmac_key
    cfg["transforms.hash.columns"] = ",".join(hashed)
    if tenancy:
        cfg["transforms.hash.tenant.field"] = "tenant_id"
    cfg["transforms.route.topic.regex"] = r"^%s\.[^.]+\.([^.]+)$" % service
    cfg["transforms.route.topic.replacement"] = "cdc.%s.$1" % context
    cfg["transforms.route.key.enforce.uniqueness"] = "false"
    if alias != "main":
        # A tenant's own database: same topic.prefix (the routing and the signal key stay the service's), so Debezium
        # would name this connector's JMX beans like the main one's and the later one would get no metrics. The tag makes
        # the name its own (...,server=<service>,database=<alias>); its signal consumer gets its own group (R3-N-44).
        cfg["custom.metric.tags"] = "database=" + alias
        cfg["signal.kafka.groupId"] = "cdc-signal-%s-%s" % (service, alias)
    if env["FORMAT"] == "strimzi":
        cfg.update(signal_consumer_auth(env["K8S_NAMESPACE"]))
    return cfg


def sink(tables, context, env, sink_pw):
    topics = ["cdc.%s.%s" % (context, t) for t in tables] + ["cdc.%s.cdc_heartbeat" % context]
    return {
        "connector.class": SINK_CLASS,
        "tasks.max": "1",
        "topics": ",".join(topics),
        "connection.url":
            "jdbc:postgresql://%s:5432/analytics?stringtype=unspecified" % env["ANALYTICS_DB_HOST"],
        "connection.username": "sink_analytics",
        "connection.password": sink_pw,
        "insert.mode": "upsert",
        "primary.key.mode": "record_key",
        "delete.enabled": "false",
        "schema.evolution": "basic",
        "key.converter": JSON_CONVERTER,
        "key.converter.schemas.enable": "true",
        "value.converter": JSON_CONVERTER,
        "value.converter.schemas.enable": "true",
        "transforms": "raw",
        "transforms.raw.type": "org.apache.kafka.connect.transforms.RegexRouter",
        "transforms.raw.regex": r"cdc\.([^.]+)\.([^.]+)",
        "transforms.raw.replacement": "$1_$2",
        "collection.name.format": "raw.${topic}",
    }


def write(out_dir, name, cfg, fmt, namespace):
    if fmt == "json":
        path = os.path.join(out_dir, name + ".json")
        text = json.dumps({"name": name, "config": cfg}, indent=2, sort_keys=True) + "\n"
    else:
        path = os.path.join(out_dir, name + ".yaml")
        rest = {k: v for k, v in cfg.items() if k not in ("connector.class", "tasks.max")}
        doc = {
            "apiVersion": STRIMZI_API,
            "kind": "KafkaConnector",
            "metadata": {
                "name": name,
                "namespace": namespace,
                "labels": {"strimzi.io/cluster": STRIMZI_CLUSTER},
            },
            "spec": {"class": cfg["connector.class"], "tasksMax": 1, "config": rest},
        }
        text = yaml.safe_dump(doc, sort_keys=True, default_flow_style=False, width=1 << 30)
    with open(path, "w", encoding="utf-8") as f:
        f.write(text)


def check_names(service, context, alias):
    if not SERVICE_NAME.fullmatch(service):
        fail("service '%s' must match [a-z][a-z0-9-]{0,58}" % service)
    if service in RESERVED_SERVICE_NAMES:
        fail("service '%s': spring.application.name must not be platform or tenant"
             " (the platform's topics and the tenant flag overrides)" % service)
    if not CONTEXT_NAME.fullmatch(context):
        fail("context '%s' must match [a-z][a-z0-9_]{0,24}" % context)
    if not DATABASE_ALIAS.fullmatch(alias):
        fail("--database '%s' must match [a-z][a-z0-9-]{0,30}" % alias)


def main():
    ap = argparse.ArgumentParser(prog="render-connector.sh")
    ap.add_argument("allowlist")
    ap.add_argument("service")
    ap.add_argument("context")
    ap.add_argument("--tenancy", action="store_true")
    ap.add_argument("--database", default="main")
    ap.add_argument("--format", choices=["json", "strimzi"], default="json")
    ap.add_argument("--out", default=".")
    a = ap.parse_args()
    check_names(a.service, a.context, a.database)
    if a.database != "main":
        # A tenant's own database: the main database's host and name would give a second source on the main database,
        # which streams its tenants again and never the alias's.
        missing = [k for k in ("CDC_DB_HOST", "CDC_DB_NAME") if not os.environ.get(k)]
        if missing:
            fail("--database %s needs %s: the host and database of elioo.tenancy.databases.%s.jdbc-url"
                 % (a.database, " and ".join(missing), a.database))
    default_bootstrap = KAFKA_TLS_BOOTSTRAP if a.format == "strimzi" else "kafka:9092"
    env = {
        "FORMAT": a.format,
        "CDC_DB_HOST": os.environ.get("CDC_DB_HOST", "postgres"),
        "CDC_DB_PORT": os.environ.get("CDC_DB_PORT", "5432"),
        "CDC_DB_NAME": os.environ.get("CDC_DB_NAME", ""),
        "ANALYTICS_DB_HOST": os.environ.get("ANALYTICS_DB_HOST", "analytics-postgres"),
        "KAFKA_BOOTSTRAP": os.environ.get("KAFKA_BOOTSTRAP", default_bootstrap),
        "K8S_NAMESPACE": os.environ.get("K8S_NAMESPACE", "kafka"),
        "CDC_SLOT_FAILOVER": os.environ.get("CDC_SLOT_FAILOVER", "false"),
    }
    tables = load_tables(a.allowlist)
    cdc_pw, hmac_key, sink_pw = secrets(a.format, a.service, env["K8S_NAMESPACE"])
    os.makedirs(a.out, exist_ok=True)
    suffix = "" if a.database == "main" else "-" + a.database
    src = source(tables, a.service, a.context, a.tenancy, a.database, env, cdc_pw, hmac_key)
    write(a.out, "analytics-source-%s%s" % (a.service, suffix), src, a.format, env["K8S_NAMESPACE"])
    if a.database == "main":
        write(a.out, "analytics-sink-" + a.service,
              sink(tables, a.context, env, sink_pw), a.format, env["K8S_NAMESPACE"])


if __name__ == "__main__":
    main()
