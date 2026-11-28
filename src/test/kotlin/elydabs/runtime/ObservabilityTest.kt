package elydabs.runtime

import elydabs.query.ConstraintViolationException
import elydabs.query.TransactionTimeoutException
import elydabs.query.eq
import elydabs.schema.Table
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.nio.file.Path
import java.sql.Connection
import java.sql.SQLException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

class ObservabilityTest {

    object Secrets : Table("secrets") {
        val id by int().primaryKey()
        val label by text()
        val secret by text()
    }

    @Test
    fun `emits events for all operation kinds, lanes, outcomes, and never leaks bound parameter secrets`(@TempDir tempDir: Path) = runRealTimeTest {
        val events = CopyOnWriteArrayList<DatabaseEvent>()
        val secretValue = "super-secret-password-123"
        val logRecords = CopyOnWriteArrayList<LogRecord>()
        val customLogger = Logger.getLogger("elydabs.test.observability.secrets").apply {
            useParentHandlers = false
            addHandler(recordingHandler(logRecords))
        }

        val db = database {
            sqlite(tempDir.resolve("obs_events.db")) {
                wal = true
                readers = 2
            }
            observability {
                slowQueryThreshold = 10.seconds
                listener = DatabaseEventListener { events += it }
                warnLogger = customLogger
            }
        }
        db.open()
        try {
            val plan = migrations {
                version(1) {
                    execute("""CREATE TABLE "secrets" ("id" INTEGER PRIMARY KEY, "label" TEXT NOT NULL, "secret" TEXT NOT NULL)""")
                }
            }
            db.migrate(plan)

            val table = db.table(Secrets)
            val inserted = table.insert {
                this[Secrets.id] = 1
                this[Secrets.label] = "primary"
                this[Secrets.secret] = secretValue
            }
            assertEquals(1, inserted)

            val found = db.query("SELECT id, label FROM secrets WHERE secret = ?", secretValue).toList()
            assertEquals(1, found.size)

            db.readTransaction {
                assertEquals(1, table.select { where { Secrets.secret eq secretValue } }.toList().size)
            }

            db.transaction {
                table.update {
                    set(Secrets.label, "updated")
                    where { Secrets.id eq 1 }
                }
            }

            assertEquals(1, table.select().asFlow().take(1).toList().size)
            assertNotNull(db.schema.inspect().tables["secrets"])

            // Failure event with errorClass
            assertFailsWith<ConstraintViolationException> {
                table.insert {
                    this[Secrets.id] = 1
                    this[Secrets.label] = "dup"
                    this[Secrets.secret] = secretValue
                }
            }

            // Literal secret inside raw SQL is also redacted in fingerprint
            assertEquals(1, db.query("SELECT id FROM secrets WHERE secret = '$secretValue'").toList().size)

            val kinds = events.map { it.kind }.toSet()
            assertTrue(OperationKind.MIGRATION in kinds)
            assertTrue(OperationKind.WRITE in kinds)
            assertTrue(OperationKind.QUERY in kinds)
            assertTrue(OperationKind.TRANSACTION in kinds)
            assertTrue(OperationKind.READ_TRANSACTION in kinds)
            assertTrue(OperationKind.STREAM in kinds)
            assertTrue(OperationKind.SCHEMA_INSPECT in kinds)

            val insertEvent = events.first { it.kind == OperationKind.WRITE && it.fingerprint.startsWith("INSERT") }
            assertEquals(ExecutionLane.WRITER, insertEvent.lane)
            assertEquals(1, insertEvent.affectedRows)
            assertEquals(OperationOutcome.SUCCESS, insertEvent.outcome)
            assertFalse(insertEvent.duration.isNegative())

            val queryEvent = events.first { it.kind == OperationKind.QUERY && it.fingerprint.contains("WHERE secret = ?") }
            assertEquals(ExecutionLane.READER, queryEvent.lane)
            assertEquals(OperationOutcome.SUCCESS, queryEvent.outcome)

            val failedEvent = events.last { it.kind == OperationKind.WRITE && it.outcome == OperationOutcome.FAILURE }
            assertEquals("ConstraintViolationException", failedEvent.errorClass)

            val streamEvent = events.first { it.kind == OperationKind.STREAM }
            assertEquals(ExecutionLane.READER, streamEvent.lane)
            assertEquals(1, streamEvent.affectedRows)
            assertEquals(OperationOutcome.CANCELLED, streamEvent.outcome)

            // Bound secrets must NEVER appear in any event fingerprint, warning, or log record
            for (event in events) {
                assertFalse(event.fingerprint.contains(secretValue), "Secret leaked in fingerprint: ${event.fingerprint}")
                assertFalse(event.cleanupWarning?.contains(secretValue) == true)
                assertFalse(event.toString().contains(secretValue))
            }
            for (record in logRecords) {
                assertFalse(record.message?.contains(secretValue) == true)
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun `slow query threshold marks slow events, logs JUL warning, and increments slowQueryCount deterministically`(@TempDir tempDir: Path) = runRealTimeTest {
        val fakeClock = TestTimeSource()
        val events = CopyOnWriteArrayList<DatabaseEvent>()
        val warnings = CopyOnWriteArrayList<LogRecord>()
        val slowLogger = Logger.getLogger("elydabs.test.observability.slow").apply {
            useParentHandlers = false
            addHandler(recordingHandler(warnings))
        }

        val db = database {
            sqlite(tempDir.resolve("obs_slow.db"))
            observability {
                slowQueryThreshold = 100.milliseconds
                timeSource = fakeClock
                warnLogger = slowLogger
                listener = DatabaseEventListener { event ->
                    events += event
                }
            }
        }
        db.open()
        try {
            db.execute("""CREATE TABLE "t" ("id" INTEGER PRIMARY KEY)""")
            events.clear()
            warnings.clear()

            // Fast operation (0ms on TestTimeSource)
            db.query("SELECT 1").toList()
            assertFalse(events.single().slow)
            assertEquals(0L, db.metrics().slowQueryCount)
            assertTrue(warnings.isEmpty())

            // Slow operation: advance TestTimeSource while inside transaction block
            events.clear()
            db.transaction {
                fakeClock += 250.milliseconds
                db.execute("INSERT INTO t (id) VALUES (?)", 1L)
            }

            val txEvent = events.single { it.kind == OperationKind.TRANSACTION }
            assertTrue(txEvent.slow, "Transaction exceeding 100ms threshold must be marked slow")
            assertEquals(250.milliseconds, txEvent.duration)
            assertEquals(1L, db.metrics().slowQueryCount)
            assertEquals(1, warnings.count { it.level == Level.WARNING && (it.message?.contains("Slow TRANSACTION") == true) })
        } finally {
            db.close()
        }
    }

    @Test
    fun `rollbackCount increments on exception rollback, timeout, and cancellation`(@TempDir tempDir: Path) = runRealTimeTest {
        val events = CopyOnWriteArrayList<DatabaseEvent>()
        val db = database {
            sqlite(tempDir.resolve("obs_rollbacks.db"))
            execution { transactionTimeout = 60.milliseconds }
            observability { listener = DatabaseEventListener { events += it } }
        }
        db.open()
        try {
            val table = db.table(Secrets)
            table.createIfAbsent()

            // Committed tx + readTransaction do NOT increment rollbackCount
            db.transaction {
                table.insert {
                    this[Secrets.id] = 1
                    this[Secrets.label] = "ok"
                    this[Secrets.secret] = "s"
                }
            }
            db.readTransaction {
                table.select().toList()
            }
            assertEquals(0L, db.metrics().rollbackCount)

            // 1. Exception rollback
            assertFailsWith<IllegalStateException> {
                db.transaction {
                    table.insert {
                        this[Secrets.id] = 2
                        this[Secrets.label] = "boom"
                        this[Secrets.secret] = "s"
                    }
                    throw IllegalStateException("rollback me")
                }
            }
            assertEquals(1L, db.metrics().rollbackCount)

            // 2. Timeout rollback
            assertFailsWith<TransactionTimeoutException> {
                db.transaction {
                    delay(5.seconds)
                }
            }
            assertEquals(2L, db.metrics().rollbackCount)

            // 3. Cancellation rollback
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val job = launch {
                db.transaction {
                    entered.complete(Unit)
                    release.await()
                }
            }
            entered.await()
            job.cancel()
            release.complete(Unit)
            job.join()
            assertEquals(3L, db.metrics().rollbackCount)

            val cancelledTxEvent = events.last { it.kind == OperationKind.TRANSACTION }
            assertEquals(OperationOutcome.CANCELLED, cancelledTxEvent.outcome)
        } finally {
            db.close()
        }
    }

    @Test
    fun `writerQueueLength reports queued writers behind parked writer`(@TempDir tempDir: Path) = runRealTimeTest {
        val db = database { sqlite(tempDir.resolve("obs_queue.db")) }
        db.open()
        try {
            db.execute("""CREATE TABLE "q" ("id" INTEGER PRIMARY KEY)""")
            assertEquals(0, db.metrics().writerQueueLength)
            assertEquals(0, db.metrics().activeOperations)

            val parked = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()

            val holder = launch {
                db.transaction {
                    parked.complete(Unit)
                    release.await()
                }
            }
            parked.await()

            // Start queued writer up to its suspension point (writerMutex.lock) deterministically
            val queued = launch(start = CoroutineStart.UNDISPATCHED) {
                db.execute("INSERT INTO q (id) VALUES (?)", 1L)
            }

            val m = db.metrics()
            assertTrue(m.writerQueueLength >= 1, "Expected writerQueueLength >= 1, got ${m.writerQueueLength}")
            assertTrue(m.activeOperations >= 2, "Expected activeOperations >= 2, got ${m.activeOperations}")

            release.complete(Unit)
            holder.join()
            queued.join()

            assertEquals(0, db.metrics().writerQueueLength)
            assertEquals(0, db.metrics().activeOperations)
        } finally {
            db.close()
        }
    }

    @Test
    fun `listener exceptions never break DB operations and CancellationException is never swallowed`(@TempDir tempDir: Path) = runRealTimeTest {
        val throwCancel = AtomicBoolean(false)
        val warnings = CopyOnWriteArrayList<LogRecord>()
        val logger = Logger.getLogger("elydabs.test.observability.listener_err").apply {
            useParentHandlers = false
            addHandler(recordingHandler(warnings))
        }

        val db = database {
            sqlite(tempDir.resolve("obs_listener_err.db"))
            observability {
                warnLogger = logger
                listener = DatabaseEventListener {
                    if (throwCancel.get()) throw CancellationException("listener cancelled")
                    throw IllegalStateException("listener bug")
                }
            }
        }
        db.open()
        try {
            db.execute("""CREATE TABLE "t" ("id" INTEGER PRIMARY KEY)""")
            val rows = db.query("SELECT 1 AS v").toList()
            assertEquals(1, rows.single().int("v"))
            assertTrue(warnings.any { it.level == Level.WARNING && (it.message?.contains("DatabaseEventListener threw") == true) })

            throwCancel.set(true)
            assertFailsWith<CancellationException> {
                db.query("SELECT 1 AS v").toList()
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun `P1 post-commit cleanup failure emits DatabaseEvent with cleanupWarning`(@TempDir tempDir: Path) = runRealTimeTest {
        val events = CopyOnWriteArrayList<DatabaseEvent>()
        val failAutoCommitTrue = AtomicBoolean(false)
        val warnings = CopyOnWriteArrayList<LogRecord>()
        val logger = Logger.getLogger("elydabs.test.observability.p1_event").apply {
            useParentHandlers = false
            addHandler(recordingHandler(warnings))
        }

        val db = database {
            sqlite(tempDir.resolve("obs_p1_cleanup.db"))
            observability {
                warnLogger = logger
                listener = DatabaseEventListener { events += it }
            }
        }
        db.openInternalWithAdapter(
            connectionAdapter = { conn -> wrapAutoCommitTrueFailure(conn, failAutoCommitTrue) },
        )
        try {
            val table = db.table(Secrets)
            table.createIfAbsent()
            events.clear()

            failAutoCommitTrue.set(true)
            val result = db.transaction {
                table.insert {
                    this[Secrets.id] = 1
                    this[Secrets.label] = "ok"
                    this[Secrets.secret] = "super-secret-password-123"
                }
                "committed"
            }

            assertEquals("committed", result)
            val txEvent = events.single { it.kind == OperationKind.TRANSACTION }
            assertEquals(OperationOutcome.SUCCESS, txEvent.outcome)
            assertNull(txEvent.errorClass)
            val cleanupWarning = txEvent.cleanupWarning
            assertNotNull(cleanupWarning)
            assertTrue(cleanupWarning.contains("Post-commit cleanup failed"))
            assertTrue(warnings.any { it.level == Level.WARNING })
        } finally {
            db.close()
        }
    }

    private fun recordingHandler(records: CopyOnWriteArrayList<LogRecord>): Handler = object : Handler() {
        override fun publish(record: LogRecord) {
            records += record
        }

        override fun flush() {}

        override fun close() {}
    }

    private fun wrapAutoCommitTrueFailure(delegate: Connection, fail: AtomicBoolean): Connection =
        Proxy.newProxyInstance(
            Connection::class.java.classLoader,
            arrayOf(Connection::class.java),
        ) { _, method, args ->
            if (method.name == "setAutoCommit" && args?.getOrNull(0) == true && fail.compareAndSet(true, false)) {
                throw SQLException("simulated post-commit autoCommit failure", "08006", 1)
            }
            try {
                method.invoke(delegate, *(args ?: emptyArray()))
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        } as Connection
}
