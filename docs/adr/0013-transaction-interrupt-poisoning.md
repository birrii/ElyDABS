# ADR-0013: SQLite Interrupt Auto-Rollback and Poisoned Transaction State

- **Status:** Accepted
- **Date:** 2026-11-28

## Context

`DATABASE_DESIGN.md` (§10–11) relies on `Statement.cancel()` (`sqlite3_interrupt()`) for statement timeout and coroutine cancellation, while `db.transaction` / `db.migrate` drive SQLite transactions via `sqlite-jdbc`'s `autoCommit = false` (`transaction_mode=IMMEDIATE`). We needed to verify what `sqlite-jdbc 3.54.1.0` (SQLite `3.54.1`) actually does when a write statement (`INSERT`/`UPDATE`/`DELETE`) inside an active `BEGIN IMMEDIATE` transaction is interrupted, and ensure user code catching exceptions or running cleanup inside the transaction cannot produce torn transactions.

## Empirical Findings (`sqlite-jdbc 3.54.1.0`, SQLite `3.54.1`)

Verified in `SqliteDriverExperimentsTest`:

1. **Write interrupt triggers implicit full-transaction rollback in SQLite:** Interrupting an `INSERT`, `UPDATE`, or `DELETE` inside `BEGIN IMMEDIATE` via `Statement.cancel()` throws `SQLException` (`SQLITE_INTERRUPT`, code `9`). SQLite implicitly rolls back the **entire** transaction (`SQLiteCommitListener.onRollback()` fires once, earlier writes in the transaction are discarded, and the `RESERVED` write lock is released immediately so other connections can write).
2. **JDBC `autoCommit` desynchronizes from SQLite:** `sqlite-jdbc` is not notified of SQLite's implicit rollback, so `conn.autoCommit` remains `false` while SQLite itself (`sqlite3_get_autocommit`) has returned to autocommit mode (`1`).
3. **Silent autocommit hazard & cleanup failure:** Any subsequent write issued on `conn` while `conn.autoCommit == false` executes in SQLite autocommit mode and commits immediately to disk. Meanwhile, `conn.commit()`, `conn.rollback()`, and `conn.autoCommit = true` all fail with `SQLException` (`code=1`, `cannot commit/rollback - no transaction is active`) — though `SQLiteConnection.setAutoCommit(true)` updates `connectionConfig.autoCommit = true` before `db.exec("commit;")` throws.
4. **Read interrupt inside write transaction does not roll back:** Interrupting a `SELECT` inside `BEGIN IMMEDIATE` throws `SQLITE_INTERRUPT` (`9`) without triggering rollback (`onRollback()` count `0`, `RESERVED` lock stays held, `commit()` succeeds).
5. **Coroutine cancellation hook timing:** `Job.invokeOnCompletion { ... }` (without `@InternalCoroutinesApi` `onCancelling = true`) only invokes its callback after the job transitions to `Completed`, which cannot occur while a blocking JDBC call on `withContext(dispatcher)` is still running.

## Decision

1. **Poison `ActiveTransaction` on any cancel or timeout:** `ActiveTransaction` tracks a `poisonedReason`. Any cancellation or timeout observed during `ActiveTransaction.execute` (`StatementCancelSlot.isCancelled`, `StatementCancelSlot.isTimedOut`, `CancellationException`, or `SQLITE_INTERRUPT` code `9`) or via the enclosing transaction coroutine's cancellation hook atomically marks the transaction poisoned.
2. **Reject subsequent operations and `commit()`:** Once poisoned, any subsequent operation in the transaction (including inside `catch` or `withContext(NonCancellable)`) throws `TransactionFailureException` before touching JDBC, and `Database.transaction` / `Database.migrate` reject `commit()` before invoking `Connection.commit()`. `Database.readTransaction` also throws `TransactionFailureException` on exit if poisoned.
3. **Immediate cancellation watcher (`withImmediateCancelHook`):** Replace `Job.invokeOnCompletion` in `ExecutionLanes.runOnLane` (and transaction blocks) with an `UNDISPATCHED` `awaitCancellation()` watcher on `Dispatchers.Unconfined` so `Statement.cancel()` and transaction poisoning fire immediately upon entering the `Cancelling` state.

## Consequences

- Catching `QueryFailureException` (on `queryTimeout`) or running `NonCancellable` DB calls after mid-transaction cancellation can never leak partial writes via SQLite autocommit or reach `commit()`.
- Cancelling a coroutine blocked inside native SQLite interrupts `Statement.cancel()` immediately rather than waiting for the statement to complete naturally.
