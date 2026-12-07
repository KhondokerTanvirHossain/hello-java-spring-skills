# Cached client (P45, the cache half) — design

Status: approved by Tanvir, 2026-12-04 (short design, approved in conversation; built with the platform build)
Part of: the platform build. The other half of P45, read models fed by events, is delivered by the
messaging design (`2026-12-04-messaging-design.md`).

## Intent

A service reads another service's data over HTTP on most requests, and that data changes rarely
and is not published as events (so no read model can be kept). Calling every time ties this
service's latency and uptime to the other. A small in-memory cache in front of the call removes
most calls and lets a short outage of the other service pass as slightly old data.

Rule (guide §9): the service consumes events for that data → keep a read model (messaging); it
does not → a cached client; it must never be stale → neither, call every time.

## Approaches

- **An explicit Caffeine cache inside the outbound adapter — chosen.** Visible where the call is
  made; works the same on both stacks (Caffeine's `AsyncCache` on reactive, `Cache` on servlet).
- Spring's `@Cacheable`. Hides the cache behind an annotation, and its reactive support and
  stale-on-error behaviour are harder to see and to test.
- A shared Redis. A shared store between services is a shared database (P45 forbids reading
  another service's Redis); a private Redis cache adds a component for a gain in-memory gives.

## Design

- Kit `core/cache/`: `CachedClient` helpers (`CachedLookup<K, V>` on servlet,
  `ReactiveCachedLookup<K, V>` on reactive) built from `elioo.cache.<name>.*` properties:
  `max-size`, `expire-after-write` (default 5 minutes), `serve-stale-for` (default 1 hour).
- **Every cache declares its size and expiry**; a cache bean without `max-size` and
  `expire-after-write` set for its name refuses the service's start, naming it. A comment at the
  cache says what it caches and why it may be stale for that long.
- Used **inside `adapter/out/api/<Remote>ClientAdapter`**, in front of the HTTP call; the port and
  the application layer do not know a cache exists.
- **Stale on error**: when the call fails with a transient error (connection refused, timeout,
  5xx, an open breaker) and an expired value is younger than `serve-stale-for`, that value is
  returned and `cache.stale.served` counts it; otherwise the usual 503 `DOWNSTREAM_UNAVAILABLE`.
- **Never cached**: errors, `404`/not-found, empty results.
- Personal data may be cached in memory with a short expiry; never written to a shared store.
- Metrics per cache (Micrometer's Caffeine binder plus stale serves): hits, misses, evictions,
  size, stale serves.
- Both stacks; no blocking on reactive (the async cache returns futures adapted to `Mono`).

## Skill changes

- Kit helpers and the start-up check, both stacks; a template example in the outbound adapter of
  the `{{Feature}}` slice (commented as the way to add a cache, off by default); guide §9 "Caching
  and read models" (the rule above, the cached client, pointer to messaging §16 for read models);
  `RULES.md`: a cache declares size and expiry; errors and not-found are never cached; no service
  reads another service's Redis or database; `decisions.md` P45 accepted with both specs.
- Tests: hit and miss; expiry; stale served within `serve-stale-for` when the remote fails, 503
  after; 404 and errors not cached; start-up refusal without size or expiry; metrics present.
- No demo: the demos have no outbound HTTP call to another service.

## My calls

1. Caffeine inside the adapter, not `@Cacheable`, not Redis.
2. Default expiry 5 minutes, stale-on-error up to 1 hour, both settable per cache.
3. Start-up refusal for a cache without size or expiry.
4. No demo.
