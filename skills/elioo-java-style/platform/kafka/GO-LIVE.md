# Go-live checklist: Kafka on Kubernetes

- [ ] Install the Strimzi operator 1.3.1 (CRDs `kafka.strimzi.io/v1`) in the target namespace.
- [ ] Run `check-manifests.sh`; for a one-node environment apply
      `kubectl kustomize --load-restrictor=LoadRestrictionsNone strimzi/one-node | kubectl apply -f -`,
      otherwise `kubectl apply -k strimzi`.
- [ ] Wait until the `Kafka` `elioo-kafka` is Ready; the topic and user operators create every
      `KafkaTopic` and `KafkaUser`, and one Secret per user (`sasl.jaas.config`, `password`).
- [ ] Wire each service's Secret as environment variables:
  - `SPRING_KAFKA_BOOTSTRAP_SERVERS=elioo-kafka-kafka-bootstrap:9093`
  - `SPRING_KAFKA_SECURITY_PROTOCOL=SASL_SSL`
  - `SPRING_KAFKA_PROPERTIES_SASL_MECHANISM=SCRAM-SHA-512`
  - `SPRING_KAFKA_PROPERTIES_SASL_JAAS_CONFIG` from the user Secret's `sasl.jaas.config`
  - `SPRING_KAFKA_PROPERTIES_SSL_TRUSTSTORE_TYPE=PEM`
  - `SPRING_KAFKA_PROPERTIES_SSL_TRUSTSTORE_LOCATION` = the path where the cluster CA
    `ca.crt` (Secret `elioo-kafka-cluster-ca-cert`) is mounted
  - `MESSAGING_ENABLED=true`
- [ ] Set `terminationGracePeriodSeconds` of at least 50 on every messaging Deployment: the relay's
      shutdown phase needs it, and a process killed sooner leaves its last batch unsent.
- [ ] Check replication: `kafka-topics.sh --describe` shows `ReplicationFactor: 3` and
      `min.insync.replicas=2` for each topic (1 and 1 on one node).
- [ ] Check the UI (`kubectl port-forward svc/kafka-ui 8080`; read-only, never routed by the
      gateway) lists the topics and groups.
- [ ] Check the metrics: broker JMX metrics and Kafka Exporter's consumer lag are scraped; alert on
      lag, on `elioo.outbox.oldest.age` and on `elioo.messaging.dead.letters`.
- [ ] Run the smoke: change an entity at its owner, see the consumer's copy follow within seconds;
      send a malformed record and see it in the dead-letter topic while the partition moves on.
