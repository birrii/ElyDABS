package elydabs.example.ktor

import elydabs.query.AffectedRowsMismatchException
import elydabs.query.Row
import elydabs.query.asc
import elydabs.query.eq
import elydabs.query.plus
import elydabs.query.requireAffectedRows
import elydabs.runtime.Database
import elydabs.runtime.migrations
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

class ServiceShuttingDownException(message: String) : IllegalStateException(message)

class UserService(
    val db: Database,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val onBeforeLoginCommit: (suspend (String) -> Unit)? = null,
    private val onLoginCommitted: ((String) -> Unit)? = null,
) {
    private val users = db.table(Users)
    private val auditEvents = db.table(AuditEvents)

    private val appJob = SupervisorJob()
    private val appScope = CoroutineScope(appJob + dispatcher + CoroutineName("user-service-app"))
    private val shutdownJob = SupervisorJob()
    private val shutdownScope = CoroutineScope(shutdownJob + dispatcher + CoroutineName("user-service-shutdown"))

    private val writeGateLock = Any()
    private var acceptingWrites = true
    private val shutdownStarted = AtomicBoolean(false)
    private val closedSignal = CompletableDeferred<Unit>()
    private val _ready = AtomicBoolean(false)

    val isReady: Boolean get() = _ready.get()

    internal fun markReady() {
        _ready.set(true)
    }

    suspend fun initSchema() {
        db.migrate(SCHEMA_MIGRATIONS)
    }

    companion object {
        val SCHEMA_MIGRATIONS = migrations {
            version(1) {
                execute(
                    """
                    CREATE TABLE users (
                        username TEXT NOT NULL CHECK (length(username) <= 64),
                        display_name TEXT NOT NULL CHECK (length(display_name) <= 100),
                        login_count INTEGER NOT NULL DEFAULT 0,
                        updated_at INTEGER NOT NULL,
                        PRIMARY KEY (username)
                    )
                    """.trimIndent(),
                )
                execute(
                    """
                    CREATE TABLE audit_events (
                        id TEXT NOT NULL,
                        username TEXT NOT NULL CHECK (length(username) <= 64),
                        action TEXT NOT NULL CHECK (length(action) <= 64),
                        created_at INTEGER NOT NULL,
                        PRIMARY KEY (id),
                        FOREIGN KEY (username) REFERENCES users(username)
                    )
                    """.trimIndent(),
                )
                execute("CREATE INDEX idx_audit_events_user_created ON audit_events(username, created_at, id)")
            }
        }
    }

    suspend fun listUsers(): List<UserRecord> =
        users.select {
            orderBy(Users.username.asc())
        }.map { it.toUserRecord() }.toList()

    suspend fun getUser(username: String): UserRecord? =
        users.select {
            where { Users.username eq username }
        }.map { it.toUserRecord() }.singleOrNull()

    suspend fun getAuditTrail(username: String): List<AuditRecord>? =
        db.readTransaction {
            val userExists = users.select {
                columns(Users.username)
                where { Users.username eq username }
            }.exists()
            if (!userExists) return@readTransaction null

            auditEvents.select {
                where { AuditEvents.username eq username }
                orderBy(AuditEvents.createdAt.asc(), AuditEvents.id.asc())
            }.map { it.toAuditRecord() }.toList()
        }

    suspend fun createUser(username: String, displayName: String): UserRecord {
        val now = Instant.now().truncatedTo(ChronoUnit.MILLIS)
        db.transaction {
            users.insert {
                this[Users.username] = username
                this[Users.displayName] = displayName
                this[Users.loginCount] = 0L
                this[Users.updatedAt] = now
            }
            auditEvents.insert {
                this[AuditEvents.id] = UUID.randomUUID()
                this[AuditEvents.username] = username
                this[AuditEvents.action] = "USER_CREATED"
                this[AuditEvents.createdAt] = now
            }
        }
        return UserRecord(username, displayName, 0L, now)
    }

    suspend fun updateDisplayName(username: String, displayName: String): UserRecord =
        runAppScopedWrite {
            val now = Instant.now().truncatedTo(ChronoUnit.MILLIS)
            db.transaction {
                users.update {
                    set(Users.displayName, displayName)
                    set(Users.updatedAt, now)
                    where { Users.username eq username }
                }.requireAffectedRows(1)
                auditEvents.insert {
                    this[AuditEvents.id] = UUID.randomUUID()
                    this[AuditEvents.username] = username
                    this[AuditEvents.action] = "USER_UPDATED"
                    this[AuditEvents.createdAt] = now
                }
                users.select {
                    where { Users.username eq username }
                }.map { it.toUserRecord() }.singleOrNull()
                    ?: throw AffectedRowsMismatchException(1, 0)
            }
        }

    suspend fun recordLogin(username: String): UserRecord =
        runAppScopedWrite {
            val now = Instant.now().truncatedTo(ChronoUnit.MILLIS)
            val updated = db.transaction {
                users.update {
                    set(Users.loginCount, Users.loginCount + 1L)
                    set(Users.updatedAt, now)
                    where { Users.username eq username }
                }.requireAffectedRows(1)
                auditEvents.insert {
                    this[AuditEvents.id] = UUID.randomUUID()
                    this[AuditEvents.username] = username
                    this[AuditEvents.action] = "USER_LOGIN"
                    this[AuditEvents.createdAt] = now
                }
                onBeforeLoginCommit?.invoke(username)
                users.select {
                    where { Users.username eq username }
                }.map { it.toUserRecord() }.singleOrNull()
                    ?: throw AffectedRowsMismatchException(1, 0)
            }
            onLoginCommitted?.invoke(username)
            updated
        }

    private suspend fun <T> runAppScopedWrite(block: suspend () -> T): T {
        val deferred = synchronized(writeGateLock) {
            if (!acceptingWrites) {
                throw ServiceShuttingDownException("UserService is shutting down")
            }
            appScope.async { block() }
        }
        return deferred.await()
    }

    fun initiateShutdown() {
        if (!shutdownStarted.compareAndSet(false, true)) return
        val inFlightWrites = synchronized(writeGateLock) {
            acceptingWrites = false
            appJob.children.toList()
        }
        shutdownScope.launch {
            try {
                runCatching { inFlightWrites.joinAll() }
                appJob.cancel()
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

    private fun Row.toUserRecord(): UserRecord = UserRecord(
        username = this[Users.username],
        displayName = this[Users.displayName],
        loginCount = this[Users.loginCount],
        updatedAt = this[Users.updatedAt],
    )

    private fun Row.toAuditRecord(): AuditRecord = AuditRecord(
        id = this[AuditEvents.id],
        username = this[AuditEvents.username],
        action = this[AuditEvents.action],
        createdAt = this[AuditEvents.createdAt],
    )
}
