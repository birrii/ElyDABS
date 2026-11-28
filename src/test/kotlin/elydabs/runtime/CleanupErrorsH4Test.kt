package elydabs.runtime

import elydabs.query.CommitOutcomeUncertainException
import elydabs.query.ConnectionFailureException
import elydabs.query.DatabaseClosedException
import elydabs.query.QueryFailureException
import elydabs.query.TransactionFailureException
import elydabs.query.eq
import elydabs.schema.Table
import kotlinx.coroutines.flow.toList
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.sql.Connection
import java.sql.SQLException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CleanupErrorsH4Test {

    object Items : Table("items") {
        val id by int().primaryKey()
        val label by text()
    }

    @Test
    fun `H4 - transaction cleanup failure replaces dirty writer connection so subsequent writes succeed`(@TempDir tempDir: Path) = runRealTimeTest {
        val db = database { sqlite(tempDir.resolve("h4_tx_cleanup.db")) }
        db.open()
        try {
            val items = db.table(Items)
            items.createIfAbsent()

            val ex = assertFailsWith<CommitOutcomeUncertainException> {
                db.transaction {
                    items.insert { this[Items.id] = 1; this[Items.label] = "before-close" }
                    db.runOnWriterForTest { conn, _ -> conn.close() }
                }
            }
            assertTrue(ex.suppressedExceptions.isNotEmpty(), "Cleanup error must be attached as suppressed, not swallowed")

            // Dirty closed connection must NOT be returned to writer lane: next transaction succeeds cleanly
            db.transaction {
                items.insert { this[Items.id] = 2; this[Items.label] = "healed" }
            }
            assertEquals(1L, items.select().count())
            assertEquals("healed", items.select { where { Items.id eq 2 } }.singleOrNull()?.get(Items.label))
            assertEquals(0, db.activeOperations)
            assertFalse(db.isWriterLocked)
        } finally {
            db.close()
        }
    }

    @Test
    fun `H4 - readTransaction cleanup failure surfaces error instead of returning silently and replaces dirty reader connection`(@TempDir tempDir: Path) = runRealTimeTest {
        val db = database {
            sqlite(tempDir.resolve("h4_read_tx_cleanup.db")) {
                wal = true
                readers = 1
            }
        }
        db.open()
        try {
            val items = db.table(Items)
            items.createIfAbsent()
            items.insert { this[Items.id] = 1; this[Items.label] = "seed" }

            assertFailsWith<TransactionFailureException> {
                db.readTransaction {
                    assertEquals(1L, items.select().count())
                    db.runOnReaderForTest { conn, _ -> conn.close() }
                    "should-not-succeed"
                }
            }

            // Reader lane must now hold a fresh healthy connection (permit not leaked, read succeeds)
            assertEquals(1, db.availableReaderPermits)
            assertEquals("seed", db.readTransaction {
                items.select { where { Items.id eq 1 } }.singleOrNull()?.get(Items.label)
            })
            assertEquals(0, db.activeOperations)
        } finally {
            db.close()
        }
    }

    @Test
    fun `H4 - wal false PRAGMA query_only OFF cleanup failure surfaces error and heals writer connection`(@TempDir tempDir: Path) = runRealTimeTest {
        val db = database {
            sqlite(tempDir.resolve("h4_query_only_cleanup.db")) { wal = false }
        }
        db.open()
        try {
            val items = db.table(Items)
            items.createIfAbsent()

            assertFailsWith<ConnectionFailureException> {
                db.runOnReaderForTest { conn, _ ->
                    // wal = false: PRAGMA query_only = ON was set; closing conn makes PRAGMA query_only = OFF fail in finally
                    conn.close()
                }
            }

            // Subsequent write must succeed (fresh writable connection with query_only = OFF)
            items.insert { this[Items.id] = 1; this[Items.label] = "writable-again" }
            assertEquals("writable-again", items.select { where { Items.id eq 1 } }.singleOrNull()?.get(Items.label))
            assertEquals(0, db.activeOperations)
            assertFalse(db.isWriterLocked)
        } finally {
            db.close()
        }
    }

    @Test
    fun `H4 - asFlow cleanup failure surfaces ConnectionFailureException and heals connection on wal true and wal false`(@TempDir tempDir: Path) = runRealTimeTest {
        for (useWal in listOf(true, false)) {
            val db = database {
                sqlite(tempDir.resolve("h4_flow_cleanup_$useWal.db")) {
                    wal = useWal
                    if (useWal) readers = 1
                }
            }
            lateinit var capturedConn: Connection
            val openCount = AtomicInteger(0)
            db.openInternal { conn ->
                val n = openCount.incrementAndGet()
                // In wal=true: connection 1 is writer, connection 2 is the single reader.
                // In wal=false: connection 1 is the single connection.
                if ((useWal && n == 2) || (!useWal && n == 1)) {
                    capturedConn = conn
                }
            }
            try {
                val items = db.table(Items)
                items.createIfAbsent()
                // Seed > AS_FLOW_BATCH_SIZE (256) rows so the streaming cursor remains open across batch boundaries
                val seedCount = 300
                items.insertAll((1..seedCount).toList()) { id ->
                    this[Items.id] = id
                    this[Items.label] = "row$id"
                }

                val qEx = assertFailsWith<QueryFailureException> {
                    items.select().asFlow().collect {
                        capturedConn.close()
                    }
                }
                if (!useWal) {
                    assertTrue(qEx.suppressedExceptions.isNotEmpty(), "PRAGMA query_only = OFF cleanup error must be attached as suppressed")
                }

                // Lane must hold a healthy replacement connection
                val rows = items.select().asFlow().toList()
                assertEquals(seedCount, rows.size)
                assertEquals("row1", rows.first()[Items.label])
                items.insert { this[Items.id] = seedCount + 1; this[Items.label] = "after-flow-heal" }
                assertEquals((seedCount + 1).toLong(), items.select().count())
                assertEquals(0, db.activeOperations)
            } finally {
                db.close()
            }
        }
    }

    @Test
    fun `H4 - migrate with disableForeignKeys replaces dirty connection on cleanup failure and preserves PRAGMA foreign_keys ON`(@TempDir tempDir: Path) = runRealTimeTest {
        val db = database { sqlite(tempDir.resolve("h4_migrate_cleanup.db")) }
        db.open()
        try {
            val plan = migrations {
                version(1, disableForeignKeys = true) {
                    execute("CREATE TABLE parents (id INTEGER PRIMARY KEY)")
                    db.runOnWriterForTest { conn, _ -> conn.close() }
                }
            }

            val ex = assertFailsWith<TransactionFailureException> {
                db.migrate(plan)
            }
            assertTrue(ex.suppressedExceptions.isNotEmpty(), "Cleanup errors must be attached as suppressed")

            // Replacement writer connection must have PRAGMA foreign_keys = ON and autoCommit = true
            val fkEnabled = db.query("PRAGMA foreign_keys").map { it.int("foreign_keys") }.singleOrNull()
            assertEquals(1, fkEnabled)
            db.execute("CREATE TABLE ok_after (id INTEGER PRIMARY KEY)")
            assertEquals(0, db.activeOperations)
            assertFalse(db.isWriterLocked)
        } finally {
            db.close()
        }
    }

    @Test
    fun `H4 - when connection reopen fails Database transitions to CLOSED instead of leaving broken lane`(@TempDir tempDir: Path) = runRealTimeTest {
        val db = database {
            sqlite(tempDir.resolve("h4_reopen_fails.db")) {
                wal = true
                readers = 1
            }
        }
        val opens = AtomicInteger(0)
        db.openInternal { _ ->
            if (opens.incrementAndGet() > 2) {
                throw SQLException("simulated driver reopen failure")
            }
        }
        try {
            val items = db.table(Items)
            items.createIfAbsent()

            assertFailsWith<ConnectionFailureException> {
                db.readTransaction {
                    db.runOnReaderForTest { conn, _ -> conn.close() }
                }
            }
            assertEquals(DatabaseState.CLOSED, db.state)
            assertFailsWith<DatabaseClosedException> {
                items.select().toList()
            }
        } finally {
            db.close()
        }
    }
}
