# Idempotency-Key (P44) — design

Status: approved by Tanvir, 2026-12-04 (built with the platform build)
Part of: the platform build (with the flags server, auth, gateway, messaging, P46).
Depends on: guide §6 (`Caller`, routes), §8 (envelope, codes), §9 (transactions); the gateway
design (passes `Idempotency-Key`, checks its form, never retries a non-idempotent method); the
messaging and audit designs (outbox writes in the same transaction).

## 1. Intent

A phone books an appointment, the server commits it, the network drops before the reply; the app
retries and the patient has two bookings. Only the service knows whether the first write
committed, so the protection lives in the service, in the same transaction as the write.

What success looks like: the app sends `Idempotency-Key: <uuid>` with the booking and resends the
same key on retry; the retry gets the same `201` and the same booking id, and the database has one
booking, one outbox event and one audit record.

## 2. Goals, non-goals, anti-goals

Goals
- **Opt-in per endpoint, required when marked** (Tanvir, 2026-12-04): an endpoint marked
  idempotent refuses a request without the key; the templates mark every create (`POST`) endpoint
  by default; a slice may unmark one with a stated reason.
- A retry with the same key and body returns the original result without a second write.
- The key is claimed in the same transaction as the business write, so a rollback frees it.
- Both stacks.

Non-goals
- Idempotency for `PUT` and `DELETE` (naturally idempotent) or for reads.
- Byte-identical replays (the replay is rebuilt from the stored result, §5.3).
- Keys shared across users, or kept longer than 24 hours.
- Gateway-side storage (the gateway only passes and checks the header).

Anti-goals
- A retry that creates a second record, a second outbox event or a second audit record.
- A key remembered for a write that rolled back or failed with a 5xx (the retry must really retry).
- One user's key replaying another user's result.

## 3. Decided with Tanvir (2026-12-04)

| Question | Decision |
|---|---|
| Which endpoints, required or optional | (a) opt-in per endpoint, required when marked; templates mark creates |
| Proposals heard, not contested | client sends a UUID per action; claimed in the business transaction; same key + body → original result; same key + other body → 422; scoped per user; 24 hours; only committed results remembered |

## 4. Approaches considered

- **Claim inside the use case's transaction — chosen.** Exactly one of "the write and the claim
  both committed" or "neither did".
- A web filter that stores the response after the handler. Simpler to apply, but the response is
  stored in a second transaction: a crash between the commit and that store leaves a committed
  write with no remembered result, and the retry writes again.
- The gateway. It cannot know whether the service committed.

## 5. The design

### 5.1 The endpoint and the key

- A controller method of a marked endpoint takes a parameter `IdempotencyKey key`, resolved by
  **the kit's own argument resolver** (not `@RequestHeader`, whose missing-header refusal is
  `HTTP_400`, §8) from the `Idempotency-Key` header: missing → 400 `FIELD_REQUIRED` naming
  `Idempotency-Key`; not 1–255 characters of `[A-Za-z0-9_-]` → 400 `FIELD_INVALID` (the gateway
  checks the same form). Taking the parameter is what marks the endpoint; the template's create
  endpoint has it.
- `IdempotencyKey` is a value type in the kit's `core/idempotency/` (like `Caller`, which the
  application layer already takes): it holds the key, the scope and the **request fingerprint**.
  The controller completes it with the bound command (`key.withCommand(command)`); the kit
  computes the fingerprint as SHA-256 of the method, the route pattern, **the resolved path
  variables** and the command's canonical JSON (sorted keys, the kit's JSON mapper). So the same
  key and body sent to a different `{doctorId}` is a different request (422), and formatting
  differences in the body do not matter. The use case receives the finished `IdempotencyKey`; no
  web type reaches the application layer.
- **Scope**: the caller's subject. **Public routes cannot be marked**: a `public` route whose
  method takes `IdempotencyKey` refuses the service's start, naming it (a check like
  `RouteRoleCheck`), because without a caller a key would be shared by everyone and a replay
  would read a resource with no owner.
- **Which endpoints may be marked**: those whose result is one resource identified by an id (a
  create, or an action that returns the resource it changed). An endpoint that returns a list, a
  batch or no body is unmarked with a stated reason.

### 5.2 Claiming, in the use case's transaction

Table `idempotency_key` in the service's schema (kit Liquibase changeset, included when
`elioo.idempotency.enabled=true`): `scope text`, `idem_key text`, `fingerprint text`,
`result_type text`, `result_id uuid`, `status_code int`, `created_at timestamptz default now()`;
primary key `(scope, idem_key)`; an index on `created_at`. It is a stated exception to the table
rules (no UUIDv7 id, no audit columns, no `deleted_at`), listed in `RULES.md` and ArchitectureTest
next to `outbox_event`.

The use case, inside its `@Transactional` method and before any write, calls the kit's
`IdempotencyPort.claim(key)`. The kit runs, in the use case's transaction (which runs at
Postgres's default `READ COMMITTED`, the kit's isolation level; the claim depends on it):

1. `set local lock_timeout = '5s'`, then
   `insert into idempotency_key (…) values (…) on conflict (scope, idem_key) do nothing returning scope`,
   then `set local lock_timeout to default`, so later locks in the transaction (audit's locking
   read, for one) keep their normal timeout.
   - `ON CONFLICT DO NOTHING` never raises a unique violation, so the transaction stays usable
     and the §9 constraint-violation mapping (to 409 `CONFLICT`) never sees the claim.
   - If another transaction holding the same key is still running, the insert waits for it.
     If it **commits**, the insert does nothing; if it **rolls back**, the insert succeeds and
     this transaction owns the claim.
   - If the wait passes 5 s, Postgres raises `lock_not_available` (`55P03`), which aborts the
     transaction; the claim adapter maps exactly that to 409 `IDEMPOTENCY_IN_PROGRESS` (never
     `DATABASE_ERROR`), and the transaction rolls back. The wait holds one pooled connection
     for at most 5 s; the pool rule (P36) sizes pools for it.
2. **A row was inserted** → `Claimed`: the use case does its work, then calls
   `complete(key, resultType, resultId, statusCode)`; both commit with the write and with the
   outbox and audit rows.
3. **Nothing was inserted** → `select` the committed row (visible to this new statement under
   `READ COMMITTED`) → `Replay`:
   - same fingerprint → the use case returns the stored result (§5.3) without writing;
   - different fingerprint → 422 `IDEMPOTENCY_KEY_REUSED`.
4. **Claim and complete are one unit.** The kit registers a before-commit check (a transaction
   synchronization, on both stacks): a transaction that claimed a key and did not complete it
   fails with an `IllegalStateException` (a bug: 500 `INTERNAL_ERROR`) and rolls back. A marked
   use case either completes or throws; a business refusal is an `AppException` (§8), which rolls
   back, so a refused request is never remembered and its retry runs again. `result_id` is
   therefore `not null` once committed.
5. Any rollback (an exception, a 4xx `AppException`, a 5xx, a reactive client that disconnects
   mid-chain and cancels it) removes the claim with everything else; a retry runs normally.

### 5.3 Replaying

- An idempotent endpoint returns a resource identified by an id (the created booking, or the
  resource an action changed). `complete` stores that id, its type and the status code.
- On `Replay`, the use case reads the resource by id **as it is now**, through the same
  owner-scoped read the slice uses everywhere (`findLiveByIdAndOwner`, §9), and returns it with
  the stored status code (`201` and the same `Location` for a create). The body may differ from
  the first response if the resource changed since; the id and the status are the same. If the
  resource has since been deleted, the replay answers 404 like any read of it. The template shows
  this; a test pins it.
- A replay writes nothing: no outbox event, no audit record, no `updated_at`.

### 5.4 Expiry

`created_at` defaults to the database's `now()`, and is indexed. A scheduled kit job deletes keys
older than 24 hours (`elioo.idempotency.ttl`) in batches of 1 000 chosen with
`for update skip locked`, so replicas running it at once never wait on each other.

### 5.5 Both stacks

- **Servlet**: JDBC; the claim's `lock_timeout` is set with `set local lock_timeout = '5s'` in the
  same transaction before the insert.
- **Reactive**: R2DBC, the same statements; the claim is part of the use case's reactive chain in
  its transaction; no blocking.
- New codes: `IDEMPOTENCY_IN_PROGRESS` (409), `IDEMPOTENCY_KEY_REUSED` (422).

### 5.6 Skill changes

- Kit `core/idempotency/` on both stacks: the argument resolver, `IdempotencyKey`, the
  fingerprint, `IdempotencyPort` and its persistence adapter, the expiry job, the changeset,
  properties.
- Templates: the create endpoint takes `IdempotencyKey`; the use case claims first and completes
  last; tests `missingKeyIs400`, `retryReplaysSameIdAndStatus`, `retryWritesNothing`,
  `differentBodyIs422`, `sameBodyOtherPathVariableIs422`, `concurrentRetryWaitsThenReplays`,
  `retryAfterFirstRollsBackRunsAgain`, `waitOver5sIs409InProgress`, `rollbackFreesTheKey`,
  `claimWithoutCompleteFailsTheTransaction`, `keysAreScopedPerUser`,
  `replayOfDeletedResourceIs404`, and a start-up test that a public route taking
  `IdempotencyKey` refuses to start. Concurrency tests account for reactive cancellation (a
  cancelled first request releases the key).
- Guide §6 (marking an endpoint, the header contract for clients), §8 (the codes), §9 (the claim
  inside the transaction); `RULES.md`: a create endpoint takes `IdempotencyKey` unless its slice
  states why not; the claim is the first call inside the transaction.
- `decisions.md`: P44 accepted with this spec.
- The demos: booking an appointment is idempotent; the smoke sends the same booking twice with one
  key and checks one row.

## 6. Failure modes

| Failure | What happens |
|---|---|
| The reply is lost after commit | the retry replays: same id, same status, no second write |
| The client retries while the first is still running | the retry waits up to 5 s; it replays if the first commits, runs itself if the first rolls back, or gets 409 and retries later |
| A resource deleted after its create | a replay answers 404, like any read |
| The first attempt failed (rolled back) | the key was never kept; the retry runs normally |
| The client reuses a key for another booking | 422 `IDEMPOTENCY_KEY_REUSED` |
| A retry after 24 hours | treated as new; clients retry within minutes, the README says so |

## 7. Left to the builder

- The exact canonical JSON settings for the fingerprint (a test vector fixes them).
- The expiry job's batch size and schedule.

## 8. My calls (for Tanvir to check)

1. **The claim is an explicit call in the use case**, not a filter, so it shares the transaction.
2. **The fingerprint hashes the bound command, not the raw body**, so formatting does not matter.
3. **A concurrent retry waits on the key's row lock up to 5 s**, then 409.
4. **Replays re-read the resource as it is now**, same id and status; the body may have changed.
5. **Only completed, committed claims are remembered**; rollbacks and failures are not.
6. **Public routes cannot be marked** (start-up refusal): without a caller a key would be shared
   and the replay unowned.
7. **24-hour expiry**, cleaned with `skip locked` batches on every replica.
8. **`INSERT … ON CONFLICT DO NOTHING`, then a `select`**: a plain insert's unique violation would
   abort the Postgres transaction; `lock_timeout` is reset right after the claim.
9. **Claim and complete are enforced as one unit** by a before-commit check; a marked use case
   completes or throws.
10. **The fingerprint includes resolved path variables**, and only endpoints returning one
    resource by id may be marked.
11. **A replay of a deleted resource answers 404**, through the slice's owner-scoped read.
