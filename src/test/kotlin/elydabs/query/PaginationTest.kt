package elydabs.query

import elydabs.runtime.Page
import elydabs.runtime.database
import elydabs.schema.Table
import elydabs.sqlite.SqliteDialect
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private object Scores : Table("scores") {
    val id by long().primaryKey()
    val player by text()
    val score by long()
}

class PaginationTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `golden SQL for limit offset and offset-only selects`() {
        val limitOffset = SqliteDialect.compile(
            buildSelect(Scores) {
                columns(Scores.id, Scores.score)
                orderBy(Scores.score.desc(), Scores.id.asc())
                limit(10)
                offset(20)
            },
        )
        assertEquals(
            """SELECT "scores"."id", "scores"."score" FROM "scores" ORDER BY "scores"."score" DESC, "scores"."id" ASC LIMIT 10 OFFSET 20""",
            limitOffset.sql,
        )

        val offsetOnly = SqliteDialect.compile(
            buildSelect(Scores) {
                columns(Scores.id)
                offset(5)
            },
        )
        assertEquals(
            """SELECT "scores"."id" FROM "scores" LIMIT -1 OFFSET 5""",
            offsetOnly.sql,
        )

        assertFailsWith<InvalidQueryException> {
            buildSelect(Scores) { offset(-1) }
        }
    }

    @Test
    fun `Query page helper paginates accurately and validates arguments`() = runTest {
        val db = database { sqlite(tempDir.resolve("pagination.db")) }
        db.open()
        try {
            val scores = db.table(Scores)
            scores.createIfAbsent()
            val seed = listOf(
                Triple(1L, "p1", 100L),
                Triple(2L, "p2", 200L),
                Triple(3L, "p3", 200L),
                Triple(4L, "p4", 300L),
                Triple(5L, "p5", 150L),
            )
            scores.insertAll(seed) { (id, player, score) ->
                this[Scores.id] = id
                this[Scores.player] = player
                this[Scores.score] = score
            }

            val base = scores.select {
                orderBy(Scores.score.desc(), Scores.id.asc())
            }.map { it[Scores.id] to it[Scores.score] }

            val p1: Page<Pair<Long, Long>> = base.page(page = 1, pageSize = 2)
            assertEquals(listOf(4L to 300L, 2L to 200L), p1.items)
            assertEquals(1, p1.page)
            assertEquals(2, p1.pageSize)
            assertTrue(p1.hasNext)

            val p2 = base.page(page = 2, pageSize = 2)
            assertEquals(listOf(3L to 200L, 5L to 150L), p2.items)
            assertTrue(p2.hasNext)

            val p3 = base.page(page = 3, pageSize = 2)
            assertEquals(listOf(1L to 100L), p3.items)
            assertFalse(p3.hasNext)

            val p4 = base.page(page = 4, pageSize = 2)
            assertTrue(p4.items.isEmpty())
            assertFalse(p4.hasNext)

            // Immutable limit/offset combinators on Query
            assertEquals(listOf(3L to 200L, 5L to 150L), base.limit(2).offset(2).toList())
            assertEquals(listOf(5L to 150L, 1L to 100L), base.offset(3).toList())

            assertFailsWith<InvalidQueryException> { base.page(page = 0, pageSize = 2) }
            assertFailsWith<InvalidQueryException> { base.page(page = 1, pageSize = 0) }
            assertFailsWith<InvalidQueryException> { base.page(page = Int.MAX_VALUE, pageSize = 2) }
            assertFailsWith<InvalidQueryException> { base.offset(1).count() }
        } finally {
            db.close()
        }
    }

    @Test
    fun `keyset pagination traverses tied sort keys without duplicates or skips in both DSL and raw SQL`() = runTest {
        val db = database { sqlite(tempDir.resolve("keyset.db")) }
        db.open()
        try {
            val scores = db.table(Scores)
            scores.createIfAbsent()
            // Intentional duplicate scores (200L repeated 3 times) to test deterministic tie-breaker (score DESC, id ASC)
            val rows = listOf(
                Triple(1L, "a", 300L),
                Triple(2L, "b", 200L),
                Triple(3L, "c", 200L),
                Triple(4L, "d", 200L),
                Triple(5L, "e", 100L),
                Triple(6L, "f", 100L),
                Triple(7L, "g", 50L),
            )
            scores.insertAll(rows) { (id, player, score) ->
                this[Scores.id] = id
                this[Scores.player] = player
                this[Scores.score] = score
            }
            val expectedOrder = listOf(1L, 2L, 3L, 4L, 5L, 6L, 7L)

            // 1. Keyset pagination using typed DSL
            val dslVisited = mutableListOf<Long>()
            var cursorScore: Long? = null
            var cursorId: Long? = null
            while (true) {
                val batch = scores.select {
                    if (cursorScore != null && cursorId != null) {
                        where {
                            (Scores.score lt cursorScore!!) or
                                ((Scores.score eq cursorScore!!) and (Scores.id gt cursorId!!))
                        }
                    }
                    orderBy(Scores.score.desc(), Scores.id.asc())
                    limit(2)
                }.toList()
                if (batch.isEmpty()) break
                dslVisited += batch.map { it[Scores.id] }
                val last = batch.last()
                cursorScore = last[Scores.score]
                cursorId = last[Scores.id]
            }
            assertEquals(expectedOrder, dslVisited)

            // 2. Keyset pagination using raw SQL
            val rawVisited = mutableListOf<Long>()
            var rawScore: Long? = null
            var rawId: Long? = null
            while (true) {
                val batch = if (rawScore == null) {
                    db.query("SELECT id, score FROM scores ORDER BY score DESC, id ASC LIMIT ?", 3).toList()
                } else {
                    db.query(
                        "SELECT id, score FROM scores WHERE (score < ?) OR (score = ? AND id > ?) ORDER BY score DESC, id ASC LIMIT ?",
                        rawScore,
                        rawScore,
                        rawId,
                        3,
                    ).toList()
                }
                if (batch.isEmpty()) break
                rawVisited += batch.map { it.long("id") }
                val last = batch.last()
                rawScore = last.long("score")
                rawId = last.long("id")
            }
            assertEquals(expectedOrder, rawVisited)
        } finally {
            db.close()
        }
    }
}
