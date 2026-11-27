package elydabs.runtime

import elydabs.query.AffectedRowsMismatchException
import elydabs.query.CommitOutcomeUncertainException
import elydabs.query.DatabaseClosedException
import elydabs.query.LockTimeoutException
import elydabs.query.TransactionFailureException
import elydabs.query.eq
import elydabs.query.requireAffectedRows
import elydabs.schema.Table
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.sql.DriverManager
import java.sql.SQLException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class TransactionTest {

    object Items : Table("items") {
        val id by int().primaryKey()
        val label by text()
    }

    @Test
    fun `commits on success, rolls back on exception, cancellation, or requireAffectedRows, and restores connection state`(@TempDir tempDir: Path) = runRealTimeTest {
        val db = database { sqlite(tempDir.resolve("tx_basic.db")) }
        db.open()
        try {
            val items = db.table(Items)
            items.createIfAbsent()

            // 1. Successful commit
            db.transaction {
                items.insert { this[Items.id] = 1; this[Items.label] = "committed" }
                items.update {
                    set(Items.label, "updated")
                    where { Items.id eq 1 }
                }.requireAffectedRows(1)
            }
            assertEquals("updated", items.select { where { Items.id eq 1 } }.singleOrNull()?.get(Items.label))

            // 2. Rollback when 2nd operation fails (requireAffectedRows mismatch)
            assertFailsWith<AffectedRowsMismatchException> {
                db.transaction {
                    items.insert { this[Items.id] = 2; this[Items.label] = "should-rollback" }
                    items.update {
                        set(Items.label, "missing")
                        where { Items.id eq 999 }
                    }.requireAffectedRows(1)
                }
            }
            assertEquals(1L, items.select().count())

            // 3. Rollback on mid-transaction cancellation
            val entered = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            var txError: Throwable? = null
            val job = launch {
                try {
                    db.transaction {
                        items.insert { this[Items.id] = 3; this[Items.label] = "cancelled" }
                        entered.complete(Unit)
                        gate.await()
                    }
                } catch (e: Throwable) {
                    txError = e
                    throw e
                }
            }
            entered.await()
            job.cancelAndJoin()
            assertTrue(txError is CancellationException, "Expected CancellationException, got $txError")
            assertEquals(1L, items.select().count())

            // 4. Connection state restored: subsequent autocommit write succeeds and no permits leaked
            items.insert { this[Items.id] = 4; this[Items.label] = "autocommit-ok" }
            assertEquals(2L, items.select().count())
            assertEquals(0, db.activeOperations)
            assertFalse(db.isWriterLocked)
            assertEquals(3, db.availableReaderPermits)
        } finally {
            db.close()
        }
    }

    @Test
    fun `rejects nested transactions on same DB and concurrent child coroutines on same transaction`(@TempDir tempDir: Path) = runRealTimeTest {
        val db = database { sqlite(tempDir.resolve("tx_guards.db")) }
        db.open()
        try {
            val items = db.table(Items)
            items.createIfAbsent()

            // Nested write tx on same DB fails immediately (no deadlock)
            db.transaction {
                assertFailsWith<TransactionFailureException> {
                    db.transaction { items.insert { this[Items.id] = 1; this[Items.label] = "nested" } }
                }
                assertFailsWith<TransactionFailureException> {
                    db.readTransaction { items.select().toList() }
                }
            }

            // Nested read tx on same DB fails immediately
            db.readTransaction {
                assertFailsWith<TransactionFailureException> {
                    db.readTransaction { items.select().toList() }
                }
                assertFailsWith<TransactionFailureException> {
                    db.transaction { items.insert { this[Items.id] = 1; this[Items.label] = "nested" } }
                }
            }

            // Concurrent child coroutine sharing same transaction connection is rejected
            val child1Entered = CountDownLatch(1)
            val releaseChild1 = CountDownLatch(1)
            db.transaction {
                coroutineScope {
                    val c1 = async {
                        db.runOnWriterForTest { _, _ ->
                            child1Entered.countDown()
                            assertTrue(releaseChild1.await(5, TimeUnit.SECONDS))
                        }
                    }
                    assertTrue(child1Entered.await(5, TimeUnit.SECONDS))
                    assertFailsWith<TransactionFailureException> {
                        items.select().toList()
                    }
                    releaseChild1.countDown()
                    c1.await()
                }
            }

            assertEquals(0, db.activeOperations)
            assertFalse(db.isWriterLocked)
        } finally {
            db.close()
        }
    }

    @Test
    fun `queues second transaction until writer frees, enforces LockTimeout, and blocks external writers via BEGIN IMMEDIATE while WAL readers proceed`(@TempDir tempDir: Path) = runRealTimeTest {
        val dbPath = tempDir.resolve("tx_lanes.db")
        val db = database {
            sqlite(dbPath) {
                wal = true
                readers = 2
                busyTimeout = 100.milliseconds
            }
            execution { writeAcquireTimeout = 150.milliseconds }
        }
        db.open()
        try {
            val items = db.table(Items)
            items.createIfAbsent()
            items.insert { this[Items.id] = 1; this[Items.label] = "v1" }

            val tx1Started = CompletableDeferred<Unit>()
            val releaseTx1 = CompletableDeferred<Unit>()
            val tx1 = launch {
                db.transaction {
                    // Even with only a SELECT (no write yet), BEGIN IMMEDIATE holds the RESERVED write lock!
                    assertEquals("v1", items.select { where { Items.id eq 1 } }.singleOrNull()?.get(Items.label))
                    tx1Started.complete(Unit)
                    releaseTx1.await()
                    items.update { set(Items.label, "v2"); where { Items.id eq 1 } }.requireAffectedRows(1)
                }
            }
            tx1Started.await()

            // 1. WAL readers still run concurrently while write transaction is open and see pre-commit v1
            assertEquals("v1", items.select { where { Items.id eq 1 } }.singleOrNull()?.get(Items.label))

            // 2. External JDBC connection attempting to write gets SQLITE_BUSY (BEGIN IMMEDIATE proven!)
            DriverManager.getConnection("jdbc:sqlite:${dbPath.toAbsolutePath()}").use { ext ->
                ext.createStatement().use { it.execute("PRAGMA busy_timeout = 50") }
                val extErr = assertFailsWith<SQLException> {
                    ext.createStatement().use { it.executeUpdate("""INSERT INTO "items" ("id", "label") VALUES (99, 'ext')""") }
                }
                assertEquals(5, extErr.errorCode and 0xFF)
            }

            // 3. Another transaction waiting past writeAcquireTimeout fails with LockTimeoutException
            assertFailsWith<LockTimeoutException> {
                db.transaction { items.insert { this[Items.id] = 2; this[Items.label] = "timeout" } }
            }

            // 4. Second transaction that waits while tx1 releases succeeds after tx1 commits
            val tx2Started = CompletableDeferred<Unit>()
            val tx2 = async {
                tx2Started.complete(Unit)
                db.transaction {
                    val cur = items.select { where { Items.id eq 1 } }.singleOrNull()?.get(Items.label)
                    items.update { set(Items.label, "$cur->v3"); where { Items.id eq 1 } }.requireAffectedRows(1)
                }
            }
            tx2Started.await()
            releaseTx1.complete(Unit)
            tx1.join()
            tx2.await()

            assertEquals("v2->v3", items.select { where { Items.id eq 1 } }.singleOrNull()?.get(Items.label))
            assertEquals(0, db.activeOperations)
            assertFalse(db.isWriterLocked)
            assertEquals(2, db.availableReaderPermits)
        } finally {
            db.close()
        }
    }

    @Test
    fun `readTransaction holds consistent WAL snapshot across concurrent writer commits and rejects writes`(@TempDir tempDir: Path) = runRealTimeTest {
        val db = database {
            sqlite(tempDir.resolve("tx_read_snapshot.db")) {
                wal = true
                readers = 2
            }
        }
        db.open()
        try {
            val items = db.table(Items)
            items.createIfAbsent()
            items.insert { this[Items.id] = 1; this[Items.label] = "before" }

            val snapshotPinned = CompletableDeferred<Unit>()
            val writerCommitted = CompletableDeferred<Unit>()

            val readerJob = async {
                db.readTransaction {
                    // Reject writes inside readTransaction
                    assertFailsWith<TransactionFailureException> {
                        items.insert { this[Items.id] = 2; this[Items.label] = "nope" }
                    }
                    assertFailsWith<TransactionFailureException> {
                        db.execute("""INSERT INTO "items" ("id", "label") VALUES (?, ?)""", 2, "nope")
                    }

                    val firstRead = items.select { where { Items.id eq 1 } }.singleOrNull()?.get(Items.label)
                    snapshotPinned.complete(Unit)
                    writerCommitted.await()

                    // Must STILL see "before" (snapshot isolation) even though writer committed "after"!
                    val secondRead = items.select { where { Items.id eq 1 } }.singleOrNull()?.get(Items.label)
                    firstRead to secondRead
                }
            }

            snapshotPinned.await()
            db.transaction {
                items.update { set(Items.label, "after"); where { Items.id eq 1 } }.requireAffectedRows(1)
            }
            writerCommitted.complete(Unit)

            val (first, second) = readerJob.await()
            assertEquals("before", first)
            assertEquals("before", second)

            // Fresh read after readTransaction sees "after"
            assertEquals("after", items.select { where { Items.id eq 1 } }.singleOrNull()?.get(Items.label))
            assertEquals(0, db.activeOperations)
            assertEquals(2, db.availableReaderPermits)
        } finally {
            db.close()
        }
    }

    @Test
    fun `COMMIT failure via PRAGMA defer_foreign_keys throws CommitOutcomeUncertainException, rolls back, and leaves connection clean`(@TempDir tempDir: Path) = runRealTimeTest {
        val db = database { sqlite(tempDir.resolve("tx_defer_fk.db")) }
        db.open()
        try {
            db.execute("CREATE TABLE parents (id INTEGER PRIMARY KEY)")
            db.execute("CREATE TABLE children (id INTEGER PRIMARY KEY, parent_id INTEGER NOT NULL REFERENCES parents(id))")

            val ex = assertFailsWith<CommitOutcomeUncertainException> {
                db.transaction {
                    // Defer FK checking until COMMIT so INSERT succeeds inside block and COMMIT itself fails!
                    db.execute("PRAGMA defer_foreign_keys = ON")
                    db.execute("INSERT INTO children (id, parent_id) VALUES (?, ?)", 1, 999)
                }
            }
            assertNotNull(ex.cause)
            assertEquals(19, (ex.vendorCode ?: 0) and 0xFF) // SQLITE_CONSTRAINT at COMMIT

            // Transaction must have been rolled back and autoCommit restored so next write works cleanly
            assertEquals(0L, db.query("SELECT COUNT(*) AS c FROM children").map { it.long("c") }.singleOrNull())
            db.execute("INSERT INTO parents (id) VALUES (?)", 10)
            db.execute("INSERT INTO children (id, parent_id) VALUES (?, ?)", 1, 10)
            assertEquals(1L, db.query("SELECT COUNT(*) AS c FROM children").map { it.long("c") }.singleOrNull())
            assertEquals(0, db.activeOperations)
            assertFalse(db.isWriterLocked)
        } finally {
            db.close()
        }
    }

    @Test
    fun `allows cross-database nested transactions (non-atomic) and drains active transaction on close`(@TempDir tempDir: Path) = runRealTimeTest {
        val db1 = database { sqlite(tempDir.resolve("cross1.db")); execution { closeTimeout = 3.seconds } }
        val db2 = database { sqlite(tempDir.resolve("cross2.db")) }
        db1.open()
        db2.open()
        try {
            val items1 = db1.table(Items)
            val items2 = db2.table(Items)
            items1.createIfAbsent()
            items2.createIfAbsent()

            // Cross-DB: db2 commits, then db1 throws -> db1 rolls back, db2 stays committed (non-atomic)
            assertFailsWith<IllegalStateException> {
                db1.transaction {
                    items1.insert { this[Items.id] = 1; this[Items.label] = "db1-rolled-back" }
                    db2.transaction {
                        items2.insert { this[Items.id] = 1; this[Items.label] = "db2-committed" }
                    }
                    throw IllegalStateException("fail db1 after db2 commit")
                }
            }
            assertEquals(0L, items1.select().count())
            assertEquals(1L, items2.select().count())

            // close() during active transaction drains it per ADR-0005
            val txEntered = CompletableDeferred<Unit>()
            val releaseTx = CompletableDeferred<Unit>()
            val txJob = launch {
                db1.transaction {
                    items1.insert { this[Items.id] = 2; this[Items.label] = "drained" }
                    txEntered.complete(Unit)
                    releaseTx.await()
                }
            }
            txEntered.await()

            val closeJob = launch { db1.close() }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (db1.state == DatabaseState.OPEN && System.nanoTime() < deadline) {
                Thread.yield()
            }
            assertEquals(DatabaseState.CLOSING, db1.state)
            assertFailsWith<DatabaseClosedException> { db1.transaction { } }

            releaseTx.complete(Unit)
            txJob.join()
            closeJob.join()
            assertEquals(DatabaseState.CLOSED, db1.state)
            assertEquals(0, db1.activeOperations)
        } finally {
            db1.close()
            db2.close()
        }
    }
}
