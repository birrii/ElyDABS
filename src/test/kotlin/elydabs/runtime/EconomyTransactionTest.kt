package elydabs.runtime

import elydabs.query.AffectedRowsMismatchException
import elydabs.query.and
import elydabs.query.eq
import elydabs.query.gte
import elydabs.query.lte
import elydabs.query.minus
import elydabs.query.plus
import elydabs.query.requireAffectedRows
import elydabs.schema.Table
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EconomyTransactionTest {

    object Players : Table("players") {
        val id by uuid().primaryKey()
        val name by varchar(16)
        val balance by long().default(0L)
    }

    object Ledger : Table("ledger") {
        val id by uuid().primaryKey()
        val sender by uuid()
        val receiver by uuid()
        val amount by long()
    }

    private suspend fun transfer(
        db: Database,
        players: BoundTable<Players>,
        ledger: BoundTable<Ledger>,
        sender: UUID,
        receiver: UUID,
        amount: Long,
    ) {
        require(amount > 0L) { "Transfer amount must be positive" }
        require(sender != receiver) { "Sender and receiver must differ" }

        db.transaction {
            players.update {
                set(Players.balance, Players.balance - amount)
                where { (Players.id eq sender) and (Players.balance gte amount) }
            }.requireAffectedRows(1)

            players.update {
                set(Players.balance, Players.balance + amount)
                where { (Players.id eq receiver) and (Players.balance lte (Long.MAX_VALUE - amount)) }
            }.requireAffectedRows(1)

            ledger.insert {
                this[Ledger.id] = UUID.randomUUID()
                this[Ledger.sender] = sender
                this[Ledger.receiver] = receiver
                this[Ledger.amount] = amount
            }
        }
    }

    @Test
    fun `200 concurrent transfers preserve total supply, never go negative, and match ledger`(@TempDir tempDir: Path) = runRealTimeTest {
        val db = database {
            sqlite(tempDir.resolve("economy.db")) {
                wal = true
                readers = 3
            }
        }
        db.open()
        try {
            val players = db.table(Players)
            val ledger = db.table(Ledger)
            players.createIfAbsent()
            ledger.createIfAbsent()

            val ids = List(4) { UUID.randomUUID() }
            val initialBalance = 1_000L
            ids.forEachIndexed { i, id ->
                players.insert {
                    this[Players.id] = id
                    this[Players.name] = "p$i"
                    this[Players.balance] = initialBalance
                }
            }

            val rng = Random(42)
            val transfers = List(200) {
                val fromIdx = rng.nextInt(ids.size)
                var toIdx = rng.nextInt(ids.size - 1)
                if (toIdx >= fromIdx) toIdx++
                Triple(ids[fromIdx], ids[toIdx], rng.nextLong(50L, 450L))
            }

            val succeeded = AtomicInteger(0)
            val rejected = AtomicInteger(0)

            transfers.map { (sender, receiver, amount) ->
                async {
                    try {
                        transfer(db, players, ledger, sender, receiver, amount)
                        succeeded.incrementAndGet()
                    } catch (_: AffectedRowsMismatchException) {
                        rejected.incrementAndGet()
                    }
                }
            }.awaitAll()

            assertEquals(200, succeeded.get() + rejected.get())
            assertTrue(succeeded.get() > 0, "Expected some transfers to succeed")

            val finalBalances = players.select().toList().associate { it[Players.id] to it[Players.balance] }
            assertTrue(finalBalances.values.all { it >= 0L }, "No balance may ever be negative: $finalBalances")
            assertEquals(initialBalance * ids.size, finalBalances.values.sum())

            val ledgerRows = ledger.select().toList()
            assertEquals(succeeded.get(), ledgerRows.size)

            // Recompute balances from immutable ledger and verify exact match
            val expected = ids.associateWith { initialBalance }.toMutableMap()
            for (row in ledgerRows) {
                val s = row[Ledger.sender]
                val r = row[Ledger.receiver]
                val amt = row[Ledger.amount]
                expected[s] = expected.getValue(s) - amt
                expected[r] = expected.getValue(r) + amt
            }
            assertEquals(expected, finalBalances)
            assertEquals(0, db.activeOperations)
            assertFalse(db.isWriterLocked)
        } finally {
            db.close()
        }
    }

    @Test
    fun `overflow on receiver balance rolls back debit, credit, and ledger completely`(@TempDir tempDir: Path) = runRealTimeTest {
        val db = database { sqlite(tempDir.resolve("economy_overflow.db")) }
        db.open()
        try {
            val players = db.table(Players)
            val ledger = db.table(Ledger)
            players.createIfAbsent()
            ledger.createIfAbsent()

            val sender = UUID.randomUUID()
            val receiver = UUID.randomUUID()
            players.insert { this[Players.id] = sender; this[Players.name] = "sender"; this[Players.balance] = 1_000L }
            players.insert { this[Players.id] = receiver; this[Players.name] = "rich"; this[Players.balance] = Long.MAX_VALUE }

            assertFailsWith<AffectedRowsMismatchException> {
                transfer(db, players, ledger, sender, receiver, 100L)
            }

            assertEquals(1_000L, players.select { where { Players.id eq sender } }.singleOrNull()?.get(Players.balance))
            assertEquals(Long.MAX_VALUE, players.select { where { Players.id eq receiver } }.singleOrNull()?.get(Players.balance))
            assertEquals(0L, ledger.select().count())
            assertEquals(0, db.activeOperations)
            assertFalse(db.isWriterLocked)
        } finally {
            db.close()
        }
    }
}
