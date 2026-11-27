package elydabs.jdbc

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.sql.DriverManager
import java.sql.SQLException
import java.sql.Statement
import java.util.Properties
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
}
