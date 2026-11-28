package elydabs.jdbc

import org.junit.jupiter.api.io.TempDir
import org.sqlite.Function
import org.sqlite.SQLiteCommitListener
import org.sqlite.SQLiteConnection
import java.nio.file.Path
import java.sql.DriverManager
import java.sql.SQLException
import java.sql.Statement
import java.util.Properties
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SqliteDriverExperimentsTest {

    @Test
    fun `experiment - Statement cancel interrupts long-running SQLite query with SQLITE_INTERRUPT and keeps connection usable`(@TempDir tempDir: Path) {
        val url = "jdbc:sqlite:${tempDir.resolve("cancel_exp.db").toAbsolutePath()}"
        DriverManager.getConnection(url).use { conn ->
            val started = CountDownLatch(1)
            val stmtRef = AtomicReference<Statement?>(null)
            val caught = AtomicReference<Throwable?>(null)

            val worker = Thread {
                try {
                    conn.prepareStatement(
                        "WITH RECURSIVE cnt(x) AS (SELECT 1 UNION ALL SELECT x + 1 FROM cnt WHERE x < 500000000) SELECT COUNT(*) FROM cnt",
                    ).use { ps ->
                        stmtRef.set(ps)
                        started.countDown()
                        ps.executeQuery().use { rs -> rs.next() }
                    }
                } catch (t: Throwable) {
                    caught.set(t)
                }
            }
            worker.start()
            assertTrue(started.await(5, TimeUnit.SECONDS))

            // Poll until native SQLite execution is underway, then issue cancel() repeatedly until worker finishes
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (worker.isAlive && System.nanoTime() < deadline) {
                runCatching { stmtRef.get()?.cancel() }
                worker.join(20)
            }
            assertTrue(!worker.isAlive, "Worker thread did not finish after Statement.cancel()")

            val err = caught.get() as? SQLException
            assertNotNull(err, "Expected SQLException from cancelled query, got ${caught.get()}")
            // SQLite SQLITE_INTERRUPT is error code 9
            assertEquals(9, err.errorCode and 0xFF, "Expected SQLITE_INTERRUPT (9), got ${err.errorCode}: ${err.message}")

            // Verify connection remains usable after Statement.cancel()
            conn.createStatement().use { st ->
                st.executeQuery("SELECT 1").use { rs ->
                    assertTrue(rs.next())
                    assertEquals(1, rs.getInt(1))
                }
            }
        }
    }

    @Test
    fun `experiment - BEGIN IMMEDIATE via transaction_mode property vs manual BEGIN IMMEDIATE`(@TempDir tempDir: Path) {
        val dbFile = tempDir.resolve("immediate_exp.db").toAbsolutePath()
        val url = "jdbc:sqlite:$dbFile"

        // Setup table with WAL
        DriverManager.getConnection(url).use { setup ->
            setup.createStatement().use { st ->
                st.execute("PRAGMA journal_mode = WAL")
                st.execute("CREATE TABLE t (id INTEGER PRIMARY KEY)")
            }
        }

        // Approach A: sqlite-jdbc connection property transaction_mode=IMMEDIATE + autoCommit=false
        val props = Properties().apply {
            setProperty("transaction_mode", "IMMEDIATE")
            setProperty("busy_timeout", "50")
        }
        DriverManager.getConnection(url, props).use { c1 ->
            DriverManager.getConnection(url, props).use { c2 ->
                c1.autoCommit = false
                // Note: sqlite-jdbc issues BEGIN IMMEDIATE on setAutoCommit(false) or first statement.
                c1.createStatement().use { it.executeQuery("SELECT COUNT(*) FROM t").close() }

                // Because c1 holds RESERVED write lock (IMMEDIATE), c2 writing must fail with SQLITE_BUSY (code 5)
                var c2Error: SQLException? = null
                try {
                    c2.createStatement().use { it.executeUpdate("INSERT INTO t VALUES (1)") }
                } catch (e: SQLException) {
                    c2Error = e
                }
                assertNotNull(c2Error, "Expected SQLITE_BUSY on c2 while c1 holds IMMEDIATE transaction")
                assertEquals(5, c2Error.errorCode and 0xFF, "Expected SQLITE_BUSY (5), got ${c2Error.errorCode}: ${c2Error.message}")
                c1.rollback()
            }
        }

        // Approach B: manual BEGIN IMMEDIATE on default connection (autoCommit = true)
        DriverManager.getConnection(url).use { c1 ->
            DriverManager.getConnection(url).use { c2 ->
                c2.createStatement().use { it.execute("PRAGMA busy_timeout = 50") }
                c1.createStatement().use { it.execute("BEGIN IMMEDIATE") }
                c1.createStatement().use { it.executeQuery("SELECT COUNT(*) FROM t").close() }

                var c2Error: SQLException? = null
                try {
                    c2.createStatement().use { it.executeUpdate("INSERT INTO t VALUES (2)") }
                } catch (e: SQLException) {
                    c2Error = e
                }
                assertNotNull(c2Error, "Expected SQLITE_BUSY on c2 while c1 holds manual BEGIN IMMEDIATE")
                assertEquals(5, c2Error.errorCode and 0xFF)
                c1.createStatement().use { it.execute("COMMIT") }
            }
        }
    }

    @Test
    fun `experiment - PRAGMA query_only ON and OFF work inside BEGIN IMMEDIATE transaction`(@TempDir tempDir: Path) {
        val dbFile = tempDir.resolve("query_only_in_immediate.db").toAbsolutePath()
        val props = Properties().apply {
            setProperty("transaction_mode", "IMMEDIATE")
        }
        DriverManager.getConnection("jdbc:sqlite:$dbFile", props).use { conn ->
            conn.createStatement().use { it.execute("CREATE TABLE t (id INTEGER PRIMARY KEY, v TEXT)") }

            conn.autoCommit = false
            // Triggers BEGIN IMMEDIATE via transaction_mode=IMMEDIATE
            conn.createStatement().use { it.executeUpdate("INSERT INTO t VALUES (1, 'before')") }

            // Enable PRAGMA query_only = ON inside the active BEGIN IMMEDIATE transaction
            conn.createStatement().use { it.execute("PRAGMA query_only = ON") }
            var readOnlyErr: SQLException? = null
            try {
                conn.createStatement().use { st ->
                    st.executeQuery("WITH x AS (SELECT 1) INSERT INTO t VALUES (2, 'leaked') RETURNING id").close()
                }
            } catch (e: SQLException) {
                readOnlyErr = e
            }
            assertNotNull(readOnlyErr, "Expected SQLITE_READONLY inside BEGIN IMMEDIATE when PRAGMA query_only = ON")
            assertEquals(8, readOnlyErr.errorCode and 0xFF, "Expected SQLITE_READONLY (8), got ${readOnlyErr.errorCode}")

            // Restore PRAGMA query_only = OFF inside the same transaction and continue writing + COMMIT
            conn.createStatement().use { it.execute("PRAGMA query_only = OFF") }
            conn.createStatement().use { it.executeUpdate("INSERT INTO t VALUES (3, 'after')") }
            conn.commit()
            conn.autoCommit = true

            conn.createStatement().use { st ->
                st.executeQuery("SELECT COUNT(*) FROM t").use { rs ->
                    assertTrue(rs.next())
                    assertEquals(2, rs.getInt(1))
                }
            }
        }
    }

    @Test
    fun `experiment - empirical PRAGMA query_only ON matrix and PreparedStatement behavior on sqlite-jdbc 3_54_1_0`(@TempDir tempDir: Path) {
        data class ProbeResult(val category: String, val sql: String, val mode: String, val outcome: String)

        val results = mutableListOf<ProbeResult>()

        fun probeStatement(conn: java.sql.Connection, sql: String, usePreparedQuery: Boolean): String {
            return try {
                if (usePreparedQuery) {
                    conn.prepareStatement(sql).use { ps ->
                        ps.executeQuery().use { rs ->
                            if (rs.next()) "ALLOWED(row=${rs.getObject(1)})" else "ALLOWED(empty)"
                        }
                    }
                } else {
                    conn.createStatement().use { st ->
                        val hasRs = st.execute(sql)
                        if (hasRs) {
                            st.resultSet.use { rs ->
                                if (rs.next()) "ALLOWED(rs=${rs.getObject(1)})" else "ALLOWED(rs-empty)"
                            }
                        } else {
                            "ALLOWED(updateCount=${st.updateCount})"
                        }
                    }
                }
            } catch (e: SQLException) {
                "REJECTED(code=${e.errorCode}, base=${e.errorCode and 0xFF}, msg=${e.message})"
            }
        }

        for (wal in listOf(false, true)) {
            val dbFile = tempDir.resolve("probe_wal_$wal.db").toAbsolutePath()
            val attachFile = tempDir.resolve("attach_wal_$wal.db").toAbsolutePath()
            val vacuumIntoFile = tempDir.resolve("vacuum_into_wal_$wal.db").toAbsolutePath()
            val modeName = "wal=$wal,query_only=ON"

            // Initialize DB
            DriverManager.getConnection("jdbc:sqlite:$dbFile").use { setup ->
                setup.createStatement().use { st ->
                    if (wal) st.execute("PRAGMA journal_mode = WAL")
                    st.execute("CREATE TABLE t (id INTEGER PRIMARY KEY, v TEXT)")
                    st.execute("CREATE INDEX idx_t_v ON t(v)")
                    st.execute("INSERT INTO t VALUES (1, 'seed')")
                }
            }
            DriverManager.getConnection("jdbc:sqlite:$attachFile").use { setup ->
                setup.createStatement().use { it.execute("CREATE TABLE ext (k TEXT)") }
            }

            // 1. Fresh connection with PRAGMA query_only = ON (autocommit=true)
            val cases = listOf(
                // Transaction control
                "tx" to "BEGIN",
                "tx" to "BEGIN IMMEDIATE",
                "tx" to "SAVEPOINT sp1",
                "tx" to "RELEASE sp1",
                "tx" to "ROLLBACK",
                "tx" to "COMMIT",
                "tx" to "END",
                // Mutating PRAGMAs
                "pragma" to "PRAGMA foreign_keys = OFF",
                "pragma" to "PRAGMA journal_mode = DELETE",
                "pragma" to "PRAGMA busy_timeout = 123",
                "pragma" to "PRAGMA synchronous = OFF",
                "pragma" to "PRAGMA user_version = 77",
                "pragma" to "PRAGMA temp_store = MEMORY",
                "pragma" to "PRAGMA cache_size = 500",
                "pragma" to "PRAGMA defer_foreign_keys = ON",
                "pragma" to "PRAGMA wal_checkpoint(TRUNCATE)",
                "pragma" to "PRAGMA optimize",
                "pragma" to "PRAGMA shrink_memory",
                "pragma" to "PRAGMA query_only = OFF",
                // Attach / maintenance
                "maint" to "ATTACH DATABASE '${attachFile.toString().replace("'", "''")}' AS aux",
                "maint" to "DETACH DATABASE aux",
                "maint" to "VACUUM",
                "maint" to "VACUUM INTO '${vacuumIntoFile.toString().replace("'", "''")}'",
                "maint" to "ANALYZE",
                "maint" to "REINDEX",
                // Extension loading
                "ext" to "SELECT load_extension('nonexistent_ext')",
            )

            for ((cat, sql) in cases) {
                DriverManager.getConnection("jdbc:sqlite:$dbFile").use { conn ->
                    conn.createStatement().use {
                        it.execute("PRAGMA foreign_keys = ON")
                        it.execute("PRAGMA query_only = ON")
                    }
                    val out = probeStatement(conn, sql, usePreparedQuery = false)
                    results += ProbeResult(cat, sql, modeName, out)
                    if (sql.startsWith("PRAGMA journal_mode =")) {
                        val after = probeStatement(conn, "PRAGMA journal_mode", usePreparedQuery = true)
                        results += ProbeResult("pragma_verify", "PRAGMA journal_mode (after)", modeName, after)
                    }
                    if (sql.startsWith("ATTACH ")) {
                        results += ProbeResult("maint_followup", "INSERT INTO aux.ext VALUES ('x')", modeName, probeStatement(conn, "INSERT INTO aux.ext VALUES ('x')", false))
                        results += ProbeResult("maint_followup", "DETACH DATABASE aux", modeName, probeStatement(conn, "DETACH DATABASE aux", false))
                    }
                    if (sql == "SAVEPOINT sp1") {
                        results += ProbeResult("tx_followup", "RELEASE sp1 (after SAVEPOINT)", modeName, probeStatement(conn, "RELEASE sp1", false))
                    }
                }
            }

            // Verify journal_mode on a fresh connection if wal=true was mutated
            if (wal) {
                DriverManager.getConnection("jdbc:sqlite:$dbFile").use { setup ->
                    setup.createStatement().use { it.execute("PRAGMA journal_mode = WAL") }
                }
            }

            // 2. Inside BEGIN IMMEDIATE (transaction_mode=IMMEDIATE, autoCommit=false) with query_only = ON
            val txProps = Properties().apply { setProperty("transaction_mode", "IMMEDIATE") }
            for ((cat, sql) in listOf(
                "in_tx" to "SAVEPOINT sp_in_tx",
                "in_tx" to "COMMIT",
                "in_tx" to "END",
                "in_tx" to "ROLLBACK",
                "in_tx" to "PRAGMA query_only = OFF",
                "in_tx" to "PRAGMA defer_foreign_keys = ON",
                "in_tx" to "PRAGMA foreign_keys = OFF",
                "in_tx" to "PRAGMA user_version = 88",
                "in_tx" to "PRAGMA busy_timeout = 10",
                "in_tx" to "PRAGMA temp_store = MEMORY",
                "in_tx" to "PRAGMA cache_size = 100",
                "in_tx" to "PRAGMA synchronous = OFF",
                "in_tx" to "ATTACH DATABASE '${attachFile.toString().replace("'", "''")}' AS aux",
                "in_tx" to "ANALYZE",
                "in_tx" to "REINDEX",
                "in_tx" to "VACUUM",
                "in_tx" to "SELECT load_extension('nonexistent_ext')",
            )) {
                DriverManager.getConnection("jdbc:sqlite:$dbFile", txProps).use { conn ->
                    conn.autoCommit = false
                    conn.createStatement().use {
                        it.executeQuery("SELECT COUNT(*) FROM t").close()
                        it.execute("PRAGMA query_only = ON")
                    }
                    val out = probeStatement(conn, sql, usePreparedQuery = false)
                    results += ProbeResult(cat, sql, "$modeName,in_tx", out)
                    runCatching { conn.createStatement().use { it.execute("PRAGMA query_only = OFF") } }
                    runCatching { conn.rollback() }
                }
            }

            // 3. PreparedStatement.executeQuery() and executeUpdate() multi-statement & special statements
            DriverManager.getConnection("jdbc:sqlite:$dbFile").use { conn ->
                conn.createStatement().use { it.execute("PRAGMA query_only = ON") }
                for (sql in listOf(
                    "SELECT 1; INSERT INTO t VALUES (99, 'multi')",
                    "SELECT 1; PRAGMA query_only = OFF",
                    "BEGIN",
                    "COMMIT",
                    "SAVEPOINT sp_q",
                    "ANALYZE",
                    "REINDEX",
                    "SELECT load_extension('nonexistent_ext')",
                    "SELECT * FROM pragma_query_only(0)",
                    "SELECT * FROM pragma_foreign_keys(0)",
                    "SELECT * FROM pragma_wal_checkpoint('TRUNCATE')",
                    "SELECT * FROM pragma_optimize()",
                    "SELECT \"load_extension\"('nonexistent_ext')",
                )) {
                    val out = probeStatement(conn, sql, usePreparedQuery = true)
                    results += ProbeResult("ps_query", sql, modeName, out)
                }
                val qoAfter = probeStatement(conn, "PRAGMA query_only", usePreparedQuery = true)
                results += ProbeResult("ps_query_verify", "PRAGMA query_only (after multi)", modeName, qoAfter)
            }
            DriverManager.getConnection("jdbc:sqlite:$dbFile").use { conn ->
                val out = try {
                    conn.prepareStatement("INSERT INTO t VALUES (90, 'm1'); INSERT INTO t VALUES (91, 'm2')").use { ps ->
                        "ALLOWED(updateCount=${ps.executeUpdate()})"
                    }
                } catch (e: SQLException) {
                    "REJECTED(code=${e.errorCode}, msg=${e.message})"
                }
                val cnt = probeStatement(conn, "SELECT COUNT(*) FROM t WHERE id IN (90, 91)", usePreparedQuery = true)
                results += ProbeResult("ps_update_multi", "INSERT 90; INSERT 91", "wal=$wal,writable", "$out -> $cnt")
            }
        }

        val summary = results.joinToString("\n") { "[${it.mode}] (${it.category}) ${it.sql} => ${it.outcome}" }
        println("=== EMPIRICAL H2 MATRIX ===\n$summary\n=== END MATRIX ===")

        fun assertOutcome(mode: String, sqlPrefix: String, expectedPrefix: String) {
            val hit = results.firstOrNull { it.mode == mode && it.sql.startsWith(sqlPrefix) }
            assertNotNull(hit, "Missing probe entry for mode=$mode sql=$sqlPrefix")
            assertTrue(
                hit.outcome.startsWith(expectedPrefix),
                "Expected '$expectedPrefix' for [$mode] $sqlPrefix, got: ${hit.outcome}",
            )
        }

        for (wal in listOf(false, true)) {
            val m = "wal=$wal,query_only=ON"
            // Transaction control allowed under PRAGMA query_only = ON (except BEGIN IMMEDIATE)
            assertOutcome(m, "BEGIN", "ALLOWED(")
            assertOutcome(m, "BEGIN IMMEDIATE", "REJECTED(code=8,")
            assertOutcome(m, "SAVEPOINT sp1", "ALLOWED(")
            assertOutcome(m, "RELEASE sp1 (after SAVEPOINT)", "ALLOWED(")
            assertOutcome("$m,in_tx", "SAVEPOINT sp_in_tx", "ALLOWED(")
            assertOutcome("$m,in_tx", "COMMIT", "ALLOWED(")
            assertOutcome("$m,in_tx", "END", "ALLOWED(")
            assertOutcome("$m,in_tx", "ROLLBACK", "ALLOWED(")

            // Mutating PRAGMAs allowed vs blocked under PRAGMA query_only = ON
            assertOutcome(m, "PRAGMA foreign_keys = OFF", "ALLOWED(")
            assertOutcome(m, "PRAGMA journal_mode = DELETE", "ALLOWED(rs=delete)")
            assertOutcome(m, "PRAGMA journal_mode (after)", "ALLOWED(row=delete)")
            assertOutcome(m, "PRAGMA busy_timeout = 123", "ALLOWED(rs=123)")
            assertOutcome(m, "PRAGMA synchronous = OFF", "ALLOWED(")
            assertOutcome(m, "PRAGMA temp_store = MEMORY", "ALLOWED(")
            assertOutcome(m, "PRAGMA cache_size = 500", "ALLOWED(")
            assertOutcome(m, "PRAGMA defer_foreign_keys = ON", "ALLOWED(")
            assertOutcome(m, "PRAGMA wal_checkpoint(TRUNCATE)", "ALLOWED(")
            assertOutcome(m, "PRAGMA shrink_memory", "ALLOWED(")
            assertOutcome(m, "PRAGMA query_only = OFF", "ALLOWED(")
            assertOutcome(m, "PRAGMA user_version = 77", "REJECTED(code=8,")
            assertOutcome(m, "PRAGMA optimize", "REJECTED(code=8,")

            // Attach / maintenance
            assertOutcome(m, "ATTACH DATABASE", "ALLOWED(")
            assertOutcome(m, "INSERT INTO aux.ext", "REJECTED(code=8,")
            assertOutcome(m, "DETACH DATABASE aux", "ALLOWED(")
            assertOutcome(m, "VACUUM", "REJECTED(code=8,")
            assertOutcome(m, "VACUUM INTO", "REJECTED(code=8,")
            assertOutcome(m, "ANALYZE", "REJECTED(code=8,")
            assertOutcome(m, "REINDEX", "REJECTED(code=8,")

            // Extension loading
            assertOutcome(m, "SELECT load_extension", "REJECTED(code=1,")

            // PreparedStatement multi-statement executes only first statement
            assertOutcome(m, "PRAGMA query_only (after multi)", "ALLOWED(row=1)")
            assertOutcome("wal=$wal,writable", "INSERT 90; INSERT 91", "ALLOWED(updateCount=1) -> ALLOWED(row=1)")
        }
    }

    @Test
    fun `experiment H1 - Statement cancel mid-INSERT UPDATE DELETE inside BEGIN IMMEDIATE transaction`(@TempDir tempDir: Path) {
        val dbFile = tempDir.resolve("h1_interrupt_write_tx.db").toAbsolutePath()
        val url = "jdbc:sqlite:$dbFile"
        val props = Properties().apply {
            setProperty("transaction_mode", "IMMEDIATE")
            setProperty("busy_timeout", "50")
        }

        for (op in listOf("INSERT", "UPDATE", "DELETE")) {
            DriverManager.getConnection(url, props).use { setup ->
                setup.createStatement().use { st ->
                    st.execute("PRAGMA journal_mode = WAL")
                    st.execute("DROP TABLE IF EXISTS t")
                    st.execute("CREATE TABLE t (id INTEGER PRIMARY KEY, v TEXT)")
                    st.executeUpdate("INSERT INTO t VALUES (10, 'seed')")
                }
            }

            DriverManager.getConnection(url, props).use { conn ->
                val entered = CountDownLatch(1)
                val commits = AtomicInteger(0)
                val rollbacks = AtomicInteger(0)
                Function.create(conn, "SIGNAL_WRITE_ENTERED", object : Function() {
                    override fun xFunc() {
                        entered.countDown()
                        result(1)
                    }
                })
                (conn as SQLiteConnection).addCommitListener(object : SQLiteCommitListener {
                    override fun onCommit() {
                        commits.incrementAndGet()
                    }

                    override fun onRollback() {
                        rollbacks.incrementAndGet()
                    }
                })

                conn.autoCommit = false
                conn.createStatement().use { it.executeUpdate("INSERT INTO t VALUES (1, 'before')") }

                val stmtRef = AtomicReference<Statement?>(null)
                val workerErr = AtomicReference<Throwable?>(null)
                val sql = when (op) {
                    "INSERT" ->
                        "WITH RECURSIVE cnt(x) AS (SELECT SIGNAL_WRITE_ENTERED() UNION ALL SELECT x + 1 FROM cnt WHERE x < 500000000) " +
                            "INSERT INTO t SELECT 2, CAST(COUNT(*) AS TEXT) FROM cnt"
                    "UPDATE" ->
                        "UPDATE t SET v = (WITH RECURSIVE cnt(x) AS (SELECT SIGNAL_WRITE_ENTERED() UNION ALL SELECT x + 1 FROM cnt WHERE x < 500000000) SELECT CAST(COUNT(*) AS TEXT) FROM cnt) WHERE id = 10"
                    else ->
                        "DELETE FROM t WHERE id = 10 AND (WITH RECURSIVE cnt(x) AS (SELECT SIGNAL_WRITE_ENTERED() UNION ALL SELECT x + 1 FROM cnt WHERE x < 500000000) SELECT COUNT(*) FROM cnt) > 0"
                }

                val worker = Thread {
                    try {
                        conn.prepareStatement(sql).use { ps ->
                            stmtRef.set(ps)
                            ps.executeUpdate()
                        }
                    } catch (t: Throwable) {
                        workerErr.set(t)
                    }
                }
                worker.start()
                assertTrue(entered.await(5, TimeUnit.SECONDS), "$op did not enter SQLite")
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (worker.isAlive && System.nanoTime() < deadline) {
                    runCatching { stmtRef.get()?.cancel() }
                    worker.join(20)
                }
                assertTrue(!worker.isAlive, "$op worker did not stop after cancel()")

                val err = workerErr.get() as? SQLException
                val autoCommitAfterInterrupt = conn.autoCommit
                val rollbacksAfterInterrupt = rollbacks.get()

                // Check whether a second connection can immediately write (i.e., RESERVED lock dropped)
                val extCanWrite: String = DriverManager.getConnection(url, Properties().apply {
                    setProperty("busy_timeout", "0")
                }).use { ext ->
                    try {
                        ext.createStatement().use { it.executeUpdate("INSERT INTO t VALUES (99, 'ext')") }
                        "YES (lock released)"
                    } catch (e: SQLException) {
                        "NO (${e.errorCode and 0xFF}: ${e.message})"
                    }
                }

                // Check subsequent write on conn while conn.autoCommit is whatever it is
                val subsequentWriteResult: String = try {
                    val rows = conn.createStatement().use { it.executeUpdate("INSERT INTO t VALUES (2, 'after')") }
                    "OK (rows=$rows)"
                } catch (e: SQLException) {
                    "ERR (${e.errorCode and 0xFF}: ${e.message})"
                }

                // Check what another reader/connection sees right now (did row 2 autocommit?!)
                val extSeesRows: List<String> = DriverManager.getConnection(url, props).use { ext ->
                    ext.createStatement().use { st ->
                        st.executeQuery("SELECT id, v FROM t ORDER BY id").use { rs ->
                            buildList {
                                while (rs.next()) add("${rs.getInt(1)}:${rs.getString(2)}")
                            }
                        }
                    }
                }

                val commitResult: String = try {
                    conn.commit()
                    "OK (autoCommit=${conn.autoCommit})"
                } catch (e: SQLException) {
                    "ERR (${e.errorCode and 0xFF}: ${e.message})"
                }

                val rollbackResult: String = try {
                    conn.rollback()
                    "OK (autoCommit=${conn.autoCommit})"
                } catch (e: SQLException) {
                    "ERR (${e.errorCode and 0xFF}: ${e.message})"
                }

                val restoreAutoCommitResult: String = try {
                    conn.autoCommit = true
                    "OK (autoCommit=${conn.autoCommit})"
                } catch (e: SQLException) {
                    "ERR (${e.errorCode and 0xFF}: ${e.message}, autoCommitAfter=${conn.autoCommit})"
                }

                // Verify if a fresh transaction on conn works after restoreAutoCommitResult
                val nextTxWorks: String = try {
                    conn.autoCommit = false
                    conn.createStatement().use { it.executeUpdate("INSERT INTO t VALUES (3, 'next_tx')") }
                    conn.commit()
                    conn.autoCommit = true
                    "OK"
                } catch (e: SQLException) {
                    "ERR (${e.errorCode and 0xFF}: ${e.message})"
                }

                println(
                    """
                    [H1 EMPIRICAL $op]
                      interruptErr: code=${err?.errorCode} (base=${err?.errorCode?.and(0xFF)}), msg=${err?.message}
                      conn.autoCommit after interrupt: $autoCommitAfterInterrupt
                      onRollback callbacks after interrupt: $rollbacksAfterInterrupt
                      external connection can write after interrupt: $extCanWrite
                      subsequent write on conn: $subsequentWriteResult
                      external connection sees rows: $extSeesRows
                      conn.commit(): $commitResult
                      conn.rollback(): $rollbackResult
                      conn.autoCommit = true: $restoreAutoCommitResult
                      next tx on conn: $nextTxWorks
                    """.trimIndent()
                )
                assertNotNull(err)
                assertEquals(9, err.errorCode and 0xFF)
            }
        }
    }

    @Test
    fun `experiment H1b - Statement cancel mid-SELECT inside BEGIN IMMEDIATE transaction`(@TempDir tempDir: Path) {
        val dbFile = tempDir.resolve("h1_interrupt_read_in_tx.db").toAbsolutePath()
        val url = "jdbc:sqlite:$dbFile"
        val props = Properties().apply {
            setProperty("transaction_mode", "IMMEDIATE")
            setProperty("busy_timeout", "50")
        }
        DriverManager.getConnection(url, props).use { setup ->
            setup.createStatement().use { st ->
                st.execute("PRAGMA journal_mode = WAL")
                st.execute("CREATE TABLE t (id INTEGER PRIMARY KEY, v TEXT)")
            }
        }
        DriverManager.getConnection(url, props).use { conn ->
            val entered = CountDownLatch(1)
            val rollbacks = AtomicInteger(0)
            Function.create(conn, "SIGNAL_READ_ENTERED", object : Function() {
                override fun xFunc() {
                    entered.countDown()
                    result(1)
                }
            })
            (conn as SQLiteConnection).addCommitListener(object : SQLiteCommitListener {
                override fun onCommit() {}
                override fun onRollback() {
                    rollbacks.incrementAndGet()
                }
            })
            conn.autoCommit = false
            conn.createStatement().use { it.executeUpdate("INSERT INTO t VALUES (1, 'before_read')") }

            val stmtRef = AtomicReference<Statement?>(null)
            val workerErr = AtomicReference<Throwable?>(null)
            val worker = Thread {
                try {
                    conn.prepareStatement(
                        "WITH RECURSIVE cnt(x) AS (SELECT SIGNAL_READ_ENTERED() UNION ALL SELECT x + 1 FROM cnt WHERE x < 500000000) SELECT COUNT(*) FROM cnt",
                    ).use { ps ->
                        stmtRef.set(ps)
                        ps.executeQuery().use { rs -> rs.next() }
                    }
                } catch (t: Throwable) {
                    workerErr.set(t)
                }
            }
            worker.start()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (worker.isAlive && System.nanoTime() < deadline) {
                runCatching { stmtRef.get()?.cancel() }
                worker.join(20)
            }
            assertTrue(!worker.isAlive)
            val rollbacksAfter = rollbacks.get()
            val extCanWrite = DriverManager.getConnection(url, Properties().apply { setProperty("busy_timeout", "0") }).use { ext ->
                try {
                    ext.createStatement().use { it.executeUpdate("INSERT INTO t VALUES (99, 'ext')") }
                    "YES"
                } catch (e: SQLException) {
                    "NO (${e.errorCode and 0xFF})"
                }
            }
            val commitRes = try {
                conn.commit()
                "OK"
            } catch (e: SQLException) {
                "ERR (${e.errorCode and 0xFF}: ${e.message})"
            }
            println("[H1b READ IN WRITE TX] interrupt=${(workerErr.get() as? SQLException)?.errorCode?.and(0xFF)}, rollbacks=$rollbacksAfter, extCanWrite=$extCanWrite, commit=$commitRes")
            runCatching { conn.rollback() }
            runCatching { conn.autoCommit = true }
        }
    }
}
