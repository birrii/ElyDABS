package elydabs.runtime

import elydabs.query.CommitOutcomeUncertainException
import elydabs.query.ConnectionFailureException
import elydabs.query.DatabaseClosedException
import elydabs.query.QueryFailureException
import elydabs.query.TransactionFailureException
import elydabs.query.eq
import elydabs.schema.Table
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.sqlite.SQLiteCommitListener
import org.sqlite.SQLiteConnection
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.nio.file.Path
import java.sql.Connection
import java.sql.SQLException
import java.sql.Statement
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger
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

    @Test
    fun `P1 - transaction returns result and persists rows when post-commit autoCommit cleanup fails and heals connection`(@TempDir tempDir: Path) = runRealTimeTest {
        val db = database { sqlite(tempDir.resolve("p1_tx_post_commit.db")) }
        val openCount = AtomicInteger(0)
        val failAutoCommitTrue = AtomicBoolean(false)
        val warnings = CopyOnWriteArrayList<LogRecord>()
        val logger = Logger.getLogger(Database::class.java.name)
        val handler = recordingHandler(warnings)
        logger.addHandler(handler)

        db.openInternalWithAdapter(
            initHook = { openCount.incrementAndGet() },
            connectionAdapter = { conn -> wrapForCleanupFailure(conn, failAutoCommitTrue = failAutoCommitTrue) },
        )
        try {
            val items = db.table(Items)
            items.createIfAbsent()
            val opensBefore = openCount.get()

            failAutoCommitTrue.set(true)
            val result = db.transaction {
                items.insert { this[Items.id] = 1; this[Items.label] = "committed-despite-cleanup" }
                "tx-ok"
            }

            assertEquals("tx-ok", result)
            assertTrue(openCount.get() > opensBefore, "Dirty writer connection must be replaced after post-commit cleanup failure")
            assertTrue(warnings.any { it.level == Level.WARNING && (it.message?.contains("Post-commit cleanup failed") == true) })
            assertEquals("committed-despite-cleanup", items.select { where { Items.id eq 1 } }.singleOrNull()?.get(Items.label))

            // Verify fresh replacement connection has autoCommit=true and subsequent transactions behave normally
            db.transaction {
                items.insert { this[Items.id] = 2; this[Items.label] = "after-heal" }
            }
            assertEquals(2L, items.select().count())
            assertEquals(0, db.activeOperations)
            assertFalse(db.isWriterLocked)
        } finally {
            logger.removeHandler(handler)
            db.close()
        }
    }

    @Test
    fun `P1 - migrate with disableForeignKeys succeeds and heals when post-commit autoCommit or PRAGMA foreign_keys ON fails`(@TempDir tempDir: Path) = runRealTimeTest {
        // Case A: autoCommit = true fails after step commit
        run {
            val db = database { sqlite(tempDir.resolve("p1_migrate_autocommit.db")) }
            val openCount = AtomicInteger(0)
            val failAutoCommitTrue = AtomicBoolean(false)
            val warnings = CopyOnWriteArrayList<LogRecord>()
            val logger = Logger.getLogger(Database::class.java.name)
            val handler = recordingHandler(warnings)
            logger.addHandler(handler)

            db.openInternalWithAdapter(
                initHook = { openCount.incrementAndGet() },
                connectionAdapter = { conn -> wrapForCleanupFailure(conn, failAutoCommitTrue = failAutoCommitTrue) },
            )
            try {
                val opensBefore = openCount.get()
                val plan = migrations {
                    version(1, disableForeignKeys = true) {
                        execute("CREATE TABLE parents (id INTEGER PRIMARY KEY)")
                        failAutoCommitTrue.set(true)
                    }
                }
                val report = db.migrate(plan)
                assertEquals(MigrationReport(0, 1, listOf(1)), report)
                assertEquals(1, db.query("PRAGMA user_version").singleOrNull()?.int("user_version"))
                assertTrue(openCount.get() > opensBefore, "Dirty connection must be replaced")
                assertTrue(warnings.any { it.level == Level.WARNING })
                assertEquals(1, db.query("PRAGMA foreign_keys").singleOrNull()?.int("foreign_keys"))
                db.execute("INSERT INTO parents (id) VALUES (?)", 10L)
                assertEquals(1L, db.query("SELECT COUNT(*) AS c FROM parents").singleOrNull()?.long("c"))
            } finally {
                logger.removeHandler(handler)
                db.close()
            }
        }

        // Case B: PRAGMA foreign_keys = ON fails after step commit & autoCommit = true
        run {
            val db = database { sqlite(tempDir.resolve("p1_migrate_fk_restore.db")) }
            val openCount = AtomicInteger(0)
            val failForeignKeysOn = AtomicBoolean(false)
            val warnings = CopyOnWriteArrayList<LogRecord>()
            val logger = Logger.getLogger(Database::class.java.name)
            val handler = recordingHandler(warnings)
            logger.addHandler(handler)

            db.openInternalWithAdapter(
                initHook = { openCount.incrementAndGet() },
                connectionAdapter = { conn -> wrapForCleanupFailure(conn, failForeignKeysOn = failForeignKeysOn) },
            )
            try {
                val opensBefore = openCount.get()
                val plan = migrations {
                    version(1, disableForeignKeys = true) {
                        execute("CREATE TABLE parents (id INTEGER PRIMARY KEY)")
                        execute("CREATE TABLE children (id INTEGER PRIMARY KEY, parent_id INTEGER NOT NULL REFERENCES parents(id))")
                        failForeignKeysOn.set(true)
                    }
                }
                val report = db.migrate(plan)
                assertEquals(MigrationReport(0, 1, listOf(1)), report)
                assertEquals(1, db.query("PRAGMA user_version").singleOrNull()?.int("user_version"))
                assertTrue(openCount.get() > opensBefore, "Dirty connection must be replaced when PRAGMA foreign_keys = ON fails")
                assertTrue(warnings.any { it.level == Level.WARNING && (it.message?.contains("foreign_keys") == true) })

                val fkAfter = db.runOnWriterForTest { c, _ ->
                    c.createStatement().use { st -> st.executeQuery("PRAGMA foreign_keys").use { rs -> rs.next(); rs.getInt(1) } }
                }
                assertEquals(1, fkAfter)
                db.execute("INSERT INTO parents (id) VALUES (?)", 1L)
                db.execute("INSERT INTO children (id, parent_id) VALUES (?, ?)", 10L, 1L)
                assertEquals(0, db.activeOperations)
                assertFalse(db.isWriterLocked)
            } finally {
                logger.removeHandler(handler)
                db.close()
            }
        }
    }

    @Test
    fun `P1 - H6 cancel-around-commit with post-commit cleanup failure still throws CancellationException and heals connection`(@TempDir tempDir: Path) = runRealTimeTest {
        val commitEntered = CountDownLatch(1)
        val releaseCommit = CountDownLatch(1)
        val armed = AtomicBoolean(false)
        val failAutoCommitTrue = AtomicBoolean(false)
        val openCount = AtomicInteger(0)
        val warnings = CopyOnWriteArrayList<LogRecord>()
        val logger = Logger.getLogger(Database::class.java.name)
        val handler = recordingHandler(warnings)
        logger.addHandler(handler)

        val db = database {
            sqlite(tempDir.resolve("p1_h6_post_commit_cleanup.db")) {
                wal = true
                readers = 1
            }
        }
        db.openInternalWithAdapter(
            initHook = { conn ->
                openCount.incrementAndGet()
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
            },
            connectionAdapter = { conn -> wrapForCleanupFailure(conn, failAutoCommitTrue = failAutoCommitTrue) },
        )
        try {
            val items = db.table(Items)
            items.createIfAbsent()
            val opensBefore = openCount.get()

            var callerCaught: Throwable? = null
            val job = launch {
                try {
                    db.transaction {
                        items.insert { this[Items.id] = 1; this[Items.label] = "h6-committed" }
                        armed.set(true)
                        failAutoCommitTrue.set(true)
                    }
                } catch (t: Throwable) {
                    callerCaught = t
                    throw t
                }
            }

            assertTrue(commitEntered.await(5, TimeUnit.SECONDS))
            job.cancel()
            releaseCommit.countDown()
            job.join()

            assertTrue(callerCaught is CancellationException, "Expected CancellationException, got $callerCaught")
            assertTrue(callerCaught!!.suppressedExceptions.isNotEmpty(), "Post-commit cleanup error must be attached as suppressed")
            assertTrue(openCount.get() > opensBefore, "Dirty connection must be replaced after post-commit cleanup failure")
            assertTrue(warnings.any { it.level == Level.WARNING })

            // Committed row persisted and lane is completely healthy for subsequent writes
            assertEquals("h6-committed", items.select { where { Items.id eq 1 } }.singleOrNull()?.get(Items.label))
            db.transaction {
                items.insert { this[Items.id] = 2; this[Items.label] = "after-h6-heal" }
            }
            assertEquals(2L, items.select().count())
            assertEquals(0, db.activeOperations)
            assertFalse(db.isWriterLocked)
        } finally {
            logger.removeHandler(handler)
            db.close()
        }
    }

    @Test
    fun `P1 - post-commit cleanup failure when reopen fails fatally marks DB CLOSED without masking committed return`(@TempDir tempDir: Path) = runRealTimeTest {
        val dbPath = tempDir.resolve("p1_post_commit_fatal_reopen.db")
        val db = database { sqlite(dbPath) { wal = false } }
        val openCount = AtomicInteger(0)
        val failAutoCommitTrue = AtomicBoolean(false)

        db.openInternalWithAdapter(
            initHook = {
                if (openCount.incrementAndGet() > 1) {
                    throw SQLException("simulated fatal reopen failure")
                }
            },
            connectionAdapter = { conn -> wrapForCleanupFailure(conn, failAutoCommitTrue = failAutoCommitTrue) },
        )
        try {
            val items = db.table(Items)
            items.createIfAbsent()

            failAutoCommitTrue.set(true)
            val result = db.transaction {
                items.insert { this[Items.id] = 1; this[Items.label] = "durable" }
                "committed-result"
            }

            assertEquals("committed-result", result)
            assertEquals(DatabaseState.CLOSED, db.state)
            assertEquals(0, db.activeOperations)
        } finally {
            db.close()
        }

        // Verify committed row is actually persisted on disk
        val verifier = database { sqlite(dbPath) { wal = false } }
        verifier.open()
        try {
            val items = verifier.table(Items)
            assertEquals("durable", items.select { where { Items.id eq 1 } }.singleOrNull()?.get(Items.label))
        } finally {
            verifier.close()
        }
    }

    private fun recordingHandler(records: CopyOnWriteArrayList<LogRecord>): Handler = object : Handler() {
        override fun publish(record: LogRecord) {
            records += record
        }

        override fun flush() {}

        override fun close() {}
    }

    private fun wrapForCleanupFailure(
        delegate: Connection,
        failAutoCommitTrue: AtomicBoolean? = null,
        failForeignKeysOn: AtomicBoolean? = null,
    ): Connection {
        return Proxy.newProxyInstance(
            Connection::class.java.classLoader,
            arrayOf(Connection::class.java),
        ) { _, method, args ->
            if (method.name == "setAutoCommit" && args?.getOrNull(0) == true && failAutoCommitTrue?.compareAndSet(true, false) == true) {
                throw SQLException("simulated post-commit autoCommit = true failure", "08006", 1)
            }
            val result = try {
                method.invoke(delegate, *(args ?: emptyArray()))
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
            if (method.name == "createStatement" && result is Statement && failForeignKeysOn != null) {
                Proxy.newProxyInstance(
                    Statement::class.java.classLoader,
                    arrayOf(Statement::class.java),
                ) { _, stMethod, stArgs ->
                    if (stMethod.name == "execute" &&
                        stArgs?.getOrNull(0) == "PRAGMA foreign_keys = ON" &&
                        failForeignKeysOn.compareAndSet(true, false)
                    ) {
                        throw SQLException("simulated post-commit PRAGMA foreign_keys = ON failure", "08006", 1)
                    }
                    try {
                        stMethod.invoke(result, *(stArgs ?: emptyArray()))
                    } catch (e: InvocationTargetException) {
                        throw e.targetException
                    }
                } as Statement
            } else {
                result
            }
        } as Connection
    }
}
