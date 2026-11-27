# ADR-0007: `BEGIN IMMEDIATE` Strategy for Phase 3 Transactions

- **Status:** Proposed (verified experimentally for Phase 3)
- **Date:** 2026-11-27

## Context

`DATABASE_DESIGN.md` Section 10 and 21 require empirically verifying how `sqlite-jdbc` configures `BEGIN IMMEDIATE` for write transactions so read-before-write transactions do not fail with lock-upgrade `SQLITE_BUSY`.

## Empirical Findings (`sqlite-jdbc 3.54.1.0`, SQLite 3.54.1)

Tested in `SqliteDriverExperimentsTest`:
1. **Connection property `transaction_mode=IMMEDIATE` + `autoCommit = false`:** Works via standard `DriverManager.getConnection(url, Properties)` with zero compile-time dependency on `org.sqlite.*`. After `conn.autoCommit = false` and a read (`SELECT`), a second connection attempting `INSERT` immediately receives `SQLITE_BUSY` (code `5`), proving the RESERVED write lock was acquired on `BEGIN IMMEDIATE`.
2. **Manual `BEGIN IMMEDIATE` / `COMMIT` / `ROLLBACK` (with `autoCommit = true`):** Also acquires the RESERVED write lock and blocks concurrent writers with `SQLITE_BUSY`.

## Decision (for Phase 3)

Configure `transaction_mode=IMMEDIATE` on the **writer connection** at open time (leaving reader connections on default `DEFERRED`), and drive Phase 3 write transactions using standard JDBC `autoCommit = false` -> `commit()` / `rollback()` -> `autoCommit = true`.

## Consequences

- Keeps `sqlite-jdbc` strictly `runtimeOnly` (no compile-time import of `org.sqlite.SQLiteConfig`).
- Writer transactions automatically acquire RESERVED lock via `BEGIN IMMEDIATE`; reader transactions (`readTransaction` in Phase 3) remain `DEFERRED` on reader connections.
