package elydabs

import elydabs.query.alias
import elydabs.query.and
import elydabs.query.asc
import elydabs.query.countAll
import elydabs.query.eq
import elydabs.query.gt
import elydabs.query.gte
import elydabs.query.minus
import elydabs.query.plus
import elydabs.query.requireAffectedRows
import elydabs.query.sum
import elydabs.runtime.Database
import elydabs.runtime.DatabaseEvent
import elydabs.runtime.DatabaseEventListener
import elydabs.runtime.MigrationReport
import elydabs.runtime.SchemaCheckReport
import elydabs.runtime.database
import elydabs.runtime.migrations
import elydabs.schema.PrimaryKey
import elydabs.schema.StringSqlType
import elydabs.schema.Table
import elydabs.schema.mappedSqlType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.math.BigDecimal
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

// README section: Quick Start
private object Players : Table("players") {
    val id by long().primaryKey()
    val name by text()
    val coins by long().default(0L)
}

// README section: Schema Definition
private enum class Role { MEMBER, ADMIN }

private val RoleSqlType = mappedSqlType(
    base = StringSqlType(),
    encode = Role::name,
    decode = Role::valueOf,
)

private object Memberships : Table("memberships") {
    val guildId by long("guild_id")
    val playerId by uuid("player_id")
    val role by custom(RoleSqlType).default(Role.MEMBER)
    val nickname by varchar(64).nullable()
    val balance by bigDecimal(scale = 2).default(BigDecimal("0.00"))
    val joinedAt by instant("joined_at")

    override val primaryKey: PrimaryKey = compositeKey(guildId, playerId)
}

// README section: Querying and Writing (Writes and RETURNING)
private object Items : Table("items") {
    val id by long().primaryKey()
    val category by text()
    val price by long()
}

// README section: Querying and Writing (Joins, Aggregations, Pagination, Streaming)
private object Orders : Table("orders") {
    val id by long().primaryKey()
    val customerId by long("customer_id")
    val total by long()
}

private object Customers : Table("customers") {
    val id by long().primaryKey()
    val name by text()
}

// README section: Transactions (Money Transfer Example)
private object Accounts : Table("accounts") {
    val id by long().primaryKey()
    val balance by long()
}

/**
 * Compiles and executes every core Kotlin snippet shown in README.md to ensure
 * documentation stays synchronized with the public API.
 * Framework integration excerpts in README section "Framework Integration" are
 * taken directly from examples/ktor, examples/bukkit, and examples/kord, which
 * are compiled and tested in their respective Gradle builds.
 */
class ReadmeSnippetsTest {

    @TempDir
    lateinit var tempDir: Path

    // README section: Quick Start
    @Test
    fun `README Quick Start snippet compiles and runs`() = runTest {
        val dbPath = tempDir.resolve("quick-start.db")
        val db = database {
            sqlite(dbPath) {
                wal = true
                readers = 3
            }
        }

        db.open()
        try {
            val schemaMigrations = migrations {
                version(1) {
                    execute(
                        """
                        CREATE TABLE players (
                            id INTEGER PRIMARY KEY,
                            name TEXT NOT NULL,
                            coins INTEGER NOT NULL DEFAULT 0
                        )
                        """.trimIndent(),
                    )
                }
            }
            db.migrate(schemaMigrations)

            val players = db.table(Players)
            players.insert {
                this[Players.id] = 1L
                this[Players.name] = "Ada"
                this[Players.coins] = 100L
            }

            val adaCoins = players.select {
                columns(Players.name, Players.coins)
                where { Players.id eq 1L }
            }.singleOrNull()?.get(Players.coins)

            db.transaction {
                players.update {
                    this[Players.coins] = (adaCoins ?: 0L) + 50L
                    where { Players.id eq 1L }
                }
            }

            val finalCoins = players.select {
                where { Players.id eq 1L }
            }.singleOrNull()!![Players.coins]
            assertEquals(150L, finalCoins)
        } finally {
            db.close()
        }
    }

    // README section: Database Lifecycle and Configuration
    @Test
    fun `README Lifecycle and Configuration snippet compiles and runs`() = runTest {
        val events = mutableListOf<DatabaseEvent>()
        val listener = DatabaseEventListener { event -> events += event }
        val db = database {
            sqlite(tempDir.resolve("configured.db")) {
                wal = true
                readers = 3
                busyTimeout = 5.seconds
            }
            execution {
                writeAcquireTimeout = 10.seconds
                readAcquireTimeout = 10.seconds
                queryTimeout = 10.seconds
                transactionTimeout = 30.seconds
                migrationTimeout = 5.minutes
                closeTimeout = 5.seconds
                dispatcher = Dispatchers.IO
            }
            observability {
                slowQueryThreshold = 1.seconds
                this.listener = listener
            }
        }

        db.open()
        try {
            assertEquals(1, db.query("SELECT 1 AS v").singleOrNull()!!.int("v"))
            assertTrue(events.isNotEmpty())
        } finally {
            db.close()
        }
    }

    // README section: Schema Definition
    @Test
    fun `README Schema Definition snippet compiles and runs`() = runTest {
        val db = database { sqlite(tempDir.resolve("schema.db")) }
        db.open()
        try {
            val memberships = db.table(Memberships)
            memberships.createIfAbsent()

            val playerId = UUID.randomUUID()
            val joined = Instant.ofEpochMilli(1_700_000_000_000L)
            memberships.insert {
                this[Memberships.guildId] = 42L
                this[Memberships.playerId] = playerId
                this[Memberships.role] = Role.ADMIN
                this[Memberships.nickname] = null
                this[Memberships.balance] = BigDecimal("123.45")
                this[Memberships.joinedAt] = joined
            }

            val row = memberships.select {
                where { (Memberships.guildId eq 42L) and (Memberships.playerId eq playerId) }
            }.singleOrNull()!!
            assertEquals(Role.ADMIN, row[Memberships.role])
            assertEquals(BigDecimal("123.45"), row[Memberships.balance])
            assertEquals(joined, row[Memberships.joinedAt])
        } finally {
            db.close()
        }
    }

    // README section: Querying and Writing (Writes, RETURNING, Joins, Aggregations, Pagination, Streaming) + Raw SQL
    @Test
    fun `README Querying, Writing, Streaming, and Raw SQL snippets compile and run`() = runTest {
        val db = database { sqlite(tempDir.resolve("query-write.db")) }
        db.open()
        try {
            // Writes and RETURNING
            val items = db.table(Items)
            items.createIfAbsent()

            val inserted = items.insertReturning {
                this[Items.id] = 1L
                this[Items.category] = "tools"
                this[Items.price] = 250L
                returning(Items.id, Items.price)
            }.single()
            assertEquals(250L, inserted[Items.price])

            items.upsert(Items.id) {
                this[Items.id] = 1L
                this[Items.category] = "tools"
                this[Items.price] = 300L
                onConflictUpdate {
                    this[Items.price] = Items.price + 50L
                }
            }

            val updated = items.updateReturning {
                this[Items.price] = Items.price - 25L
                where { Items.id eq 1L }
                returning(Items.price)
            }.single()
            assertEquals(275L, updated[Items.price])

            val deleted = items.deleteReturning {
                where { Items.price gte 200L }
                returning(Items.id)
            }
            assertEquals(1, deleted.size)

            // Joins, Aggregations, and Pagination
            val customers = db.table(Customers)
            val orders = db.table(Orders)
            customers.createIfAbsent()
            orders.createIfAbsent()

            customers.insert {
                this[Customers.id] = 1L
                this[Customers.name] = "Grace"
            }
            orders.insertAll(listOf(10L to 100L, 11L to 200L, 12L to 300L)) { (id, total) ->
                this[Orders.id] = id
                this[Orders.customerId] = 1L
                this[Orders.total] = total
            }

            val orderCount = countAll() alias "order_count"
            val totalSpent = sum(Orders.total) alias "total_spent"

            val summary = customers.select {
                leftJoin(Orders) { Customers.id eq Orders.customerId }
                columns(Customers.name, orderCount, totalSpent)
                groupBy(Customers.id, Customers.name)
                orderBy(Customers.id.asc())
            }.singleOrNull()!!
            assertEquals(3L, summary[orderCount])
            assertEquals(600L, summary[totalSpent])

            val page1 = orders.select {
                orderBy(Orders.id.asc())
            }.page(page = 1, pageSize = 2)
            assertEquals(2, page1.items.size)
            assertTrue(page1.hasNext)

            val lastId = page1.items.last()[Orders.id]
            val nextSlice = orders.select {
                where { Orders.id gt lastId }
                orderBy(Orders.id.asc())
                limit(2)
            }.toList()
            assertEquals(1, nextSlice.size)
            assertEquals(12L, nextSlice.single()[Orders.id])

            // Streaming with asFlow()
            val streamedIds = orders.select {
                orderBy(Orders.id.asc())
            }.map { it[Orders.id] }
                .asFlow()
                .take(2)
                .toList()
            assertEquals(listOf(10L, 11L), streamedIds)

            // Raw SQL
            db.execute(
                "INSERT INTO orders (id, customer_id, total) VALUES (?, ?, ?)",
                99L,
                1L,
                450L,
            )
            val grandTotal = db.query(
                "SELECT SUM(total) AS grand_total FROM orders WHERE customer_id = ?",
                1L,
            ).singleOrNull()!!.long("grand_total")
            assertEquals(1050L, grandTotal)
        } finally {
            db.close()
        }
    }

    // README section: Transactions (Money Transfer Example)
    @Test
    fun `README Money Transfer transaction snippet compiles and runs`() = runTest {
        val db = database { sqlite(tempDir.resolve("transfer.db")) }
        db.open()
        try {
            val accounts = db.table(Accounts)
            accounts.createIfAbsent()
            accounts.insert {
                this[Accounts.id] = 1L
                this[Accounts.balance] = 500L
            }
            accounts.insert {
                this[Accounts.id] = 2L
                this[Accounts.balance] = 100L
            }

            val fromId = 1L
            val toId = 2L
            val amount = 150L
            db.transaction {
                accounts.update {
                    this[Accounts.balance] = Accounts.balance - amount
                    where { (Accounts.id eq fromId) and (Accounts.balance gte amount) }
                }.requireAffectedRows(1)

                accounts.update {
                    this[Accounts.balance] = Accounts.balance + amount
                    where { Accounts.id eq toId }
                }.requireAffectedRows(1)
            }

            assertEquals(350L, accounts.select { where { Accounts.id eq 1L } }.singleOrNull()!![Accounts.balance])
            assertEquals(250L, accounts.select { where { Accounts.id eq 2L } }.singleOrNull()!![Accounts.balance])
        } finally {
            db.close()
        }
    }

    // README section: Migrations
    @Test
    fun `README Migrations snippet compiles and runs`() = runTest {
        val db = database { sqlite(tempDir.resolve("migrations.db")) }
        db.open()
        try {
            val plan = migrations {
                version(1) {
                    execute("CREATE TABLE guilds (id INTEGER PRIMARY KEY, name TEXT NOT NULL)")
                    execute(
                        """
                        CREATE TABLE guild_notes (
                            id INTEGER PRIMARY KEY,
                            guild_id INTEGER NOT NULL REFERENCES guilds(id),
                            body TEXT NOT NULL
                        )
                        """.trimIndent(),
                    )
                }
                version(2, disableForeignKeys = true) {
                    execute("CREATE TABLE guilds_new (id INTEGER PRIMARY KEY, name TEXT NOT NULL, tier TEXT NOT NULL DEFAULT 'free')")
                    execute("INSERT INTO guilds_new (id, name) SELECT id, name FROM guilds")
                    execute("DROP TABLE guilds")
                    execute("ALTER TABLE guilds_new RENAME TO guilds")
                }
            }
            val report: MigrationReport = db.migrate(plan, timeout = 10.minutes)
            assertEquals(0, report.previousVersion)
            assertEquals(2, report.currentVersion)
            assertEquals(listOf(1, 2), report.appliedVersions)
        } finally {
            db.close()
        }
    }

    // README section: Schema Drift Check
    @Test
    fun `README Schema Drift Check snippet compiles and runs`() = runTest {
        val db = database { sqlite(tempDir.resolve("drift.db")) }
        db.open()
        try {
            db.table(Players).createIfAbsent()
            val report: SchemaCheckReport = db.schema.check(Players)
            assertTrue(report.isClean)
        } finally {
            db.close()
        }
    }

    // README section: Observability
    @Test
    fun `README Observability snippet compiles and runs`() = runTest {
        val events = mutableListOf<DatabaseEvent>()
        val db = database {
            sqlite(tempDir.resolve("observability.db"))
            observability {
                slowQueryThreshold = 200.milliseconds
                listener = { event -> events += event }
            }
        }
        db.open()
        try {
            db.query("SELECT 1 AS ok").singleOrNull()
            val snapshot = db.metrics()
            assertEquals(0, snapshot.activeOperations)
        } finally {
            db.close()
        }
        assertTrue(events.any { it.fingerprint == "SELECT 1 AS ok" })
    }
}
