package elydabs.runtime

import elydabs.query.ConstraintViolationException
import elydabs.query.MigrationException
import elydabs.query.TransactionFailureException
import elydabs.query.TransactionTimeoutException
import elydabs.query.eq
import elydabs.schema.Table
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class MigrationTest {

    @TempDir
    lateinit var tempDir: Path

    private fun newDb(name: String = "migrations.db", wal: Boolean = true): Database = database {
        sqlite(tempDir.resolve(name)) {
            this.wal = wal
            readers = 2
            busyTimeout = 5.seconds
        }
        execution {
            writeAcquireTimeout = 10.seconds
            readAcquireTimeout = 10.seconds
            queryTimeout = 10.seconds
            closeTimeout = 5.seconds
        }
    }

    @Test
    fun `migrations builder rejects non-positive duplicate and non-contiguous versions`() {
        assertFailsWith<MigrationException> {
            migrations { version(0) { execute("SELECT 1") } }
        }
        assertFailsWith<MigrationException> {
            migrations { version(-1) { execute("SELECT 1") } }
        }
        assertFailsWith<MigrationException> {
            migrations {
                version(1) { execute("SELECT 1") }
                version(1) { execute("SELECT 1") }
            }
        }
        assertFailsWith<MigrationException> {
            migrations {
                version(1) { execute("SELECT 1") }
                version(3) { execute("SELECT 1") }
            }
        }
        assertFailsWith<MigrationException> {
            migrations {
                version(2) { execute("SELECT 1") }
            }
        }
    }

    @Test
    fun `open does not run migrations automatically and migrate from empty database works`() = runTest {
        val db = newDb("empty.db")
        db.open()
        try {
            assertEquals(0, db.query("PRAGMA user_version").singleOrNull()?.int("user_version"))
            val tablesBefore = db.query("SELECT name FROM sqlite_master WHERE type = 'table'").toList()
            assertTrue(tablesBefore.isEmpty())

            val plan = migrations {
                version(1) {
                    execute("CREATE TABLE items (id INTEGER PRIMARY KEY, name TEXT NOT NULL)")
                }
                version(2) {
                    execute("ALTER TABLE items ADD COLUMN note TEXT")
                    execute("INSERT INTO items (id, name, note) VALUES (?, ?, ?)", 1L, "sword", "seeded")
                }
            }

            val report = db.migrate(plan)
            assertEquals(MigrationReport(previousVersion = 0, currentVersion = 2, appliedVersions = listOf(1, 2)), report)
            assertEquals(2, db.query("PRAGMA user_version").singleOrNull()?.int("user_version"))

            val row = db.query("SELECT id, name, note FROM items WHERE id = ?", 1L).singleOrNull()
            assertEquals("sword", row?.string("name"))
            assertEquals("seeded", row?.stringOrNull("note"))

            // Repeated call is idempotent
            val second = db.migrate(plan)
            assertEquals(MigrationReport(previousVersion = 2, currentVersion = 2, appliedVersions = emptyList()), second)
        } finally {
            db.close()
        }
    }

    @Test
    fun `incremental migration and higher database version rejection`() = runTest {
        val dbPath = tempDir.resolve("incremental.db")

        val v1Plan = migrations {
            version(1) {
                execute("CREATE TABLE users (id INTEGER PRIMARY KEY, name TEXT NOT NULL)")
                execute("INSERT INTO users (id, name) VALUES (?, ?)", 1L, "Alice")
            }
        }
        val db1 = database { sqlite(dbPath) }
        db1.open()
        try {
            val r1 = db1.migrate(v1Plan)
            assertEquals(listOf(1), r1.appliedVersions)
        } finally {
            db1.close()
        }

        val v2Plan = migrations {
            version(1) {
                execute("CREATE TABLE users (id INTEGER PRIMARY KEY, name TEXT NOT NULL)")
            }
            version(2) {
                execute("ALTER TABLE users ADD COLUMN role TEXT NOT NULL DEFAULT 'member'")
                // Kotlin logic inside migration block
                val count = query("SELECT COUNT(*) AS c FROM users").singleOrNull()?.long("c") ?: 0L
                assertEquals(1L, count)
                execute("UPDATE users SET role = ? WHERE id = ?", "admin", 1L)
            }
        }
        val db2 = database { sqlite(dbPath) }
        db2.open()
        try {
            val r2 = db2.migrate(v2Plan)
            assertEquals(MigrationReport(previousVersion = 1, currentVersion = 2, appliedVersions = listOf(2)), r2)
            assertEquals("admin", db2.query("SELECT role FROM users WHERE id = ?", 1L).singleOrNull()?.string("role"))

            // Older code knowing only up to v1 must fail cleanly without downgrading
            assertFailsWith<MigrationException> {
                db2.migrate(v1Plan)
            }
            assertEquals(2, db2.query("PRAGMA user_version").singleOrNull()?.int("user_version"))
        } finally {
            db2.close()
        }
    }

    @Test
    fun `mid-migration error rolls back failing step and leaves user_version at last committed version`() = runTest {
        val db = newDb("rollback.db")
        db.open()
        try {
            val failingPlan = migrations {
                version(1) {
                    execute("CREATE TABLE accounts (id INTEGER PRIMARY KEY, balance INTEGER NOT NULL)")
                    execute("INSERT INTO accounts (id, balance) VALUES (?, ?)", 1L, 100L)
                }
                version(2) {
                    execute("CREATE TABLE temp_should_rollback (id INTEGER PRIMARY KEY)")
                    execute("UPDATE accounts SET balance = ? WHERE id = ?", 999L, 1L)
                    // Duplicate PK triggers ConstraintViolationException mid-v2
                    execute("INSERT INTO accounts (id, balance) VALUES (?, ?)", 1L, 200L)
                }
                version(3) {
                    execute("CREATE TABLE should_never_run (id INTEGER PRIMARY KEY)")
                }
            }

            assertFailsWith<ConstraintViolationException> {
                db.migrate(failingPlan)
            }

            assertEquals(1, db.query("PRAGMA user_version").singleOrNull()?.int("user_version"))
            assertEquals(100L, db.query("SELECT balance FROM accounts WHERE id = ?", 1L).singleOrNull()?.long("balance"))
            val tables = db.query("SELECT name FROM sqlite_master WHERE type = 'table'").toList().map { it.string("name") }
            assertEquals(listOf("accounts"), tables)
        } finally {
            db.close()
        }
    }

    @Test
    fun `migrate cannot be called inside transaction or readTransaction`() = runTest {
        val db = newDb("in-tx.db")
        db.open()
        try {
            val plan = migrations {
                version(1) { execute("CREATE TABLE t (id INTEGER PRIMARY KEY)") }
            }
            assertFailsWith<TransactionFailureException> {
                db.transaction { db.migrate(plan) }
            }
            assertFailsWith<TransactionFailureException> {
                db.readTransaction { db.migrate(plan) }
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun `empirical proof PRAGMA foreign_keys OFF is a no-op inside a transaction`() = runTest {
        val db = newDb("fk-noop.db")
        db.open()
        try {
            val fkInsideTx = db.transaction {
                db.runOnWriterForTest { conn, _ ->
                    conn.createStatement().use { it.execute("PRAGMA foreign_keys = OFF") }
                }
                db.query("PRAGMA foreign_keys").singleOrNull()?.int("foreign_keys")
            }
            assertEquals(1, fkInsideTx, "SQLite ignores PRAGMA foreign_keys = OFF inside a transaction")
        } finally {
            db.close()
        }
    }

    @Test
    fun `rebuild-table migration preserves data indexes and foreign keys with PRAGMA foreign_key_check`() = runTest {
        val db = newDb("rebuild.db")
        db.open()
        try {
            val v1 = migrations {
                version(1) {
                    execute(
                        """
                        CREATE TABLE parents (
                            id INTEGER PRIMARY KEY,
                            code TEXT NOT NULL
                        )
                        """.trimIndent(),
                    )
                    execute("CREATE UNIQUE INDEX idx_parents_code ON parents(code)")
                    execute(
                        """
                        CREATE TABLE children (
                            id INTEGER PRIMARY KEY,
                            parent_id INTEGER NOT NULL REFERENCES parents(id) ON DELETE RESTRICT,
                            label TEXT NOT NULL
                        )
                        """.trimIndent(),
                    )
                    execute("INSERT INTO parents (id, code) VALUES (?, ?)", 1L, "P1")
                    execute("INSERT INTO parents (id, code) VALUES (?, ?)", 2L, "P2")
                    execute("INSERT INTO children (id, parent_id, label) VALUES (?, ?, ?)", 10L, 1L, "child-a")
                    execute("INSERT INTO children (id, parent_id, label) VALUES (?, ?, ?)", 20L, 2L, "child-b")
                }
            }
            db.migrate(v1)

            // v2 rebuilds `parents` to add a NOT NULL column with CHECK constraint and change column layout
            // while `children` references `parents(id)` via FOREIGN KEY.
            val v2 = migrations {
                version(1) {
                    execute("CREATE TABLE parents (id INTEGER PRIMARY KEY, code TEXT NOT NULL)")
                }
                version(2, disableForeignKeys = true) {
                    // Verify foreign_keys is actually OFF outside the tx during rebuild
                    assertEquals(0, query("PRAGMA foreign_keys").singleOrNull()?.int("foreign_keys"))
                    execute(
                        """
                        CREATE TABLE parents_new (
                            id INTEGER PRIMARY KEY,
                            code TEXT NOT NULL,
                            tier INTEGER NOT NULL CHECK (tier >= 1)
                        )
                        """.trimIndent(),
                    )
                    execute("INSERT INTO parents_new (id, code, tier) SELECT id, code, 1 FROM parents")
                    execute("DROP TABLE parents")
                    execute("ALTER TABLE parents_new RENAME TO parents")
                    execute("CREATE UNIQUE INDEX idx_parents_code ON parents(code)")
                }
            }

            val report = db.migrate(v2)
            assertEquals(MigrationReport(previousVersion = 1, currentVersion = 2, appliedVersions = listOf(2)), report)

            // 1. Data preserved
            val parents = db.query("SELECT id, code, tier FROM parents ORDER BY id ASC").toList()
            assertEquals(2, parents.size)
            assertEquals("P1", parents[0].string("code"))
            assertEquals(1, parents[0].int("tier"))
            val children = db.query("SELECT id, parent_id, label FROM children ORDER BY id ASC").toList()
            assertEquals(listOf("child-a", "child-b"), children.map { it.string("label") })

            // 2. Unique index preserved
            val indexes = db.query("PRAGMA index_list('parents')").toList().map { it.string("name") }
            assertTrue("idx_parents_code" in indexes)
            assertFailsWith<ConstraintViolationException> {
                db.execute("INSERT INTO parents (id, code, tier) VALUES (?, ?, ?)", 3L, "P1", 1)
            }

            // 3. Foreign keys re-enabled after migrate and enforced on child table
            val fkAfter = db.runOnWriterForTest { c, _ ->
                c.createStatement().use { st -> st.executeQuery("PRAGMA foreign_keys").use { rs -> rs.next(); rs.getInt(1) } }
            }
            assertEquals(1, fkAfter)
            val fkViolations = db.query("PRAGMA foreign_key_check").toList()
            assertTrue(fkViolations.isEmpty())
            assertFailsWith<ConstraintViolationException> {
                db.execute("INSERT INTO children (id, parent_id, label) VALUES (?, ?, ?)", 30L, 999L, "orphan")
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun `rebuild-table migration rolls back when PRAGMA foreign_key_check detects orphan rows`() = runTest {
        val db = newDb("rebuild-fk-fail.db")
        db.open()
        try {
            val v1 = migrations {
                version(1) {
                    execute("CREATE TABLE parents (id INTEGER PRIMARY KEY, code TEXT NOT NULL)")
                    execute("CREATE TABLE children (id INTEGER PRIMARY KEY, parent_id INTEGER NOT NULL REFERENCES parents(id))")
                    execute("INSERT INTO parents (id, code) VALUES (?, ?)", 1L, "P1")
                    execute("INSERT INTO parents (id, code) VALUES (?, ?)", 2L, "P2")
                    execute("INSERT INTO children (id, parent_id) VALUES (?, ?)", 10L, 2L)
                }
            }
            db.migrate(v1)

            // Buggy rebuild drops parent id=2 even though child id=10 references it
            val brokenV2 = migrations {
                version(1) { execute("SELECT 1") }
                version(2, disableForeignKeys = true) {
                    execute("CREATE TABLE parents_new (id INTEGER PRIMARY KEY, code TEXT NOT NULL)")
                    execute("INSERT INTO parents_new (id, code) SELECT id, code FROM parents WHERE id = 1")
                    execute("DROP TABLE parents")
                    execute("ALTER TABLE parents_new RENAME TO parents")
                }
            }

            val ex = assertFailsWith<MigrationException> {
                db.migrate(brokenV2)
            }
            assertTrue(ex.message!!.contains("foreign_key_check"))

            // Version unchanged, parent id=2 restored by rollback, and foreign_keys re-enabled!
            assertEquals(1, db.query("PRAGMA user_version").singleOrNull()?.int("user_version"))
            assertEquals(2L, db.query("SELECT COUNT(*) AS c FROM parents").singleOrNull()?.long("c"))
            val fkAfter = db.runOnWriterForTest { c, _ ->
                c.createStatement().use { st -> st.executeQuery("PRAGMA foreign_keys").use { rs -> rs.next(); rs.getInt(1) } }
            }
            assertEquals(1, fkAfter)
        } finally {
            db.close()
        }
    }

    @Test
    fun `migrate serializes against a waiting concurrent writer without interleaving`() = runTest {
        val db = newDb("concurrent-migrate.db")
        db.open()
        try {
            val inMigration = CompletableDeferred<Unit>()
            val releaseMigration = CompletableDeferred<Unit>()

            val ItemsTable = object : Table("items") {
                val id by long().primaryKey()
                val name by text()
                val versionTag by text("version_tag")
            }

            val plan = migrations {
                version(1) {
                    execute("CREATE TABLE items (id INTEGER PRIMARY KEY, name TEXT NOT NULL)")
                    inMigration.complete(Unit)
                    releaseMigration.await()
                }
                version(2) {
                    execute("ALTER TABLE items ADD COLUMN version_tag TEXT NOT NULL DEFAULT 'v2'")
                }
            }

            val items = db.table(ItemsTable)

            coroutineScope {
                val migrateJob = async(Dispatchers.Default) {
                    db.migrate(plan)
                }
                inMigration.await()

                // Writer starts while migration is still mid-v1; must queue behind the whole migrate()
                val writerJob = async(Dispatchers.Default) {
                    items.insert {
                        this[ItemsTable.id] = 1L
                        this[ItemsTable.name] = "after-migrate"
                        this[ItemsTable.versionTag] = "v2-written"
                    }
                }

                releaseMigration.complete(Unit)
                val report = migrateJob.await()
                val inserted = writerJob.await()

                assertEquals(listOf(1, 2), report.appliedVersions)
                assertEquals(1, inserted)
            }

            val saved = items.select { where { ItemsTable.id eq 1L } }.singleOrNull()
            assertEquals("v2-written", saved?.get(ItemsTable.versionTag))
        } finally {
            db.close()
        }
    }

    @Test
    fun `P2 - slow migration step exceeding transactionTimeout succeeds under migrationTimeout per step`() = runRealTimeTest {
        assertEquals(5.minutes, ExecutionConfig().migrationTimeout)
        assertFailsWith<IllegalArgumentException> {
            ExecutionConfig(migrationTimeout = (-1).milliseconds)
        }

        val db = database {
            sqlite(tempDir.resolve("p2_migration_succeeds.db"))
            execution {
                transactionTimeout = 80.milliseconds
                migrationTimeout = 5.seconds
            }
        }
        db.open()
        try {
            val plan = migrations {
                version(1) {
                    delay(120.milliseconds)
                    execute("CREATE TABLE step_one (id INTEGER PRIMARY KEY)")
                }
                version(2) {
                    delay(120.milliseconds)
                    execute("CREATE TABLE step_two (id INTEGER PRIMARY KEY)")
                }
            }

            val report = db.migrate(plan)
            assertEquals(MigrationReport(0, 2, listOf(1, 2)), report)
            assertEquals(2, db.query("PRAGMA user_version").singleOrNull()?.int("user_version"))
        } finally {
            db.close()
        }
    }

    @Test
    fun `P2 - migration step exceeding timeout fails with TransactionTimeoutException, poisons tx, rolls back user_version, restores foreign_keys ON, and next write works`() = runRealTimeTest {
        val db = database {
            sqlite(tempDir.resolve("p2_migration_timeout.db"))
            execution {
                transactionTimeout = 5.seconds
                migrationTimeout = 5.seconds
            }
        }
        db.open()
        try {
            assertFailsWith<IllegalArgumentException> {
                db.migrate(migrations {}, timeout = (-1).milliseconds)
            }

            var nonCancellablePoisonError: Throwable? = null
            val plan = migrations {
                version(1, disableForeignKeys = true) {
                    execute("CREATE TABLE should_rollback (id INTEGER PRIMARY KEY)")
                    try {
                        delay(5.seconds)
                    } finally {
                        withContext(NonCancellable) {
                            try {
                                execute("CREATE TABLE must_not_run_after_timeout (id INTEGER PRIMARY KEY)")
                            } catch (t: Throwable) {
                                nonCancellablePoisonError = t
                            }
                        }
                    }
                }
            }

            assertFailsWith<TransactionTimeoutException> {
                db.migrate(plan, timeout = 80.milliseconds)
            }

            assertTrue(
                nonCancellablePoisonError is TransactionFailureException,
                "Timed-out migration tx must be poisoned against post-timeout writes, got $nonCancellablePoisonError",
            )
            assertEquals(0, db.query("PRAGMA user_version").singleOrNull()?.int("user_version"))
            val tables = db.query("SELECT name FROM sqlite_master WHERE type = 'table'").toList()
            assertTrue(tables.isEmpty(), "Timed-out migration DDL must roll back")

            val fkAfter = db.runOnWriterForTest { c, _ ->
                c.createStatement().use { st -> st.executeQuery("PRAGMA foreign_keys").use { rs -> rs.next(); rs.getInt(1) } }
            }
            assertEquals(1, fkAfter, "PRAGMA foreign_keys = ON must be restored after migration timeout")

            // Next write succeeds cleanly
            db.execute("CREATE TABLE healthy_after (id INTEGER PRIMARY KEY)")
            db.execute("INSERT INTO healthy_after (id) VALUES (?)", 42L)
            assertEquals(1L, db.query("SELECT COUNT(*) AS c FROM healthy_after").singleOrNull()?.long("c"))
            assertEquals(0, db.activeOperations)
            assertFalse(db.isWriterLocked)

            // Duration.ZERO disables per-step timeout
            val zeroTimeoutPlan = migrations {
                version(1) {
                    delay(20.milliseconds)
                    execute("CREATE TABLE zero_timeout_ok (id INTEGER PRIMARY KEY)")
                }
            }
            val zeroReport = db.migrate(zeroTimeoutPlan, timeout = Duration.ZERO)
            assertEquals(MigrationReport(0, 1, listOf(1)), zeroReport)
        } finally {
            db.close()
        }
    }
}
