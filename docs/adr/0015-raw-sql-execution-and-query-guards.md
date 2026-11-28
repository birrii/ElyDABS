# ADR-0015: Raw SQL Execution and Query Guards (`ReadOnlySqlGuard` / `ExecutionSqlGuard`)

- **Status:** Accepted
- **Date:** 2026-11-28

## Context

`ADR-0008` and `ADR-0010` enforced read-only semantics on `db.query(...)` via `PRAGMA query_only = ON` plus a token scanner (`ReadOnlySqlGuard`). However, two gaps remained:
1. `PRAGMA query_only = ON` does **not** block connection-state mutations, transaction-control statements, database attachment, or `REINDEX` on empty/indexless tables, and `ReadOnlySqlGuard` returned early after `SELECT`/`VALUES`/`EXPLAIN` (missing `ANALYZE`, transaction control, `load_extension(...)`, and multi-statement queries such as `SELECT 1; PRAGMA query_only = OFF`).
2. `db.execute(...)` had no API-boundary SQL guard at all, allowing raw SQL to corrupt connection/transaction invariants (`COMMIT`/`ROLLBACK`/`BEGIN`/`SAVEPOINT` inside or outside `db.transaction`, `PRAGMA query_only = ON`, `PRAGMA foreign_keys = OFF`, `PRAGMA journal_mode = DELETE`, `PRAGMA user_version = ...`, `PRAGMA busy_timeout = ...`, `ATTACH`/`DETACH`, `VACUUM`/`ANALYZE`/`REINDEX`).

## Empirical Findings (`sqlite-jdbc 3.54.1.0`, SQLite `3.54.1`, temp-file DBs)

Verified in `SqliteDriverExperimentsTest` for both `wal = false` and `wal = true` (standalone and inside `BEGIN IMMEDIATE` with `PRAGMA query_only = ON`):

| Category | Statement | `PRAGMA query_only = ON` (`wal=false` & `wal=true`) | Notes |
|---|---|---|---|
| Transaction control | `BEGIN` | **ALLOWED** | Starts a deferred transaction despite `query_only = ON` |
| Transaction control | `BEGIN IMMEDIATE` | **REJECTED** (`SQLITE_READONLY`, code 8) | Attempts write lock acquisition |
| Transaction control | `SAVEPOINT sp1` / `RELEASE sp1` | **ALLOWED** | Both standalone and inside `BEGIN IMMEDIATE` |
| Transaction control | `COMMIT` / `END` / `ROLLBACK` | **ALLOWED** (in active tx) | Breaks outer `autoCommit = false` state if run via raw SQL |
| Mutating PRAGMA | `PRAGMA query_only = OFF` | **ALLOWED** | Disables `query_only` on the connection |
| Mutating PRAGMA | `PRAGMA foreign_keys = OFF` | **ALLOWED** | Disables FK checks outside tx (no-op inside tx) |
| Mutating PRAGMA | `PRAGMA journal_mode = DELETE` | **ALLOWED** | Actually switches WAL DB file back to `delete` mode |
| Mutating PRAGMA | `PRAGMA busy_timeout = 123` | **ALLOWED** | Clobbers configured `busy_timeout` |
| Mutating PRAGMA | `PRAGMA synchronous = OFF` | **ALLOWED** (outside tx) | Fails inside tx with `SQLITE_ERROR` ("Safety level may not be changed inside a transaction") |
| Mutating PRAGMA | `PRAGMA temp_store = MEMORY` | **ALLOWED** | Mutates connection temp store |
| Mutating PRAGMA | `PRAGMA cache_size = 500` | **ALLOWED** | Mutates connection page cache size |
| Mutating PRAGMA | `PRAGMA defer_foreign_keys = ON` | **ALLOWED** | Alters FK deferral inside tx |
| Mutating PRAGMA | `PRAGMA wal_checkpoint(TRUNCATE)` | **ALLOWED** | Runs WAL checkpoint |
| Mutating PRAGMA | `PRAGMA shrink_memory` | **ALLOWED** | Triggers memory shrink |
| Mutating PRAGMA | `PRAGMA user_version = 77` | **REJECTED** (`SQLITE_READONLY`, code 8) | Modifies DB header |
| Mutating PRAGMA | `PRAGMA optimize` | **REJECTED** (`SQLITE_READONLY`, code 8) | When index/stats exist |
| Attach / maintenance | `ATTACH DATABASE '...' AS aux` / `DETACH` | **ALLOWED** | Attaches external DB to pooled connection (`INSERT INTO aux.t` still hits `SQLITE_READONLY` while `query_only = ON`) |
| Attach / maintenance | `VACUUM`, `VACUUM INTO '...'`, `ANALYZE`, `REINDEX` | **REJECTED** (`SQLITE_READONLY`, code 8) | Inside tx `VACUUM` hits `SQLITE_ERROR` (`cannot VACUUM from within a transaction`) |
| Extension loading | `SELECT load_extension(...)` / `"load_extension"(...)` | **REJECTED** (`SQLITE_ERROR`, code 1, `not authorized`) | `SQLITE_DBCONFIG_ENABLE_LOAD_EXTENSION` is off by default in `sqlite-jdbc`; `"load_extension"` quoted identifier is still parsed as a function call |
| Multi-statement | `SELECT 1; PRAGMA query_only = OFF` / `INSERT 90; INSERT 91` | **ONLY FIRST EXECUTES** | `sqlite-jdbc` `PreparedStatement` prepares only the first statement and silently drops trailing statements |

## Decision

1. **Shared lexical scanner (`SqlScanner` in `ReadOnlySqlGuard.kt`):** Skip whitespace, `--` and `/* ... */` comments, single-quoted string literals (`'...'`), and quoted/bracketed identifiers (`"..."`, `` `...` ``, `[...]`). Unwrap `EXPLAIN [QUERY PLAN]` before validating the target statement.
2. **Strengthen `ReadOnlySqlGuard` (`db.query`):**
   - Continue preserving `ADR-0010` read-only PRAGMAs (no-arg read PRAGMAs excluding action PRAGMAs, plus allowlisted introspection PRAGMAs with `(...)` and no `=`).
   - Reject `ANALYZE`, all transaction-control keywords (`BEGIN`, `COMMIT`, `END` as statement-leading, `ROLLBACK`, `SAVEPOINT`, `RELEASE`), `PRAGMA` after `WITH`, multi-statement `; <tail>`, and `load_extension(...)` (unquoted or quoted identifier followed by `(`, or statement-leading `LOAD_EXTENSION`).
   - Do not flag `CASE ... END`, scalar `REPLACE(...)`, or keywords inside string literals/quoted identifiers/comments.
3. **Add `ExecutionSqlGuard` (`db.execute`):**
   - Reject with `InvalidQueryException` before acquiring any lane:
     - All transaction-control statements (`BEGIN`, `COMMIT`, `END` at statement start, `ROLLBACK`, `SAVEPOINT`, `RELEASE`), while still allowing `BEGIN ... END` inside `CREATE [TEMP|TEMPORARY] TRIGGER` and `CASE ... END`.
     - All `PRAGMA` statements (including `EXPLAIN PRAGMA` and `WITH ... PRAGMA`). Internal library lifecycle/migration paths (`JdbcAdapter.openSqliteConnection`, `ExecutionLanes`, `Database.migrate` for `PRAGMA user_version` and `disableForeignKeys`) continue to invoke JDBC `Statement` directly and are unaffected.
     - All database attach/maintenance statements (`ATTACH`, `DETACH`, `VACUUM`, `VACUUM INTO`, `ANALYZE`, `REINDEX`).
     - Extension loading (`load_extension(...)` unquoted or quoted outside single-quoted string literals/comments).
     - Multiple top-level statements separated by `;` (outside `CREATE TRIGGER ... BEGIN ... END`).

## Consequences

- Both `db.query(...)` and `db.execute(...)` fail fast with `InvalidQueryException` on raw SQL that would alter connection/transaction state, attach external databases, perform maintenance/checkpointing, load extensions, or smuggle trailing statements.
- Internal `Database.migrate()` (`PRAGMA user_version`, `disableForeignKeys = true`) and `MigrationScope.execute()` DDL/DML (including `CREATE TRIGGER ... BEGIN ...; ... END;`) continue to function normally.
- Callers needing deferred FKs or low-level connection pragmas cannot inject them through public `db.execute(...)`; connection configuration belongs in `DatabaseConfig` and schema versioning belongs in `db.migrate(...)`.
