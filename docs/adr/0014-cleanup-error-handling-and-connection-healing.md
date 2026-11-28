# ADR-0014: Cleanup Error Handling and Dirty Connection Replacement

- **Status:** Accepted
- **Date:** 2026-11-28

## Context

`Database.kt` and `ExecutionLanes.kt` previously wrapped connection cleanup steps (`Connection.rollback()`, `Connection.autoCommit = true`, `PRAGMA query_only = OFF`, `PRAGMA foreign_keys = ON`, `ResultSet.close()`, `PreparedStatement.close()`) in `runCatching { ... }`. Swallowing cleanup exceptions masked failures from callers and returned dirty or closed JDBC connections back into `ExecutionLanes` (for example, with `PRAGMA query_only = ON`, `PRAGMA foreign_keys = OFF`, `autoCommit = false`, or a closed connection handle).

Additionally, as documented in `ADR-0013`, interrupting a write statement inside `db.transaction` triggers an implicit SQLite rollback that causes `rollback()` and `autoCommit = true` in `sqlite-jdbc 3.54.1.0` to throw `SQLException("cannot commit/rollback - no transaction is active")`.

## Decision

1. **Remove swallowed `runCatching` from lane and transaction cleanup:**
   - Cleanups in `Database.transaction`, `Database.readTransaction`, `Database.migrate` (both per-step tx cleanup and `PRAGMA foreign_keys = ON` restoration), `Database.streamRows` (`asFlow()`), and `ExecutionLanes.runOnLane` (`PRAGMA query_only = OFF`) execute without swallowing failures.
   - If the primary operation succeeded and no SQLite `COMMIT` occurred (`committed == false`), a cleanup failure is surfaced directly as `TransactionFailureException` or `ConnectionFailureException`.
   - **Post-commit exception (`committed == true`):** Once `Connection.commit()` has succeeded in `Database.transaction` or a `Database.migrate` step, throwing a post-commit cleanup error (`autoCommit = true` or `PRAGMA foreign_keys = ON`) would falsely signal rollback to a caller whose write is already durable on disk. Therefore, when `committed == true` and `primaryFailure == null`, `handleCleanupFailure` does **not** throw to the caller: it silently closes and replaces the dirty connection via `replaceDirtyConnection` (failing `Database` closed via `handleFatalConnectionFailure` if reopening itself fails, without masking the committed return), logs a warning (`java.util.logging.Logger` / observability warning event), and returns the committed transaction or migration result.
   - If the primary operation already threw (including `CancellationException`, `QueryFailureException`, or `CommitOutcomeUncertainException`), cleanup errors are attached via `Throwable.addSuppressed(...)` so neither the primary error nor `CancellationException` is lost. In the H6 cancel-around-commit case (`committed == true` with `primaryFailure is CancellationException`), `CancellationException` still propagates while the dirty connection is silently replaced and the cleanup warning/suppression is recorded.
2. **Close and reopen dirty connections via `ExecutionLanes.ConnectionSlot`:**
   - `ExecutionLanes` tracks `writerSlot` and `readerSlots` via `ConnectionSlot` rather than bare immutable `Connection` references.
   - On any cleanup failure (or when a streaming connection is discovered closed while `Database` is `OPEN`), `replaceDirtyConnection(slot, cause)` closes the dirty connection and opens a fresh replacement connection via `JdbcAdapter.openSqliteConnection(...)` (reapplying `PRAGMA foreign_keys = ON`, `busy_timeout`, `WAL`, `readOnly`, `transaction_mode=IMMEDIATE`, and `initHook`).
   - Closing and reopening localized broken connections keeps `Database` healthy across H1 interrupt auto-rollbacks and single-connection faults, instead of permanently bricking the whole `Database` on a single recoverable fault.
3. **Fail closed if reopening fails:**
   - If `Database` is already `CLOSING` or `CLOSED`, dirty connections are closed without reopening.
   - If reopening fails while `OPEN`, `Database` transitions to `CLOSED`, cancels active statements, closes remaining connections, and propagates `ConnectionFailureException` (or preserves an in-flight `CancellationException` with the reopen error attached as suppressed).

## Consequences

- Dirty or closed connections can never be returned to `ExecutionLanes`.
- Callers never observe silent success when pre-commit connection cleanup fails during `readTransaction`, `asFlow`, `migrate`, or `wal = false` reads.
- Callers never observe false rollback exceptions when post-commit cleanup (`autoCommit = true` or `PRAGMA foreign_keys = ON`) fails after a durable `COMMIT`; the lane heals silently and logs/records the warning.
- Unrecoverable reopen failures fail closed (`DatabaseState.CLOSED`) rather than leaving broken permits/connections in circulation (and preserve committed returns when `COMMIT` already succeeded).
