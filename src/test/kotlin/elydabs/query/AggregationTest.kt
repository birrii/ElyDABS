package elydabs.query

import elydabs.runtime.database
import elydabs.schema.Table
import elydabs.sqlite.SqliteDialect
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

private object Sales : Table("sales") {
    val id by long().primaryKey()
    val category by text()
    val amount by long()
    val note by text().nullable()
}

private object OtherAggTable : Table("other_agg") {
    val id by long().primaryKey()
}

class AggregationTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `golden SQL for count sum min max avg with groupBy and aliases`() {
        val totalCnt = countAll() alias "total_cnt"
        val nonNullNotes = count(Sales.note) alias "note_cnt"
        val sumAmt = sum(Sales.amount) alias "sum_amt"
        val minAmt = min(Sales.amount)
        val maxAmt = max(Sales.amount)
        val avgAmt = avg(Sales.amount) alias "avg_amt"

        val compiled = SqliteDialect.compile(
            buildSelect(Sales) {
                columns(Sales.category, totalCnt, nonNullNotes, sumAmt, minAmt, maxAmt, avgAmt)
                where { Sales.amount gt 0L }
                groupBy(Sales.category)
                orderBy(sumAmt.desc(), Sales.category.asc())
            },
        )
        assertEquals(
            """SELECT "sales"."category", COUNT(*) AS "total_cnt", COUNT("sales"."note") AS "note_cnt", SUM("sales"."amount") AS "sum_amt", MIN("sales"."amount"), MAX("sales"."amount"), AVG("sales"."amount") AS "avg_amt" FROM "sales" WHERE ("sales"."amount" > ?) GROUP BY "sales"."category" ORDER BY "sum_amt" DESC, "sales"."category" ASC""",
            compiled.sql,
        )
        assertEquals(listOf(0L), compiled.bindings.map { it.value })

        // Ownership validation rejects foreign table columns in aggregate or groupBy
        assertFailsWith<InvalidQueryException> {
            buildSelect(Sales) { columns(sum(OtherAggTable.id)) }
        }
        assertFailsWith<InvalidQueryException> {
            buildSelect(Sales) { groupBy(OtherAggTable.id) }
        }
    }

    @Test
    fun `aggregation integration test covers groupBy empty table NULL aggregates and distinct aliases`() = runTest {
        val db = database { sqlite(tempDir.resolve("agg.db")) }
        db.open()
        try {
            val sales = db.table(Sales)
            sales.createIfAbsent()

            // Empty table: COUNT(*) = 0, SUM/MIN/MAX/AVG = null
            val emptyCnt = countAll()
            val emptySum = sum(Sales.amount)
            val emptyMin = min(Sales.amount)
            val emptyMax = max(Sales.amount)
            val emptyAvg = avg(Sales.amount)
            val emptyRow = sales.select {
                columns(emptyCnt, emptySum, emptyMin, emptyMax, emptyAvg)
            }.singleOrNull()!!
            assertEquals(0L, emptyRow[emptyCnt])
            assertNull(emptyRow[emptySum])
            assertNull(emptyRow[emptyMin])
            assertNull(emptyRow[emptyMax])
            assertNull(emptyRow[emptyAvg])

            // Populate two categories
            sales.insertAll(
                listOf(
                    Triple(1L, "weapons", 100L to "sword"),
                    Triple(2L, "weapons", 300L to null),
                    Triple(3L, "potions", 50L to "heal"),
                    Triple(4L, "potions", 150L to "mana"),
                    Triple(5L, "potions", 100L to null),
                ),
            ) { (id, cat, amtNote) ->
                this[Sales.id] = id
                this[Sales.category] = cat
                this[Sales.amount] = amtNote.first
                this[Sales.note] = amtNote.second
            }

            val cntAll = countAll() alias "cnt"
            val cntNote = count(Sales.note) alias "noted"
            val sumAmount = sum(Sales.amount) alias "total"
            val minAmount = min(Sales.amount)
            val maxAmount = max(Sales.amount)
            val avgAmount = avg(Sales.amount)

            val grouped = sales.select {
                columns(Sales.category, cntAll, cntNote, sumAmount, minAmount, maxAmount, avgAmount)
                groupBy(Sales.category)
                orderBy(sumAmount.desc(), Sales.category.asc())
            }.toList()

            assertEquals(2, grouped.size)

            val weapons = grouped[0]
            assertEquals("weapons", weapons[Sales.category])
            assertEquals(2L, weapons[cntAll])
            assertEquals(1L, weapons[cntNote])
            assertEquals(400L, weapons[sumAmount])
            assertEquals(100L, weapons[minAmount])
            assertEquals(300L, weapons[maxAmount])
            assertEquals(200.0, weapons[avgAmount])

            val potions = grouped[1]
            assertEquals("potions", potions[Sales.category])
            assertEquals(3L, potions[cntAll])
            assertEquals(2L, potions[cntNote])
            assertEquals(300L, potions[sumAmount])
            assertEquals(50L, potions[minAmount])
            assertEquals(150L, potions[maxAmount])
            assertEquals(100.0, potions[avgAmount])

            // Query.count() rejects groupBy
            assertFailsWith<InvalidQueryException> {
                sales.select { groupBy(Sales.category) }.count()
            }
        } finally {
            db.close()
        }
    }
}
