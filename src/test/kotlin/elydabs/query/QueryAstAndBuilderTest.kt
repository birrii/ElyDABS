package elydabs.query

import elydabs.schema.Table
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class QueryAstAndBuilderTest {

    object Players : Table("players") {
        val id by uuid().primaryKey()
        val name by varchar(16)
        val balance by long().default(0L)
        val lastSeen by instant("last_seen").nullable()
    }

    object Homes : Table("homes") {
        val owner by uuid()
        val name by varchar(32)
        val world by varchar(64)
        val x by double()
        val y by double()
        val z by double()
        override val primaryKey = compositeKey(owner, name)
    }

    @Test
    fun `builds immutable insert statement with typed assignments including explicit null`() {
        val id = UUID.randomUUID()
        val stmt = buildInsert(Players) {
            this[Players.id] = id
            this[Players.name] = "Steve"
            this[Players.lastSeen] = null
        }

        assertEquals(Players, stmt.table)
        assertEquals(3, stmt.assignments.size)
        assertEquals(Players.id, stmt.assignments[0].column)
        assertEquals(Players.lastSeen, stmt.assignments[2].column)
    }

    @Test
    fun `builds select statement with where, orderBy, limit, and nullable column predicates`() {
        val now = Instant.ofEpochMilli(1_700_000_000_000L)
        val stmt = buildSelect(Players) {
            where {
                (Players.balance gt 1000L) and
                    (Players.name like "St%") and
                    (Players.lastSeen.isNull() or (Players.lastSeen gte now))
            }
            orderBy(Players.balance.desc())
            limit(10)
        }

        assertEquals(Players, stmt.table)
        assertEquals(Players.columns, stmt.columns)
        assertNotNull(stmt.where)
        assertEquals(listOf(OrderBy(Players.balance, ascending = false)), stmt.orderBy)
        assertEquals(10, stmt.limit)
    }

    @Test
    fun `builds update statement with arithmetic expression and where`() {
        val id = UUID.randomUUID()
        val stmt = buildUpdate(Players) {
            set(Players.balance, Players.balance + 500L)
            where { Players.id eq id }
        }

        assertEquals(1, stmt.assignments.size)
        assertNotNull(stmt.where)
    }

    @Test
    fun `rejects update and delete without where predicate by default`() {
        assertFailsWith<InvalidQueryException> {
            buildUpdate(Players) {
                set(Players.balance, 0L)
            }
        }
        assertFailsWith<InvalidQueryException> {
            buildDelete(Players) { }
        }
    }

    @Test
    fun `allows explicit unfiltered updateAll and deleteAll`() {
        val updateAll = buildUpdate(Players, allowUnfiltered = true) {
            set(Players.balance, 0L)
        }
        assertNull(updateAll.where)

        val deleteAll = buildDelete(Players, allowUnfiltered = true) { }
        assertNull(deleteAll.where)
    }

    @Test
    fun `rejects columns belonging to another table across insert, select, update, and delete`() {
        assertFailsWith<InvalidQueryException> {
            buildInsert(Players) {
                this[Homes.name] = "home1"
            }
        }
        assertFailsWith<InvalidQueryException> {
            buildSelect(Players) {
                where { Homes.world eq "overworld" }
            }
        }
        assertFailsWith<InvalidQueryException> {
            buildSelect(Players) {
                orderBy(Homes.x.asc())
            }
        }
        assertFailsWith<InvalidQueryException> {
            buildUpdate(Players) {
                set(Players.balance, Homes.x.let { Players.balance + 1L })
                where { Homes.world eq "nether" }
            }
        }
        assertFailsWith<InvalidQueryException> {
            buildDelete(Players) {
                where { Homes.name eq "base" }
            }
        }
    }

    @Test
    fun `rejects empty insert or update and negative limit`() {
        assertFailsWith<InvalidQueryException> { buildInsert(Players) { } }
        assertFailsWith<InvalidQueryException> {
            buildUpdate(Players) { where { Players.name eq "Steve" } }
        }
        assertFailsWith<InvalidQueryException> {
            buildSelect(Players) { limit(-1) }
        }
    }
}
