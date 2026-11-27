# ADR-0008: Read-Only Enforcement on Reader Connections and `db.query`

- **Status:** Accepted
- **Date:** 2026-11-27

## Context

`db.query(...)` routes to the reader lane (or the single writer connection when `wal = false`). Without explicit read-only enforcement, a caller could accidentally pass `INSERT`/`UPDATE`/`DELETE` SQL to `db.query(...)`, bypassing writer lane serialization or mutating state on a reader connection.

## Decision

Enforce read-only in two layers:
1. **SQLite connection level:** Every reader connection executes `PRAGMA query_only = ON` in its init hook. SQLite rejects any mutating statement with `SQLITE_READONLY` (code `8`), which `JdbcAdapter` maps to `InvalidQueryException`.
2. **API boundary level:** `db.query(sql, ...)` checks the leading SQL keyword (after stripping leading comments/whitespace) and rejects mutating statements (`INSERT`, `UPDATE`, `DELETE`, `REPLACE`, `CREATE`, `DROP`, `ALTER`, `VACUUM`, `REINDEX`, `ATTACH`, `DETACH`) with `InvalidQueryException` before acquiring any lane — covering `wal = false` mode as well.

## Consequences

- Reader connections cannot mutate the database even via tricky SQL (`WITH ...`, triggers, or raw connection access).
- `wal = false` mode preserves the same `db.query` read-only contract without blocking legitimate writes on the single connection.
