# ADR-0012: SQLite `user_version` Migrations and Table-Rebuild `PRAGMA foreign_keys` Protocol

- **Status:** Accepted
- **Date:** 2026-11-28

## Context

`DATABASE_DESIGN.md` (§13) defines a minimal forward-only migration system backed by `PRAGMA user_version`, where each migration version runs inside a single write transaction and rolls back on failure. SQLite's `ALTER TABLE` has limited capabilities, so structural changes (changing column constraints/types, modifying primary keys or foreign keys) require a 12-step table rebuild (create new table, copy rows, drop old table, rename new table, recreate indexes).

However, SQLite's official `ALTER TABLE` documentation (*Making Other Kinds Of Table Schema Changes*, `https://www.sqlite.org/lang_altertable.html`) highlights a critical constraint:
1. `PRAGMA foreign_keys = OFF` is a **no-op inside a transaction**; it only takes effect when executed while no transaction is active (`autoCommit == true`).
2. When rebuilding a parent table referenced by a child table's `FOREIGN KEY`, `DROP TABLE parent` fails with a foreign key constraint violation if `PRAGMA foreign_keys = ON`.
3. Disabling `foreign_keys` across a rebuild requires running `PRAGMA foreign_key_check` **inside the transaction before `COMMIT`** (rolling back if any violation row is returned), and re-enabling `PRAGMA foreign_keys = ON` **after `COMMIT` or `ROLLBACK`** (once `autoCommit == true`).

## Verified Evidence

Verified empirically on `sqlite-jdbc 3.54.1.0` (SQLite `3.54.1`) in `src/test/kotlin/elydabs/runtime/MigrationTest.kt`:
1. Executing `PRAGMA foreign_keys = OFF` inside `db.transaction { ... }` leaves `PRAGMA foreign_keys` equal to `1` (confirmed no-op).
2. Executing `PRAGMA foreign_keys = OFF` on the writer connection while `autoCommit == true`, running the rebuild (`CREATE TABLE ..._new`, `INSERT INTO ... SELECT ...`, `DROP TABLE`, `ALTER TABLE ... RENAME TO ...`, `CREATE INDEX ...`), running `PRAGMA foreign_key_check`, setting `PRAGMA user_version = N`, committing, and restoring `PRAGMA foreign_keys = ON` after `autoCommit = true` preserves all rows, indexes, and child FK enforcement.
3. If the rebuild introduces an orphan child reference, `PRAGMA foreign_key_check` returns violation rows before commit, `migrate()` throws `MigrationException`, the transaction rolls back (restoring the original table and keeping `PRAGMA user_version` unchanged), and `PRAGMA foreign_keys = ON` is restored in `NonCancellable` cleanup.
4. `PRAGMA user_version = N` inside a rolled-back transaction is itself rolled back by SQLite.

## Decision

1. **Public API:** Expose `migrations { version(n, disableForeignKeys = false) { ... } }` and `suspend fun Database.migrate(migrations: Migrations): MigrationReport` (never called implicitly inside `Database.open()`).
2. **Contiguous forward-only versions:** `MigrationsBuilder` validates versions are strictly contiguous `1..N` with no duplicates. `db.migrate()` throws `MigrationException` if the database's `PRAGMA user_version` exceeds `migrations.latestVersion` (no automatic downgrade).
3. **Whole-migration writer-lane ownership:** `db.migrate()` acquires the writer lane (`withWriterConnection`) across the pending migration run so concurrent writers queue deterministically behind schema upgrades and never observe half-migrated state between consecutive versions. Each version still commits in its own write transaction (`BEGIN IMMEDIATE`) with `PRAGMA user_version = <version>` written atomically before `commit()`.
4. **Explicit opt-in for table rebuilds (`disableForeignKeys = true`):**
   - Default `disableForeignKeys = false` keeps `PRAGMA foreign_keys = ON` for normal migrations.
   - When `disableForeignKeys = true`, `Database.migrate()` executes `PRAGMA foreign_keys = OFF` before `autoCommit = false`, runs `PRAGMA foreign_key_check` inside the transaction before `PRAGMA user_version` and `commit()` (aborting with `MigrationException` and rolling back if any violation exists), and unconditionally restores `PRAGMA foreign_keys = ON` after `autoCommit = true` inside `NonCancellable`.

## Consequences

- Normal migrations remain fully protected by foreign-key enforcement.
- Table-rebuild migrations follow SQLite's official 12-step procedure safely without requiring consumers to manipulate raw JDBC connections or `autoCommit`.
- **Single-process caveat:** Holding the writer lane serializes all in-process writers; concurrent external OS processes are governed by SQLite's `busy_timeout` as documented in §10 and §13.
