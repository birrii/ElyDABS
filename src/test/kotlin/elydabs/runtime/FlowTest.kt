package elydabs.runtime

import elydabs.query.DatabaseClosedException
import elydabs.query.InvalidQueryException
import elydabs.query.Row
import elydabs.query.TransactionFailureException
import elydabs.query.asc
import elydabs.schema.Table
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private object StreamItems : Table("stream_items") {
    val id by long().primaryKey()
    val name by text()
}

class FlowTest {

    @TempDir
    lateinit var tempDir: Path

    private fun openDb(
        name: String,
        wal: Boolean = true,
        readers: Int = 2,
        closeTimeoutMs: Long = 5_000L,
        acquireTimeout: Duration = 5.seconds,
    ): Database = database {
        sqlite(tempDir.resolve(name)) {
            this.wal = wal
            this.readers = readers
            busyTimeout = 5.seconds
        }
        execution {
            writeAcquireTimeout = acquireTimeout
            readAcquireTimeout = acquireTimeout
            queryTimeout = 5.seconds
            closeTimeout = closeTimeoutMs.milliseconds
        }
    }

    @Test
    fun `asFlow is cold emits materialized snapshots independent of ResultSet and supports raw queries`() = runTest {
        val db = openDb("cold.db", readers = 2)
        db.open()
        val collectedRows: List<Row>
        try {
            val items = db.table(StreamItems)
            items.createIfAbsent()
            items.insertAll((1L..5L).toList()) { id ->
                this[StreamItems.id] = id
                this[StreamItems.name] = "item-$id"
            }

            // Creating the flow does not execute or acquire any permit
            val coldFlow = items.select { orderBy(StreamItems.id.asc()) }.asFlow()
            assertEquals(2, db.availableReaderPermits)
            assertEquals(0, db.activeOperations)

            val firstRun = coldFlow.toList()
            assertEquals(listOf(1L, 2L, 3L, 4L, 5L), firstRun.map { it[StreamItems.id] })

            // Second collection runs a fresh query seeing newly inserted row
            items.insert {
                this[StreamItems.id] = 6L
                this[StreamItems.name] = "item-6"
            }
            collectedRows = coldFlow.toList()
            assertEquals(6, collectedRows.size)

            // RawQuery.asFlow()
            val rawIds = db.query("SELECT id FROM stream_items ORDER BY id ASC").asFlow().toList().map { it.long("id") }
            assertEquals(listOf(1L, 2L, 3L, 4L, 5L, 6L), rawIds)

            assertEquals(2, db.availableReaderPermits)
            assertEquals(0, db.activeOperations)
        } finally {
            db.close()
        }

        // Rows remain readable after database is completely closed (materialized snapshot)
        assertEquals("item-6", collectedRows.last()[StreamItems.name])
    }

    @Test
    fun `asFlow is forbidden inside transaction and readTransaction`() = runTest {
        val db = openDb("in-tx.db")
        db.open()
        try {
            val items = db.table(StreamItems)
            items.createIfAbsent()

            assertFailsWith<TransactionFailureException> {
                db.transaction {
                    items.select().asFlow().toList()
                }
            }
            assertFailsWith<TransactionFailureException> {
                db.readTransaction {
                    items.select().asFlow().toList()
                }
            }
            assertFailsWith<TransactionFailureException> {
                db.transaction {
                    db.query("SELECT id FROM stream_items").asFlow().toList()
                }
            }
            assertEquals(2, db.availableReaderPermits)
            assertEquals(0, db.activeOperations)
        } finally {
            db.close()
        }
    }

    @Test
    fun `asFlow releases reader permit on early termination take and collector exception`() = runTest {
        val db = openDb("early-term.db", readers = 2)
        db.open()
        try {
            val items = db.table(StreamItems)
            items.createIfAbsent()
            items.insertAll((1L..20L).toList()) { id ->
                this[StreamItems.id] = id
                this[StreamItems.name] = "item-$id"
            }

            // Early termination via take(2)
            val two = items.select { orderBy(StreamItems.id.asc()) }.asFlow().take(2).toList()
            assertEquals(listOf(1L, 2L), two.map { it[StreamItems.id] })
            assertEquals(2, db.availableReaderPermits)
            assertEquals(0, db.activeOperations)

            // Collector failure mid-stream
            assertFailsWith<IllegalStateException> {
                items.select { orderBy(StreamItems.id.asc()) }.asFlow().collect { row ->
                    if (row[StreamItems.id] == 3L) throw IllegalStateException("collector boom")
                }
            }
            assertEquals(2, db.availableReaderPermits)
            assertEquals(0, db.activeOperations)
        } finally {
            db.close()
        }
    }

    @Test
    fun `slow collector holds reader permit and releases cleanly on cancel without leak`() = runTest {
        val db = openDb("slow-cancel.db", readers = 2)
        db.open()
        try {
            val items = db.table(StreamItems)
            items.createIfAbsent()
            items.insertAll((1L..10L).toList()) { id ->
                this[StreamItems.id] = id
                this[StreamItems.name] = "item-$id"
            }

            val firstEmitted = CompletableDeferred<Unit>()
            val resumeGate = CompletableDeferred<Unit>()

            coroutineScope {
                val slowJob = launch(Dispatchers.Default) {
                    items.select { orderBy(StreamItems.id.asc()) }.asFlow().collect { _ ->
                        firstEmitted.complete(Unit)
                        resumeGate.await()
                    }
                }
                firstEmitted.await()

                // Slow collector holds exactly 1 of 2 reader permits (backpressure without unbounded buffer)
                assertEquals(1, db.availableReaderPermits)
                assertEquals(1, db.activeOperations)

                // A second reader query can still run concurrently on the remaining reader permit
                val concurrentCount = items.select().count()
                assertEquals(10L, concurrentCount)

                // Cancel the collector while paused mid-stream
                slowJob.cancel(CancellationException("stop collecting"))
                slowJob.join()
            }

            // Permit and activeOperations fully released; subsequent reads succeed
            assertEquals(2, db.availableReaderPermits)
            assertEquals(0, db.activeOperations)
            assertEquals(10, items.select().toList().size)
        } finally {
            db.close()
        }
    }

    @Test
    fun `close during active collection drains gracefully and rejects new collection`() = runTest {
        val db = openDb("close-drain.db", readers = 2, closeTimeoutMs = 5_000L)
        db.open()

        val items = db.table(StreamItems)
        items.createIfAbsent()
        items.insertAll((1L..5L).toList()) { id ->
            this[StreamItems.id] = id
            this[StreamItems.name] = "item-$id"
        }

        val firstRowSeen = CompletableDeferred<Unit>()
        val allowFinish = CompletableDeferred<Unit>()

        val collected = coroutineScope {
            val collectorJob = async(Dispatchers.Default) {
                val out = mutableListOf<Long>()
                items.select { orderBy(StreamItems.id.asc()) }.asFlow().collect { row ->
                    out += row[StreamItems.id]
                    if (out.size == 1) {
                        firstRowSeen.complete(Unit)
                        allowFinish.await()
                    }
                }
                out
            }

            firstRowSeen.await()
            val closeJob = launch(Dispatchers.Default) { db.close() }

            // Wait deterministically until database enters CLOSING state
            while (db.state != DatabaseState.CLOSING) {
                kotlinx.coroutines.yield()
            }
            // New collection while closing is rejected
            assertFailsWith<DatabaseClosedException> {
                items.select().asFlow().toList()
            }

            allowFinish.complete(Unit)
            val res = collectorJob.await()
            closeJob.join()
            res
        }

        assertEquals(listOf(1L, 2L, 3L, 4L, 5L), collected)
        assertEquals(DatabaseState.CLOSED, db.state)
        assertEquals(0, db.activeOperations)
    }

    @Test
    fun `asFlow in wal=false mode enforces and restores PRAGMA query_only on early termination`() = runTest {
        val db = openDb("no-wal-flow.db", wal = false, readers = 1)
        db.open()
        try {
            val items = db.table(StreamItems)
            items.createIfAbsent()
            items.insertAll((1L..5L).toList()) { id ->
                this[StreamItems.id] = id
                this[StreamItems.name] = "item-$id"
            }

            val first = items.select { orderBy(StreamItems.id.asc()) }.asFlow().take(1).toList()
            assertEquals(listOf(1L), first.map { it[StreamItems.id] })
            assertEquals(0, db.activeOperations)

            // Subsequent write on single connection succeeds (PRAGMA query_only restored to OFF)
            val inserted = items.insert {
                this[StreamItems.id] = 6L
                this[StreamItems.name] = "item-6"
            }
            assertEquals(1, inserted)
            assertTrue(items.select().count() == 6L)
        } finally {
            db.close()
        }
    }

    @Test
    fun `H5a wal=false re-entrant operations inside collect fail immediately with InvalidQueryException`() = runTest {
        withContext(Dispatchers.Default) {
            val db = openDb("h5a-fixed.db", wal = false, readers = 1, acquireTimeout = 30.seconds)
            db.open()
            try {
                val items = db.table(StreamItems)
                items.createIfAbsent()
                items.insert {
                    this[StreamItems.id] = 1L
                    this[StreamItems.name] = "a"
                }

                withTimeout(2.seconds) {
                    val emptyMigrations = migrations { }
                    val qErr = assertFailsWith<InvalidQueryException> {
                        items.select().asFlow().collect {
                            db.query("SELECT id FROM stream_items").toList()
                        }
                    }
                    assertTrue(qErr.message.orEmpty().contains("asFlow()"))

                    assertFailsWith<InvalidQueryException> {
                        items.select().asFlow().collect {
                            db.execute("INSERT INTO stream_items (id, name) VALUES (?, ?)", 2L, "b")
                        }
                    }
                    assertFailsWith<InvalidQueryException> {
                        items.select().asFlow().collect {
                            items.select().toList()
                        }
                    }
                    assertFailsWith<InvalidQueryException> {
                        items.select().asFlow().collect {
                            items.select().asFlow().toList()
                        }
                    }
                    assertFailsWith<InvalidQueryException> {
                        items.select().asFlow().collect {
                            db.transaction { }
                        }
                    }
                    assertFailsWith<InvalidQueryException> {
                        items.select().asFlow().collect {
                            db.readTransaction { }
                        }
                    }
                    assertFailsWith<InvalidQueryException> {
                        items.select().asFlow().collect {
                            db.migrate(emptyMigrations)
                        }
                    }
                    assertFailsWith<InvalidQueryException> {
                        items.select().asFlow().collect {
                            withContext(Dispatchers.Default) {
                                db.query("SELECT 1").toList()
                            }
                        }
                    }
                    assertFailsWith<InvalidQueryException> {
                        items.select().asFlow().collect {
                            coroutineScope {
                                launch { db.query("SELECT 1").toList() }
                            }
                        }
                    }
                }
                assertEquals(0, db.activeOperations)
                assertEquals(1L, items.select().count())
            } finally {
                db.close()
            }
        }
    }

    @Test
    fun `H5b wal=true N concurrent flows calling db query inside collect fail immediately without deadlock`() = runTest {
        withContext(Dispatchers.Default) {
            val readers = 2
            val db = openDb("h5b-fixed.db", wal = true, readers = readers, acquireTimeout = 30.seconds)
            db.open()
            try {
                val items = db.table(StreamItems)
                items.createIfAbsent()
                items.insertAll((1L..3L).toList()) { id ->
                    this[StreamItems.id] = id
                    this[StreamItems.name] = "item-$id"
                }

                val enteredCount = AtomicInteger(0)
                val allInCollect = CompletableDeferred<Unit>()

                val failures = withTimeout(2.seconds) {
                    coroutineScope {
                        (1..readers).map {
                            async {
                                runCatching {
                                    items.select().asFlow().collect {
                                        if (enteredCount.incrementAndGet() == readers) {
                                            allInCollect.complete(Unit)
                                        }
                                        allInCollect.await()
                                        db.query("SELECT id FROM stream_items").toList()
                                    }
                                }.exceptionOrNull()
                            }
                        }.awaitAll()
                    }
                }
                assertEquals(readers, failures.size)
                assertTrue(failures.all { it is InvalidQueryException }, "Expected InvalidQueryException, got: $failures")
                assertEquals(readers, db.availableReaderPermits)
                assertEquals(0, db.activeOperations)
            } finally {
                db.close()
            }
        }
    }

    @Test
    fun `asFlow preserves SafeCollector compatibility with flow operators and allows operations on a different Database`() = runTest {
        val db1 = openDb("flow-db1.db", wal = true, readers = 1)
        val db2 = openDb("flow-db2.db", wal = true, readers = 1)
        db1.open()
        db2.open()
        try {
            val t1 = db1.table(StreamItems)
            val t2 = db2.table(StreamItems)
            t1.createIfAbsent()
            t2.createIfAbsent()
            t1.insertAll((1L..5L).toList()) { id ->
                this[StreamItems.id] = id
                this[StreamItems.name] = "db1-$id"
            }
            t2.insert {
                this[StreamItems.id] = 100L
                this[StreamItems.name] = "db2-100"
            }

            // Operators using SafeCollector (transform, take) plus map/filter must not violate Flow invariant
            val transformed = t1.select { orderBy(StreamItems.id.asc()) }
                .asFlow()
                .filter { it[StreamItems.id] % 2L == 1L }
                .transform { emit(it[StreamItems.id] * 10L) }
                .take(2)
                .map { it + 1L }
                .toList()
            assertEquals(listOf(11L, 31L), transformed)

            // Nested query on a DIFFERENT Database instance inside collect is allowed
            val pairs = mutableListOf<Pair<Long, Long>>()
            t1.select { orderBy(StreamItems.id.asc()) }.asFlow().take(2).collect { r1 ->
                val r2Count = t2.select().count()
                pairs += r1[StreamItems.id] to r2Count
            }
            assertEquals(listOf(1L to 1L, 2L to 1L), pairs)
            assertEquals(1, db1.availableReaderPermits)
            assertEquals(1, db2.availableReaderPermits)
        } finally {
            db1.close()
            db2.close()
        }
    }
}
