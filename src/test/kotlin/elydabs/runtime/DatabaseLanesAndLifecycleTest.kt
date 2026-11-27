package elydabs.runtime

import elydabs.query.ConnectionFailureException
import elydabs.query.ConstraintViolationException
import elydabs.query.DatabaseClosedException
import elydabs.query.InvalidQueryException
import elydabs.query.LockTimeoutException
import elydabs.query.QueryFailureException
import elydabs.query.eq
import elydabs.schema.Table
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.io.TempDir
import org.sqlite.Function
import java.nio.file.Path
import java.sql.DriverManager
import java.sql.SQLException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class DatabaseLanesAndLifecycleTest {

    object Items : Table("items") {
        val id by int().primaryKey()
        val label by text()
    }

    @Test
    fun `enforces lifecycle state machine, idempotent close, no reopen, and open failure cleanup`(@TempDir tempDir: Path) = runTest {
        val db = database { sqlite(tempDir.resolve("lifecycle.db")) }
        assertEquals(DatabaseState.NEW, db.state)

        // Query before open fails with DatabaseClosedException
        assertFailsWith<DatabaseClosedException> { db.query("SELECT 1").toList() }

        db.open()
        assertEquals(DatabaseState.OPEN, db.state)
        assertFailsWith<IllegalStateException> { db.open() }

        db.close()
        assertEquals(DatabaseState.CLOSED, db.state)
        // Idempotent close
        db.close()
        assertEquals(DatabaseState.CLOSED, db.state)

        // Cannot reopen or query after close
        assertFailsWith<DatabaseClosedException> { db.open() }
        assertFailsWith<DatabaseClosedException> { db.query("SELECT 1").toList() }

        // Close on NEW transitions cleanly to CLOSED
        val neverOpened = database { sqlite(tempDir.resolve("never.db")) }
        neverOpened.close()
        assertEquals(DatabaseState.CLOSED, neverOpened.state)

        // Open failure (non-existent parent directory) closes cleanly and throws ConnectionFailureException
        val broken = database { sqlite(tempDir.resolve("missing_dir/sub/fail.db")) }
        assertFailsWith<ConnectionFailureException> { broken.open() }
        assertEquals(DatabaseState.CLOSED, broken.state)
    }

    @Test
    fun `runs init hook and enforces PRAGMA foreign_keys=ON on writer and every reader connection`(@TempDir tempDir: Path) = runTest {
        withContext(Dispatchers.Default) {
            val readers = 3
            val hookCalls = AtomicInteger(0)
            val db = database {
                sqlite(tempDir.resolve("fk.db")) {
                    wal = true
                    this.readers = readers
                }
            }
            db.openInternal { conn ->
                hookCalls.incrementAndGet()
                conn.createStatement().use { st ->
                    st.executeQuery("PRAGMA foreign_keys").use { rs ->
                        assertTrue(rs.next())
                        assertEquals(1, rs.getInt(1), "PRAGMA foreign_keys must be ON on every connection")
                    }
                }
            }
            try {
                assertEquals(1 + readers, hookCalls.get())
                assertEquals(1 + readers, db.totalConnections)

                // Verify foreign_keys is actually enforced on writer (child referencing missing parent fails)
                db.execute("CREATE TABLE parents (id INTEGER PRIMARY KEY)")
                db.execute("CREATE TABLE children (id INTEGER PRIMARY KEY, parent_id INTEGER NOT NULL REFERENCES parents(id))")
                assertFailsWith<ConstraintViolationException> {
                    db.execute("INSERT INTO children (id, parent_id) VALUES (?, ?)", 1, 999)
                }

                // Verify every reader connection concurrently reports PRAGMA foreign_keys = 1
                val allEntered = CountDownLatch(readers)
                val release = CountDownLatch(1)
                val fkValues = (1..readers).map {
                    async {
                        db.runOnReaderForTest { conn, _ ->
                            allEntered.countDown()
                            assertTrue(release.await(5, TimeUnit.SECONDS))
                            conn.createStatement().use { st ->
                                st.executeQuery("PRAGMA foreign_keys").use { rs ->
                                    rs.next()
                                    rs.getInt(1)
                                }
                            }
                        }
                    }
                }
                assertTrue(allEntered.await(5, TimeUnit.SECONDS), "All $readers reader connections should run concurrently")
                release.countDown()
                assertEquals(List(readers) { 1 }, fkValues.awaitAll())

                assertEquals(0, db.activeOperations)
                assertFalse(db.isWriterLocked)
                assertEquals(readers, db.availableReaderPermits)
            } finally {
                db.close()
            }
        }
    }

    @Test
    fun `allows concurrent WAL reads while writer is active and readers see committed writes`(@TempDir tempDir: Path) = runTest {
        withContext(Dispatchers.Default) {
            val db = database {
                sqlite(tempDir.resolve("wal_concurrent.db")) {
                    wal = true
                    readers = 3
                }
            }
            db.open()
            try {
                val items = db.table(Items)
                items.createIfAbsent()
                items.insert { this[Items.id] = 1; this[Items.label] = "initial" }

                // Hold writer lane open with deterministic latch
                val writerEntered = CountDownLatch(1)
                val releaseWriter = CountDownLatch(1)
                val writerJob = launch {
                    db.runOnWriterForTest { conn, _ ->
                        writerEntered.countDown()
                        assertTrue(releaseWriter.await(5, TimeUnit.SECONDS))
                        conn.prepareStatement("""INSERT INTO "items" ("id", "label") VALUES (?, ?)""").use { ps ->
                            ps.setInt(1, 2)
                            ps.setString(2, "committed")
                            ps.executeUpdate()
                        }
                    }
                }

                assertTrue(writerEntered.await(5, TimeUnit.SECONDS))

                // While writer holds writer lane, readers execute concurrently and complete!
                val readResults = (1..3).map {
                    async { items.select { where { Items.id eq 1 } }.firstOrNull()?.get(Items.label) }
                }.awaitAll()
                assertEquals(listOf("initial", "initial", "initial"), readResults)

                // Release writer and wait for write to return
                releaseWriter.countDown()
                writerJob.join()

                // Reader must immediately see committed write after write returns
                assertEquals("committed", items.select { where { Items.id eq 2 } }.firstOrNull()?.get(Items.label))
                assertEquals(0, db.activeOperations)
                assertFalse(db.isWriterLocked)
                assertEquals(3, db.availableReaderPermits)
            } finally {
                db.close()
            }
        }
    }

    @Test
    fun `writer queue executes strictly FIFO`(@TempDir tempDir: Path) = runTest {
        withContext(Dispatchers.Default) {
            val db = database { sqlite(tempDir.resolve("fifo.db")) }
            db.open()
            try {
                val order = Collections.synchronizedList(mutableListOf<Int>())
                val firstEntered = CountDownLatch(1)
                val releaseFirst = CountDownLatch(1)

                val w1 = launch {
                    db.runOnWriterForTest { _, _ ->
                        order += 1
                        firstEntered.countDown()
                        assertTrue(releaseFirst.await(5, TimeUnit.SECONDS))
                    }
                }
                assertTrue(firstEntered.await(5, TimeUnit.SECONDS))

                // Launch w2, w3, w4 sequentially onto a single-threaded dispatcher so Mutex.lock() enqueues in deterministic order
                val enqueueDispatcher = Dispatchers.Default.limitedParallelism(1)
                val w2Queued = CompletableDeferred<Unit>()
                val w3Queued = CompletableDeferred<Unit>()
                val w4Queued = CompletableDeferred<Unit>()

                val w2 = launch(enqueueDispatcher) {
                    w2Queued.complete(Unit)
                    db.runOnWriterForTest { _, _ -> order += 2 }
                }
                w2Queued.await()
                val w3 = launch(enqueueDispatcher) {
                    w3Queued.complete(Unit)
                    db.runOnWriterForTest { _, _ -> order += 3 }
                }
                w3Queued.await()
                val w4 = launch(enqueueDispatcher) {
                    w4Queued.complete(Unit)
                    db.runOnWriterForTest { _, _ -> order += 4 }
                }
                w4Queued.await()
                // Barrier on enqueueDispatcher ensures w2, w3, w4 have all entered Mutex.lock() in order
                withContext(enqueueDispatcher) { }

                releaseFirst.countDown()
                listOf(w1, w2, w3, w4).forEach { it.join() }

                assertEquals(listOf(1, 2, 3, 4), order)
                assertFalse(db.isWriterLocked)
            } finally {
                db.close()
            }
        }
    }

    @Test
    fun `cancelling coroutine waiting for writer lock does not leak permit and throws CancellationException`(@TempDir tempDir: Path) = runTest {
        withContext(Dispatchers.Default) {
            val db = database { sqlite(tempDir.resolve("cancel_wait.db")) }
            db.open()
            try {
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                val holder = launch {
                    db.runOnWriterForTest { _, _ ->
                        entered.countDown()
                        assertTrue(release.await(5, TimeUnit.SECONDS))
                    }
                }
                assertTrue(entered.await(5, TimeUnit.SECONDS))

                val waiterStarted = CompletableDeferred<Unit>()
                var waiterError: Throwable? = null
                val waiter = launch {
                    waiterStarted.complete(Unit)
                    try {
                        db.execute("CREATE TABLE never_created (id INTEGER)")
                    } catch (e: Throwable) {
                        waiterError = e
                        throw e
                    }
                }
                waiterStarted.await()
                waiter.cancelAndJoin()
                assertTrue(waiterError == null || waiterError is CancellationException, "CancellationException must not be wrapped: $waiterError")

                release.countDown()
                holder.join()

                // Writer lane must still work cleanly with zero leaked permits
                db.execute("CREATE TABLE ok (id INTEGER PRIMARY KEY)")
                assertEquals(0, db.activeOperations)
                assertFalse(db.isWriterLocked)
            } finally {
                db.close()
            }
        }
    }

    @Test
    fun `throws LockTimeoutException on writeAcquireTimeout without leaking writer lock`(@TempDir tempDir: Path) = runTest {
        withContext(Dispatchers.Default) {
            val db = database {
                sqlite(tempDir.resolve("lock_timeout.db"))
                execution { writeAcquireTimeout = 80.milliseconds }
            }
            db.open()
            try {
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                val holder = launch {
                    db.runOnWriterForTest { _, _ ->
                        entered.countDown()
                        assertTrue(release.await(5, TimeUnit.SECONDS))
                    }
                }
                assertTrue(entered.await(5, TimeUnit.SECONDS))

                assertFailsWith<LockTimeoutException> {
                    db.execute("CREATE TABLE should_timeout (id INTEGER)")
                }

                release.countDown()
                holder.join()

                // Subsequent write succeeds cleanly
                db.execute("CREATE TABLE after_timeout (id INTEGER)")
                assertEquals(0, db.activeOperations)
                assertFalse(db.isWriterLocked)
            } finally {
                db.close()
            }
        }
    }

    @Test
    fun `handles external SQLITE_BUSY according to busy_timeout`(@TempDir tempDir: Path) = runTest {
        withContext(Dispatchers.Default) {
            val dbPath = tempDir.resolve("busy.db")
            val db = database {
                sqlite(dbPath) {
                    wal = true
                    busyTimeout = 150.milliseconds
                }
            }
            db.open()
            try {
                val items = db.table(Items)
                items.createIfAbsent()

                // External connection holds BEGIN IMMEDIATE write lock across busyTimeout -> LockTimeoutException
                DriverManager.getConnection("jdbc:sqlite:${dbPath.toAbsolutePath()}").use { ext ->
                    ext.createStatement().use { it.execute("BEGIN IMMEDIATE") }
                    try {
                        val ex = assertFailsWith<LockTimeoutException> {
                            items.insert { this[Items.id] = 1; this[Items.label] = "blocked" }
                        }
                        assertEquals(5, (ex.vendorCode ?: 0) and 0xFF)
                    } finally {
                        ext.createStatement().use { it.execute("ROLLBACK") }
                    }
                }

                // After external lock released, write succeeds cleanly
                assertEquals(1, items.insert { this[Items.id] = 1; this[Items.label] = "ok" })
                assertEquals(0, db.activeOperations)
                assertFalse(db.isWriterLocked)
            } finally {
                db.close()
            }
        }
    }

    @Test
    fun `wal=false routes all reads and writes through a single connection`(@TempDir tempDir: Path) = runTest {
        val hookCalls = AtomicInteger(0)
        val db = database {
            sqlite(tempDir.resolve("single_conn.db")) {
                wal = false
                readers = 3
            }
        }
        db.openInternal { hookCalls.incrementAndGet() }
        try {
            assertEquals(1, hookCalls.get())
            assertEquals(1, db.totalConnections)
            assertEquals(0, db.availableReaderPermits)

            val items = db.table(Items)
            items.createIfAbsent()
            items.insert { this[Items.id] = 42; this[Items.label] = "solo" }
            assertEquals("solo", items.select { where { Items.id eq 42 } }.singleOrNull()?.get(Items.label))
        } finally {
            db.close()
        }
    }

    @Test
    fun `close during active query rejects new operations, drains in-flight query, and closes cleanly`(@TempDir tempDir: Path) = runTest {
        withContext(Dispatchers.Default) {
            val db = database {
                sqlite(tempDir.resolve("close_during_query.db"))
                execution { closeTimeout = 3.seconds }
            }
            db.open()

            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val inFlightOp = async {
                db.runOnReaderForTest { conn, _ ->
                    entered.countDown()
                    assertTrue(release.await(5, TimeUnit.SECONDS))
                    conn.createStatement().use { st ->
                        st.executeQuery("SELECT 7").use { rs -> rs.next(); rs.getInt(1) }
                    }
                }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))

            val closingStarted = CompletableDeferred<Unit>()
            val closeJob = launch {
                closingStarted.complete(Unit)
                db.close()
            }
            closingStarted.await()

            // Wait deterministically until state transitions to CLOSING
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (db.state == DatabaseState.OPEN && System.nanoTime() < deadline) {
                Thread.yield()
            }
            assertEquals(DatabaseState.CLOSING, db.state)

            // New operations must be rejected immediately while CLOSING
            assertFailsWith<DatabaseClosedException> { db.query("SELECT 1").toList() }

            // Release in-flight op; both in-flight op and close() must complete cleanly
            release.countDown()
            assertEquals(7, inFlightOp.await())
            closeJob.join()

            assertEquals(DatabaseState.CLOSED, db.state)
            assertEquals(0, db.activeOperations)
        }
    }

    @Test
    fun `cancelling mid-query via Database interrupts SQLite deterministically without leaking reader permit`(@TempDir tempDir: Path) = runRealTimeTest {
        val enteredSql = CountDownLatch(1)
        val db = database {
            sqlite(tempDir.resolve("cancel_mid_query.db")) {
                wal = true
                readers = 2
            }
            execution { queryTimeout = 10.seconds }
        }
        db.openInternal { conn ->
            Function.create(conn, "SIGNAL_ENTERED", object : Function() {
                override fun xFunc() {
                    enteredSql.countDown()
                    result(1)
                }
            })
        }
        try {
            var caught: Throwable? = null
            val job = launch {
                try {
                    db.query(
                        "WITH RECURSIVE cnt(x) AS (SELECT SIGNAL_ENTERED() UNION ALL SELECT x + 1 FROM cnt WHERE x < 50000000) SELECT COUNT(*) FROM cnt",
                    ).toList()
                } catch (e: Throwable) {
                    caught = e
                    throw e
                }
            }
            // Wait deterministically until SQLite is executing inside sqlite3_step()
            assertTrue(enteredSql.await(5, TimeUnit.SECONDS))
            job.cancelAndJoin()
            assertTrue(caught == null || caught is CancellationException, "Expected CancellationException, got $caught")

            assertEquals(0, db.activeOperations)
            assertEquals(2, db.availableReaderPermits)
            assertEquals(1, db.query("SELECT 1 AS n").map { it.int("n") }.singleOrNull())
        } finally {
            db.close()
        }
    }

    @Test
    fun `queryTimeout interrupts CPU-heavy SQLite query with QueryFailureException and releases permit`(@TempDir tempDir: Path) = runRealTimeTest {
        val db = database {
            sqlite(tempDir.resolve("query_timeout.db")) {
                wal = true
                readers = 2
            }
            execution { queryTimeout = 1.seconds }
        }
        db.open()
        try {
            assertFailsWith<QueryFailureException> {
                db.query(
                    "WITH RECURSIVE cnt(x) AS (SELECT 1 UNION ALL SELECT x + 1 FROM cnt WHERE x < 500000000) SELECT COUNT(*) FROM cnt",
                ).toList()
            }
            assertEquals(0, db.activeOperations)
            assertEquals(2, db.availableReaderPermits)
            assertEquals(1, db.query("SELECT 1 AS n").map { it.int("n") }.singleOrNull())
        } finally {
            db.close()
        }
    }

    @Test
    fun `enforces read-only on reader connections and rejects write SQL in db query`(@TempDir tempDir: Path) = runRealTimeTest {
        val db = database {
            sqlite(tempDir.resolve("readonly.db")) {
                wal = true
                readers = 2
            }
        }
        db.open()
        try {
            db.table(Items).createIfAbsent()

            // PRAGMA query_only must be 1 on reader connections
            val queryOnly = db.query("PRAGMA query_only").map { it.int("query_only") }.singleOrNull()
            assertEquals(1, queryOnly)

            // Write SQL sent to db.query() is rejected with InvalidQueryException
            assertFailsWith<InvalidQueryException> {
                db.query("""INSERT INTO "items" ("id", "label") VALUES (?, ?)""", 1, "bad").toList()
            }
            assertFailsWith<InvalidQueryException> {
                db.query("-- comment\nDELETE FROM \"items\"").toList()
            }

            // Even raw JDBC write directly on a reader connection is rejected by SQLite PRAGMA query_only
            assertFailsWith<SQLException> {
                db.runOnReaderForTest { conn, _ ->
                    conn.createStatement().use { it.executeUpdate("""INSERT INTO "items" ("id", "label") VALUES (2, 'nope')""") }
                }
            }
        } finally {
            db.close()
        }

        // Also rejected when wal = false (single connection)
        val singleDb = database {
            sqlite(tempDir.resolve("readonly_single.db")) { wal = false }
        }
        singleDb.open()
        try {
            singleDb.table(Items).createIfAbsent()
            assertFailsWith<InvalidQueryException> {
                singleDb.query("""INSERT INTO "items" ("id", "label") VALUES (?, ?)""", 1, "bad").toList()
            }
        } finally {
            singleDb.close()
        }
    }

    @Test
    fun `wal=false and transaction db query reject CTE write SQL while allowing valid CTE read and subsequent writes`(@TempDir tempDir: Path) = runRealTimeTest {
        val db = database {
            sqlite(tempDir.resolve("cte_readonly_single.db")) { wal = false }
        }
        db.open()
        try {
            val items = db.table(Items)
            items.createIfAbsent()

            // Valid read CTE (including quoted/literal write keyword) must succeed
            val readCte = db.query("WITH x AS (SELECT 1 AS n, 'INSERT' AS op) SELECT n FROM x").map { it.int("n") }.singleOrNull()
            assertEquals(1, readCte)

            // Connection-level PRAGMA query_only = ON must be enforced during reads on wal = false single connection
            val queryOnlyDuringRead = db.query("PRAGMA query_only").map { it.int("query_only") }.singleOrNull()
            assertEquals(1, queryOnlyDuringRead)
            val rawReadOnlyErr = assertFailsWith<SQLException> {
                db.runOnReaderForTest { conn, _ ->
                    conn.createStatement().use {
                        it.executeQuery("""WITH x AS (SELECT 1) INSERT INTO "items" ("id", "label") VALUES (99, 'raw-leak') RETURNING "id"""").close()
                    }
                }
            }
            assertEquals(8, rawReadOnlyErr.errorCode and 0xFF)

            // CTE-wrapped INSERT / INSERT RETURNING / UPDATE / DELETE via db.query must be rejected when wal = false
            assertFailsWith<InvalidQueryException> {
                db.query("""WITH x AS (SELECT 1) INSERT INTO "items" ("id", "label") VALUES (1, 'leaked-insert')""").toList()
            }
            assertFailsWith<InvalidQueryException> {
                db.query("""WITH x AS (SELECT 1) INSERT INTO "items" ("id", "label") VALUES (2, 'leaked-returning') RETURNING "id"""").toList()
            }
            assertEquals(0L, items.select().count())

            // Seed one row via legitimate write, then verify CTE UPDATE and CTE DELETE via db.query are rejected
            items.insert { this[Items.id] = 10; this[Items.label] = "keep" }
            assertFailsWith<InvalidQueryException> {
                db.query("""WITH x AS (SELECT 1) UPDATE "items" SET "label" = 'mutated' WHERE "id" = 10""").toList()
            }
            assertFailsWith<InvalidQueryException> {
                db.query("""WITH x AS (SELECT 1) UPDATE "items" SET "label" = 'mutated' WHERE "id" = 10 RETURNING "id"""").toList()
            }
            assertFailsWith<InvalidQueryException> {
                db.query("""WITH x AS (SELECT 1) DELETE FROM "items" WHERE "id" = 10""").toList()
            }
            assertFailsWith<InvalidQueryException> {
                db.query("""WITH x AS (SELECT 1) DELETE FROM "items" WHERE "id" = 10 RETURNING "id"""").toList()
            }
            assertEquals("keep", items.select { where { Items.id eq 10 } }.singleOrNull()?.get(Items.label))

            // Inside readTransaction with wal = false, CTE write via db.query and raw reader access must both be rejected
            db.readTransaction {
                assertEquals(1, db.query("WITH x AS (SELECT 1 AS n) SELECT n FROM x").map { it.int("n") }.singleOrNull())
                assertEquals(1, db.query("PRAGMA query_only").map { it.int("query_only") }.singleOrNull())
                assertFailsWith<InvalidQueryException> {
                    db.query("""WITH x AS (SELECT 1) INSERT INTO "items" ("id", "label") VALUES (11, 'leaked-read-tx') RETURNING "id"""").toList()
                }
                val readTxRawErr = assertFailsWith<SQLException> {
                    db.runOnReaderForTest { conn, _ ->
                        conn.createStatement().use {
                            it.executeQuery("""WITH x AS (SELECT 1) INSERT INTO "items" ("id", "label") VALUES (11, 'raw-read-tx') RETURNING "id"""").close()
                        }
                    }
                }
                assertEquals(8, readTxRawErr.errorCode and 0xFF)
            }
            assertEquals(1L, items.select().count())

            // Inside write transaction, db.query with CTE write and raw reader access are rejected, while subsequent real write in same tx succeeds
            db.transaction {
                assertEquals(1, db.query("WITH x AS (SELECT 1 AS n) SELECT n FROM x").map { it.int("n") }.singleOrNull())
                assertEquals(1, db.query("PRAGMA query_only").map { it.int("query_only") }.singleOrNull())
                assertFailsWith<InvalidQueryException> {
                    db.query("""WITH x AS (SELECT 1) INSERT INTO "items" ("id", "label") VALUES (12, 'leaked-tx') RETURNING "id"""").toList()
                }
                val txRawErr = assertFailsWith<SQLException> {
                    db.runOnReaderForTest { conn, _ ->
                        conn.createStatement().use {
                            it.executeQuery("""WITH x AS (SELECT 1) INSERT INTO "items" ("id", "label") VALUES (12, 'raw-tx') RETURNING "id"""").close()
                        }
                    }
                }
                assertEquals(8, txRawErr.errorCode and 0xFF)
                items.insert { this[Items.id] = 13; this[Items.label] = "tx-write-ok" }
            }
            assertEquals(null, items.select { where { Items.id eq 12 } }.singleOrNull())
            assertEquals("tx-write-ok", items.select { where { Items.id eq 13 } }.singleOrNull()?.get(Items.label))

            // Subsequent autocommit write after rejections must succeed
            items.insert { this[Items.id] = 14; this[Items.label] = "post-reject-ok" }
            assertEquals("post-reject-ok", items.select { where { Items.id eq 14 } }.singleOrNull()?.get(Items.label))
        } finally {
            db.close()
        }
    }

    @Test
    fun `wal=false restores PRAGMA query_only=OFF after mid-query cancellation so subsequent writes succeed`(@TempDir tempDir: Path) = runRealTimeTest {
        val enteredSql = CountDownLatch(1)
        val db = database {
            sqlite(tempDir.resolve("wal_false_cancel.db")) { wal = false }
            execution { queryTimeout = 10.seconds }
        }
        db.openInternal { conn ->
            Function.create(conn, "SIGNAL_ENTERED_SINGLE", object : Function() {
                override fun xFunc() {
                    enteredSql.countDown()
                    result(1)
                }
            })
        }
        try {
            val items = db.table(Items)
            items.createIfAbsent()

            var caught: Throwable? = null
            val job = launch {
                try {
                    db.query(
                        "WITH RECURSIVE cnt(x) AS (SELECT SIGNAL_ENTERED_SINGLE() UNION ALL SELECT x + 1 FROM cnt WHERE x < 50000000) SELECT COUNT(*) FROM cnt",
                    ).toList()
                } catch (e: Throwable) {
                    caught = e
                    throw e
                }
            }
            assertTrue(enteredSql.await(5, TimeUnit.SECONDS))
            job.cancelAndJoin()
            assertTrue(caught == null || caught is CancellationException, "Expected CancellationException, got $caught")

            // PRAGMA query_only must be restored to 0 on the single connection so writes succeed
            items.insert { this[Items.id] = 1; this[Items.label] = "after-cancel-ok" }
            assertEquals("after-cancel-ok", items.select { where { Items.id eq 1 } }.singleOrNull()?.get(Items.label))
            assertEquals(0, db.activeOperations)
            assertFalse(db.isWriterLocked)
        } finally {
            db.close()
        }
    }

    @Test
    fun `db query allows CTE REPLACE scalar function while rejecting CTE REPLACE INTO on wal and non-wal`(@TempDir tempDir: Path) = runRealTimeTest {
        for (useWal in listOf(false, true)) {
            val db = database {
                sqlite(tempDir.resolve("replace_wal_$useWal.db")) {
                    wal = useWal
                    if (useWal) readers = 1
                }
            }
            db.open()
            try {
                val items = db.table(Items)
                items.createIfAbsent()

                val replaced = db.query("WITH x AS (SELECT 'abc' AS s) SELECT REPLACE(s, 'a', 'z') AS r FROM x")
                    .map { it.string("r") }
                    .singleOrNull()
                assertEquals("zbc", replaced)

                val replacedComment = db.query("WITH x AS (SELECT 'abc' AS s) SELECT REPLACE /* fn */ (s, 'b', 'y') AS r FROM x")
                    .map { it.string("r") }
                    .singleOrNull()
                assertEquals("ayc", replacedComment)

                assertFailsWith<InvalidQueryException> {
                    db.query("""WITH x AS (SELECT 1) REPLACE INTO "items" ("id", "label") VALUES (1, 'x')""").toList()
                }
                assertFailsWith<InvalidQueryException> {
                    db.query("""WITH x AS (SELECT 1) REPLACE /* dml */ INTO "items" ("id", "label") VALUES (1, 'x') RETURNING "id"""").toList()
                }
                assertEquals(0L, items.select().count())
            } finally {
                db.close()
            }
        }
    }

    @Test
    fun `db query rejects mutating PRAGMAs while allowing read-only and introspection PRAGMAs`(@TempDir tempDir: Path) = runRealTimeTest {
        for (useWal in listOf(false, true)) {
            val db = database {
                sqlite(tempDir.resolve("pragma_wal_$useWal.db")) {
                    wal = useWal
                    if (useWal) readers = 1
                }
            }
            db.open()
            try {
                val items = db.table(Items)
                items.createIfAbsent()

                val initialJournalMode = db.query("PRAGMA journal_mode").map { it.string("journal_mode") }.singleOrNull()
                val expectedJournalMode = if (useWal) "wal" else "delete"
                assertEquals(expectedJournalMode, initialJournalMode)

                val mutatingPragmas = listOf(
                    "PRAGMA query_only = OFF",
                    "PRAGMA query_only(0)",
                    "PRAGMA main.query_only = 0",
                    "PRAGMA /* comment */ \"query_only\" = OFF",
                    "PRAGMA [query_only] = 0",
                    "PRAGMA journal_mode = WAL",
                    "PRAGMA journal_mode = DELETE",
                    "PRAGMA wal_checkpoint(TRUNCATE)",
                    "PRAGMA wal_checkpoint",
                    "PRAGMA user_version = 1",
                    "PRAGMA table_info(\"items\") = 1",
                    "PRAGMA query_only; PRAGMA query_only = OFF",
                    "EXPLAIN PRAGMA query_only = OFF",
                    "EXPLAIN QUERY PLAN PRAGMA query_only = OFF",
                )
                for (sql in mutatingPragmas) {
                    assertFailsWith<InvalidQueryException>("Expected InvalidQueryException for: $sql") {
                        db.query(sql).toList()
                    }
                }

                // WITH ... PRAGMA is rejected by SQLite before any mutation (and must not disable query_only)
                assertFailsWith<QueryFailureException> {
                    db.query("WITH x AS (SELECT 1) PRAGMA query_only = OFF").toList()
                }

                // Read-only PRAGMAs and introspection PRAGMAs continue to succeed
                assertEquals(1, db.query("PRAGMA query_only").map { it.int("query_only") }.singleOrNull())
                assertEquals(1, db.query("PRAGMA main.query_only;").map { it.int("query_only") }.singleOrNull())
                assertEquals(expectedJournalMode, db.query("PRAGMA journal_mode").map { it.string("journal_mode") }.singleOrNull())

                val tableInfoCols = db.query("""PRAGMA table_info("items")""").map { it.string("name") }.toList()
                assertEquals(listOf("id", "label"), tableInfoCols)
                val quotedIntrospection = db.query("""PRAGMA /* ok */ "main"."table_info"('items');""").map { it.string("name") }.toList()
                assertEquals(listOf("id", "label"), quotedIntrospection)

                // Reader connection must still reject raw JDBC writes with SQLITE_READONLY
                val rawErr = assertFailsWith<SQLException> {
                    db.runOnReaderForTest { conn, _ ->
                        conn.createStatement().use {
                            it.executeUpdate("""INSERT INTO "items" ("id", "label") VALUES (1, 'bad')""")
                        }
                    }
                }
                assertEquals(8, rawErr.errorCode and 0xFF)
            } finally {
                db.close()
            }
        }
    }
}
