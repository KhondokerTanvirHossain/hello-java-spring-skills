# The demo platform (servlet)

The appointment, reporting and analytics services of this demo with the whole platform around them, from one
`docker compose up`: the gateway in front (P49), Keycloak behind its auth host, Redis, Kafka with its topics and Kafka
Connect, the flags server (P47), the audit service and its console (P46) and the telemetry stack (P43). The services publish no port: every
call goes through the gateway, which checks the token on every request, and the service checks the role.
`demo/` is the same platform around the reactive stack's services.

Local only: every password below is a throwaway, and every port is published on 127.0.0.1.

## Start

You need Docker with Compose 2.24 or later and about 8 GB of memory for it, `curl`, `jq` and `python3` for the
terminal steps, and a browser that sends `*.localhost` to
this machine and treats it as a secure context (Chrome, Edge or Firefox; Keycloak marks its cookies `Secure` there).

```sh
bash scripts/build-demo-images.sh demo-servlet    # once, from the repository root: the images compose cannot build
cd demo-servlet
docker compose up -d                      # everything; no profiles
docker compose ps -a                      # the one-shots "Exited (0)": overlay, seed, kafka-topics-render, kafka-topics,
                                          # connect-register and the three *-migrate; the rest running
```

The images: the gateway, the flags server, the audit service and Kafka Connect build from a copy with the Gradle wrapper,
so the script builds them (`build-gateway.sh --image`, `build-flags-server.sh --image`, `build-audit.sh --image`,
`build-connect-image.sh --image`), and the three services' images (appointment, reporting, analytics) and the Keycloak
one-shots' image through compose. Run it again after a change to any of them.

Two one-shots get Keycloak ready before the gateway and the audit service start: `overlay` runs
`platform/keycloak/apply-overlay.sh` with `platform/keycloak/demo.env` (the audience, the roles, the gateway, mobile, audit
console and conformance clients), and `seed` (`keycloak/seed.sh`) adds the users and hands the gateway and the audit
console their client secrets through the volume `demo-secrets`, never through compose or the environment.

| Who | User | Password |
|---|---|---|
| a patient | `patient1` | `Demo-Local-Pass-1` |
| a doctor | `doctor1` | `Demo-Local-Pass-1` |
| reporting's admin | `admin1` | `Demo-Local-Pass-1` |
| an auditor (audit console only) | `auditor1` | `Demo-Local-Pass-1` |
| an analytics viewer | `viewer1` | `Demo-Local-Pass-1` |
| an analytics admin | `analyst1` | `Demo-Local-Pass-1` |
| the flags console | `admin` | `Temporary-Pass-1`, changed at the first sign-in |
| Keycloak's master admin (`kcadm.sh` only) | `admin` | `admin` |

`DEMO_USER_PASSWORD` sets another password for the six demo users before the first `up` (12 characters or more, not the
user name: the realm's password policy).

| Address | What |
|---|---|
| `http://app.localhost:8080` | the gateway: `/api/...`, the web sign-in, `POST /logout` |
| `http://auth.localhost:8080` | the gateway's auth host: Keycloak's sign-in pages and token endpoint, nothing else |
| `localhost:8081` | the gateway's management port (`/actuator/health/readiness`), never routed |
| `localhost:8091/ff4j-console` | the flags console |
| `localhost:18090` | the audit console |
| `localhost:3000` | Grafana (traces in Tempo, metrics in Prometheus) |
| `localhost:8085` | Kafka's read-only UI |
| `localhost:8083` | Kafka Connect's REST API (the analytics pipeline's connectors) |
| `localhost:18080` | Keycloak itself, for `kcadm.sh`; its admin console is not routed (the browser address is the auth host) |

Databases: appointment 5433, reporting 5434, flags 5435, audit 5436, analytics 5438 (user and password in `docker-compose.yml`). Each port
moves with its variable (`GATEWAY_PORT`, `KEYCLOAK_PORT`, `AUDIT_PORT`, ...); `GATEWAY_PORT` and `AUDIT_PORT` also move
Keycloak's public address and the redirect URIs, so set them before the first `up`.

## The full cycle

### 1. Sign in through the gateway

Open `http://app.localhost:8080/oauth2/authorization/keycloak` and sign in as `patient1`. The gateway runs the sign-in
with Keycloak (PKCE), keeps the tokens in its Redis session and gives the browser two cookies: `SESSION` (HttpOnly) and
`XSRF-TOKEN`. It then sends you to `/`, which this demo has no web app for (404). Now
`http://app.localhost:8080/api/v1/appointment/patient/me` answers in the browser with the session: 404 until the patient
registers (below), 200 after. A web app echoes the `XSRF-TOKEN` cookie in `X-XSRF-TOKEN` on every POST, PUT and DELETE;
without it the gateway answers 403.

### 2. The mobile path, and a booking with an Idempotency-Key

A mobile app signs in with the mobile client (PKCE, in the system browser). From a terminal the demo uses the conformance
test client's direct grant instead, through the same auth host. Its secret is Keycloak's own; read it with `kcadm.sh`:

```sh
SECRET=$(docker compose exec -T keycloak sh -c '
  /opt/keycloak/bin/kcadm.sh config credentials --server http://localhost:8080 --realm master \
    --user admin --password admin --config /tmp/kcadm.config >/dev/null &&
  /opt/keycloak/bin/kcadm.sh get clients -r demo -q clientId=demo-api-conformance --fields secret \
    --format csv --noquotes --config /tmp/kcadm.config')
token() {
  curl -s http://auth.localhost:8080/realms/demo/protocol/openid-connect/token \
    -d grant_type=password -d scope=openid -d client_id=demo-api-conformance --data-urlencode "client_secret=$SECRET" \
    -d "username=$1" -d password=Demo-Local-Pass-1 | jq -r .access_token
}
API=http://app.localhost:8080/api/v1/appointment
DAY=$(python3 -c 'import datetime; print(datetime.date.today() + datetime.timedelta(days=1))')

DOCTOR=$(curl -s -X POST "$API/doctor/me" -H "Authorization: Bearer $(token doctor1)" \
  -H 'Content-Type: application/json' -d '{"fullName":"Dr. Demo","specialty":"Cardiology"}' | jq -r .data.id)
PATIENT=$(curl -s -X POST "$API/patient/me" -H "Authorization: Bearer $(token patient1)" \
  -H 'Content-Type: application/json' -d '{"fullName":"Demo Patient","dateOfBirth":"1990-04-12"}' | jq -r .data.id)
KEY=$(uuidgen)
curl -s -X POST "$API/patient/appointments" -H "Authorization: Bearer $(token patient1)" \
  -H 'Content-Type: application/json' -H "Idempotency-Key: $KEY" \
  -d "{\"doctorId\":\"$DOCTOR\",\"startsAt\":\"${DAY}T10:00:00Z\",\"reason\":\"Check-up\"}" -D -
```

The answer is 201 with the appointment and a `Trace-Id` header; send the same request again with the same key and the
service replays the first answer instead of booking twice. The token's `aud` holds `demo-api` (the system) and
`demo-gateway` (the gateway, which introspects it); `GATEWAY_CLIENT_ID` in `docker-compose.yml` must equal the overlay's
gateway client, or introspection refuses the gateway and every user gets 401. `rest.http` in appointment and reporting holds the
same requests for an IDE.

### 3. The event in reporting

The booking leaves appointment through its outbox on `appointment.appointment.v1` (Kafka UI: `localhost:8085`), and
reporting keeps a copy:

```sh
curl -s "http://app.localhost:8080/api/v1/reporting/admin/appointments/daily-counts?from=$DAY&to=$DAY" \
  -H "Authorization: Bearer $(token admin1)"
```

### 4. A flag off and on

Open `http://localhost:8091/ff4j-console`, sign in as `admin` with `Temporary-Pass-1` and choose a new password. The
service registered one flag per route; switch `route.GET./api/v1/appointment/patient/me` off, and within seconds the route
answers 503 `FEATURE_DISABLED` through the gateway; switch it on and it answers 200 again. Every change shows on the flags
console's own audit page, `http://localhost:8091/audit` (the flags server keeps its own trail; it does not write to the
audit service).

### 5. The audit record

Open `http://localhost:18090` and sign in as `auditor1` (Keycloak's form, on the gateway's auth host; only the role
`auditor` lets a user in). The audit tab, searched by the patient's id (`$PATIENT`), shows the booking's `CREATED` row with
its fields; the activity tab, searched by `patient1`'s user id (the token's `sub`), shows the gateway's activity rows: one
per request, its path masked (`/api/v1/appointment/patient/appointments/{id}`), with its status and trace id.

### 6. The trace

Every response carries `Trace-Id`. In Grafana (`http://localhost:3000`), Explore, Tempo, search that id: the gateway's
span, the call to appointment and the service's own spans. The service's log lines carry the same `traceId` and the
user as `userId` (`docker compose logs appointment`).

### 7. The analytics pipeline

Appointment's `appointment-migrate` keeps its analytics publication (GUIDE §19, P52); Kafka Connect, registered by
`connect-register` from `analytics/connectors/`, streams the columns `appointment`'s `allowlist.yaml` lists (the patient's id
hashed) into the analytics database; the `analytics` service refreshes a report from them every minute. Book an appointment
(step 2), wait up to two and a half minutes, then read the day step 2 booked (`$DAY`; a range spans at most 366 days) as
`viewer1` (a token as in step 2, or the gateway's session):

```sh
curl -s "http://app.localhost:8080/api/v1/analytics/analytics-viewer/appointments-per-doctor-day?from=$DAY&to=$DAY" \
  -H "Authorization: Bearer $(token viewer1)"
```

`analyst1` (role `analytics-admin`) reads the same report under `/api/v1/analytics/analytics-admin/...`. The connectors are
rendered files (`platform/analytics/render-connector.sh`, checked by `scripts/check-skill.sh`); with tenants,
the tenancy overlay `docker-compose.tenancy.yml` carries the analytics pieces too (its header says how).

## Stop

```sh
docker compose down -v    # every container and volume: Keycloak's realm, the databases, the topics
```

`docker compose down` without `-v` keeps the volumes, and the next `up` starts where this one stopped (the one-shots run
again and change nothing).

## Proof

From the repository root, `bash scripts/build-gateway.sh --up --demo servlet` runs this cycle end to end in a compose
project of its own (`tests/gateway/up.sh`), on other ports, and removes it afterwards.

## IDE runs

`application-local.properties` points a service at this Keycloak (the issuer `http://auth.localhost:8080/realms/demo`,
the keys on `localhost:18080`). Stop the container first (`docker compose stop appointment`) and run it with
`SPRING_PROFILES_ACTIVE=local` and `DB_JDBC_URL`, `DB_USERNAME`, `DB_PASSWORD` for its database; it listens on 8082
(reporting 8084, analytics 8087: Kafka Connect holds 8083), beside the gateway, which then cannot reach it.
