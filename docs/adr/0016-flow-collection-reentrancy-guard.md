# ADR-0016: `CoroutineContext`-Scoped Flow Collection Re-entrancy Guard (H5)

- **Status:** Accepted
- **Date:** 2026-11-28

## Context

`Query.asFlow()` and `RawQuery.asFlow()` acquire a reader connection (or the single writer connection when `wal = false`) for the entire lifetime of `collect { ... }` to provide strict 1-1 backpressure without unbounded buffering (`DATABASE_DESIGN.md` Section 12).

Because the connection/lane permit remains held while the collector lambda runs:
1. When `wal = false` (`readers = 1` on the single writer connection), any re-entrant database operation inside `collect { ... }` (`db.query`, `db.execute`, `select`, `transaction`, `readTransaction`, `migrate`, `asFlow`) tries to lock the same `writerMutex` and deadlocks until `LockTimeoutException`.
2. When `wal = true` with `N` reader connections, `N` concurrent `asFlow().collect { ... }` coroutines exhaust all `N` reader permits; if each collector calls `db.query` (or `select`) inside `collect`, all `N` coroutines deadlock waiting on `readerSemaphore` until `LockTimeoutException`.

Both failure modes were reproduced deterministically in `FlowTest` (with `wal = false` and `wal = true, readers = 2`) before implementing the fix.

## Decision

Track active `asFlow()` collections per `Database` identity via the `CoroutineContext` `Job` hierarchy:

1. In `Database.streamRows`, `Flow.collect` enters a `coroutineScope { ... }` whose `ScopeCoroutine` `Job` (`coroutineContext[Job]`) is registered in `Database.activeFlowJobs` for the duration of collection and removed in `finally`.
2. Before entering any database operation (`runTracked`, `transaction`, `readTransaction`, `migrate`, and `streamRows`), `Database.ensureNotInFlowCollection` walks `currentCoroutineContext()[Job]` through `Job.parent`. If any ancestor `Job` is in `this.activeFlowJobs`, it fails immediately with `InvalidQueryException` explaining that re-entrant operations on the same `Database` inside `asFlow().collect` would deadlock.

### Why `ScopeCoroutine` `Job` tracking instead of `withContext(CustomContextElement)` or subclassing `CompletableJob`

- Adding a non-`Job` `CoroutineContext.Element` around `delegate.collect(collector)` breaks `kotlinx.coroutines.flow.internal.SafeCollector` context preservation whenever downstream operators (`transform`, nested `flow { ... }`) wrap the collector (`"Flow invariant is violated"`).
- Subclassing `CompletableJob` emits a Kotlin compiler opt-in deprecation warning (`"not intended to be inherited from"`) and breaks `SafeCollector.transitiveCoroutineParent`, which only unwraps `ScopeCoroutine`.
- Using `coroutineScope { ... }` creates a standard `ScopeCoroutine` that `SafeCollector` unwraps cleanly while giving each `collect` invocation a unique `Job` identity.

## Consequences

- Re-entrant calls (`db.query`, `db.execute`, `select`, `transaction`, `readTransaction`, `migrate`, `asFlow`) inside `asFlow().collect` (including via `withContext` or child coroutines inside `collect`) fail immediately with `InvalidQueryException` instead of blocking until `LockTimeoutException`.
- Sibling coroutines on the same outer scope and operations targeting a *different* `Database` instance inside `collect` remain permitted.
- Downstream Flow operators (`filter`, `transform`, `take`, `map`) remain fully compatible with `SafeCollector`.
