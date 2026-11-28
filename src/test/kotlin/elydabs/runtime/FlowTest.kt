package elydabs.runtime

import elydabs.query.DatabaseClosedException
import elydabs.query.Row
import elydabs.query.TransactionFailureException
import elydabs.query.asc
import elydabs.schema.Table
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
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
    ): Database = database {
        sqlite(tempDir.resolve(name)) {
            this.wal = wal
            this.readers = readers
            busyTimeout = 5.seconds
        }
        execution {
            writeAcquireTimeout = 5.seconds
            readAcquireTimeout = 5.seconds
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
}
