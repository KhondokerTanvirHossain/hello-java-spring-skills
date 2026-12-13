## 15. Feature flags

A flag changes what a deployed service does without a deploy: it hides an unfinished API,
switches off a misbehaving one, or picks between two implementations of one port. Flags live in
a central ff4j server; every service reads them through the kit's `core/flags`, and slice code
never sees a flag type. (accepted: P41)

### Three uses, and no others

| Use | What you write | What answers |
|---|---|---|
| 1. Hide an unfinished API in production: deployed, not callable until switched on | `@Unreleased` on the controller method | 404 `HTTP_404`, exactly like a route that does not exist, until the route's flag exists and is on |
| 2. Switch off a misbehaving API during an incident | nothing: every route has a flag name already | 503 `FEATURE_DISABLED` while its flag is off |
| 3. Switch one port between two implementations at runtime, for every caller | one `@Bean` calling `FeatureSwitches.choose(…)` in the slice's `config/` | the variant the flag names, from the next call on |

**When not to use a flag.** A flag is for a release or an operational decision. A switch goes
away once that decision is made; a route flag lives as long as its route, as its incident switch
(Removing a flag, below). So a flag is:
- **never authorization.** The security chain (deny by default, the route's role, §6) is the only
  thing that decides who may call what. A flag can only narrow what the chain already allows; a
  role without access to an API never gains it through a flag.
- **never a contract change.** A new request or response shape is a new version in the path
  (`/api/v2/…`, §6), never one path answering two shapes by flag.
- **never a permanent business rule.** "Premium doctors get the refund" is a rule of the domain,
  with its data in the service's tables; a rule that lives only in the flag server escapes the
  tests, the reviews and the database.
- **never read in `domain` or `application`.** `ArchitectureTest.domain_and_application_are_free_of_flags`
  refuses `dev.openfeature`, `org.ff4j` and `core.flags` there. The service injects a port and
  never knows a flag exists.

### Names and defaults

| Flag | Name | In ff4j |
|---|---|---|
| A route | `route.<METHOD>.<pattern>`, e.g. `route.POST./api/v1/meds/patient/appointments` | a feature (on or off) |
| A switch | `<spring.application.name>.<name>`, e.g. `meds.appointment.cancellation`; the slice writes only `appointment.cancellation` and the service prefix is added for it | a property: a string naming the variant |

- **Every flag of a service is in the ff4j group named after `spring.application.name`**, and the
  service fetches only that group. Route flags are unique across services because their pattern
  holds the service segment; switches because of the prefix.
- **The pattern is the matched mapping's, as written** (`/api/v1/meds/patient/readings/{id}`),
  never the request's path. So is the method: a `HEAD` uses the `GET` route's flag unless a
  `HEAD` mapping of its own exists.
- **Default on.** A route with no flag answers normally, so an empty or unreachable ff4j server
  never takes an API down. Only an existing flag can switch a released route off. A switch with
  no flag uses its default variant.
- **Actuator is never gated**, nor are static resources: the gate decides controller methods
  (libraries' included, which answer normally while no flag names them) and functional routes.

Configuration, in the kit's `application.properties`, each from an environment variable:

| Property | Variable, default | Means |
|---|---|---|
| `elioo.flags.enabled` | `FLAGS_ENABLED`, `false` | `false`: no server is called and only `elioo.flags.local.*` apply, so a service runs safely without ff4j. The `local` profile sets it `false` explicitly |
| `elioo.flags.server.base-url` | `FLAGS_SERVER_BASE_URL`, none | the flags server (below), the part before `/ff4j/…`; required when enabled, or the service refuses to start |
| `elioo.flags.server.token` | `FLAGS_SERVER_TOKEN`, none | sent as `Authorization: Bearer <token>` when set |
| `elioo.flags.server.register-token` | `FLAGS_SERVER_REGISTER_TOKEN`, none | sent as `Authorization: Bearer <token>` with the registration (below); absent: nothing is registered, and one INFO line says so |
| `elioo.flags.refresh-interval` | `FLAGS_REFRESH_INTERVAL`, `10s` | how often the flags are fetched |
| `elioo.flags.registration-interval` | `FLAGS_REGISTRATION_INTERVAL`, `24h` | how often the registration is sent again while the service runs |
| `elioo.flags.server.connect-timeout`, `…response-timeout` | `FLAGS_SERVER_CONNECT_TIMEOUT` `1s`, `FLAGS_SERVER_RESPONSE_TIMEOUT` `3s` | the fetch's limits |
| `elioo.flags.local.<name>` | none | flags for a local run, loaded once when not enabled: `true`/`false` is a feature, any other value a switch; a `tenant.<slug>.<feature>` key is that tenant's override (§18) |

A route flag's name holds `/`, so its local key needs Spring's bracket form:

```properties
elioo.flags.local.[route.GET./api/v1/meds/patient/readings]=false
elioo.flags.local.meds.reading.rounding=floor
```

### The two refusals

| | Unreleased | Switched off |
|---|---|---|
| When | `@Unreleased`, and its flag is missing or not on for this caller | released (no `@Unreleased`), and its flag is off for this caller |
| Status, code | 404 `HTTP_404`, the no-route row of §8 | 503 `FEATURE_DISABLED` |
| Body | the no-route envelope: the same body and headers as a path that does not exist, apart from the path and the trace id | the envelope, title "Service Unavailable", detail "Temporarily unavailable"; neither the flag nor the route is named |
| Other methods | the route takes part in no match: `OPTIONS`, a CORS preflight, a wrong-method 405 and its `Allow` header answer as if it did not exist | answered as usual |
| Logs | only the stock no-route WARN a missing route logs; the flag name at DEBUG | one WARN, `Route refused: decision=DISABLED, flag=…, pattern=…, traceId=…`; never a request value |
| API docs | never in `/v3/api-docs` (nor the tags and schemas only it uses), even with its flag on; it appears once the annotation is removed at release | listed as usual |

Unreleased reads as "not there"; switched off reads as "try later", for clients and gateways.

**The gate runs after the security chain and after handler mapping.** A request without a token
is 401 on an unreleased route exactly as on a missing one, and a caller the route's role refuses
is refused before any flag is read (§6). Only then does the gate read `route.<METHOD>.<pattern>`,
with the caller's id and roles in the evaluation context.

**Startup refuses what would let a route skip the gate** (fail closed):
- a `RequestMappingHandlerMapping` that is not the kit's `FeatureGateMapping`: `@EnableWebMvc`,
  `@EnableWebFlux` or an extra mapping bean. Remove it; Boot's registration installs the kit's.
- an `@Unreleased` mapping identical to a released one (same method and pattern, path-variable
  names aside: `/x/{id}` and `/x/{key}` are one route): with its flag on it would answer in the
  released one's place. Give them different mappings.
- an `@Unreleased` mapping whose route flag a released mapping names too (same method and
  pattern, whatever their params, headers or media types; a mapping that declares no method
  names every method's flag): the released route turns the one flag on, and the unreleased route
  answers. Give the unreleased route its own path or method.

```java
public record RoundReadingRequestDto(
        @Schema(description = "The reading to round.", example = "72.45")
        @NotNull(message = "Value is required")
        BigDecimal value
) {
}

@Unreleased
@PostMapping("/api/v1/meds/patient/rounded-readings")
public ResponseEntity<ApiResponse<RoundedReadingResponseDto>> round(
        @Valid @RequestBody RoundReadingRequestDto request) { … }
```

The reading travels in the body, `{ "value": 72.45 }`, never in the URL (§6, P33).
To release it: switch `route.POST./api/v1/meds/patient/rounded-readings` on in the console
(registration has created it, off), or narrow it with a rule below first; then remove
`@Unreleased` in the next release. The flag stays: it is now the route's incident switch.

### ff4j's rules, evaluated in the service

The refresher copies the service's group (features with their strategies and permissions, and
properties) into an **in-memory ff4j instance inside the service**. Every check asks that local
instance, so a rule set in the ff4j console behaves as ff4j defines it, and no check does I/O.
The caller's id and roles go into ff4j's execution context.

- **Permissions narrow, never widen.** A feature's permissions are checked against the caller's
  roles; an anonymous caller has none, so a feature with permissions is off for it. The security
  chain has already decided who may call the route at all.
- **Whitelist and blacklist** match the caller's id. Use a whitelist to give some users a feature
  first.
- **Ponderation (percentage) is random per request**, ff4j's own semantics: the same user gets
  the feature on one call and not on the next. It is not a per-user rollout; target users with a
  whitelist.
- **Expressions** are evaluated over every feature in the service's group. A referenced feature
  is read without its permissions, which never widens that feature itself. A whitelist feature in
  an expression makes the expression off for an anonymous caller. ff4j 3.0.0's JDBC store splits
  a strategy's parameters on `&`, so an expression with `&` loses its tail on the server: write it
  with `|` and `!` (`!(!a|!b)` for `a&b`), or use one flag per condition.
- **Office hours** are judged by the service's `Clock` (§5), in its zone (UTC by default): the
  hours, the weekday and the holiday dates.
- **A custom strategy class the service does not have** cannot run: the feature answers its
  plain `enable` value, with one WARN naming the class. A strategy that cannot be configured
  makes its feature off, with one WARN (fail closed), and so does one that fails while
  evaluating: a whitelist or blacklist asked about an anonymous caller is off.
- **A strategy that fails to initialise turns its feature off.** This is the one exception to
  "a misconfigured flag never takes an API down": a strategy only narrows who gets a feature, so
  failing open would widen it. On a released route the feature is 503 until the strategy is
  fixed; the WARN names the feature.
- The kit runs thread-safe equivalents of ff4j's expression, server-filter and office-hour
  strategies. A subclass of one of those runs as ff4j's own code, which is not thread-safe: do
  not subclass them.

### Switching an implementation

One port, two or more implementations behind it, and one bean that picks between them on each
call. What the variants are decides where they live; there are two cases.

**A domain policy** (how a reading is rounded, what a cancellation refunds): a rule about the
data, so it lives in the domain (§5, decided: D6). The interface and every variant are plain Java
in the slice's `domain/`, named by what they do (no suffix, never `…V2`), each with its own unit
test. They are not beans: the slice's switch config builds them and declares the one bean of the
port's type, so the service's injection is unambiguous and the guide uses no `@Primary` here.

```java
@Configuration
public class AppointmentSwitchConfig {

    @Bean
    public CancellationPolicy cancellationPolicy(FeatureSwitches switches) {
        return switches.choose("appointment.cancellation", CancellationPolicy.class,
                               Map.of("refund", new RefundingCancellation(FULL_REFUND_NOTICE),
                                      "plain", PlainCancellation.create()), "refund");
    }
}
```

- A variant is built with `new` and the values it takes. One that takes nothing has a private
  constructor and a static `create()`: a public no-argument constructor in `domain` fails
  `domain_has_no_public_no_arg_constructor` (§5).
- A domain variant takes values, never a port: the domain depends on nothing outside it (§5). The
  policy decides (`refundFor(…)` answers the amount); the service then calls its payment port with
  that decision. A choice between two outside services is the second case.

**An outbound choice** (two providers of one thing: two SMS gateways, two payment processors):
a `*ClientPort` in `application/port/out/`, each variant a `*ClientAdapter` bean in
`adapter/out/api/` (§9). The switch bean takes the adapters by their own class and is
`@Primary`, so the service gets the switch and not one adapter:

```java
@Bean
@Primary
public SmsClientPort smsClientPort(FeatureSwitches switches,
                                   AlphaSmsClientAdapter alpha, BetaSmsClientAdapter beta) {
    return switches.choose("sms.gateway", SmsClientPort.class, Map.of("alpha", alpha, "beta", beta), "alpha");
}
```

For both:
- **The switch bean** lives in the slice's `config/` package (`<slice>/config/*SwitchConfig`),
  the one slice class that uses `FeatureSwitches`. Apart from it, a slice imports from
  `core.flags` only the `@Unreleased` marker, on a controller or router. The service injects the
  port and never knows a flag exists.
- **One switch per port type.** Two switch beans of one port would be two `@Primary` beans (startup
  fails) or two beans the service cannot choose between; a second choice is a second port.
- The flag read is `meds.appointment.cancellation` (`FeatureSwitches` adds the service prefix),
  an in-memory lookup on every call of a port method, so a change takes effect on the next call.
- No flag: the default variant, silently. A value that names no variant: the default, with one
  WARN per distinct value. A default that is not one of the variants, or a variant that does not
  implement the port, refuses startup.
- **Switches are global**: the value does not depend on the caller (ff4j's rules apply to
  features, not properties). Behaviour per caller is not a switch, and a permanent one is a
  business rule (above).

### Refresh and failure

- The refresher fetches the service's group every `elioo.flags.refresh-interval` (10 s), never on
  a request thread. Startup does not wait for it; until the first fetch arrives the code defaults
  apply (every released route on, every switch on its default, every `@Unreleased` route 404).
- A successful fetch replaces the whole snapshot, even with an empty one, so deleting a flag
  takes effect. A group the server does not have reads as no features, with one INFO.
- A failed fetch (server down, slow, an error, a body over 1 MB) keeps the last good snapshot:
  one WARN when failures start, with the error code and never a URL; one INFO when it recovers;
  nothing per failed attempt.
- The properties are asked with `?service=<spring.application.name>`: the flags server answers
  only the service's switches and the tenant overrides of its group's features, so the answer
  grows with the service's own flags, not with every service and every tenant (unfiltered, it is
  every property in the store). The kit filters again, so a server without the filter never hands
  a service another's flags. (F96)
- A failed properties call never stops the group's: when the group answers, the features it
  switched off apply with the last good properties, so a kill switch still lands. Nothing is
  switched on, added or removed until the properties answer again: a feature switched on may come
  with a tenant override that keeps it off for a tenant, and that override is in the properties.
  It still counts as a failure, with the WARN. Before any properties have loaded, nothing loads; a
  group 404 after a failed properties call is a failure, not "no feature left" (a wrong base URL
  answers 404 to both); when the group fails too, the properties' failure is the one reported.
  (F96)
- Two meters, with `elioo.flags.enabled=true` and a `MeterRegistry`: `elioo.flags.refresh.failures`
  (Prometheus `elioo_flags_refresh_failures_total`), tagged `error` with the WARN's code (`TIMEOUT`
  for any timeout, `BODY_TOO_LARGE`, `HTTP_<status>`, else the failure's class), and
  `elioo.flags.refresh.age` (`elioo_flags_refresh_age_seconds`), the seconds since the last
  refresh that fetched both calls, counted from startup until the first. Alert on the age, not
  the WARN: `elioo_flags_refresh_age_seconds > 300` means a pod has run on old flags for over
  5 minutes (30 missed refreshes); `increase(elioo_flags_refresh_failures_total{error="BODY_TOO_LARGE"}[10m]) > 0`
  means the service's flags outgrew 1 MB. The kit ships no alert rules: put these in the
  platform's. (F96)
- A changed flag logs one INFO, `Flag changed: flag=…, old -> new`; a changed strategy or
  permission is logged as `params changed` or `permissions changed`, never with the values.

### Tests

- **Each variant** is a plain unit test of its own class: no flag, no Spring (a domain variant's
  test sits beside the domain's, §11).
- **The switch on its own**: the switch bean over OpenFeature's in-memory provider, one test per
  variant and one for the default:

```java
OpenFeatureAPI api = OpenFeatureAPI.createIsolated();
api.setProviderAndWait("meds", new InMemoryProvider(Map.of("meds.appointment.cancellation",
        Flag.<String>builder().variant("value", "plain").defaultVariant("value").build())));
CancellationPolicy policy = new AppointmentSwitchConfig()
        .cancellationPolicy(new FeatureSwitches(api.getClient("meds"), "meds"));
```

- **Integration tests** set flags in the running context through the kit's `FlagEngine`, and
  put an empty snapshot back after each test (the context is shared):

```java
@Autowired
private FlagEngine flagEngine;

@AfterEach
void noFlags() {
    flagEngine.replace(FlagDocument.empty());
}

private void flags(String routeFlag, String rounding) {
    flagEngine.replace(new FlagDocument(Map.of(routeFlag, new Feature(routeFlag, true)),
            Map.of("meds.reading.rounding", rounding)));
}
```

- An `@Unreleased` endpoint is tested off (404 `HTTP_404` with no flag) and on, with one test per
  variant it reaches. A test never needs an ff4j server.

### Removing a flag

A route flag lives as long as its route: registration creates one for every mapped route. A
switch is removed once its decision is permanent; one left behind is a second code path nobody
tests.
- **Released:** switch the flag on in the console, then remove `@Unreleased` in the next release.
  The flag stays as the route's incident switch.
- **An incident is over:** switch the flag on.
- **A variant has won:** declare the winner as the port's bean (or, for an outbound choice, drop
  the losing adapter), delete the losing variant, its tests and the switch bean; the property
  goes once it is on the stale list.
- **A route pattern changes:** the flag's name changes with it. Registration creates the new
  flag; the old one stops matching anything and is deleted from the stale list.

Delete a flag only from the stale list (below). A flag deleted while its route still exists comes
back at the service's next registration, on for a released route and off for an unreleased one;
that is the intended state, not a bug.

### The flags server

The ff4j server every service reads is the skill's own, `platform/flags-server/`: a servlet
service built from the kit, with ff4j's console behind local sign-in, an audit trail of every
change, and two endpoints of its own. To set up the flags server (or an ff4j console) for a
platform, copy `platform/flags-server/` whole; its
[README](../platform/flags-server/README.md) is the deploy reference: environment variables, the
two database users, the first sign-in, token rotation. (accepted: P47)

| Contract | Request | Answers |
|---|---|---|
| Read | `GET /ff4j/store/groups/{group}` and `GET /ff4j/propertyStore/properties?service={group}`, with the read token (`elioo.flags.server.token`) | what the refresher already reads: the group, and the service's switches and its features' tenant overrides (without `service`, every property); any other `/ff4j/**` path is 404, and nothing there writes |
| Registration | `POST /flags/registrations`, with the register token (`elioo.flags.server.register-token`); the service, every mapped route (its flag, and whether it is `@Unreleased`) and every switch (name, variants, default); at most 256 KB | 200 `{"created":n,"released":n,"unchanged":n}`, or 400 in the envelope with nothing written |

**Registration is create-only**, one transaction per request:
- A missing route flag is created in the service's group: on for a released route, off for an
  `@Unreleased` one. That is what the gate does without a flag, so registering changes nothing.
- A missing switch is created as a string property on its default, its variants as the choices.
- An existing flag or switch is never changed, with two exceptions: a switch gains the variants
  the service added, and **the release rule**: a route now registered released, whose flag
  registration created off and no person has changed since, is switched on. So removing
  `@Unreleased` before anyone switched the flag on never makes the release answer 503.
- 400 for a service that is not a valid group name, a flag not starting with `route.`, a switch
  not starting with `<service>.`, a flag or switch name over 100 characters, a flag, switch or
  variant with `<`, `>`, `"`, `'`, `\`, `&`, a backtick or a control character (ff4j's console
  writes them into its pages), a variant with a comma or a leading or trailing space, or variants
  over 1000 characters as stored (`a, b`).
- A released and an `@Unreleased` route never share a route flag: startup refuses it (above).
  Released mappings that differ only in params or headers share theirs, registered once.

**The kit registers**, only with `elioo.flags.enabled=true` and `FLAGS_SERVER_REGISTER_TOKEN`
set: after the context starts, then every `elioo.flags.registration-interval` (24 h), from the
refresher's own thread after that refresh's fetch. A failure (server down, non-2xx, timeout) logs
one WARN with the status only and is retried on every refresh until it succeeds; it never blocks
startup, a request or the fetch. `Flag registration failing ... error=HTTP_400` means the
service's own registration is invalid (a switch not starting with `<service>.`, say): fix the
code, as no retry will.

- **Internal network only, and never routed by the gateway.** Services reach it by name with
  their token; people reach the console through the internal network or a VPN.
- **The stale page**, `/flags/stale`, lists flags not registered for 30 days (`FLAGS_STALE_AFTER`:
  probably removed from the code), flags never registered (created by hand) and released routes
  switched off (usually an incident switch left off). The daily registration keeps a healthy
  service off it.
- **A group switch never releases an unfinished API.** Enabling a service's group in the console
  switches its flags on one by one and skips every route whose latest registration is
  `@Unreleased`; releasing one is always a single switch on its own flag. Disabling the group is
  the whole service's incident switch.

### Reactive

- **The gate** is two pieces. `FeatureGateMapping` (the controllers' mapping) keeps an unreleased
  controller route unmatched, as on the servlet stack. `FeatureGate`, a `HandlerMapping` placed
  first, asks the other mappings for the request's handler and then decides the rest: a
  switched-off route (controller or functional) is 503, an unreleased functional route is passed
  over as missing.
- **A functional route is unreleased** by the route attribute `Unreleased.class.getName()` set
  to `true` right after the route, or right after a `.path(…)` or `.nest(…)` group to mark every
  route in it:

```java
return route()
        .POST(RouteNames.ROUNDED_READING, handler::round)
        .withAttribute(Unreleased.class.getName(), true)
        .build();
```

  Functional routes are read once at startup, which refuses a marker it cannot place: one on an
  `.add()` of several routes at once, or one on a route without a path; and an unreleased route
  whose flag a released route names too, functional or controller, either way round (a route
  with a path and no method names every method's flag).
- A switched port's method returns its `Mono` or `Flux` from the chosen bean; the variant is
  chosen when the method is called, without blocking.
- The refresher has its own `WebClient` on a `ConnectionProvider` named `elioo-flags`: one
  connection and one pending slot, the timeouts above. The two calls of a refresh run back to
  back, and Reactor Netty hands the connection back just after a response completes, or closes it
  after a call cut off at its deadline, so the second call may wait that moment in the slot, for
  up to a call deadline (connect plus response timeout), so the group still lands after a slow
  properties answer; nothing else ever waits there.

### Servlet

- **The gate** is `FeatureGateMapping` (an unreleased route is never matched) and
  `FeatureGateInterceptor` (a switched-off route is 503). There are no functional routes on this
  stack (§6).
- Startup also refuses `spring.mvc.pathmatch.matching-strategy=ant-path-matcher`: a flag names a
  route by its path pattern, which only the default `path-pattern-parser` gives.
- The refresher calls through the kit's `RestClient.Builder`, on its sized pool and socket timeouts (§9),
  not a pool of its own: `elioo.flags.server.connect-timeout` plus `response-timeout` is each call's
  deadline, past which the call's thread is interrupted and the fetch fails `TIMEOUT`.

### Rules

- **Enforced** `domain` and `application` read no flag: no `dev.openfeature`, `org.ff4j` or `core.flags` type (`domain_and_application_are_free_of_flags`). (accepted: P41)
- **Convention** A flag is a release or operational decision only: never authorization (the security chain decides who may call), never a contract change (a new version path instead), never a permanent business rule such as a tier. (accepted: P41)
- **Convention** A route's flag is `route.<METHOD>.<pattern>` (the matched mapping's method and pattern; `HEAD` follows `GET`); a switch's is `<spring.application.name>.<name>`, an ff4j property; every flag sits in the ff4j group named after the service. (accepted: P41)
- **Enforced (kit)** Default on: a route with no flag answers normally; only an existing flag switches a released route off (`FeatureGateIntegrationTest`). (accepted: P41)
- **Enforced (kit)** An `@Unreleased` route whose flag is not on for the caller answers exactly as a missing route: 404 `HTTP_404`, the same `OPTIONS`, 405 and `Allow`, only the stock no-route log line; it is never in `/v3/api-docs` (`FeatureGateIntegrationTest`). (accepted: P41)
- **Enforced (kit)** A released route whose flag is off answers 503 `FEATURE_DISABLED`, "Temporarily unavailable", naming neither flag nor route, with one WARN line (flag, pattern, trace id) (`FeatureGateIntegrationTest`). (accepted: P41)
- **Enforced (kit)** The gate runs after the security chain and after mapping: a request without a token is 401 on an unreleased route as on a missing one (`FeatureGateIntegrationTest`); startup refuses a request mapping that is not the gate's (`@EnableWeb…` or an extra mapping bean), an `@Unreleased` mapping identical to a released one, path-variable names aside, and an `@Unreleased` mapping whose route flag a released one names, whatever its params or headers (`FeatureGateWiringTest`). (accepted: P41, P47)
- **Enforced (kit)** [servlet] Startup refuses `spring.mvc.pathmatch.matching-strategy=ant-path-matcher` (`FeatureGateWiringTest`). (accepted: P41)
- **Enforced (kit)** [reactive] A functional route is unreleased by the route attribute `Unreleased.class.getName()` = `true` right after it or on its `.path(…)`/`.nest(…)` group; a marker on an `.add()` of several routes, or an unreleased route whose flag a released one names, refuses startup (`FeatureGateTest`). (accepted: P41, P47)
- **Enforced (kit)** Every flag check is an in-memory lookup on a local ff4j; the refresher runs off the request path, asks for the service's own properties (`?service=`), replaces the snapshot on success and keeps the last good one on failure (a failed properties call still applies the switch-offs the group answers, never a switch-on), with one WARN when failing starts, one INFO on recovery, and the meters `elioo.flags.refresh.failures` and `elioo.flags.refresh.age` (the stack's `*FlagRefresherTest`, `FlagRefreshMetricsTest`). (accepted: P41, F96)
- **Enforced (kit)** ff4j rules run as ff4j defines them, with the caller's id and roles; a permission only narrows; a missing custom strategy class falls back to `enable` with one WARN; a strategy that cannot be configured is off (`FlagEngineTest`). (accepted: P41)
- **Convention** Users are targeted with a whitelist, never a percentage (ponderation is random per request); ff4j's expression, server-filter and office-hour strategies are never subclassed. (accepted: P41)
- **Convention** A switch is one port picked by `FeatureSwitches.choose(…)` in the slice's `config/*SwitchConfig`, one switch per port type: a domain policy's interface and variants are plain Java in `domain/`, built in the `*SwitchConfig` (no `@Primary`); an outbound choice is a `*ClientPort` with one `*ClientAdapter` per variant and a `@Primary` switch bean. Switches are global, never per caller. (accepted: P41)
- **Enforced (kit)** A switch with no flag uses its default; a value that names no variant uses the default, with one WARN per distinct value (`FeatureSwitchesTest`). (accepted: P41)
- **Convention** Tests set flags through OpenFeature's in-memory provider (a switch alone) or the context's `FlagEngine`, reset after each test, never an ff4j server; each variant has its own tests; an `@Unreleased` endpoint is tested off (404 `HTTP_404`) and on. (accepted: P41)
- **Convention** A route flag lives as long as its route: to release, switch the flag on in the console, then remove `@Unreleased` in the next release, and the flag stays as the route's incident switch; a flag is deleted only from the stale list (one deleted while its route exists comes back at the next registration); the losing variant and the switch bean go once one wins; a changed route pattern renames its flag. (accepted: P41, P47)
- **Enforced (kit)** With a register token, a service registers its route flags and switches after start and every `elioo.flags.registration-interval`; a failure logs one WARN with the status only and is retried on the next refresh, never blocking startup, a request or the fetch (the stack's `*FlagRegistrationTest`). (accepted: P47)
- **Convention** Registration is create-only: a missing route flag is created on when released and off when `@Unreleased`, a missing switch on its default; an existing one is never changed, except for new variants and the release rule (a released route whose flag registration created off, untouched by a person, is switched on) (`RegistrarTest` in `platform/flags-server`). (accepted: P47)
- **Convention** The flags server is internal-network only and never routed by the gateway: services reach it by name with their own tokens. (accepted: P47)
