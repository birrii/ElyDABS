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

private object JoinUsers : Table("join_users") {
    val id by long().primaryKey()
    val name by text()
}

private object JoinOrders : Table("join_orders") {
    val id by long().primaryKey()
    val userId by long("user_id")
    val amount by long()
    val memo by text().nullable()
}

private object UnjoinedAudit : Table("unjoined_audit") {
    val id by long().primaryKey()
}

class JoinTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `golden SQL for INNER JOIN and LEFT JOIN with aliases and ownership validation`() {
        val userIdAlias = JoinUsers.id alias "user_id"
        val orderIdAlias = JoinOrders.id alias "order_id"

        val innerSql = SqliteDialect.compile(
            buildSelect(JoinUsers) {
                columns(userIdAlias, JoinUsers.name, orderIdAlias, JoinOrders.amount)
                innerJoin(JoinOrders) { JoinUsers.id eq JoinOrders.userId }
                where { JoinOrders.amount gte 100L }
                orderBy(JoinOrders.amount.desc(), orderIdAlias.asc())
            },
        )
        assertEquals(
            """SELECT "join_users"."id" AS "user_id", "join_users"."name", "join_orders"."id" AS "order_id", "join_orders"."amount" FROM "join_users" INNER JOIN "join_orders" ON ("join_users"."id" = "join_orders"."user_id") WHERE ("join_orders"."amount" >= ?) ORDER BY "join_orders"."amount" DESC, "order_id" ASC""",
            innerSql.sql,
        )
        assertEquals(listOf(100L), innerSql.bindings.map { it.value })

        val leftSql = SqliteDialect.compile(
            buildSelect(JoinUsers) {
                leftJoin(JoinOrders) { JoinUsers.id eq JoinOrders.userId }
                orderBy(JoinUsers.id.asc())
            },
        )
        assertEquals(
            """SELECT "join_users"."id", "join_users"."name", "join_orders"."id", "join_orders"."user_id", "join_orders"."amount", "join_orders"."memo" FROM "join_users" LEFT JOIN "join_orders" ON ("join_users"."id" = "join_orders"."user_id") ORDER BY "join_users"."id" ASC""",
            leftSql.sql,
        )

        // Ownership validation rejects unjoined 3rd table in every clause
        assertFailsWith<InvalidQueryException> {
            buildSelect(JoinUsers) {
                innerJoin(JoinOrders) { JoinUsers.id eq UnjoinedAudit.id }
            }
        }
        assertFailsWith<InvalidQueryException> {
            buildSelect(JoinUsers) {
                columns(JoinUsers.id, UnjoinedAudit.id)
                innerJoin(JoinOrders) { JoinUsers.id eq JoinOrders.userId }
            }
        }
        assertFailsWith<InvalidQueryException> {
            buildSelect(JoinUsers) {
                innerJoin(JoinOrders) { JoinUsers.id eq JoinOrders.userId }
                where { UnjoinedAudit.id eq 1L }
            }
        }
        assertFailsWith<InvalidQueryException> {
            buildSelect(JoinUsers) {
                innerJoin(JoinOrders) { JoinUsers.id eq JoinOrders.userId }
                orderBy(UnjoinedAudit.id.asc())
            }
        }
        // Rejects chaining a second join or self-join
        assertFailsWith<InvalidQueryException> {
            buildSelect(JoinUsers) {
                innerJoin(JoinOrders) { JoinUsers.id eq JoinOrders.userId }
                leftJoin(UnjoinedAudit) { JoinUsers.id eq UnjoinedAudit.id }
            }
        }
        assertFailsWith<InvalidQueryException> {
            buildSelect(JoinUsers) {
                innerJoin(JoinUsers) { JoinUsers.id eq JoinUsers.id }
            }
        }
    }

    @Test
    fun `INNER JOIN LEFT JOIN and joined aggregation work end-to-end on real SQLite`() = runTest {
        val db = database { sqlite(tempDir.resolve("join.db")) }
        db.open()
        try {
            val users = db.table(JoinUsers)
            val orders = db.table(JoinOrders)
            users.createIfAbsent()
            orders.createIfAbsent()

            users.insertAll(listOf(1L to "Alice", 2L to "Bob", 3L to "Charlie")) { (id, name) ->
                this[JoinUsers.id] = id
                this[JoinUsers.name] = name
            }
            orders.insertAll(
                listOf(
                    Triple(10L, 1L, 250L to "first"),
                    Triple(11L, 1L, 150L to null),
                    Triple(12L, 2L, 500L to "big"),
                ),
            ) { (id, uid, amtMemo) ->
                this[JoinOrders.id] = id
                this[JoinOrders.userId] = uid
                this[JoinOrders.amount] = amtMemo.first
                this[JoinOrders.memo] = amtMemo.second
            }

            // 1. INNER JOIN with colliding column names (`id` in both tables) and distinct aliases
            val uIdAlias = JoinUsers.id alias "u_id"
            val oIdAlias = JoinOrders.id alias "o_id"
            val innerRows = users.select {
                columns(JoinUsers.id, uIdAlias, JoinUsers.name, JoinOrders.id, oIdAlias, JoinOrders.amount, JoinOrders.memo)
                innerJoin(JoinOrders) { JoinUsers.id eq JoinOrders.userId }
                orderBy(JoinOrders.id.asc())
            }.toList()

            assertEquals(3, innerRows.size)
            assertEquals(1L, innerRows[0][JoinUsers.id])
            assertEquals(1L, innerRows[0][uIdAlias])
            assertEquals(10L, innerRows[0][JoinOrders.id])
            assertEquals(10L, innerRows[0][oIdAlias])
            assertEquals("first", innerRows[0][JoinOrders.memo])
            assertNull(innerRows[1][JoinOrders.memo])

            // Unselected alias with same target has distinct identity and throws MissingColumnException
            val unselectedAlias = JoinUsers.id alias "other_alias"
            assertFailsWith<MissingColumnException> { innerRows[0][unselectedAlias] }

            // 2. LEFT JOIN default columns includes both tables; unmatched Charlie returns null via getOrNull
            val leftRows = users.select {
                leftJoin(JoinOrders) { JoinUsers.id eq JoinOrders.userId }
                orderBy(JoinUsers.id.asc(), JoinOrders.id.asc())
            }.toList()
            assertEquals(4, leftRows.size)
            val charlieRow = leftRows.last()
            assertEquals(3L, charlieRow[JoinUsers.id])
            assertEquals("Charlie", charlieRow[JoinUsers.name])
            assertNull(charlieRow.getOrNull(JoinOrders.id))
            assertNull(charlieRow.getOrNull(JoinOrders.amount))
            assertNull(charlieRow[JoinOrders.memo])
            assertFailsWith<InvalidQueryException> { charlieRow[JoinOrders.amount] }

            // 3. LEFT JOIN + GROUP BY + Aggregation
            val orderCount = count(JoinOrders.id) alias "order_count"
            val totalSpent = sum(JoinOrders.amount) alias "total_spent"
            val summary = users.select {
                columns(JoinUsers.name, orderCount, totalSpent)
                leftJoin(JoinOrders) { JoinUsers.id eq JoinOrders.userId }
                groupBy(JoinUsers.id, JoinUsers.name)
                orderBy(JoinUsers.id.asc())
            }.toList()

            assertEquals(3, summary.size)
            assertEquals("Alice" to (2L to 400L), summary[0][JoinUsers.name] to (summary[0][orderCount] to summary[0][totalSpent]))
            assertEquals("Bob" to (1L to 500L), summary[1][JoinUsers.name] to (summary[1][orderCount] to summary[1][totalSpent]))
            assertEquals("Charlie" to (0L to null), summary[2][JoinUsers.name] to (summary[2][orderCount] to summary[2][totalSpent]))

            // 4. Query.count() on joined query
            val joinedCount = users.select {
                innerJoin(JoinOrders) { JoinUsers.id eq JoinOrders.userId }
                where { JoinOrders.amount gte 200L }
            }.count()
            assertEquals(2L, joinedCount)
        } finally {
            db.close()
        }
    }
}
