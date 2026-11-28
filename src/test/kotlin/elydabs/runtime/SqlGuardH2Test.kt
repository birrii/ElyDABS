package elydabs.runtime

import elydabs.query.InvalidQueryException
import elydabs.query.eq
import elydabs.schema.Table
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class SqlGuardH2Test {

    object Items : Table("items") {
        val id by int().primaryKey()
        val label by text()
    }

    @Test
    fun `db execute and db query reject transaction control, mutating PRAGMAs, attach-maintenance, extension loading, and multi-statement across wal modes and inside transaction`(@TempDir tempDir: Path) = runRealTimeTest {
        for (useWal in listOf(false, true)) {
            val dbPath = tempDir.resolve("h2_guard_wal_$useWal.db")
            val attachPath = tempDir.resolve("h2_attach_wal_$useWal.db")
            val vacuumPath = tempDir.resolve("h2_vacuum_wal_$useWal.db")

            val db = database {
                sqlite(dbPath) {
                    wal = useWal
                    if (useWal) readers = 2
                }
            }
            db.open()
            try {
                val items = db.table(Items)
                items.createIfAbsent()
                items.insert { this[Items.id] = 1; this[Items.label] = "seed" }

                val forbiddenInExecute = listOf(
                    // Transaction control
                    "BEGIN",
                    "BEGIN IMMEDIATE",
                    "BEGIN EXCLUSIVE",
                    "COMMIT",
                    "END",
                    "END TRANSACTION",
                    "ROLLBACK",
                    "SAVEPOINT sp1",
                    "RELEASE sp1",
                    "RELEASE SAVEPOINT sp1",
                    "WITH x AS (SELECT 1) COMMIT",
                    "INSERT INTO items VALUES (2, 'x'); COMMIT",
                    // Mutating & all PRAGMAs
                    "PRAGMA foreign_keys = OFF",
                    "PRAGMA journal_mode = DELETE",
                    "PRAGMA busy_timeout = 1",
                    "PRAGMA query_only = ON",
                    "PRAGMA query_only = OFF",
                    "PRAGMA synchronous = OFF",
                    "PRAGMA user_version = 99",
                    "PRAGMA temp_store = MEMORY",
                    "PRAGMA cache_size = 100",
                    "PRAGMA defer_foreign_keys = ON",
                    "PRAGMA wal_checkpoint(TRUNCATE)",
                    "PRAGMA optimize",
                    "EXPLAIN PRAGMA query_only = ON",
                    // Attach / maintenance
                    "ATTACH DATABASE '${attachPath.toAbsolutePath()}' AS aux",
                    "DETACH DATABASE aux",
                    "VACUUM",
                    "VACUUM INTO '${vacuumPath.toAbsolutePath()}'",
                    "ANALYZE",
                    "REINDEX",
                    // Extension loading
                    "SELECT load_extension('evil.so')",
                    "load_extension('evil.so')",
                    """INSERT INTO items VALUES (2, "load_extension"('evil.so'))""",
                    // Multi-statement
                    "INSERT INTO items VALUES (2, 'a'); INSERT INTO items VALUES (3, 'b')",
                )

                val forbiddenInQuery = listOf(
                    // Transaction control
                    "BEGIN",
                    "BEGIN IMMEDIATE",
                    "COMMIT",
                    "END",
                    "ROLLBACK",
                    "SAVEPOINT sp1",
                    "RELEASE sp1",
                    "EXPLAIN COMMIT",
                    // Attach / maintenance
                    "ATTACH DATABASE '${attachPath.toAbsolutePath()}' AS aux",
                    "DETACH DATABASE aux",
                    "VACUUM",
                    "VACUUM INTO '${vacuumPath.toAbsolutePath()}'",
                    "ANALYZE",
                    "REINDEX",
                    "WITH x AS (SELECT 1) ANALYZE",
                    // Extension loading
                    "SELECT load_extension('evil.so')",
                    "load_extension('evil.so')",
                    """SELECT "load_extension"('evil.so')""",
                    "SELECT [load_extension]('evil.so')",
                    "SELECT `load_extension`('evil.so')",
                    "WITH x AS (SELECT load_extension('evil.so')) SELECT * FROM x",
                    // Multi-statement
                    "SELECT 1; PRAGMA query_only = OFF",
                    "SELECT 1; INSERT INTO items VALUES (99, 'x')",
                    "EXPLAIN SELECT 1; DROP TABLE items",
                )

                // Standalone checks
                for (sql in forbiddenInExecute) {
                    assertFailsWith<InvalidQueryException>("db.execute(wal=$useWal) must reject: $sql") {
                        db.execute(sql)
                    }
                }
                for (sql in forbiddenInQuery) {
                    assertFailsWith<InvalidQueryException>("db.query(wal=$useWal) must reject: $sql") {
                        db.query(sql).toList()
                    }
                }

                // Inside db.transaction checks + verify transaction integrity and subsequent writes remain clean
                db.transaction {
                    for (sql in forbiddenInExecute) {
                        assertFailsWith<InvalidQueryException>("in-tx db.execute(wal=$useWal) must reject: $sql") {
                            db.execute(sql)
                        }
                    }
                    for (sql in forbiddenInQuery) {
                        assertFailsWith<InvalidQueryException>("in-tx db.query(wal=$useWal) must reject: $sql") {
                            db.query(sql).toList()
                        }
                    }

                    // Legitimate DML with CASE ... END and string literals containing keywords still work
                    val updated = db.execute(
                        """UPDATE "items" SET "label" = CASE WHEN "id" = ? THEN 'COMMIT; PRAGMA' ELSE "label" END WHERE "id" = ?""",
                        1,
                        1,
                    )
                    assertEquals(1, updated)
                }

                // Verify connection state was never poisoned (foreign_keys=1, journal_mode intact, writes work)
                val expectedJournal = if (useWal) "wal" else "delete"
                assertEquals(expectedJournal, db.query("PRAGMA journal_mode").map { it.string("journal_mode") }.singleOrNull())
                assertEquals(1, db.query("PRAGMA foreign_keys").map { it.int("foreign_keys") }.singleOrNull())
                assertEquals("COMMIT; PRAGMA", items.select { where { Items.id eq 1 } }.singleOrNull()?.get(Items.label))

                // Read-only PRAGMAs and CASE ... END queries still work per ADR-0010
                assertEquals(1, db.query("PRAGMA query_only").map { it.int("query_only") }.singleOrNull())
                assertEquals(listOf("id", "label"), db.query("""PRAGMA table_info("items")""").map { it.string("name") }.toList())
                assertEquals(
                    "ok",
                    db.query("WITH x AS (SELECT 1 AS v) SELECT CASE WHEN v = 1 THEN 'ok' ELSE 'no' END AS r FROM x")
                        .map { it.string("r") }
                        .singleOrNull(),
                )
            } finally {
                db.close()
            }
        }
    }

    @Test
    fun `db execute still allows CREATE TRIGGER with BEGIN END and db migrate internal user_version and foreign_keys continue to work`(@TempDir tempDir: Path) = runRealTimeTest {
        val db = database {
            sqlite(tempDir.resolve("h2_trigger_migrate.db")) { wal = true; readers = 1 }
        }
        db.open()
        try {
            val plan = migrations {
                version(1) {
                    execute("CREATE TABLE audit_log (id INTEGER PRIMARY KEY, note TEXT NOT NULL)")
                    execute("CREATE TABLE items (id INTEGER PRIMARY KEY, label TEXT NOT NULL)")
                    execute(
                        """
                        CREATE TRIGGER items_after_insert AFTER INSERT ON items
                        BEGIN
                            INSERT INTO audit_log (note) VALUES (
                                CASE WHEN NEW.label = 'x' THEN 'matched' ELSE NEW.label END
                            );
                        END;
                        """.trimIndent(),
                    )
                }
                version(2, disableForeignKeys = true) {
                    execute("CREATE TABLE items_new (id INTEGER PRIMARY KEY, label TEXT NOT NULL)")
                    execute("INSERT INTO items_new SELECT id, label FROM items")
                    execute("DROP TABLE items")
                    execute("ALTER TABLE items_new RENAME TO items")
                }
            }

            val report = db.migrate(plan)
            assertEquals(2, report.currentVersion)
            assertEquals(2, db.query("PRAGMA user_version").map { it.int("user_version") }.singleOrNull())
            assertEquals(1, db.query("PRAGMA foreign_keys").map { it.int("foreign_keys") }.singleOrNull())

            // Re-add trigger on rebuilt table and verify multi-statement trigger body works
            db.execute(
                """
                CREATE TEMP TRIGGER temp_items_ins AFTER INSERT ON items
                BEGIN
                    INSERT INTO audit_log (note) VALUES (NEW.label);
                    UPDATE audit_log SET note = 'done:' || note WHERE note = NEW.label;
                END
                """.trimIndent(),
            )
            db.execute("INSERT INTO items (id, label) VALUES (?, ?)", 10, "hello")
            assertEquals(
                listOf("done:hello"),
                db.query("SELECT note FROM audit_log").map { it.string("note") }.toList(),
            )
        } finally {
            db.close()
        }
    }
}
