package elydabs.sqlite

import elydabs.query.CreateTableStatement
import elydabs.query.and
import elydabs.query.buildDelete
import elydabs.query.buildInsert
import elydabs.query.buildSelect
import elydabs.query.buildUpdate
import elydabs.query.desc
import elydabs.query.eq
import elydabs.query.gt
import elydabs.query.inList
import elydabs.query.isNull
import elydabs.query.like
import elydabs.query.or
import elydabs.query.plus
import elydabs.schema.SchemaException
import elydabs.schema.Table
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class SqliteDialectTest {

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
    fun `quotes identifiers and escapes embedded double quotes`() {
        assertEquals("\"players\"", SqliteDialect.quote("players"))
        assertEquals("\"weird\"\"name\"", SqliteDialect.quote("weird\"name"))
        assertFailsWith<SchemaException> { SqliteDialect.quote("") }
        assertFailsWith<SchemaException> { SqliteDialect.quote("bad\u0000id") }
    }

    @Test
    fun `compiles CREATE TABLE for Players and Homes with composite key`() {
        val playersSql = SqliteDialect.compile(CreateTableStatement(Players)).sql
        assertEquals(
            """CREATE TABLE IF NOT EXISTS "players" ("id" TEXT NOT NULL, "name" TEXT NOT NULL CHECK (length("name") <= 16), "balance" INTEGER NOT NULL DEFAULT 0, "last_seen" INTEGER, PRIMARY KEY ("id"))""",
            playersSql,
        )

        val homesSql = SqliteDialect.compile(CreateTableStatement(Homes)).sql
        assertEquals(
            """CREATE TABLE IF NOT EXISTS "homes" ("owner" TEXT NOT NULL, "name" TEXT NOT NULL CHECK (length("name") <= 32), "world" TEXT NOT NULL CHECK (length("world") <= 64), "x" REAL NOT NULL, "y" REAL NOT NULL, "z" REAL NOT NULL, PRIMARY KEY ("owner", "name"))""",
            homesSql,
        )
    }

    @Test
    fun `compiles INSERT with ordered bindings and never interpolates values`() {
        val id = UUID.fromString("00000000-0000-0000-0000-000000000001")
        val evil = "'; DROP TABLE players; --"
        val compiled = SqliteDialect.compile(
            buildInsert(Players) {
                this[Players.id] = id
                this[Players.name] = evil
                this[Players.lastSeen] = null
            }
        )

        assertEquals(
            """INSERT INTO "players" ("id", "name", "last_seen") VALUES (?, ?, ?)""",
            compiled.sql,
        )
        assertFalse(compiled.sql.contains("DROP TABLE"))
        assertEquals(listOf<Any?>(id, evil, null), compiled.bindings.map { it.value })
    }

    @Test
    fun `compiles SELECT with parenthesized predicates, IN, empty IN, IS NULL, ORDER BY, LIMIT`() {
        val compiled = SqliteDialect.compile(
            buildSelect(Players) {
                where {
                    ((Players.balance gt 1000L) and (Players.name like "St%")) or
                        (Players.lastSeen.isNull() and (Players.name inList listOf("Alex", "Steve")))
                }
                orderBy(Players.balance.desc())
                limit(10)
            }
        )

        assertEquals(
            """SELECT "players"."id", "players"."name", "players"."balance", "players"."last_seen" FROM "players" WHERE ((("players"."balance" > ?) AND ("players"."name" LIKE ?)) OR (("players"."last_seen" IS NULL) AND ("players"."name" IN (?, ?)))) ORDER BY "players"."balance" DESC LIMIT 10""",
            compiled.sql,
        )
        assertEquals(listOf<Any?>(1000L, "St%", "Alex", "Steve"), compiled.bindings.map { it.value })

        val emptyIn = SqliteDialect.compile(
            buildSelect(Players) {
                where { Players.name inList emptyList() }
            }
        )
        assertEquals(
            """SELECT "players"."id", "players"."name", "players"."balance", "players"."last_seen" FROM "players" WHERE (1 = 0)""",
            emptyIn.sql,
        )
        assertEquals(emptyList(), emptyIn.bindings)
    }

    @Test
    fun `compiles UPDATE with arithmetic expression and DELETE with composite key`() {
        val id = UUID.fromString("00000000-0000-0000-0000-000000000002")
        val update = SqliteDialect.compile(
            buildUpdate(Players) {
                set(Players.balance, Players.balance + 500L)
                where { Players.id eq id }
            }
        )
        assertEquals(
            """UPDATE "players" SET "balance" = ("players"."balance" + ?) WHERE ("players"."id" = ?)""",
            update.sql,
        )
        assertEquals(listOf<Any?>(500L, id), update.bindings.map { it.value })

        val delete = SqliteDialect.compile(
            buildDelete(Homes) {
                where { (Homes.owner eq id) and (Homes.name eq "base") }
            }
        )
        assertEquals(
            """DELETE FROM "homes" WHERE (("homes"."owner" = ?) AND ("homes"."name" = ?))""",
            delete.sql,
        )
        assertEquals(listOf<Any?>(id, "base"), delete.bindings.map { it.value })
    }
}
