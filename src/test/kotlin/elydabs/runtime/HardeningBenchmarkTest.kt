package elydabs.runtime

import elydabs.jdbc.JdbcAdapter
import elydabs.query.Binding
import elydabs.query.CompiledStatement
import elydabs.query.Row
import elydabs.query.asc
import elydabs.query.eq
import elydabs.schema.Table
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.sql.DriverManager
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

private object BenchItems : Table("bench_items") {
    val id by long().primaryKey()
    val name by text()
    val amount by long()
}

@Tag("benchmark")
class HardeningBenchmarkTest {

    @TempDir
    lateinit var tempDir: Path

    private fun openBenchDb(
        name: String,
        wal: Boolean,
        readers: Int = 3,
    ): Database = database {
        sqlite(tempDir.resolve(name)) {
            this.wal = wal
            this.readers = readers
            busyTimeout = 5.seconds
        }
        execution {
            writeAcquireTimeout = 30.seconds
            readAcquireTimeout = 30.seconds
            queryTimeout = 30.seconds
            closeTimeout = 10.seconds
        }
    }

    private suspend fun seedRows(db: Database, count: Int, batchSize: Int = 5_000) {
        val table = db.table(BenchItems)
        table.createIfAbsent()
        var start = 1L
        while (start <= count) {
            val end = minOf(start + batchSize - 1, count.toLong())
            val ids = (start..end).toList()
            db.transaction {
                table.insertAll(ids) { id ->
                    this[BenchItems.id] = id
                    this[BenchItems.name] = "item-$id"
                    this[BenchItems.amount] = id * 10L
                }
            }
            start = end + 1
        }
    }

    private inline fun measureMs(block: () -> Unit): Double {
        val t0 = System.nanoTime()
        block()
        val t1 = System.nanoTime()
        return (t1 - t0) / 1_000_000.0
    }

    private suspend inline fun measureMedianMs(rounds: Int = 3, block: () -> Unit): Pair<Double, List<Double>> {
        val runs = DoubleArray(rounds)
        for (i in 0 until rounds) {
            runs[i] = measureMs(block)
        }
        val sorted = runs.sorted()
        return sorted[rounds / 2] to runs.toList()
    }

    private fun fmt(value: Double): String = String.format(Locale.US, "%.2f", value)

    @Test
    fun `benchmark H9-i PRAGMA query_only per-read overhead in wal=false and db_transaction`() = runTest(timeout = 180.seconds) {
        withContext(Dispatchers.Default) {
            val tableSize = 2_000
            val warmupReads = 1_000
            val measuredReads = 5_000
            val expectedSum = (1..measuredReads).sumOf { idx -> ((idx % tableSize) + 1).toLong() * 10L }

            val dbNoWal = openBenchDb("bench-nowal.db", wal = false, readers = 1)
            val dbWal = openBenchDb("bench-wal.db", wal = true, readers = 3)
            dbNoWal.open()
            dbWal.open()
            try {
                seedRows(dbNoWal, tableSize)
                seedRows(dbWal, tableSize)
                val tblNoWal = dbNoWal.table(BenchItems)
                val tblWal = dbWal.table(BenchItems)

                val compiledLimit1Sql = tblNoWal.select { where { BenchItems.id eq 1L } }.limit(1).compile().sql
                val rawSql = "SELECT id, name, amount FROM bench_items WHERE id = ? LIMIT 1"

                // Warmup all paths
                repeat(warmupReads) { idx ->
                    val k = ((idx % tableSize) + 1).toLong()
                    tblNoWal.select { where { BenchItems.id eq k } }.firstOrNull()
                    tblWal.select { where { BenchItems.id eq k } }.firstOrNull()
                    val compiled = CompiledStatement(compiledLimit1Sql, listOf(Binding(k, BenchItems.id.type)))
                    dbNoWal.runOnWriterForTest { conn, slot ->
                        JdbcAdapter.executeQueryTyped(conn, compiled, BenchItems.columns, 30.seconds, slot)
                    }
                }
                dbNoWal.transaction {
                    repeat(warmupReads) { idx ->
                        val k = ((idx % tableSize) + 1).toLong()
                        tblNoWal.select { where { BenchItems.id eq k } }.firstOrNull()
                    }
                }

                // 1. wal=false, outside tx, WITH PRAGMA query_only=ON/OFF + extra withContext (standard select().firstOrNull())
                val (noWalOutWithMs, noWalOutWithRuns) = measureMedianMs {
                    var sum = 0L
                    for (idx in 1..measuredReads) {
                        val k = ((idx % tableSize) + 1).toLong()
                        val row = tblNoWal.select { where { BenchItems.id eq k } }.firstOrNull()!!
                        sum += row[BenchItems.amount]
                    }
                    assertEquals(expectedSum, sum)
                }

                // 2. wal=false, outside tx, WITHOUT PRAGMA (exact same JdbcAdapter.executeQueryTyped + StatementCancelSlot on writer lane)
                val (noWalOutWithoutMs, noWalOutWithoutRuns) = measureMedianMs {
                    var sum = 0L
                    for (idx in 1..measuredReads) {
                        val k = ((idx % tableSize) + 1).toLong()
                        val compiled = CompiledStatement(compiledLimit1Sql, listOf(Binding(k, BenchItems.id.type)))
                        val row = dbNoWal.runOnWriterForTest { conn, slot ->
                            JdbcAdapter.executeQueryTyped(conn, compiled, BenchItems.columns, 30.seconds, slot)
                        }.first()
                        sum += row[BenchItems.amount]
                    }
                    assertEquals(expectedSum, sum)
                }

                // 3. wal=true, outside tx (dedicated reader, WITHOUT PRAGMA toggle)
                val (walOutWithoutMs, walOutWithoutRuns) = measureMedianMs {
                    var sum = 0L
                    for (idx in 1..measuredReads) {
                        val k = ((idx % tableSize) + 1).toLong()
                        val row = tblWal.select { where { BenchItems.id eq k } }.firstOrNull()!!
                        sum += row[BenchItems.amount]
                    }
                    assertEquals(expectedSum, sum)
                }

                // 4. wal=false, inside db.transaction, WITH PRAGMA query_only=ON/OFF + extra withContext
                val (noWalInTxWithMs, noWalInTxWithRuns) = measureMedianMs {
                    var sum = 0L
                    dbNoWal.transaction {
                        for (idx in 1..measuredReads) {
                            val k = ((idx % tableSize) + 1).toLong()
                            val row = tblNoWal.select { where { BenchItems.id eq k } }.firstOrNull()!!
                            sum += row[BenchItems.amount]
                        }
                    }
                    assertEquals(expectedSum, sum)
                }

                // 5. wal=false, inside db.transaction, WITHOUT PRAGMA (exact same JdbcAdapter.executeQueryTyped on writer lane)
                val (noWalInTxWithoutMs, noWalInTxWithoutRuns) = measureMedianMs {
                    var sum = 0L
                    dbNoWal.transaction {
                        for (idx in 1..measuredReads) {
                            val k = ((idx % tableSize) + 1).toLong()
                            val compiled = CompiledStatement(compiledLimit1Sql, listOf(Binding(k, BenchItems.id.type)))
                            val row = dbNoWal.runOnWriterForTest { conn, slot ->
                                JdbcAdapter.executeQueryTyped(conn, compiled, BenchItems.columns, 30.seconds, slot)
                            }.first()
                            sum += row[BenchItems.amount]
                        }
                    }
                    assertEquals(expectedSum, sum)
                }

                // 6. wal=true, inside db.transaction (writer lane -> WITH PRAGMA query_only=ON/OFF + extra withContext)
                val (walInTxWithMs, walInTxWithRuns) = measureMedianMs {
                    var sum = 0L
                    dbWal.transaction {
                        for (idx in 1..measuredReads) {
                            val k = ((idx % tableSize) + 1).toLong()
                            val row = tblWal.select { where { BenchItems.id eq k } }.firstOrNull()!!
                            sum += row[BenchItems.amount]
                        }
                    }
                    assertEquals(expectedSum, sum)
                }

                // 7. wal=true, inside db.transaction, WITHOUT PRAGMA (JdbcAdapter.executeQueryTyped on writer lane)
                val (walInTxWithoutMs, walInTxWithoutRuns) = measureMedianMs {
                    var sum = 0L
                    dbWal.transaction {
                        for (idx in 1..measuredReads) {
                            val k = ((idx % tableSize) + 1).toLong()
                            val compiled = CompiledStatement(compiledLimit1Sql, listOf(Binding(k, BenchItems.id.type)))
                            val row = dbWal.runOnWriterForTest { conn, slot ->
                                JdbcAdapter.executeQueryTyped(conn, compiled, BenchItems.columns, 30.seconds, slot)
                            }.first()
                            sum += row[BenchItems.amount]
                        }
                    }
                    assertEquals(expectedSum, sum)
                }

                // 8. wal=true, inside db.readTransaction (dedicated reader -> WITHOUT PRAGMA toggle)
                val (walReadTxWithoutMs, walReadTxWithoutRuns) = measureMedianMs {
                    var sum = 0L
                    dbWal.readTransaction {
                        for (idx in 1..measuredReads) {
                            val k = ((idx % tableSize) + 1).toLong()
                            val row = tblWal.select { where { BenchItems.id eq k } }.firstOrNull()!!
                            sum += row[BenchItems.amount]
                        }
                    }
                    assertEquals(expectedSum, sum)
                }

                // 9. Raw JDBC baseline on single temp-file connection (isolates pure SQLite PRAGMA toggle cost)
                val rawConn = DriverManager.getConnection("jdbc:sqlite:${tempDir.resolve("bench-nowal.db").toAbsolutePath()}")
                try {
                    rawConn.autoCommit = false
                    rawConn.prepareStatement(rawSql).use { ps ->
                        repeat(warmupReads) { idx ->
                            val k = ((idx % tableSize) + 1).toLong()
                            ps.setLong(1, k)
                            ps.executeQuery().use { rs -> if (rs.next()) rs.getLong(3) }
                        }

                        val (rawWithMs, rawWithRuns) = measureMedianMs {
                            var rawSum = 0L
                            for (idx in 1..measuredReads) {
                                val k = ((idx % tableSize) + 1).toLong()
                                rawConn.createStatement().use { st -> st.execute("PRAGMA query_only = ON") }
                                ps.setLong(1, k)
                                ps.executeQuery().use { rs -> if (rs.next()) rawSum += rs.getLong(3) }
                                rawConn.createStatement().use { st -> st.execute("PRAGMA query_only = OFF") }
                            }
                            assertEquals(expectedSum, rawSum)
                        }

                        val (rawWithoutMs, rawWithoutRuns) = measureMedianMs {
                            var rawSum = 0L
                            for (idx in 1..measuredReads) {
                                val k = ((idx % tableSize) + 1).toLong()
                                ps.setLong(1, k)
                                ps.executeQuery().use { rs -> if (rs.next()) rawSum += rs.getLong(3) }
                            }
                            assertEquals(expectedSum, rawSum)
                        }

                        println("=== H9(i) Point Reads ($measuredReads reads, median of 3 runs, warmup=$warmupReads) ===")
                        println("wal=false outside-tx WITH PRAGMA+extraHop   : ${fmt(noWalOutWithMs)} ms (${fmt(measuredReads / (noWalOutWithMs / 1000.0))} reads/s) runs=${noWalOutWithRuns.map { fmt(it) }}")
                        println("wal=false outside-tx WITHOUT PRAGMA         : ${fmt(noWalOutWithoutMs)} ms (${fmt(measuredReads / (noWalOutWithoutMs / 1000.0))} reads/s) runs=${noWalOutWithoutRuns.map { fmt(it) }}")
                        println("  -> ratio (WITH / WITHOUT)                 : ${fmt(noWalOutWithMs / noWalOutWithoutMs)}x")
                        println("wal=true  outside-tx WITHOUT PRAGMA         : ${fmt(walOutWithoutMs)} ms (${fmt(measuredReads / (walOutWithoutMs / 1000.0))} reads/s) runs=${walOutWithoutRuns.map { fmt(it) }}")
                        println("wal=false inside-tx  WITH PRAGMA+extraHop   : ${fmt(noWalInTxWithMs)} ms (${fmt(measuredReads / (noWalInTxWithMs / 1000.0))} reads/s) runs=${noWalInTxWithRuns.map { fmt(it) }}")
                        println("wal=false inside-tx  WITHOUT PRAGMA         : ${fmt(noWalInTxWithoutMs)} ms (${fmt(measuredReads / (noWalInTxWithoutMs / 1000.0))} reads/s) runs=${noWalInTxWithoutRuns.map { fmt(it) }}")
                        println("  -> ratio (WITH / WITHOUT)                 : ${fmt(noWalInTxWithMs / noWalInTxWithoutMs)}x")
                        println("wal=true  inside-tx  WITH PRAGMA+extraHop   : ${fmt(walInTxWithMs)} ms (${fmt(measuredReads / (walInTxWithMs / 1000.0))} reads/s) runs=${walInTxWithRuns.map { fmt(it) }}")
                        println("wal=true  inside-tx  WITHOUT PRAGMA         : ${fmt(walInTxWithoutMs)} ms (${fmt(measuredReads / (walInTxWithoutMs / 1000.0))} reads/s) runs=${walInTxWithoutRuns.map { fmt(it) }}")
                        println("  -> ratio (WITH / WITHOUT)                 : ${fmt(walInTxWithMs / walInTxWithoutMs)}x")
                        println("wal=true  readTx     WITHOUT PRAGMA         : ${fmt(walReadTxWithoutMs)} ms (${fmt(measuredReads / (walReadTxWithoutMs / 1000.0))} reads/s) runs=${walReadTxWithoutRuns.map { fmt(it) }}")
                        println("raw-JDBC  inside-tx  WITH PRAGMA toggle     : ${fmt(rawWithMs)} ms (${fmt(measuredReads / (rawWithMs / 1000.0))} reads/s) runs=${rawWithRuns.map { fmt(it) }}")
                        println("raw-JDBC  inside-tx  WITHOUT PRAGMA toggle  : ${fmt(rawWithoutMs)} ms (${fmt(measuredReads / (rawWithoutMs / 1000.0))} reads/s) runs=${rawWithoutRuns.map { fmt(it) }}")
                        println("  -> ratio (raw WITH / WITHOUT)             : ${fmt(rawWithMs / rawWithoutMs)}x")
                    }
                } finally {
                    rawConn.rollback()
                    rawConn.close()
                }
            } finally {
                dbNoWal.close()
                dbWal.close()
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun batchedStreamFlow(
        dbPath: Path,
        sql: String,
        batchSize: Int,
        readerDispatcher: kotlinx.coroutines.CoroutineDispatcher,
    ): Flow<Row> = flow {
        val conn = DriverManager.getConnection("jdbc:sqlite:${dbPath.toAbsolutePath()}")
        try {
            val (ps, rs) = withContext(readerDispatcher) {
                conn.createStatement().use { it.execute("PRAGMA query_only = ON") }
                val stmt = conn.prepareStatement(sql)
                stmt to stmt.executeQuery()
            }
            try {
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val batch = withContext(readerDispatcher) {
                        val out = ArrayList<Row>(batchSize)
                        var count = 0
                        while (count < batchSize && rs.next()) {
                            out += JdbcAdapter.materializeRow(rs, BenchItems.columns)
                            count++
                        }
                        out
                    }
                    if (batch.isEmpty()) break
                    for (row in batch) {
                        emit(row)
                    }
                }
            } finally {
                withContext(readerDispatcher) {
                    runCatching { rs.close() }
                    runCatching { ps.close() }
                }
            }
        } finally {
            conn.close()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `benchmark H9-ii asFlow per-row dispatcher hop vs toList and batched streaming on 100000 rows`() = runTest(timeout = 240.seconds) {
        val rowCount = 100_000
        val expectedSum = rowCount.toLong() * (rowCount.toLong() + 1L) / 2L * 10L
        val dbPath = tempDir.resolve("bench-flow.db")
        val db = openBenchDb("bench-flow.db", wal = true, readers = 3)
        db.open()
        val singleThreadDispatcher = Executors.newSingleThreadExecutor { r ->
            Thread(r, "bench-collector").apply { isDaemon = true }
        }.asCoroutineDispatcher()
        try {
            withContext(Dispatchers.Default) {
                seedRows(db, rowCount)
            }
            val query = db.table(BenchItems).select { orderBy(BenchItems.id.asc()) }
            val compiledSql = query.compile().sql
            val readerDispatcher = Dispatchers.IO.limitedParallelism(3)

            // Part A: Collector on Dispatchers.Default (shared ForkJoin/CoroutineScheduler pool with Dispatchers.IO)
            withContext(Dispatchers.Default) {
                assertEquals(rowCount, query.toList().size)
                var warmupCount = 0
                query.asFlow().collect { warmupCount++ }
                assertEquals(rowCount, warmupCount)

                val (toListMedian, toListRuns) = measureMedianMs {
                    var sum = 0L
                    val list = query.toList()
                    for (row in list) sum += row[BenchItems.amount]
                    assertEquals(expectedSum, sum)
                }

                val (asFlowMedian, asFlowRuns) = measureMedianMs {
                    var sum = 0L
                    query.asFlow().collect { row -> sum += row[BenchItems.amount] }
                    assertEquals(expectedSum, sum)
                }

                val batchSizes = listOf(16, 64, 256, 1024)
                val batchMedians = LinkedHashMap<Int, Double>()
                for (bs in batchSizes) {
                    var warmSum = 0L
                    batchedStreamFlow(dbPath, compiledSql, bs, readerDispatcher).collect { warmSum += it[BenchItems.amount] }
                    assertEquals(expectedSum, warmSum)

                    val rounds = if (bs == 256) 3 else 1
                    val (med, _) = measureMedianMs(rounds = rounds) {
                        var sum = 0L
                        batchedStreamFlow(dbPath, compiledSql, bs, readerDispatcher).collect { row ->
                            sum += row[BenchItems.amount]
                        }
                        assertEquals(expectedSum, sum)
                    }
                    batchMedians[bs] = med
                }

                println("=== H9(ii-A) 100,000 rows, collector=Dispatchers.Default (median of 3 runs) ===")
                println("toList()                    : ${fmt(toListMedian)} ms (${fmt(rowCount / (toListMedian / 1000.0))} rows/s) runs=${toListRuns.map { fmt(it) }}")
                println("asFlow() (current 1-row)    : ${fmt(asFlowMedian)} ms (${fmt(rowCount / (asFlowMedian / 1000.0))} rows/s) runs=${asFlowRuns.map { fmt(it) }}")
                println("  -> ratio (asFlow / toList): ${fmt(asFlowMedian / toListMedian)}x slower")
                for ((bs, ms) in batchMedians) {
                    println("batchedStream(batch=$bs)    : ${fmt(ms)} ms (${fmt(rowCount / (ms / 1000.0))} rows/s) | vs toList=${fmt(ms / toListMedian)}x | vs asFlow=${fmt(asFlowMedian / ms)}x")
                }
            }

            // Part B: Collector on dedicated single-threaded dispatcher (e.g. main/event-loop thread -> real cross-thread hops)
            withContext(singleThreadDispatcher) {
                var warmCount = 0
                query.asFlow().collect { warmCount++ }
                assertEquals(rowCount, warmCount)

                val (toListMedian, toListRuns) = measureMedianMs {
                    var sum = 0L
                    val list = query.toList()
                    for (row in list) sum += row[BenchItems.amount]
                    assertEquals(expectedSum, sum)
                }

                val (asFlowMedian, asFlowRuns) = measureMedianMs {
                    var sum = 0L
                    query.asFlow().collect { row -> sum += row[BenchItems.amount] }
                    assertEquals(expectedSum, sum)
                }

                val batchSizes = listOf(16, 64, 256, 1024)
                val batchMedians = LinkedHashMap<Int, Double>()
                for (bs in batchSizes) {
                    var warmSum = 0L
                    batchedStreamFlow(dbPath, compiledSql, bs, readerDispatcher).collect { warmSum += it[BenchItems.amount] }
                    assertEquals(expectedSum, warmSum)

                    val rounds = if (bs == 256) 3 else 1
                    val (med, _) = measureMedianMs(rounds = rounds) {
                        var sum = 0L
                        batchedStreamFlow(dbPath, compiledSql, bs, readerDispatcher).collect { row ->
                            sum += row[BenchItems.amount]
                        }
                        assertEquals(expectedSum, sum)
                    }
                    batchMedians[bs] = med
                }

                println("=== H9(ii-B) 100,000 rows, collector=SingleThreadDispatcher (cross-thread hop, median of 3 runs) ===")
                println("toList()                    : ${fmt(toListMedian)} ms (${fmt(rowCount / (toListMedian / 1000.0))} rows/s) runs=${toListRuns.map { fmt(it) }}")
                println("asFlow() (current 1-row)    : ${fmt(asFlowMedian)} ms (${fmt(rowCount / (asFlowMedian / 1000.0))} rows/s) runs=${asFlowRuns.map { fmt(it) }}")
                println("  -> ratio (asFlow / toList): ${fmt(asFlowMedian / toListMedian)}x slower")
                for ((bs, ms) in batchMedians) {
                    println("batchedStream(batch=$bs)    : ${fmt(ms)} ms (${fmt(rowCount / (ms / 1000.0))} rows/s) | vs toList=${fmt(ms / toListMedian)}x | vs asFlow=${fmt(asFlowMedian / ms)}x")
                }
            }
        } finally {
            singleThreadDispatcher.close()
            db.close()
        }
    }
}
