package elydabs.sqlite

import elydabs.query.ConstraintViolationException
import elydabs.query.CreateTableStatement
import elydabs.query.asc
import elydabs.query.eq
import elydabs.query.gt
import elydabs.runtime.database
import elydabs.schema.Table
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import java.math.BigDecimal
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class SqlTypeAndDdlIntegrationTest {

    object AllTypes : Table("all_types") {
        val id by int().primaryKey()
        val i by int().nullable()
        val l by long().default(0L)
        val lNull by long("l_null").nullable()
        val b by boolean().default(true)
        val bNull by boolean("b_null").nullable()
        val s by varchar(8).default("O'Brien")
        val sNull by varchar(8, "s_null").nullable()
        val u by uuid().nullable()
        val uBin by uuidBinary("u_bin").nullable()
        val ts by instant().nullable()
        val d by double().nullable()
        val raw by blob().nullable()
        val money by bigDecimal(scale = 2).default(BigDecimal("0.00"))
        val moneyNull by bigDecimal(scale = 4, name = "money_null").nullable()
    }

    @Test
    fun `renders CHECK constraints for varchar, defaults with escaping, uuidBinary BLOB, and bigDecimal INTEGER`() {
        val sql = SqliteDialect.compile(CreateTableStatement(AllTypes)).sql
        assertEquals(
            """CREATE TABLE IF NOT EXISTS "all_types" (""" +
                """"id" INTEGER NOT NULL, """ +
                """"i" INTEGER, """ +
                """"l" INTEGER NOT NULL DEFAULT 0, """ +
                """"l_null" INTEGER, """ +
                """"b" INTEGER NOT NULL DEFAULT 1, """ +
                """"b_null" INTEGER, """ +
                """"s" TEXT NOT NULL DEFAULT 'O''Brien' CHECK (length("s") <= 8), """ +
                """"s_null" TEXT CHECK (length("s_null") <= 8), """ +
                """"u" TEXT, """ +
                """"u_bin" BLOB, """ +
                """"ts" INTEGER, """ +
                """"d" REAL, """ +
                """"raw" BLOB, """ +
                """"money" INTEGER NOT NULL DEFAULT 0, """ +
                """"money_null" INTEGER, """ +
                """PRIMARY KEY ("id"))""",
            sql,
        )
    }

    @Test
    fun `round-trips all SqlTypes including boundaries, NULLs, defaults, and enforces varchar CHECK on SQLite`(@TempDir tempDir: Path) = runTest {
        val db = database { sqlite(tempDir.resolve("types.db")) }
        db.open()
        try {
            val tbl = db.table(AllTypes)
            tbl.createIfAbsent()

            // Row 1: defaults + all nullable columns NULL
            tbl.insert { this[AllTypes.id] = 1 }
            val row1 = tbl.select { where { AllTypes.id eq 1 } }.firstOrNull()!!
            assertNull(row1[AllTypes.i])
            assertEquals(0L, row1[AllTypes.l])
            assertNull(row1[AllTypes.lNull])
            assertEquals(true, row1[AllTypes.b])
            assertNull(row1[AllTypes.bNull])
            assertEquals("O'Brien", row1[AllTypes.s])
            assertNull(row1[AllTypes.sNull])
            assertNull(row1[AllTypes.u])
            assertNull(row1[AllTypes.uBin])
            assertNull(row1[AllTypes.ts])
            assertNull(row1[AllTypes.d])
            assertNull(row1[AllTypes.raw])
            assertEquals(BigDecimal("0.00"), row1[AllTypes.money])
            assertNull(row1[AllTypes.moneyNull])

            // Row 2: boundary values
            val minUuid = UUID(0L, 0L)
            val maxUuid = UUID(-1L, -1L)
            val preEpoch = Instant.ofEpochMilli(-12_345L)
            val bytes = byteArrayOf(0, 1, 127, -128, -1)
            val bigMoney = BigDecimal("-9999999999999.12")

            tbl.insert {
                this[AllTypes.id] = 2
                this[AllTypes.i] = Int.MIN_VALUE
                this[AllTypes.l] = Long.MAX_VALUE
                this[AllTypes.lNull] = Long.MIN_VALUE
                this[AllTypes.b] = false
                this[AllTypes.bNull] = true
                this[AllTypes.s] = "12345678"
                this[AllTypes.sNull] = ""
                this[AllTypes.u] = minUuid
                this[AllTypes.uBin] = maxUuid
                this[AllTypes.ts] = preEpoch
                this[AllTypes.d] = -1.25e100
                this[AllTypes.raw] = bytes
                this[AllTypes.money] = bigMoney
                this[AllTypes.moneyNull] = BigDecimal("0.0001")
            }

            val row2 = tbl.select { where { AllTypes.id eq 2 } }.firstOrNull()!!
            assertEquals(Int.MIN_VALUE, row2[AllTypes.i])
            assertEquals(Long.MAX_VALUE, row2[AllTypes.l])
            assertEquals(Long.MIN_VALUE, row2[AllTypes.lNull])
            assertEquals(false, row2[AllTypes.b])
            assertEquals(true, row2[AllTypes.bNull])
            assertEquals("12345678", row2[AllTypes.s])
            assertEquals("", row2[AllTypes.sNull])
            assertEquals(minUuid, row2[AllTypes.u])
            assertEquals(maxUuid, row2[AllTypes.uBin])
            assertEquals(preEpoch, row2[AllTypes.ts])
            assertEquals(-1.25e100, row2[AllTypes.d])
            assertContentEquals(bytes, row2[AllTypes.raw])
            assertEquals(bigMoney, row2[AllTypes.money])
            assertEquals(BigDecimal("0.0001"), row2[AllTypes.moneyNull])

            // Numeric ORDER BY and comparison on fixed-scale BigDecimal (9.50 < 10.00, -2.00 < -1.00)
            tbl.insert { this[AllTypes.id] = 10; this[AllTypes.money] = BigDecimal("10.00") }
            tbl.insert { this[AllTypes.id] = 11; this[AllTypes.money] = BigDecimal("9.50") }
            tbl.insert { this[AllTypes.id] = 12; this[AllTypes.money] = BigDecimal("-2.00") }
            val ordered = tbl.select {
                where { AllTypes.money gt BigDecimal("-10.00") }
                orderBy(AllTypes.money.asc())
            }.map { it[AllTypes.money] }.toList()
            assertEquals(
                listOf(BigDecimal("-2.00"), BigDecimal("0.00"), BigDecimal("9.50"), BigDecimal("10.00")),
                ordered,
            )

            // Scale overflow must fail loudly instead of silently rounding
            assertFailsWith<ArithmeticException> {
                tbl.insert { this[AllTypes.id] = 13; this[AllTypes.money] = BigDecimal("1.234") }
            }

            // CHECK constraint must reject string longer than varchar(8)
            assertFailsWith<ConstraintViolationException> {
                tbl.insert {
                    this[AllTypes.id] = 3
                    this[AllTypes.s] = "123456789"
                }
            }
            assertFailsWith<ConstraintViolationException> {
                tbl.insert {
                    this[AllTypes.id] = 4
                    this[AllTypes.sNull] = "123456789"
                }
            }
        } finally {
            db.close()
        }
    }
}
