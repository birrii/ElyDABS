package elydabs.sqlite

import elydabs.query.DropTableStatement
import elydabs.query.InvalidQueryException
import elydabs.query.TruncateTableStatement
import elydabs.query.UnsupportedCapabilityException
import elydabs.query.buildDelete
import elydabs.query.buildDeleteAll
import elydabs.query.buildInsert
import elydabs.query.buildInsertAll
import elydabs.query.buildInsertOrIgnore
import elydabs.query.buildUpdate
import elydabs.query.buildUpdateAll
import elydabs.query.buildUpsert
import elydabs.query.eq
import elydabs.query.plus
import elydabs.schema.PrimaryKey
import elydabs.schema.Table
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MvpStatementsAndCapabilitiesTest {

    object Players : Table("players") {
        val id by uuid().primaryKey()
        val name by varchar(16)
        val balance by long().default(0L)
    }

    object Homes : Table("homes") {
        val owner by uuid()
        val name by varchar(32)
        val world by varchar(64)
        override val primaryKey: PrimaryKey = compositeKey(owner, name)
    }

    @Test
    fun `compiles insertOrIgnore and upsert with conflictOn and onConflictUpdate`() {
        val id = UUID.fromString("00000000-0000-0000-0000-000000000010")
        val ignored = SqliteDialect.compile(
            buildInsertOrIgnore(Players) {
                this[Players.id] = id
                this[Players.name] = "Steve"
            },
        )
        assertEquals(
            """INSERT OR IGNORE INTO "players" ("id", "name") VALUES (?, ?)""",
            ignored.sql,
        )
        assertEquals(listOf<Any?>(id, "Steve"), ignored.bindings.map { it.value })

        val upserted = SqliteDialect.compile(
            buildUpsert(Players, Players.id) {
                this[Players.id] = id
                this[Players.name] = "Steve"
                onConflictUpdate {
                    set(Players.name, "Steve2")
                    set(Players.balance, Players.balance + 10L)
                }
            },
        )
        assertEquals(
            """INSERT INTO "players" ("id", "name") VALUES (?, ?) ON CONFLICT ("id") DO UPDATE SET "name" = ?, "balance" = ("players"."balance" + ?)""",
            upserted.sql,
        )
        assertEquals(listOf<Any?>(id, "Steve", "Steve2", 10L), upserted.bindings.map { it.value })

        val compositeUpsert = SqliteDialect.compile(
            buildUpsert(Homes, Homes.owner, Homes.name) {
                this[Homes.owner] = id
                this[Homes.name] = "base"
                this[Homes.world] = "world"
                onConflictUpdate { set(Homes.world, "world_nether") }
            },
        )
        assertEquals(
            """INSERT INTO "homes" ("owner", "name", "world") VALUES (?, ?, ?) ON CONFLICT ("owner", "name") DO UPDATE SET "world" = ?""",
            compositeUpsert.sql,
        )
        assertEquals(listOf<Any?>(id, "base", "world", "world_nether"), compositeUpsert.bindings.map { it.value })
    }

    @Test
    fun `compiles batch insertAll deterministically and rejects empty or mismatched rows`() {
        val id1 = UUID.fromString("00000000-0000-0000-0000-000000000001")
        val id2 = UUID.fromString("00000000-0000-0000-0000-000000000002")
        val batch = SqliteDialect.compile(
            buildInsertAll(Players, listOf(id1 to "Steve", id2 to "Alex")) { (id, name) ->
                this[Players.id] = id
                this[Players.name] = name
            },
        )
        assertEquals(
            """INSERT INTO "players" ("id", "name") VALUES (?, ?), (?, ?)""",
            batch.sql,
        )
        assertEquals(listOf<Any?>(id1, "Steve", id2, "Alex"), batch.bindings.map { it.value })

        assertFailsWith<InvalidQueryException> {
            buildInsertAll(Players, emptyList<Pair<UUID, String>>()) { }
        }
        assertFailsWith<InvalidQueryException> {
            buildInsertAll(Players, listOf(true, false)) { includeBalance ->
                this[Players.id] = id1
                this[Players.name] = "Steve"
                if (includeBalance) this[Players.balance] = 10L
            }
        }
    }

    @Test
    fun `compiles RETURNING when supported and rejects when SQLite version is too old`() {
        val id = UUID.fromString("00000000-0000-0000-0000-000000000011")
        val stmt = buildInsert(Players) {
            this[Players.id] = id
            this[Players.name] = "Steve"
            returning(Players.id, Players.balance)
        }
        val modern = SqliteDialect.forVersion(SqliteVersion(3, 54, 1))
        assertTrue(modern.capabilities.supportsReturning)
        assertTrue(modern.capabilities.supportsUpsert)
        assertFalse(modern.capabilities.supportsTruncate)
        assertEquals(
            """INSERT INTO "players" ("id", "name") VALUES (?, ?) RETURNING "players"."id", "players"."balance"""",
            modern.compile(stmt).sql,
        )

        val oldReturning = SqliteDialect.forVersion(SqliteVersion(3, 34, 0))
        assertFalse(oldReturning.capabilities.supportsReturning)
        assertTrue(oldReturning.capabilities.supportsUpsert)
        assertFailsWith<UnsupportedCapabilityException> { oldReturning.compile(stmt) }

        val updateRetStmt = buildUpdate(Players) {
            set(Players.balance, Players.balance + 5L)
            where { Players.id eq id }
            returning(Players.id, Players.balance)
        }
        assertEquals(
            """UPDATE "players" SET "balance" = ("players"."balance" + ?) WHERE ("players"."id" = ?) RETURNING "players"."id", "players"."balance"""",
            modern.compile(updateRetStmt).sql,
        )
        assertFailsWith<UnsupportedCapabilityException> { oldReturning.compile(updateRetStmt) }

        val deleteRetStmt = buildDelete(Players) {
            where { Players.id eq id }
            returning(Players.id, Players.name)
        }
        assertEquals(
            """DELETE FROM "players" WHERE ("players"."id" = ?) RETURNING "players"."id", "players"."name"""",
            modern.compile(deleteRetStmt).sql,
        )
        assertFailsWith<UnsupportedCapabilityException> { oldReturning.compile(deleteRetStmt) }

        val oldUpsert = SqliteDialect.forVersion(SqliteVersion(3, 23, 0))
        assertFalse(oldUpsert.capabilities.supportsUpsert)
        val upsertStmt = buildUpsert(Players, Players.id) {
            this[Players.id] = id
            this[Players.name] = "Steve"
            onConflictUpdate { set(Players.name, "Steve") }
        }
        assertFailsWith<UnsupportedCapabilityException> { oldUpsert.compile(upsertStmt) }
    }

    @Test
    fun `compiles explicit updateAll, deleteAll, drop, and rejects truncate on SQLite`() {
        val updateAll = SqliteDialect.compile(
            buildUpdateAll(Players) {
                set(Players.balance, 0L)
                returning(Players.id)
            },
        )
        assertEquals("""UPDATE "players" SET "balance" = ? RETURNING "players"."id"""", updateAll.sql)
        assertEquals(listOf<Any?>(0L), updateAll.bindings.map { it.value })

        val deleteAll = SqliteDialect.compile(buildDeleteAll(Players))
        assertEquals("""DELETE FROM "players"""", deleteAll.sql)
        assertEquals(emptyList(), deleteAll.bindings)

        assertEquals(
            """DROP TABLE IF EXISTS "players"""",
            SqliteDialect.compile(DropTableStatement(Players, ifExists = true)).sql,
        )
        assertEquals(
            """DROP TABLE "players"""",
            SqliteDialect.compile(DropTableStatement(Players, ifExists = false)).sql,
        )
        assertFailsWith<UnsupportedCapabilityException> {
            SqliteDialect.compile(TruncateTableStatement(Players))
        }
    }

    @Test
    fun `parses sqlite version strings and rejects invalid upsert builders`() {
        assertEquals(SqliteVersion(3, 54, 1), SqliteVersion.parse("3.54.1"))
        assertEquals(SqliteVersion(3, 35, 0), SqliteVersion.parse("3.35.0"))
        assertTrue(SqliteVersion(3, 35, 0) > SqliteVersion(3, 24, 0))

        val id = UUID.randomUUID()
        assertFailsWith<InvalidQueryException> {
            buildUpsert(Players) { // empty conflictOn
                this[Players.id] = id
                onConflictUpdate { set(Players.name, "x") }
            }
        }
        assertFailsWith<InvalidQueryException> {
            buildUpsert(Players, Homes.owner) { // foreign conflictOn column
                this[Players.id] = id
                onConflictUpdate { set(Players.name, "x") }
            }
        }
        assertFailsWith<InvalidQueryException> {
            buildUpsert(Players, Players.id) { // missing onConflictUpdate
                this[Players.id] = id
            }
        }
        assertFailsWith<InvalidQueryException> {
            buildUpdate(Players) {
                set(Players.balance, 1L)
                where { Players.id eq id }
                returning(Homes.name) // foreign returning column
            }
        }
    }
}
