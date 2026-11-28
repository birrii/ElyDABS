package elydabs.example.bukkit.domain

import elydabs.query.AffectedRowsMismatchException
import elydabs.query.Row
import elydabs.query.and
import elydabs.query.asc
import elydabs.query.eq
import elydabs.query.gte
import elydabs.query.lte
import elydabs.query.minus
import elydabs.query.or
import elydabs.query.plus
import elydabs.query.requireAffectedRows
import elydabs.runtime.Database
import elydabs.runtime.migrations
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

class InvalidHomeNameException(message: String) : IllegalArgumentException(message)
class ServiceNotReadyException(message: String) : IllegalStateException(message)
class ServiceShuttingDownException(message: String) : IllegalStateException(message)

class HomeEconomyService(
    val db: Database,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val onBeforeTransferCommit: (suspend () -> Unit)? = null,
) {
    private val accounts = db.table(Accounts)
    private val homes = db.table(Homes)
    private val ledger = db.table(Ledger)

    private val scopeJob = SupervisorJob()
    private val serviceScope = CoroutineScope(scopeJob + dispatcher + CoroutineName("home-economy-service"))
    private val shutdownJob = SupervisorJob()
    private val shutdownScope = CoroutineScope(shutdownJob + dispatcher + CoroutineName("home-economy-shutdown"))

    private val gateLock = Any()
    private var acceptingOperations = true
    private val shutdownStarted = AtomicBoolean(false)
    private val closedSignal = CompletableDeferred<Unit>()
    private val _ready = AtomicBoolean(false)

    val isReady: Boolean get() = _ready.get()

    suspend fun open() {
        val allowed = synchronized(gateLock) { acceptingOperations }
        if (!allowed) throw ServiceShuttingDownException("HomeEconomyService is shutting down")
        db.open()
        try {
            db.migrate(SCHEMA_MIGRATIONS)
            _ready.set(true)
        } catch (t: Throwable) {
            withContext(NonCancellable) {
                runCatching { db.close() }
            }
            throw t
        }
    }

    suspend fun ensureAccount(playerUuid: UUID, playerName: String, initialBalance: Long = 0L): AccountRecord {
        require(playerName.isNotBlank()) { "playerName must not be blank" }
        require(initialBalance >= 0L) { "initialBalance must be non-negative: $initialBalance" }
        return runGuarded {
            val now = Instant.now().truncatedTo(ChronoUnit.MILLIS)
            db.transaction {
                accounts.insertOrIgnore {
                    this[Accounts.uuid] = playerUuid
                    this[Accounts.name] = playerName
                    this[Accounts.balance] = initialBalance
                    this[Accounts.updatedAt] = now
                }
                accounts.update {
                    set(Accounts.name, playerName)
                    set(Accounts.updatedAt, now)
                    where { Accounts.uuid eq playerUuid }
                }.requireAffectedRows(1)
                accounts.select {
                    where { Accounts.uuid eq playerUuid }
                }.map { it.toAccountRecord() }.singleOrNull()
                    ?: throw AffectedRowsMismatchException(1, 0)
            }
        }
    }

    suspend fun createAccount(playerUuid: UUID, playerName: String, initialBalance: Long = 0L): AccountRecord {
        require(playerName.isNotBlank()) { "playerName must not be blank" }
        require(initialBalance >= 0L) { "initialBalance must be non-negative: $initialBalance" }
        return runGuarded {
            val now = Instant.now().truncatedTo(ChronoUnit.MILLIS)
            db.transaction {
                accounts.insert {
                    this[Accounts.uuid] = playerUuid
                    this[Accounts.name] = playerName
                    this[Accounts.balance] = initialBalance
                    this[Accounts.updatedAt] = now
                }
            }
            AccountRecord(playerUuid, playerName, initialBalance, now)
        }
    }

    suspend fun setHome(
        ownerUuid: UUID,
        ownerName: String,
        homeName: String,
        location: LocationSnapshot,
    ): HomeRecord {
        require(ownerName.isNotBlank()) { "ownerName must not be blank" }
        val normalized = normalizeHomeName(homeName)
        validateLocation(location)
        return runGuarded {
            val now = Instant.now().truncatedTo(ChronoUnit.MILLIS)
            db.transaction {
                homes.upsert(Homes.owner, Homes.name) {
                    this[Homes.owner] = ownerUuid
                    this[Homes.name] = normalized
                    this[Homes.world] = location.world
                    this[Homes.x] = location.x
                    this[Homes.y] = location.y
                    this[Homes.z] = location.z
                    this[Homes.yaw] = location.yaw
                    this[Homes.pitch] = location.pitch
                    this[Homes.updatedAt] = now
                    onConflictUpdate {
                        set(Homes.world, location.world)
                        set(Homes.x, location.x)
                        set(Homes.y, location.y)
                        set(Homes.z, location.z)
                        set(Homes.yaw, location.yaw)
                        set(Homes.pitch, location.pitch)
                        set(Homes.updatedAt, now)
                    }
                }
            }
            HomeRecord(ownerUuid, normalized, location, now)
        }
    }

    suspend fun getHome(ownerUuid: UUID, homeName: String): HomeRecord? {
        val normalized = normalizeHomeName(homeName)
        return runGuarded {
            homes.select {
                where { (Homes.owner eq ownerUuid) and (Homes.name eq normalized) }
            }.map { it.toHomeRecord() }.singleOrNull()
        }
    }

    suspend fun deleteHome(ownerUuid: UUID, homeName: String): Boolean {
        val normalized = normalizeHomeName(homeName)
        return runGuarded {
            db.transaction {
                homes.delete {
                    where { (Homes.owner eq ownerUuid) and (Homes.name eq normalized) }
                } > 0
            }
        }
    }

    suspend fun getBalance(playerUuid: UUID, playerName: String): Long {
        require(playerName.isNotBlank()) { "playerName must not be blank" }
        return runGuarded {
            accounts.select {
                columns(Accounts.balance)
                where { Accounts.uuid eq playerUuid }
            }.map { it[Accounts.balance] }.singleOrNull() ?: 0L
        }
    }

    suspend fun getAllAccounts(): List<AccountRecord> =
        runGuarded {
            accounts.select {
                orderBy(Accounts.uuid.asc())
            }.map { it.toAccountRecord() }.toList()
        }

    suspend fun getLedgerEntries(): List<LedgerEntry> =
        runGuarded {
            ledger.select {
                orderBy(Ledger.createdAt.asc(), Ledger.id.asc())
            }.map { it.toLedgerEntry() }.toList()
        }

    suspend fun pay(
        senderUuid: UUID,
        senderName: String,
        receiverUuid: UUID,
        receiverName: String,
        amount: Long,
    ): TransferResult {
        require(senderName.isNotBlank()) { "senderName must not be blank" }
        require(receiverName.isNotBlank()) { "receiverName must not be blank" }
        if (amount <= 0L) return TransferResult.InvalidAmount
        if (senderUuid == receiverUuid) return TransferResult.SelfTransfer

        return runGuarded {
            val now = Instant.now().truncatedTo(ChronoUnit.MILLIS)
            val ledgerId = UUID.randomUUID()
            var stage = "debit"
            try {
                db.transaction {
                    accounts.update {
                        set(Accounts.balance, Accounts.balance - amount)
                        set(Accounts.name, senderName)
                        set(Accounts.updatedAt, now)
                        where { (Accounts.uuid eq senderUuid) and (Accounts.balance gte amount) }
                    }.requireAffectedRows(1)

                    stage = "credit"
                    accounts.update {
                        set(Accounts.balance, Accounts.balance + amount)
                        set(Accounts.name, receiverName)
                        set(Accounts.updatedAt, now)
                        where {
                            (Accounts.uuid eq receiverUuid) and
                                (Accounts.balance lte (Long.MAX_VALUE - amount))
                        }
                    }.requireAffectedRows(1)

                    onBeforeTransferCommit?.invoke()

                    ledger.insert {
                        this[Ledger.id] = ledgerId
                        this[Ledger.senderUuid] = senderUuid
                        this[Ledger.receiverUuid] = receiverUuid
                        this[Ledger.amount] = amount
                        this[Ledger.createdAt] = now
                    }

                    val updated = accounts.select {
                        columns(Accounts.uuid, Accounts.balance)
                        where { (Accounts.uuid eq senderUuid) or (Accounts.uuid eq receiverUuid) }
                    }.toList().associate { it[Accounts.uuid] to it[Accounts.balance] }

                    TransferResult.Success(
                        ledgerId = ledgerId,
                        senderBalance = updated.getValue(senderUuid),
                        receiverBalance = updated.getValue(receiverUuid),
                        amount = amount,
                        createdAt = now,
                    )
                }
            } catch (_: AffectedRowsMismatchException) {
                if (stage == "debit") {
                    val senderExists = accounts.select {
                        columns(Accounts.uuid)
                        where { Accounts.uuid eq senderUuid }
                    }.exists()
                    if (senderExists) TransferResult.InsufficientFunds else TransferResult.SenderNotFound
                } else {
                    val receiverExists = accounts.select {
                        columns(Accounts.uuid)
                        where { Accounts.uuid eq receiverUuid }
                    }.exists()
                    if (receiverExists) TransferResult.BalanceOverflow else TransferResult.ReceiverNotFound
                }
            }
        }
    }

    fun initiateShutdown() {
        if (!shutdownStarted.compareAndSet(false, true)) return
        val inFlight = synchronized(gateLock) {
            acceptingOperations = false
            _ready.set(false)
            scopeJob.children.toList()
        }
        shutdownScope.launch {
            try {
                runCatching { inFlight.joinAll() }
                scopeJob.cancel()
                db.close()
            } finally {
                closedSignal.complete(Unit)
                shutdownJob.cancel()
            }
        }
    }

    suspend fun awaitClosed() {
        closedSignal.await()
    }

    suspend fun shutdown() {
        initiateShutdown()
        awaitClosed()
    }

    private suspend fun <T> runGuarded(block: suspend () -> T): T {
        val deferred = synchronized(gateLock) {
            if (!acceptingOperations) {
                throw ServiceShuttingDownException("HomeEconomyService is shutting down")
            }
            if (!_ready.get()) {
                throw ServiceNotReadyException("HomeEconomyService is not ready yet")
            }
            serviceScope.async { block() }
        }
        return deferred.await()
    }

    private fun normalizeHomeName(raw: String): String {
        val normalized = raw.trim().lowercase()
        if (normalized.isEmpty() || normalized.length > MAX_HOME_NAME_LENGTH || !HOME_NAME_PATTERN.matches(normalized)) {
            throw InvalidHomeNameException(
                "Invalid home name '$raw': must be 1..$MAX_HOME_NAME_LENGTH chars matching [a-z0-9_-]",
            )
        }
        return normalized
    }

    private fun validateLocation(location: LocationSnapshot) {
        require(location.world.isNotBlank()) { "world must not be blank" }
        require(
            location.x.isFinite() &&
                location.y.isFinite() &&
                location.z.isFinite() &&
                location.yaw.isFinite() &&
                location.pitch.isFinite(),
        ) { "location coordinates must be finite" }
    }

    private fun Row.toHomeRecord(): HomeRecord = HomeRecord(
        owner = this[Homes.owner],
        name = this[Homes.name],
        location = LocationSnapshot(
            world = this[Homes.world],
            x = this[Homes.x],
            y = this[Homes.y],
            z = this[Homes.z],
            yaw = this[Homes.yaw],
            pitch = this[Homes.pitch],
        ),
        updatedAt = this[Homes.updatedAt],
    )

    private fun Row.toAccountRecord(): AccountRecord = AccountRecord(
        uuid = this[Accounts.uuid],
        name = this[Accounts.name],
        balance = this[Accounts.balance],
        updatedAt = this[Accounts.updatedAt],
    )

    private fun Row.toLedgerEntry(): LedgerEntry = LedgerEntry(
        id = this[Ledger.id],
        senderUuid = this[Ledger.senderUuid],
        receiverUuid = this[Ledger.receiverUuid],
        amount = this[Ledger.amount],
        createdAt = this[Ledger.createdAt],
    )

    companion object {
        const val MAX_HOME_NAME_LENGTH = 32
        private val HOME_NAME_PATTERN = Regex("^[a-z0-9_-]+$")

        val SCHEMA_MIGRATIONS = migrations {
            version(1) {
                execute(
                    """
                    CREATE TABLE accounts (
                        uuid TEXT NOT NULL,
                        name TEXT NOT NULL CHECK (length(name) <= 16),
                        balance INTEGER NOT NULL DEFAULT 0,
                        updated_at INTEGER NOT NULL,
                        PRIMARY KEY (uuid)
                    )
                    """.trimIndent(),
                )
                execute(
                    """
                    CREATE TABLE homes (
                        owner TEXT NOT NULL,
                        name TEXT NOT NULL CHECK (length(name) <= 32),
                        world TEXT NOT NULL CHECK (length(world) <= 64),
                        x REAL NOT NULL,
                        y REAL NOT NULL,
                        z REAL NOT NULL,
                        yaw REAL NOT NULL,
                        pitch REAL NOT NULL,
                        updated_at INTEGER NOT NULL,
                        PRIMARY KEY (owner, name)
                    )
                    """.trimIndent(),
                )
                execute("CREATE INDEX idx_homes_owner ON homes(owner)")
                execute(
                    """
                    CREATE TABLE ledger (
                        id TEXT NOT NULL,
                        sender_uuid TEXT NOT NULL,
                        receiver_uuid TEXT NOT NULL,
                        amount INTEGER NOT NULL,
                        created_at INTEGER NOT NULL,
                        PRIMARY KEY (id),
                        FOREIGN KEY (sender_uuid) REFERENCES accounts(uuid),
                        FOREIGN KEY (receiver_uuid) REFERENCES accounts(uuid)
                    )
                    """.trimIndent(),
                )
                execute("CREATE INDEX idx_ledger_created ON ledger(created_at, id)")
            }
        }
    }
}
