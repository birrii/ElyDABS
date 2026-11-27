# ADR-0010: Single-Connection and Writable-Transaction `PRAGMA query_only` Enforcement

- **Status:** Accepted
- **Date:** 2026-11-27

## Context

`ADR-0008` enforced read-only semantics on WAL reader connections (`PRAGMA query_only = ON` in connection init) plus a leading-keyword check in `db.query(...)`. Two gaps remained:
1. When `wal = false` (single-connection mode), `ExecutionLanes.withReaderConnection` delegates to the writable `writerConnection`, and reads inside `db.transaction { ... }` also run on `writerConnection`. Neither toggled `PRAGMA query_only = ON`.
2. `rejectWriteSqlInQuery` only inspected the leading SQL keyword, so CTE-wrapped DML (`WITH x AS (SELECT 1) INSERT/UPDATE/DELETE ... [RETURNING ...]`) passed the API boundary check. Furthermore, in `sqlite-jdbc 3.54.1.0`, `JDBC3PreparedStatement.executeQuery()` rejects non-returning statements at prepare time (`"Query does not return results"`, code `0` -> `QueryFailureException`), whereas `WITH ... RETURNING ...` steps and mutates the database unless `PRAGMA query_only = ON` is active.

## Empirical Findings (`sqlite-jdbc 3.54.1.0`, SQLite 3.54.1)

Verified in `SqliteDriverExperimentsTest` and `DatabaseLanesAndLifecycleTest`:
1. **`PRAGMA query_only` inside `BEGIN IMMEDIATE`:** Executing `PRAGMA query_only = ON` inside an active `BEGIN IMMEDIATE` transaction (`transaction_mode=IMMEDIATE`, `autoCommit = false`) causes `WITH x AS (SELECT 1) INSERT ... RETURNING ...` to fail with `SQLITE_READONLY` (error code `8`). Executing `PRAGMA query_only = OFF` on a fresh `Statement` inside the same transaction restores writability so subsequent `INSERT` and `COMMIT` succeed.
2. **Non-`RETURNING` CTE writes via `PreparedStatement.executeQuery()`:** `JDBC3PreparedStatement.executeQuery()` checks `columnCount == 0` and throws `SQLException("Query does not return results")` before stepping, so API-boundary detection is also required for consistent `InvalidQueryException` feedback.

## Decision

Strengthen both layers without restricting valid read CTEs (`WITH ... SELECT ...`):
1. **Connection level (`ExecutionLanes`, `ActiveTransaction`):** Whenever a read operation (`isWrite = false`) executes on a writable connection (`wal = false` standalone reads, `wal = false` `readTransaction` reads, or reads inside `db.transaction`), execute `PRAGMA query_only = ON` on the lane before running the block, and restore `PRAGMA query_only = OFF` in a `NonCancellable + dispatcher` `finally` block using a fresh `Statement` after `StatementCancelSlot.detach()`. Dedicated WAL reader connections keep `PRAGMA query_only = ON` permanently and are never toggled off.
2. **API boundary (`Database.rejectWriteSqlInQuery`):** Tokenize top-level SQL outside comments, quoted identifiers/strings, and parenthesized CTE bodies so `WITH ... INSERT/UPDATE/DELETE/REPLACE INTO/...` is rejected with `InvalidQueryException` before acquiring a lane, while valid read CTEs (including those with quoted/literal keywords and scalar `REPLACE(...)` calls followed by `(`) succeed. Additionally, `PRAGMA` (and `EXPLAIN [QUERY PLAN] PRAGMA`) statements in `db.query(...)` are allowed only for read-only no-argument queries (excluding action pragmas such as `wal_checkpoint`, `optimize`, `incremental_vacuum`, `shrink_memory`) or allowlisted read-only introspection calls (`table_info`, `table_xinfo`, `table_list`, `index_list`, `index_info`, `index_xinfo`, `foreign_key_list`, `foreign_key_check`, `integrity_check`, `quick_check`) without `=`, rejecting mutating `PRAGMA`s (`PRAGMA query_only = OFF`, `PRAGMA query_only(0)`, `PRAGMA journal_mode = WAL`, `PRAGMA wal_checkpoint(TRUNCATE)`, etc.) before `prepareStatement` can apply them on WAL readers or single connections.

## Consequences

- `wal = false`, `db.readTransaction` (`wal = false`), and `db.query`/`select` inside `db.transaction` all enforce SQLite engine-level read-only protection via `PRAGMA query_only = ON`.
- Mid-query cancellation (`Statement.cancel()`) and read-only rejections cleanly restore `PRAGMA query_only = OFF` so subsequent writes on the single writer connection never fail spuriously.
- Adds two tiny `PRAGMA` statements per read on writable connections (`wal = false` or in-transaction reads); WAL reader lane throughput is unaffected.
