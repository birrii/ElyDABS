package elydabs.runtime

import elydabs.query.AffectedRowsMismatchException
import elydabs.query.CommitOutcomeUncertainException
import elydabs.query.DatabaseClosedException
import elydabs.query.LockTimeoutException
import elydabs.query.QueryFailureException
import elydabs.query.TransactionFailureException
import elydabs.query.TransactionTimeoutException
import elydabs.query.eq
import elydabs.query.requireAffectedRows
import elydabs.schema.Table
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.io.TempDir
import org.sqlite.Function
import org.sqlite.SQLiteCommitListener
import org.sqlite.SQLiteConnection
import java.nio.file.Path
import java.sql.DriverManager
import java.sql.SQLException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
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
                    db.runOnWriterForTest { conn, _ ->
                        conn.createStatement().use { it.execute("PRAGMA defer_foreign_keys = ON") }
                    }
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

    @Test
    fun `using retained TransactionContext after transaction or readTransaction exits throws TransactionFailureException and keeps connections clean`(@TempDir tempDir: Path) = runRealTimeTest {
        val db = database {
            sqlite(tempDir.resolve("stale_tx_ctx.db")) {
                wal = true
                readers = 2
            }
        }
        db.open()
        try {
            val items = db.table(Items)
            items.createIfAbsent()
            items.insert { this[Items.id] = 1; this[Items.label] = "seed" }

            val outerScope = this

            suspend fun assertStaleContextRejected(staleCtx: CoroutineContext) {
                withContext(staleCtx) {
                    val sErr = assertFailsWith<TransactionFailureException> { items.select().toList() }
                    assertTrue(sErr.message?.contains("no longer active") == true, "Unexpected message: ${sErr.message}")
                    val iErr = assertFailsWith<TransactionFailureException> {
                        items.insert { this[Items.id] = 999; this[Items.label] = "stale" }
                    }
                    assertTrue(iErr.message?.contains("no longer active") == true, "Unexpected message: ${iErr.message}")
                    val qErr = assertFailsWith<TransactionFailureException> {
                        db.query("""SELECT "id" FROM "items"""").toList()
                    }
                    assertTrue(qErr.message?.contains("no longer active") == true, "Unexpected message: ${qErr.message}")
                    val eErr = assertFailsWith<TransactionFailureException> {
                        db.execute("""INSERT INTO "items" ("id", "label") VALUES (998, 'stale')""")
                    }
                    assertTrue(eErr.message?.contains("no longer active") == true, "Unexpected message: ${eErr.message}")
                    val txErr = assertFailsWith<TransactionFailureException> {
                        db.transaction { items.insert { this[Items.id] = 997; this[Items.label] = "stale" } }
                    }
                    assertTrue(txErr.message?.contains("no longer active") == true, "Unexpected message: ${txErr.message}")
                    val rtxErr = assertFailsWith<TransactionFailureException> {
                        db.readTransaction { items.select().toList() }
                    }
                    assertTrue(rtxErr.message?.contains("no longer active") == true, "Unexpected message: ${rtxErr.message}")
                }
            }

            // 1. Escaped coroutine launched on outer scope while inside committed db.transaction
            val txEndedGate = CompletableDeferred<Unit>()
            val escapedFromCommitStarted = CompletableDeferred<Unit>()
            lateinit var escapedFromCommitJob: kotlinx.coroutines.Job
            lateinit var capturedWriteTxCtx: CoroutineContext
            db.transaction {
                capturedWriteTxCtx = currentCoroutineContext()[TransactionContext]!!
                escapedFromCommitJob = outerScope.launch(capturedWriteTxCtx) {
                    escapedFromCommitStarted.complete(Unit)
                    txEndedGate.await()
                    assertFailsWith<TransactionFailureException> {
                        items.insert { this[Items.id] = 2; this[Items.label] = "escaped-after-commit" }
                    }
                }
                escapedFromCommitStarted.await()
                items.insert { this[Items.id] = 10; this[Items.label] = "committed" }
            }
            txEndedGate.complete(Unit)
            escapedFromCommitJob.join()
            assertStaleContextRejected(capturedWriteTxCtx)

            // 2. Retained context after rolled-back db.transaction
            lateinit var capturedRollbackTxCtx: CoroutineContext
            assertFailsWith<IllegalStateException> {
                db.transaction {
                    capturedRollbackTxCtx = currentCoroutineContext()[TransactionContext]!!
                    items.insert { this[Items.id] = 11; this[Items.label] = "rolled-back" }
                    throw IllegalStateException("force rollback")
                }
            }
            assertStaleContextRejected(capturedRollbackTxCtx)

            // 3. Escaped coroutine + retained context after db.readTransaction completes and after error
            val readEndedGate = CompletableDeferred<Unit>()
            val escapedFromReadStarted = CompletableDeferred<Unit>()
            lateinit var escapedFromReadJob: kotlinx.coroutines.Job
            lateinit var capturedReadTxCtx: CoroutineContext
            db.readTransaction {
                capturedReadTxCtx = currentCoroutineContext()[TransactionContext]!!
                escapedFromReadJob = outerScope.launch(capturedReadTxCtx) {
                    escapedFromReadStarted.complete(Unit)
                    readEndedGate.await()
                    assertFailsWith<TransactionFailureException> {
                        items.select().toList()
                    }
                }
                escapedFromReadStarted.await()
                assertEquals(2L, items.select().count())
            }
            readEndedGate.complete(Unit)
            escapedFromReadJob.join()
            assertStaleContextRejected(capturedReadTxCtx)

            lateinit var capturedFailedReadTxCtx: CoroutineContext
            assertFailsWith<IllegalStateException> {
                db.readTransaction {
                    capturedFailedReadTxCtx = currentCoroutineContext()[TransactionContext]!!
                    throw IllegalStateException("read tx aborted")
                }
            }
            assertStaleContextRejected(capturedFailedReadTxCtx)

            // 4. Escaped coroutine actively executing inside ActiveTransaction when block exits drains before commit/release
            val inFlightEntered = CountDownLatch(1)
            val allowInFlightFinish = CountDownLatch(1)
            lateinit var inFlightEscaped: kotlinx.coroutines.Job
            val txCompleted = CompletableDeferred<Unit>()
            val ownerTx = launch {
                db.transaction {
                    val txCtx = currentCoroutineContext()[TransactionContext]!!
                    inFlightEscaped = outerScope.launch(txCtx) {
                        db.runOnWriterForTest { conn, _ ->
                            inFlightEntered.countDown()
                            assertTrue(allowInFlightFinish.await(5, TimeUnit.SECONDS))
                            // Must still execute safely inside the transaction before commit/release
                            conn.createStatement().use { st ->
                                st.executeUpdate("""INSERT INTO "items" ("id", "label") VALUES (15, 'drained-before-commit')""")
                            }
                        }
                    }
                    assertTrue(inFlightEntered.await(5, TimeUnit.SECONDS))
                    // Owner block exits while escaped coroutine is still inside runOnWriterForTest
                }
                txCompleted.complete(Unit)
            }
            assertTrue(inFlightEntered.await(5, TimeUnit.SECONDS))
            allowInFlightFinish.countDown()
            ownerTx.join()
            txCompleted.await()
            inFlightEscaped.join()
            assertEquals("drained-before-commit", items.select { where { Items.id eq 15 } }.singleOrNull()?.get(Items.label))

            // 5. Returned connections remain clean and reusable
            assertEquals(0, db.activeOperations)
            assertFalse(db.isWriterLocked)
            assertEquals(2, db.availableReaderPermits)
            items.insert { this[Items.id] = 20; this[Items.label] = "post-stale-ok" }
            assertEquals(4L, items.select().count())
            db.transaction {
                items.insert { this[Items.id] = 21; this[Items.label] = "post-stale-tx-ok" }
            }
            assertEquals("post-stale-tx-ok", db.readTransaction {
                items.select { where { Items.id eq 21 } }.singleOrNull()?.get(Items.label)
            })
        } finally {
            db.close()
        }
    }

    @Test
    fun `H1 - queryTimeout on write inside transaction poisons ActiveTransaction so caught error cannot leak writes or commit`(@TempDir tempDir: Path) = runRealTimeTest {
        val db = database {
            sqlite(tempDir.resolve("h1_timeout_poison.db"))
            execution { queryTimeout = 100.milliseconds }
        }
        db.open()
        try {
            val items = db.table(Items)
            items.createIfAbsent()

            var subsequentWriteRejected = false
            var subsequentReadRejected = false
            val ex = assertFailsWith<TransactionFailureException> {
                db.transaction {
                    items.insert { this[Items.id] = 1; this[Items.label] = "before-timeout" }
                    assertFailsWith<QueryFailureException> {
                        db.execute(
                            "WITH RECURSIVE cnt(x) AS (SELECT 1 UNION ALL SELECT x + 1 FROM cnt WHERE x < 500000000) " +
                                """INSERT INTO "items" ("id", "label") SELECT 2, CAST(COUNT(*) AS TEXT) FROM cnt""",
                        )
                    }
                    // Subsequent ops inside the same block after timeout must fail with TransactionFailureException
                    try {
                        items.insert { this[Items.id] = 3; this[Items.label] = "must-not-autocommit" }
                    } catch (e: TransactionFailureException) {
                        subsequentWriteRejected = true
                    }
                    try {
                        items.select().toList()
                    } catch (e: TransactionFailureException) {
                        subsequentReadRejected = true
                    }
                    // Even if block returns normally after catching errors, commit() must be rejected!
                }
            }
            assertFalse(ex is CommitOutcomeUncertainException, "Poisoned tx must not attempt commit(), got: $ex")
            assertTrue(subsequentWriteRejected, "Subsequent write after mid-tx timeout should throw TransactionFailureException")
            assertTrue(subsequentReadRejected, "Subsequent read after mid-tx timeout should throw TransactionFailureException")

            // Nothing committed (neither row 1 nor row 3), and subsequent writes/tx work cleanly
            assertEquals(0L, items.select().count())
            db.transaction {
                items.insert { this[Items.id] = 10; this[Items.label] = "clean-after-poison" }
            }
            assertEquals(1L, items.select().count())
            assertEquals("clean-after-poison", items.select { where { Items.id eq 10 } }.singleOrNull()?.get(Items.label))
            assertEquals(0, db.activeOperations)
            assertFalse(db.isWriterLocked)
        } finally {
            db.close()
        }
    }

    @Test
    fun `H1 - mid-write cancellation inside transaction interrupts SQLite, poisons ActiveTransaction, rolls back, and leaves connection clean`(@TempDir tempDir: Path) = runRealTimeTest {
        val entered = CountDownLatch(1)
        val db = database {
            sqlite(tempDir.resolve("h1_cancel_poison.db"))
            execution { queryTimeout = 10.seconds }
        }
        db.openInternal { conn ->
            Function.create(conn, "SIGNAL_TX_WRITE", object : Function() {
                override fun xFunc() {
                    entered.countDown()
                    result(1)
                }
            })
        }
        try {
            val items = db.table(Items)
            items.createIfAbsent()

            var nonCancellableWriteRejected = false
            var cancelledWriteBlocked = false
            var txErr: Throwable? = null
            val job = launch {
                try {
                    db.transaction {
                        items.insert { this[Items.id] = 1; this[Items.label] = "before-cancel" }
                        try {
                            db.execute(
                                "WITH RECURSIVE cnt(x) AS (SELECT SIGNAL_TX_WRITE() UNION ALL SELECT x + 1 FROM cnt WHERE x < 500000000) " +
                                    """INSERT INTO "items" ("id", "label") SELECT 2, CAST(COUNT(*) AS TEXT) FROM cnt""",
                            )
                        } catch (_: Throwable) {
                            // Deliberately simulate user code catching CancellationException / Throwable and trying to continue
                        }
                        try {
                            items.insert { this[Items.id] = 3; this[Items.label] = "must-not-leak" }
                        } catch (_: CancellationException) {
                            cancelledWriteBlocked = true
                        }
                        withContext(NonCancellable) {
                            try {
                                items.insert { this[Items.id] = 4; this[Items.label] = "must-not-leak-noncancellable" }
                            } catch (e: TransactionFailureException) {
                                nonCancellableWriteRejected = true
                            }
                        }
                    }
                } catch (t: Throwable) {
                    txErr = t
                    throw t
                }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            job.cancelAndJoin()

            assertTrue(cancelledWriteBlocked, "Subsequent write after mid-tx cancel should throw CancellationException")
            assertTrue(nonCancellableWriteRejected, "Subsequent write under NonCancellable after mid-tx cancel should throw TransactionFailureException")
            assertTrue(
                txErr is CancellationException || (txErr is TransactionFailureException && txErr !is CommitOutcomeUncertainException),
                "Expected CancellationException or TransactionFailureException (not CommitOutcomeUncertainException), got $txErr",
            )
            assertEquals(0L, items.select().count())

            // Subsequent transaction must still run inside a real transaction (autoCommit properly restored)
            assertFailsWith<IllegalStateException> {
                db.transaction {
                    items.insert { this[Items.id] = 20; this[Items.label] = "should-rollback-too" }
                    throw IllegalStateException("verify autoCommit=false works on next tx")
                }
            }
            assertEquals(0L, items.select().count())
            db.transaction {
                items.insert { this[Items.id] = 21; this[Items.label] = "ok" }
            }
            assertEquals(1L, items.select().count())
            assertEquals(0, db.activeOperations)
            assertFalse(db.isWriterLocked)
        } finally {
            db.close()
        }
    }

    @Test
    fun `H3 - transactionTimeout cancels suspended writer transaction, rolls back, throws TransactionTimeoutException, and lets next writer run`(@TempDir tempDir: Path) = runRealTimeTest {
        assertFailsWith<IllegalArgumentException> {
            ExecutionConfig(transactionTimeout = (-1).milliseconds)
        }
        assertEquals(30.seconds, ExecutionConfig().transactionTimeout)

        val db = database {
            sqlite(tempDir.resolve("h3_tx_timeout.db")) {
                wal = true
                readers = 1
            }
            execution {
                transactionTimeout = 100.milliseconds
                writeAcquireTimeout = 3.seconds
            }
        }
        db.open()
        try {
            val items = db.table(Items)
            items.createIfAbsent()

            val tx1Entered = CompletableDeferred<Unit>()
            val writer2Deferred = async {
                tx1Entered.await()
                db.transaction {
                    items.insert { this[Items.id] = 2; this[Items.label] = "second-writer" }
                }
            }

            var caughtInsideNonCancellable = false
            val timeoutEx = assertFailsWith<TransactionTimeoutException> {
                db.transaction {
                    items.insert { this[Items.id] = 1; this[Items.label] = "must-rollback" }
                    tx1Entered.complete(Unit)
                    try {
                        delay(5.seconds)
                    } finally {
                        withContext(NonCancellable) {
                            try {
                                items.insert { this[Items.id] = 99; this[Items.label] = "must-not-leak" }
                            } catch (e: TransactionFailureException) {
                                caughtInsideNonCancellable = true
                            }
                        }
                    }
                }
            }
            assertTrue((timeoutEx as Throwable) is TransactionFailureException)
            assertFalse((timeoutEx as Throwable) is LockTimeoutException)
            assertTrue(caughtInsideNonCancellable, "Timed-out transaction must poison ActiveTransaction")

            // Second writer waiting on writer lane proceeds immediately after rollback and release
            writer2Deferred.await()
            assertEquals(1L, items.select().count())
            assertEquals("second-writer", items.select { where { Items.id eq 2 } }.singleOrNull()?.get(Items.label))

            // readTransaction also enforces transactionTimeout and releases reader permit
            assertFailsWith<TransactionTimeoutException> {
                db.readTransaction {
                    items.select().toList()
                    delay(5.seconds)
                }
            }
            assertEquals(1, db.availableReaderPermits)
            assertEquals("second-writer", db.readTransaction {
                items.select { where { Items.id eq 2 } }.singleOrNull()?.get(Items.label)
            })

            // migrate enforces per-step migrationTimeout/timeout and rolls back user_version
            val plan = migrations {
                version(1) {
                    db.execute("""CREATE TABLE "mig_test" ("id" INTEGER PRIMARY KEY)""")
                    delay(5.seconds)
                }
            }
            assertFailsWith<TransactionTimeoutException> {
                db.migrate(plan, timeout = 100.milliseconds)
            }
            assertEquals(0, db.query("PRAGMA user_version").map { it.int("user_version") }.singleOrNull())

            // Inner user withTimeout inside transaction is NOT misclassified as TransactionTimeoutException
            assertFailsWith<TimeoutCancellationException> {
                db.transaction {
                    withTimeout(20.milliseconds) {
                        delay(5.seconds)
                    }
                }
            }

            assertEquals(0, db.activeOperations)
            assertFalse(db.isWriterLocked)
            assertEquals(1, db.availableReaderPermits)
        } finally {
            db.close()
        }
    }

    @Test
    fun `H3 - Duration ZERO disables transactionTimeout`(@TempDir tempDir: Path) = runRealTimeTest {
        val db = database {
            sqlite(tempDir.resolve("h3_tx_timeout_zero.db"))
            execution { transactionTimeout = Duration.ZERO }
        }
        db.open()
        try {
            val items = db.table(Items)
            items.createIfAbsent()
            db.transaction {
                delay(30.milliseconds)
                items.insert { this[Items.id] = 1; this[Items.label] = "no-timeout" }
            }
            assertEquals(1L, items.select().count())
        } finally {
            db.close()
        }
    }

    @Test
    fun `H6 - cancel while commit is executing via SQLiteCommitListener leaves connection and lane clean`(@TempDir tempDir: Path) = runRealTimeTest {
        val commitEntered = CountDownLatch(1)
        val releaseCommit = CountDownLatch(1)
        val armed = AtomicBoolean(false)

        val db = database {
            sqlite(tempDir.resolve("h6_cancel_commit.db")) {
                wal = true
                readers = 2
            }
        }
        db.openInternal { conn ->
            if (conn is SQLiteConnection) {
                conn.addCommitListener(object : SQLiteCommitListener {
                    override fun onCommit() {
                        if (armed.compareAndSet(true, false)) {
                            commitEntered.countDown()
                            assertTrue(releaseCommit.await(5, TimeUnit.SECONDS))
                        }
                    }

                    override fun onRollback() {}
                })
            }
        }
        try {
            val items = db.table(Items)
            items.createIfAbsent()

            var callerCaught: Throwable? = null
            val job = launch {
                try {
                    db.transaction {
                        items.insert { this[Items.id] = 1; this[Items.label] = "committed-during-cancel" }
                        armed.set(true)
                    }
                } catch (t: Throwable) {
                    callerCaught = t
                    throw t
                }
            }

            assertTrue(commitEntered.await(5, TimeUnit.SECONDS), "Commit hook did not fire")
            // Cancel the transaction coroutine right while SQLite COMMIT is executing
            job.cancel()
            releaseCommit.countDown()
            job.join()

            val rowCount = items.select().count()

            // SQLite COMMIT completed before coroutine cancellation unwound runOnWriterLane,
            // so data committed while caller observes CancellationException (never swallowed),
            // and connection/lane remain completely clean afterwards.
            assertTrue(callerCaught is CancellationException, "Expected CancellationException, got $callerCaught")
            assertEquals(1L, rowCount)

            // Verify autoCommit = true was restored and writer/reader lanes are completely clean
            assertEquals(0, db.activeOperations)
            assertFalse(db.isWriterLocked)
            assertEquals(2, db.availableReaderPermits)
            assertFailsWith<IllegalStateException> {
                db.transaction {
                    items.insert { this[Items.id] = 2; this[Items.label] = "must-rollback" }
                    throw IllegalStateException("verify autoCommit=false on next tx")
                }
            }
            assertEquals(1L, items.select().count())
            db.transaction {
                items.insert { this[Items.id] = 3; this[Items.label] = "after-h6" }
            }
            assertEquals(2L, items.select().count())
        } finally {
            db.close()
        }
    }

    @Test
    fun `H6 - cancel right before commit rolls back data and leaves connection and lane clean`(@TempDir tempDir: Path) = runRealTimeTest {
        val db = database {
            sqlite(tempDir.resolve("h6_cancel_before_commit.db")) {
                wal = true
                readers = 2
            }
        }
        db.open()
        try {
            val items = db.table(Items)
            items.createIfAbsent()

            val readyToReturn = CompletableDeferred<Unit>()
            val releaseReturn = CompletableDeferred<Unit>()
            var callerCaught: Throwable? = null

            val job = launch {
                try {
                    db.transaction {
                        items.insert { this[Items.id] = 1; this[Items.label] = "before-commit-cancel" }
                        readyToReturn.complete(Unit)
                        releaseReturn.await()
                    }
                } catch (t: Throwable) {
                    callerCaught = t
                    throw t
                }
            }

            readyToReturn.await()
            job.cancel()
            releaseReturn.complete(Unit)
            job.join()

            assertTrue(callerCaught is CancellationException, "Expected CancellationException, got $callerCaught")
            assertEquals(0L, items.select().count())
            assertEquals(0, db.activeOperations)
            assertFalse(db.isWriterLocked)
            assertEquals(2, db.availableReaderPermits)

            db.transaction {
                items.insert { this[Items.id] = 2; this[Items.label] = "clean-after" }
            }
            assertEquals(1L, items.select().count())
        } finally {
            db.close()
        }
    }
}
