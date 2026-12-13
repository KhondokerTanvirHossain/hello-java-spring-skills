# Go-live checklist: Kafka on Kubernetes

- [ ] Install the Strimzi operator 1.3.1 (CRDs `kafka.strimzi.io/v1`) in the target namespace.
- [ ] Run `check-manifests.sh`; for a one-node environment apply
      `kubectl kustomize --load-restrictor=LoadRestrictionsNone strimzi/one-node | kubectl apply -f -`,
      otherwise `kubectl apply -k strimzi`.
- [ ] Wait until the `Kafka` `elioo-kafka` is Ready; the topic and user operators create every
      `KafkaTopic` and `KafkaUser`, and one Secret per user (`sasl.jaas.config`, `password`).
- [ ] Copy the Secrets each service reads into that service's namespace: the operators write them in
      the Kafka namespace, and a pod can mount only a Secret of its own namespace. Per service, its
      user Secret (named as the `KafkaUser`) and the cluster CA Secret `elioo-kafka-cluster-ca-cert`
      (`ca.crt` only, never the CA key Secret). Keep them in sync with a tool that copies Secrets
      across namespaces (External Secrets, a reflector), not by hand: Strimzi renews the cluster CA
      and a rotated password, and a stale copy fails the next connection.
- [ ] Wire each service's Secret as environment variables:
  - `KAFKA_BOOTSTRAP_SERVERS=elioo-kafka-kafka-bootstrap.<kafka namespace>:9093` (the kit's
    `messaging.properties` reads it)
  - `SPRING_KAFKA_SECURITY_PROTOCOL=SASL_SSL`
  - `SPRING_KAFKA_PROPERTIES_SASL_MECHANISM=SCRAM-SHA-512`
  - `SPRING_KAFKA_PROPERTIES_SASL_JAAS_CONFIG` from the user Secret's `sasl.jaas.config`
  - `SPRING_KAFKA_PROPERTIES_SSL_TRUSTSTORE_TYPE=PEM`
  - `SPRING_KAFKA_PROPERTIES_SSL_TRUSTSTORE_LOCATION` = the path where the cluster CA
    `ca.crt` (Secret `elioo-kafka-cluster-ca-cert`) is mounted
  - `MESSAGING_ENABLED=true`
- [ ] Apply a topic's `KafkaTopic` and its publisher's ACL (the `KafkaUser`) before the publisher
      runs with `MESSAGING_ENABLED=true`, and the same for a new topic version (`<entity>.v2`): the
      outbox sends in `seq` order, so one row Kafka refuses (no such topic, not authorised) holds up
      every row of the service behind it until the topic and the ACL exist (Runbook below).
- [ ] Set `terminationGracePeriodSeconds` on every messaging Deployment to the sum of its shutdown
      phases plus a margin: each phase may take up to `spring.lifecycle.timeout-per-shutdown-phase`
      (50 s), and they run one after the other (the relay's, the listeners', the web server's graceful
      shutdown). 110 for a service that publishes or consumes, 160 for one that does both. A process
      killed sooner leaves its last batch unsent.
- [ ] Check replication: `kafka-topics.sh --describe` shows `ReplicationFactor: 3` and
      `min.insync.replicas=2` for each topic (1 and 1 on one node), and every data topic
      `min.compaction.lag.ms=604800000`.
- [ ] Kafka Connect (analytics, P52), only where a service joins analytics:
  - Build and push the image: `bash scripts/build-connect-image.sh --image <registry>/elioo-kafka-connect:<tag>`,
    then `docker push` it. Replace the placeholder `registry.example.com/elioo-kafka-connect:1.0.0` in
    `strimzi/connect/kafka-connect.yaml` with that registry and tag.
  - Create the Secrets in the Kafka namespace: `analytics-hmac` (key `key`: base64 of at least 32 random
    bytes), `analytics-sink` (key `password`: the analytics database login `sink_analytics`) and one
    `analytics-cdc-<service>` (key `password`: that service's `cdc_<service>` login) per service. Add each
    `analytics-cdc-<service>` name to `strimzi/connect/rbac.yaml`. A key never sits in a rendered config.
  - Apply `strimzi` (or `strimzi/one-node`): the `KafkaConnect`, its `KafkaUser` `kafka-connect`, the
    `connect.*` topics and the Role. Wait until `elioo-connect` is Ready.
  - On CloudNativePG or managed Postgres render the source with `CDC_SLOT_FAILOVER=true`
    (`slot.failover=true`), and check the platform supports failover slots (Postgres 17 or later).
  - Render the connectors with `../analytics/render-connector.sh <allowlist> <service> <context> --format strimzi
    --out <dir>`, with `CDC_DB_HOST`, `ANALYTICS_DB_HOST` and `K8S_NAMESPACE` set (their defaults are the compose
    names), and `CDC_DB_NAME` when the database is not the service's name with each `-` as `_` (see
    `../analytics/README.md`, "Rendering the connectors", and `../analytics/GO-LIVE.md`, the connectors), and apply
    them; check each `KafkaConnector` reports `Ready`.
- [ ] Kafka UI. It reads every topic, the audit trail included, so it is closed to the cluster: its
      `NetworkPolicy` admits no pod, and it asks for a login. Before applying, create the Secret
      `kafka-ui-login` (keys `username`, `password`: a long random password) in the Kafka namespace, from the
      secret store, never from a file in git. Give `pods/portforward` in the Kafka namespace, and the login, only
      to the named operators who may read every topic. Check: `kubectl port-forward svc/kafka-ui 8080` shows the
      login page, and after signing in lists the topics and groups; from any other pod,
      `curl -m5 http://kafka-ui.<kafka namespace>:8080/api/clusters` times out.
- [ ] Check the metrics: broker JMX metrics and Kafka Exporter's consumer lag are scraped; alert on
      lag, on `elioo.outbox.oldest.age` and on `elioo.messaging.dead.letters`.
- [ ] Check no messaging service logs `Messaging is off (elioo.messaging.enabled=false)` at start-up.
- [ ] Run the smoke: change an entity at its owner, see the consumer's copy follow within seconds;
      send a malformed record and see it in the dead-letter topic while the partition moves on.

## Runbook

- **An outbox row is stuck.** `elioo.outbox.oldest.age` keeps rising on the leader,
  `elioo.outbox.send.failures` grows every round, and the leader logged one WARN
  `Outbox send failed, the round stops here …` naming the row's `topic`, `key`, `eventId` and `seq`
  (then DEBUG while it keeps failing). Every row behind it waits: that is what keeps a key's events
  in order. Read the WARN's `error`: a missing topic or a denied write means the `KafkaTopic` or the
  service's ACL is missing; apply it, and the next round sends the row and the backlog drains (one
  INFO `Outbox sends work again`). Never delete or mark a row by hand to get past it: its consumers
  would miss that change for good; if the row itself must go, republish its topic afterwards.
- **A leader that is gone still holds the lock.** The lock session sets TCP keepalives, so the
  database ends the session of a leader whose host vanished within about 45 s, and another instance
  takes over on its next round. To end it at once, find it by its name:
  `SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE application_name = '<service>-outbox-relay-lock';`
  The instance that held it stops relaying on its next round.
- **Leadership changed during a Kafka outage.** A leader whose lock session ended (by keepalive, a
  restart, or by hand) finishes the round it is in; with Kafka failing, sends of that round can stay
  in its producer for up to 30 s and land after the new leader's newer events of the same keys. A
  live key can then end on an older version on the compacted topic (the consumers' copies are right:
  they never go back), and a key deleted meanwhile comes back, on the topic after its tombstone and
  as a live row in every copy. Once Kafka answers again and a minute has passed:
  1. Republish each topic the service owns (`--elioo.messaging.republish=<topic>`): every live
     entity goes out again at its current version.
  2. Send again the `DELETED` events and tombstones published since a minute before the change:
     `UPDATE <schema>.outbox_event SET published_at = NULL WHERE published_at > '<time of the change>'::timestamptz - interval '1 minute' AND (payload IS NULL OR payload->>'change' = 'DELETED');`
     The relay sends them on its next round. A deleted key has no later event, so sending its
     `DELETED` again is only a duplicate, and every copy ends without the key (GUIDE §16, Publishing).
