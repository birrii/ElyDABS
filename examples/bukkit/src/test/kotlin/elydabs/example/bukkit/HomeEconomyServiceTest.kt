package elydabs.example.bukkit

import elydabs.example.bukkit.domain.HomeEconomyService
import elydabs.example.bukkit.domain.InvalidHomeNameException
import elydabs.example.bukkit.domain.LocationSnapshot
import elydabs.example.bukkit.domain.ServiceNotReadyException
import elydabs.example.bukkit.domain.ServiceShuttingDownException
import elydabs.example.bukkit.domain.TransferResult
import elydabs.runtime.DatabaseState
import elydabs.runtime.database
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class HomeEconomyServiceTest {

    @TempDir
    lateinit var tempDir: Path

    private fun openTestDb(name: String = "bukkit-test.db") = database {
        sqlite(tempDir.resolve(name)) {
            wal = true
            readers = 3
            busyTimeout = 5.seconds
        }
        execution {
            writeAcquireTimeout = 10.seconds
            readAcquireTimeout = 10.seconds
            queryTimeout = 10.seconds
            closeTimeout = 5.seconds
        }
    }

    @Test
    fun `sethome home and delhome support insert upsert overwrite and isolation per player`() = runTest {
        val db = openTestDb()
        val service = HomeEconomyService(db)
        service.open()
        try {
            val alice = UUID.randomUUID()
            val bob = UUID.randomUUID()
            val baseLoc = LocationSnapshot("world", 10.5, 64.0, -22.25, 90.0, 15.0)
            val movedLoc = LocationSnapshot("world_nether", -100.0, 72.0, 400.5, -45.0, -5.0)

            val created = service.setHome(alice, "Alice", "  Base_1 ", baseLoc)
            assertEquals("base_1", created.name)
            assertEquals(baseLoc, service.getHome(alice, "BASE_1")?.location)

            // Upsert overwrites existing composite key (owner, name)
            service.setHome(alice, "Alice", "base_1", movedLoc)
            val updated = service.getHome(alice, "base_1")
            assertNotNull(updated)
            assertEquals(movedLoc, updated.location)

            // Same home name for another player is independent
            service.setHome(bob, "Bob", "base_1", baseLoc)
            assertEquals(baseLoc, service.getHome(bob, "base_1")?.location)

            assertTrue(service.deleteHome(alice, "base_1"))
            assertNull(service.getHome(alice, "base_1"))
            assertFalse(service.deleteHome(alice, "base_1"))
            assertNotNull(service.getHome(bob, "base_1"))
        } finally {
            service.shutdown()
        }
    }

    @Test
    fun `invalid home names and pre-open calls are rejected cleanly`() = runTest {
        val db = openTestDb()
        val service = HomeEconomyService(db)
        val player = UUID.randomUUID()

        assertFailsWith<ServiceNotReadyException> {
            service.getBalance(player, "Alice")
        }

        service.open()
        try {
            val loc = LocationSnapshot("world", 0.0, 64.0, 0.0, 0.0, 0.0)
            for (badName in listOf("", "   ", "bad name", "home;drop", "a".repeat(33))) {
                assertFailsWith<InvalidHomeNameException> {
                    service.setHome(player, "Alice", badName, loc)
                }
                assertFailsWith<InvalidHomeNameException> {
                    service.getHome(player, badName)
                }
                assertFailsWith<InvalidHomeNameException> {
                    service.deleteHome(player, badName)
                }
            }
        } finally {
            service.shutdown()
        }
    }

    @Test
    fun `balance and pay cover happy path and all failure rollbacks`() = runTest {
        val db = openTestDb()
        val service = HomeEconomyService(db)
        service.open()
        try {
            val alice = UUID.randomUUID()
            val bob = UUID.randomUUID()
            val missing = UUID.randomUUID()
            val whale = UUID.randomUUID()

            assertEquals(0L, service.getBalance(alice, "Alice"))

            service.createAccount(alice, "Alice", 500L)
            service.ensureAccount(bob, "Bob", 100L)
            // Subsequent ensureAccount preserves balance while updating name
            assertEquals(100L, service.ensureAccount(bob, "Bobby", 999L).balance)
            service.createAccount(whale, "Whale", Long.MAX_VALUE - 10L)

            // Happy path
            val ok = assertIs<TransferResult.Success>(service.pay(alice, "Alice", bob, "Bobby", 150L))
            assertEquals(350L, ok.senderBalance)
            assertEquals(250L, ok.receiverBalance)
            assertEquals(350L, service.getBalance(alice, "Alice"))
            assertEquals(250L, service.getBalance(bob, "Bobby"))

            // Invalid amount (<= 0)
            assertEquals(TransferResult.InvalidAmount, service.pay(alice, "Alice", bob, "Bobby", 0L))
            assertEquals(TransferResult.InvalidAmount, service.pay(alice, "Alice", bob, "Bobby", -50L))

            // Self transfer
            assertEquals(TransferResult.SelfTransfer, service.pay(alice, "Alice", alice, "Alice", 10L))

            // Missing sender
            assertEquals(TransferResult.SenderNotFound, service.pay(missing, "Ghost", bob, "Bobby", 10L))
            assertEquals(250L, service.getBalance(bob, "Bobby"))

            // Missing receiver rolls back sender debit
            assertEquals(TransferResult.ReceiverNotFound, service.pay(alice, "Alice", missing, "Ghost", 25L))
            assertEquals(350L, service.getBalance(alice, "Alice"))

            // Insufficient balance
            assertEquals(TransferResult.InsufficientFunds, service.pay(alice, "Alice", bob, "Bobby", 351L))
            assertEquals(350L, service.getBalance(alice, "Alice"))
            assertEquals(250L, service.getBalance(bob, "Bobby"))

            // Long.MAX_VALUE overflow rolls back sender debit and writes no ledger entry
            assertEquals(TransferResult.BalanceOverflow, service.pay(alice, "Alice", whale, "Whale", 20L))
            assertEquals(350L, service.getBalance(alice, "Alice"))
            assertEquals(Long.MAX_VALUE - 10L, service.getBalance(whale, "Whale"))

            val ledger = service.getLedgerEntries()
            assertEquals(1, ledger.size)
            assertEquals(ok.ledgerId, ledger.single().id)
            assertEquals(150L, ledger.single().amount)
        } finally {
            service.shutdown()
        }
    }

    @Test
    fun `200 concurrent pay transfers preserve total supply non-negative balances and ledger invariant`() = runTest {
        val db = openTestDb("concurrent-economy.db")
        val service = HomeEconomyService(db)
        service.open()
        try {
            val players = List(4) { idx -> UUID.randomUUID() to "Player$idx" }
            val initialPerPlayer = 500L
            players.forEach { (uuid, name) ->
                service.createAccount(uuid, name, initialPerPlayer)
            }
            val expectedTotalSupply = initialPerPlayer * players.size

            val results = coroutineScope {
                List(200) { i ->
                    async(Dispatchers.Default) {
                        val (senderUuid, senderName) = players[i % players.size]
                        val (receiverUuid, receiverName) = players[(i + 1 + (i % 3)) % players.size]
                        val amount = ((i % 7) + 1) * 25L // 25..175, mixes successes and InsufficientFunds
                        senderUuid to (receiverUuid to service.pay(senderUuid, senderName, receiverUuid, receiverName, amount))
                    }
                }.awaitAll()
            }

            val successes = results.mapNotNull { (_, pair) -> pair.second as? TransferResult.Success }
            assertTrue(successes.isNotEmpty(), "Expected at least some concurrent transfers to succeed")

            val accounts = service.getAllAccounts()
            assertEquals(players.size, accounts.size)
            assertTrue(accounts.all { it.balance >= 0L }, "Balances must never become negative")
            assertEquals(expectedTotalSupply, accounts.sumOf { it.balance })

            val ledger = service.getLedgerEntries()
            assertEquals(successes.size, ledger.size)
            for ((uuid, _) in players) {
                val credited = ledger.filter { it.receiverUuid == uuid }.sumOf { it.amount }
                val debited = ledger.filter { it.senderUuid == uuid }.sumOf { it.amount }
                val actual = accounts.first { it.uuid == uuid }.balance
                assertEquals(initialPerPlayer + credited - debited, actual)
            }
        } finally {
            service.shutdown()
        }
    }

    @Test
    fun `shutdown rejects new operations drains in-flight transfer and closes database cleanly`() = runTest {
        val dbPath = tempDir.resolve("shutdown-drain.db")
        val inTxReached = CompletableDeferred<Unit>()
        val releaseCommit = CompletableDeferred<Unit>()

        val db = database {
            sqlite(dbPath) {
                wal = true
                readers = 2
                busyTimeout = 5.seconds
            }
        }
        val service = HomeEconomyService(
            db = db,
            onBeforeTransferCommit = {
                inTxReached.complete(Unit)
                releaseCommit.await()
            },
        )
        service.open()

        val alice = UUID.randomUUID()
        val bob = UUID.randomUUID()
        service.createAccount(alice, "Alice", 200L)
        service.createAccount(bob, "Bob", 50L)

        val inFlightPay = coroutineScope {
            val transferJob = async(Dispatchers.Default) {
                service.pay(alice, "Alice", bob, "Bob", 75L)
            }
            inTxReached.await()

            // Initiate shutdown while transfer is inside db.transaction
            service.initiateShutdown()

            // New operations are immediately rejected
            assertFailsWith<ServiceShuttingDownException> {
                service.pay(alice, "Alice", bob, "Bob", 10L)
            }
            assertFailsWith<ServiceShuttingDownException> {
                service.getBalance(alice, "Alice")
            }
            assertFailsWith<ServiceShuttingDownException> {
                service.setHome(alice, "Alice", "spawn", LocationSnapshot("world", 0.0, 64.0, 0.0, 0.0, 0.0))
            }

            // Release in-flight transaction and wait for drain + close
            releaseCommit.complete(Unit)
            val result = assertIs<TransferResult.Success>(transferJob.await())
            service.awaitClosed()
            result
        }

        assertEquals(125L, inFlightPay.senderBalance)
        assertEquals(125L, inFlightPay.receiverBalance)
        assertEquals(DatabaseState.CLOSED, db.state)

        // Verify persistence on reopened database using real SQLite file
        val reopenedDb = database { sqlite(dbPath) }
        val reopenedService = HomeEconomyService(reopenedDb)
        reopenedService.open()
        try {
            assertEquals(125L, reopenedService.getBalance(alice, "Alice"))
            assertEquals(125L, reopenedService.getBalance(bob, "Bob"))
            assertEquals(1, reopenedService.getLedgerEntries().size)
        } finally {
            reopenedService.shutdown()
        }
    }
}
