package elydabs.query

import elydabs.schema.PrimaryKey
import elydabs.schema.Table
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertFailsWith

class OwnershipValidationTest {

    object Players : Table("players") {
        val id by uuid().primaryKey()
        val name by varchar(16)
        val balance by long().default(0L)
    }

    object Homes : Table("homes") {
        val owner by uuid()
        val name by varchar(32)
        val x by double()
        override val primaryKey: PrimaryKey = compositeKey(owner, name)
    }

    @Test
    fun `rejects foreign columns in insert, insertOrIgnore, upsert, and insertAll`() {
        val id = UUID.randomUUID()
        assertFailsWith<InvalidQueryException> {
            buildInsert(Players) { this[Homes.name] = "bad" }
        }
        assertFailsWith<InvalidQueryException> {
            buildInsert(Players) {
                this[Players.id] = id
                returning(Homes.name)
            }
        }
        assertFailsWith<InvalidQueryException> {
            buildInsertOrIgnore(Players) { this[Homes.owner] = id }
        }
        assertFailsWith<InvalidQueryException> {
            buildUpsert(Players, Homes.owner) {
                this[Players.id] = id
                onConflictUpdate { set(Players.name, "a") }
            }
        }
        assertFailsWith<InvalidQueryException> {
            buildUpsert(Players, Players.id) {
                this[Players.id] = id
                onConflictUpdate { set(Homes.name, "a") }
            }
        }
        assertFailsWith<InvalidQueryException> {
            buildInsertAll(Players, listOf("a")) { this[Homes.name] = it }
        }
        assertFailsWith<InvalidQueryException> {
            buildInsertAll(Players, listOf(id), returning = listOf(Homes.owner)) { this[Players.id] = it }
        }
    }

    @Test
    fun `rejects foreign columns in select projection, all predicate kinds, and orderBy`() {
        assertFailsWith<InvalidQueryException> {
            buildSelect(Players) { columns(Players.id, Homes.name) }
        }
        assertFailsWith<InvalidQueryException> {
            buildSelect(Players) { where { Homes.x gt 0.0 } }
        }
        assertFailsWith<InvalidQueryException> {
            buildSelect(Players) { where { (Players.balance gt 0L) and Homes.name.isNotNull() } }
        }
        assertFailsWith<InvalidQueryException> {
            buildSelect(Players) { where { Homes.name inList listOf("a", "b") } }
        }
        assertFailsWith<InvalidQueryException> {
            buildSelect(Players) { where { Homes.name like "a%" } }
        }
        assertFailsWith<InvalidQueryException> {
            buildSelect(Players) { orderBy(Players.balance.desc(), Homes.x.asc()) }
        }
    }

    @Test
    fun `rejects foreign columns in update, updateAll, delete, and deleteAll`() {
        assertFailsWith<InvalidQueryException> {
            buildUpdate(Players) {
                set(Homes.name, "bad")
                where { Players.name eq "Steve" }
            }
        }
        assertFailsWith<InvalidQueryException> {
            buildUpdateAll(Players) {
                set(Homes.x, Homes.x + 1.0)
            }
        }
        assertFailsWith<InvalidQueryException> {
            buildUpdate(Players) {
                set(Players.balance, 1L)
                where { Homes.name eq "base" }
            }
        }
        assertFailsWith<InvalidQueryException> {
            buildDelete(Players) { where { Homes.name eq "base" } }
        }
        assertFailsWith<InvalidQueryException> {
            buildDeleteAll(Players) { returning(Homes.owner) }
        }
    }
}
