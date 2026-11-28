package elydabs.runtime

import elydabs.query.ConstraintViolationException
import elydabs.query.InvalidQueryException
import elydabs.query.MissingColumnException
import elydabs.query.UnsupportedCapabilityException
import elydabs.query.and
import elydabs.query.buildDeleteAll
import elydabs.query.desc
import elydabs.query.eq
import elydabs.query.gt
import elydabs.query.isNull
import elydabs.query.plus
import elydabs.schema.PrimaryKey
import elydabs.schema.Table
import elydabs.sqlite.SqliteDialect
import elydabs.sqlite.SqliteVersion
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SqliteRuntimeIntegrationTest {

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
        override val primaryKey: PrimaryKey = compositeKey(owner, name)
    }

    object Notes : Table("notes") {
        val id by int().primaryKey()
        val body by text()
    }

    data class Account(val id: UUID, val name: String, val balance: Long, val lastSeen: Instant?)
    data class Home(val owner: UUID, val name: String, val world: String, val x: Double, val y: Double, val z: Double)

    @Test
    fun `executes Players CRUD, terminal operations, upsert, insertOrIgnore, insertAll, and RETURNING`(@TempDir tempDir: Path) = runTest {
        val db = database { sqlite(tempDir.resolve("players.db")) }
        db.open()
        try {
            val players = db.table(Players)
            players.createIfAbsent()

            val steveId = UUID.randomUUID()
            val alexId = UUID.randomUUID()
            val seen = Instant.ofEpochMilli(1_700_000_000_500L)

            val returned = players.insertReturning {
                this[Players.id] = steveId
                this[Players.name] = "Steve"
                returning(Players.id, Players.balance)
            }
            assertEquals(1, returned.size)
            assertEquals(steveId, returned.single()[Players.id])
            assertEquals(0L, returned.single()[Players.balance])

            // insertOrIgnore on duplicate PK should insert 0 rows without throwing
            assertEquals(0, players.insertOrIgnore {
                this[Players.id] = steveId
                this[Players.name] = "Ignored"
            })

            // upsert updates existing row and returns updated columns
            val upserted = players.upsertReturning(Players.id) {
                this[Players.id] = steveId
                this[Players.name] = "Steve"
                onConflictUpdate {
                    set(Players.balance, Players.balance + 250L)
                }
                returning(Players.balance)
            }
            assertEquals(250L, upserted.single()[Players.balance])

            // batch insertAll
            val batchInserted = players.insertAll(listOf(alexId to "Alex")) { (id, name) ->
                this[Players.id] = id
                this[Players.name] = name
                this[Players.balance] = 1500L
                this[Players.lastSeen] = seen
            }
            assertEquals(1, batchInserted)

            // terminal operations: count, exists, singleOrNull, firstOrNull, toList
            assertEquals(2L, players.select().count())
            assertTrue(players.select { where { Players.balance gt 1000L } }.exists())
            assertFalse(players.select { where { Players.balance gt 9999L } }.exists())
            assertEquals(alexId, players.select { where { Players.balance gt 1000L } }.singleOrNull()?.get(Players.id))
            assertFailsWith<InvalidQueryException> { players.select().singleOrNull() }

            val accounts = players.select { orderBy(Players.balance.desc()) }.map {
                Account(it[Players.id], it[Players.name], it[Players.balance], it[Players.lastSeen])
            }.toList()
            assertEquals(
                listOf(
                    Account(alexId, "Alex", 1500L, seen),
                    Account(steveId, "Steve", 250L, null),
                ),
                accounts,
            )

            assertEquals("Steve", players.select { where { Players.lastSeen.isNull() } }.firstOrNull()?.get(Players.name))

            assertEquals(2, players.updateAll { set(Players.balance, Players.balance + 10L) })
            assertEquals(2, players.deleteAll())
            assertEquals(0L, players.select().count())

            assertFailsWith<UnsupportedCapabilityException> { players.truncate() }
            players.drop()
        } finally {
            db.close()
        }
    }

    @Test
    fun `enforces Homes composite PK, generated keys, MissingColumn, and error mapping without leaking values`(@TempDir tempDir: Path) = runTest {
        val db = database { sqlite(tempDir.resolve("homes.db")) }
        db.open()
        try {
            val homes = db.table(Homes)
            homes.createIfAbsent()

            val owner = UUID.randomUUID()
            homes.insert {
                this[Homes.owner] = owner
                this[Homes.name] = "base"
                this[Homes.world] = "world"
                this[Homes.x] = 10.5
                this[Homes.y] = 64.0
                this[Homes.z] = -20.25
            }

            val secretWorld = "super-secret-world-token"
            val ex = assertFailsWith<ConstraintViolationException> {
                homes.insert {
                    this[Homes.owner] = owner
                    this[Homes.name] = "base"
                    this[Homes.world] = secretWorld
                    this[Homes.x] = 0.0
                    this[Homes.y] = 0.0
                    this[Homes.z] = 0.0
                }
            }
            assertNotNull(ex.cause)
            assertNotNull(ex.vendorCode)
            assertFalse(ex.message.orEmpty().contains(secretWorld))

            val row = homes.select {
                columns(Homes.name)
                where { (Homes.owner eq owner) and (Homes.name eq "base") }
            }.firstOrNull()!!
            assertEquals("base", row[Homes.name])
            assertFailsWith<MissingColumnException> { row[Homes.world] }

            // Generated key test (SQLite rowid)
            val notes = db.table(Notes)
            notes.createIfAbsent()
            val key = notes.insertAndGetKey {
                this[Notes.id] = 7
                this[Notes.body] = "hello"
            }
            assertEquals(7L, key)
        } finally {
            db.close()
        }
    }

    @Test
    fun `updateReturning and deleteReturning return typed rows and guard misuse and capability`(@TempDir tempDir: Path) = runTest {
        val db = database { sqlite(tempDir.resolve("returning.db")) }
        db.open()
        try {
            val players = db.table(Players)
            players.createIfAbsent()

            val steveId = UUID.randomUUID()
            val alexId = UUID.randomUUID()
            players.insertAll(listOf(steveId to "Steve", alexId to "Alex")) { (id, name) ->
                this[Players.id] = id
                this[Players.name] = name
                this[Players.balance] = 100L
            }

            // updateReturning returns updated rows (and empty list when no row matches)
            val updatedRows = players.updateReturning {
                set(Players.balance, Players.balance + 50L)
                where { Players.id eq steveId }
                returning(Players.id, Players.name, Players.balance)
            }
            assertEquals(1, updatedRows.size)
            assertEquals(steveId, updatedRows.single()[Players.id])
            assertEquals("Steve", updatedRows.single()[Players.name])
            assertEquals(150L, updatedRows.single()[Players.balance])

            val noMatchUpdate = players.updateReturning {
                set(Players.balance, 999L)
                where { Players.id eq UUID.randomUUID() }
                returning(Players.id)
            }
            assertTrue(noMatchUpdate.isEmpty())

            // deleteReturning returns deleted rows and removes them from table
            val deletedRows = players.deleteReturning {
                where { Players.id eq alexId }
                returning(Players.id, Players.name, Players.balance)
            }
            assertEquals(1, deletedRows.size)
            assertEquals(alexId, deletedRows.single()[Players.id])
            assertEquals("Alex", deletedRows.single()[Players.name])
            assertEquals(100L, deletedRows.single()[Players.balance])
            assertEquals(1L, players.select().count())

            val noMatchDelete = players.deleteReturning {
                where { Players.id eq alexId }
                returning(Players.id)
            }
            assertTrue(noMatchDelete.isEmpty())

            // Missing returning(...) or empty returning() or missing where(...) fails with InvalidQueryException
            assertFailsWith<InvalidQueryException> {
                players.updateReturning {
                    set(Players.balance, 200L)
                    where { Players.id eq steveId }
                }
            }
            assertFailsWith<InvalidQueryException> {
                players.updateReturning {
                    set(Players.balance, 200L)
                    where { Players.id eq steveId }
                    returning()
                }
            }
            assertFailsWith<InvalidQueryException> {
                players.updateReturning {
                    set(Players.balance, 200L)
                    returning(Players.id)
                }
            }
            assertFailsWith<InvalidQueryException> {
                players.deleteReturning {
                    where { Players.id eq steveId }
                }
            }
            assertFailsWith<InvalidQueryException> {
                players.deleteReturning {
                    where { Players.id eq steveId }
                    returning()
                }
            }
            assertFailsWith<InvalidQueryException> {
                players.deleteReturning {
                    returning(Players.id)
                }
            }
            assertFailsWith<InvalidQueryException> {
                players.updateReturning {
                    set(Players.balance, 200L)
                    where { Players.id eq steveId }
                    returning(Homes.name)
                }
            }

            // Int/key-returning writes reject returning(...) cleanly before I/O
            assertFailsWith<InvalidQueryException> {
                players.insert {
                    this[Players.id] = UUID.randomUUID()
                    this[Players.name] = "BadInsert"
                    returning(Players.id)
                }
            }
            assertFailsWith<InvalidQueryException> {
                players.insertOrIgnore {
                    this[Players.id] = UUID.randomUUID()
                    this[Players.name] = "BadIgnore"
                    returning(Players.id)
                }
            }
            assertFailsWith<InvalidQueryException> {
                players.insertAndGetKey {
                    this[Players.id] = UUID.randomUUID()
                    this[Players.name] = "BadKey"
                    returning(Players.id)
                }
            }
            assertFailsWith<InvalidQueryException> {
                players.upsert(Players.id) {
                    this[Players.id] = steveId
                    this[Players.name] = "BadUpsert"
                    onConflictUpdate { set(Players.name, "BadUpsert") }
                    returning(Players.id)
                }
            }
            assertFailsWith<InvalidQueryException> {
                players.update {
                    set(Players.balance, 1L)
                    where { Players.id eq steveId }
                    returning(Players.id)
                }
            }
            assertFailsWith<InvalidQueryException> {
                players.updateAll {
                    set(Players.balance, 1L)
                    returning(Players.id)
                }
            }
            assertFailsWith<InvalidQueryException> {
                players.delete {
                    where { Players.id eq steveId }
                    returning(Players.id)
                }
            }
            assertFailsWith<InvalidQueryException> {
                db.executeWriteStatement(
                    buildDeleteAll(Players) {
                        returning(Players.id)
                    },
                )
            }

            // State unchanged after rejected returning(...) calls
            assertEquals(150L, players.select { where { Players.id eq steveId } }.singleOrNull()?.get(Players.balance))

            // Capability check on older SQLite version (< 3.35.0)
            db.overrideDialectForTest(SqliteDialect.forVersion(SqliteVersion(3, 34, 0)))
            assertFailsWith<UnsupportedCapabilityException> {
                players.updateReturning {
                    set(Players.balance, 500L)
                    where { Players.id eq steveId }
                    returning(Players.id)
                }
            }
            assertFailsWith<UnsupportedCapabilityException> {
                players.deleteReturning {
                    where { Players.id eq steveId }
                    returning(Players.id)
                }
            }
        } finally {
            db.close()
        }
    }
}
