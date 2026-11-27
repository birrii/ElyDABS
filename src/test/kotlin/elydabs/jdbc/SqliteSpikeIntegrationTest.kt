package elydabs.jdbc

import elydabs.query.InvalidQueryException
import elydabs.query.MissingColumnException
import elydabs.query.and
import elydabs.query.desc
import elydabs.query.eq
import elydabs.query.gt
import elydabs.query.isNull
import elydabs.query.plus
import elydabs.schema.Table
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.sql.SQLException
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SqliteSpikeIntegrationTest {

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

    data class Account(val id: UUID, val name: String, val balance: Long, val lastSeen: Instant?)
    data class Home(val owner: UUID, val name: String, val world: String, val x: Double, val y: Double, val z: Double)

    @Test
    fun `runs Players CRUD with defaults, nullable column, arithmetic update, and mapping on temp SQLite file`(@TempDir tempDir: Path) {
        val dbFile = tempDir.resolve("players.db")
        SpikeDatabase.openSqlite(dbFile).use { db ->
            val players = db.table(Players)
            players.createIfAbsent()

            val steveId = UUID.randomUUID()
            val alexId = UUID.randomUUID()
            val seen = Instant.ofEpochMilli(1_700_000_000_500L)

            // Omit balance to test SQLite DEFAULT 0; omit lastSeen -> NULL.
            players.insert {
                this[Players.id] = steveId
                this[Players.name] = "Steve"
            }
            players.insert {
                this[Players.id] = alexId
                this[Players.name] = "Alex"
                this[Players.balance] = 1500L
                this[Players.lastSeen] = seen
            }

            val updated = players.update {
                set(Players.balance, Players.balance + 500L)
                where { Players.id eq steveId }
            }
            assertEquals(1, updated)

            val accounts = players.select {
                orderBy(Players.balance.desc())
            }.map {
                Account(it[Players.id], it[Players.name], it[Players.balance], it[Players.lastSeen])
            }.toList()

            assertEquals(
                listOf(
                    Account(alexId, "Alex", 1500L, seen),
                    Account(steveId, "Steve", 500L, null),
                ),
                accounts,
            )

            val nullLastSeen = players.select {
                where { Players.lastSeen.isNull() }
            }.firstOrNull()
            assertEquals("Steve", nullLastSeen?.get(Players.name))
            assertNull(nullLastSeen?.get(Players.lastSeen))

            val rich = players.select {
                where { Players.balance gt 1000L }
                limit(1)
            }.toList()
            assertEquals(1, rich.size)
            assertEquals(alexId, rich.single()[Players.id])

            val deleted = players.delete {
                where { Players.id eq alexId }
            }
            assertEquals(1, deleted)
            assertEquals(1, players.select().toList().size)
        }
        assertTrue(dbFile.toFile().exists())
    }

    @Test
    fun `runs Homes CRUD with composite primary key enforcement on temp SQLite file`(@TempDir tempDir: Path) {
        val dbFile = tempDir.resolve("homes.db")
        SpikeDatabase.openSqlite(dbFile).use { db ->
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
            homes.insert {
                this[Homes.owner] = owner
                this[Homes.name] = "nether"
                this[Homes.world] = "world_nether"
                this[Homes.x] = 1.0
                this[Homes.y] = 80.0
                this[Homes.z] = 2.0
            }

            // Composite PK (owner, name) must reject duplicate pair.
            assertFailsWith<SQLException> {
                homes.insert {
                    this[Homes.owner] = owner
                    this[Homes.name] = "base"
                    this[Homes.world] = "world_the_end"
                    this[Homes.x] = 0.0
                    this[Homes.y] = 0.0
                    this[Homes.z] = 0.0
                }
            }

            val moved = homes.update {
                set(Homes.x, 99.5)
                where { (Homes.owner eq owner) and (Homes.name eq "base") }
            }
            assertEquals(1, moved)

            val fetched = homes.select {
                where { (Homes.owner eq owner) and (Homes.name eq "base") }
            }.map {
                Home(it[Homes.owner], it[Homes.name], it[Homes.world], it[Homes.x], it[Homes.y], it[Homes.z])
            }.firstOrNull()
            assertEquals(Home(owner, "base", "world", 99.5, 64.0, -20.25), fetched)

            assertEquals(1, homes.delete { where { (Homes.owner eq owner) and (Homes.name eq "nether") } })
            assertEquals(1, homes.select().toList().size)
        }
    }

    @Test
    fun `enforces MissingColumnException, SQL injection safety, and query validation`(@TempDir tempDir: Path) {
        val dbFile = tempDir.resolve("safety.db")
        SpikeDatabase.openSqlite(dbFile).use { db ->
            val players = db.table(Players)
            players.createIfAbsent()

            val id = UUID.randomUUID()
            val payload = "'; DROP TABLE x;" // 16 chars: fits varchar(16) CHECK while testing SQLi safety
            players.insert {
                this[Players.id] = id
                this[Players.name] = payload
            }

            // Projected select: reading unselected column throws MissingColumnException, distinct from SQL NULL.
            val row = players.select {
                columns(Players.name, Players.lastSeen)
                where { Players.id eq id }
            }.firstOrNull()!!

            assertEquals(payload, row[Players.name])
            assertNull(row[Players.lastSeen])
            assertFailsWith<MissingColumnException> { row[Players.balance] }

            // Unfiltered delete and wrong-table column rejected before JDBC.
            assertFailsWith<InvalidQueryException> { players.delete { } }
            assertFailsWith<InvalidQueryException> {
                players.select { where { Homes.world eq "world" } }.toList()
            }
        }
    }
}
