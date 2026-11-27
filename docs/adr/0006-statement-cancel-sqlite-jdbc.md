# ADR-0006: `Statement.cancel()` Behavior with `sqlite-jdbc`

- **Status:** Accepted
- **Date:** 2026-11-27

## Context

`DATABASE_DESIGN.md` Section 10 requires verifying how `Statement.cancel()` behaves under `sqlite-jdbc` when a coroutine is cancelled mid-query, without assuming driver semantics.

## Empirical Findings (`sqlite-jdbc 3.54.1.0`, SQLite 3.54.1)

Tested in `SqliteDriverExperimentsTest`:
1. Calling `Statement.cancel()` from another thread while a long-running recursive CTE query is executing invokes native `sqlite3_interrupt` and interrupts the query promptly, throwing `SQLException` with `SQLITE_INTERRUPT` (error code `9`).
2. After interruption and closing the `PreparedStatement`/`ResultSet`, the underlying `Connection` remains healthy and immediately executes subsequent queries cleanly.
3. Calling `Statement.cancel()` before native execution begins is a no-op, so cancellation during the tiny window between `prepareStatement` and `executeQuery` is best-effort.

## Decision

- Track the active `Statement` per lane execution via `AtomicReference<Statement?>`.
- Register a coroutine `invokeOnCompletion` hook that invokes `stmtRef.get()?.cancel()` when the coroutine is cancelled, and dispose the handle in `finally`.
- Never return the connection or release its lane permit (`Mutex`/`Semaphore`) until the blocking JDBC call has unwound inside `withContext(laneDispatcher)` and closed `ResultSet`/`PreparedStatement`.
- Do not wrap the query body in `NonCancellable`; only connection close/drain cleanup uses bounded `NonCancellable`.

## Consequences

- Cancelled long-running queries stop promptly in SQLite without leaking permits or corrupting connections.
- Short-running queries that have not yet entered native SQLite finish and unwind cleanly before releasing the connection.
