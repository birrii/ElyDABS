package elydabs.query

import elydabs.runtime.database
import elydabs.schema.Table
import elydabs.sqlite.SqliteVersion
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import java.math.BigDecimal
import java.nio.file.Path
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RawSqlContractTest {

    object Players : Table("players") {
        val id by uuid().primaryKey()
        val name by varchar(16)
        val balance by long().default(0L)
        val lastSeen by instant("last_seen").nullable()
    }

    @Test
    fun `binds all Section 9 supported parameter types and null`() {
        val uuid = UUID.randomUUID()
        val instant = Instant.ofEpochMilli(1_700_000_000_000L)
        val bytes = byteArrayOf(1, 2, 3)

        val compiled = compileRawSql(
            "SELECT ?, ?, ?, ?, ?, ?, ?, ?, ?",
            42,
            1000L,
            true,
            "Steve",
            uuid,
            instant,
            3.14,
            bytes,
            null,
        )

        assertEquals(9, compiled.bindings.size)
        assertEquals(42, compiled.bindings[0].value)
        assertEquals(1000L, compiled.bindings[1].value)
        assertEquals(true, compiled.bindings[2].value)
        assertEquals("Steve", compiled.bindings[3].value)
        assertEquals(uuid, compiled.bindings[4].value)
        assertEquals(instant, compiled.bindings[5].value)
        assertEquals(3.14, compiled.bindings[6].value)
        assertContentEquals(bytes, compiled.bindings[7].value as ByteArray)
        assertNull(compiled.bindings[8].value)
    }

    @Test
    fun `rejects unsupported parameter types including BigDecimal and blank SQL`() {
        assertFailsWith<UnsupportedParameterTypeException> {
            compileRawSql("SELECT ?", BigDecimal("12.34"))
        }
        assertFailsWith<UnsupportedParameterTypeException> {
            compileRawSql("SELECT ?", LocalDate.now())
        }
        assertFailsWith<UnsupportedParameterTypeException> {
            compileRawSql("SELECT ?", listOf(1, 2))
        }
        assertFailsWith<UnsupportedParameterTypeException> {
            compileRawSql("SELECT ?", Any())
        }
        assertFailsWith<InvalidQueryException> {
            compileRawSql("   ")
        }
    }

    @Test
    fun `executes raw SQL query and execute on temp SQLite file and verifies SQLite version`(@TempDir tempDir: Path) = runTest {
        val db = database { sqlite(tempDir.resolve("raw.db")) }
        db.open()
        try {
            val versionStr = db.query("SELECT sqlite_version() AS v").map { it.string("v") }.firstOrNull()!!
            val parsed = SqliteVersion.parse(versionStr)
            assertTrue(parsed >= SqliteVersion.RETURNING_MIN, "Expected SQLite >= 3.35.0, got $parsed")

            val players = db.table(Players)
            players.createIfAbsent()

            val id = UUID.randomUUID()
            val seen = Instant.ofEpochMilli(1_700_000_000_250L)
            val inserted = db.execute(
                "INSERT INTO \"players\" (\"id\", \"name\", \"balance\", \"last_seen\") VALUES (?, ?, ?, ?)",
                id, "Steve", 500L, seen,
            )
            assertEquals(1, inserted)

            val updated = db.execute(
                "UPDATE \"players\" SET \"balance\" = \"balance\" + ? WHERE \"id\" = ?",
                250L, id,
            )
            assertEquals(1, updated)

            val row = db.query(
                "SELECT \"id\", \"name\", \"balance\", \"last_seen\" FROM \"players\" WHERE \"balance\" > ?",
                600L,
            ).firstOrNull()!!

            assertEquals(id, row.uuid("id"))
            assertEquals("Steve", row.string("name"))
            assertEquals(750L, row.long("balance"))
            assertEquals(seen, row.instant("last_seen"))
            assertFailsWith<MissingColumnException> { row.string("missing_col") }
        } finally {
            db.close()
        }
    }
}
