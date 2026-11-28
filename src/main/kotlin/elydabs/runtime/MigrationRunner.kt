package elydabs.runtime

import elydabs.query.ConnectionFailureException
import elydabs.query.MigrationException
import elydabs.query.TransactionFailureException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.sql.Connection
import java.sql.SQLException
import kotlin.time.Duration

/**
 * Executes forward-only SQLite schema migrations (`PRAGMA user_version`) with per-step timeouts and FK handling.
 */
internal class MigrationRunner(
    private val db: Database,
    private val transactionRunner: TransactionRunner,
    private val streamingRunner: StreamingRunner,
) {
    suspend fun migrate(
        migrations: Migrations,
        timeout: Duration,
    ): MigrationReport {
        require(!timeout.isNegative()) { "migration timeout must be non-negative: $timeout" }
        currentCoroutineContext().ensureActive()
        streamingRunner.ensureNotInFlowCollection("migrate()")
        val existingCtx = db.ensureNoActiveTransaction("migrate() cannot be called inside an active transaction")
        val meta = OperationMeta(
            lane = ExecutionLane.WRITER,
            fingerprint = "MIGRATE",
            affectedRows = 0,
        )
        return db.observeOperation(kind = OperationKind.MIGRATION, meta = meta) {
            db.withInFlight { activeLanes ->
                activeLanes.withWriterConnection { slot ->
                    val initialVersion = activeLanes.runOnWriterLane(slot) { c, _ ->
                        readUserVersion(c)
                    }
                    if (initialVersion < 0) {
                        throw MigrationException("Invalid negative PRAGMA user_version: $initialVersion")
                    }
                    if (initialVersion > migrations.latestVersion) {
                        throw MigrationException(
                            "Database schema version ($initialVersion) is higher than latest known migration (${migrations.latestVersion}); downgrade is not supported",
                        )
                    }
                    val pending = migrations.steps.filter { it.version > initialVersion }
                    if (pending.isEmpty()) {
                        meta.fingerprint = "MIGRATE v$initialVersion->v$initialVersion"
                        return@withWriterConnection MigrationReport(initialVersion, initialVersion, emptyList())
                    }

                    var currentVersion = initialVersion
                    meta.fingerprint = "MIGRATE v$initialVersion->v${migrations.latestVersion}"
                    val applied = mutableListOf<Int>()
                    val scope = MigrationScope(db)
                    for (step in pending) {
                        currentCoroutineContext().ensureActive()
                        db.ensureOpen()
                        if (step.disableForeignKeys) {
                            activeLanes.runOnWriterLane(slot) { c, _ ->
                                c.createStatement().use { it.execute("PRAGMA foreign_keys = OFF") }
                            }
                        }
                        var stepPrimaryFailure: Throwable? = null
                        var stepCommitted = false
                        try {
                            transactionRunner.executeWriteInSlot(
                                activeLanes = activeLanes,
                                slot = slot,
                                existingCtx = existingCtx,
                                timeout = timeout,
                                startFailureMessage = { e ->
                                    "Failed to start migration transaction for v${step.version}: ${e.message}"
                                },
                                commitFailureMessage = { e ->
                                    "Commit failed for migration v${step.version}; outcome may be uncertain: ${e.message}"
                                },
                                beforeCommitOnWriterLane = { c ->
                                    if (step.disableForeignKeys) {
                                        val violations = try {
                                            checkForeignKeys(c)
                                        } catch (e: SQLException) {
                                            throw TransactionFailureException(
                                                "Failed to run PRAGMA foreign_key_check for migration v${step.version}: ${e.message}",
                                                e,
                                                e.sqlState,
                                                e.errorCode,
                                            )
                                        }
                                        if (violations.isNotEmpty()) {
                                            throw MigrationException(
                                                "PRAGMA foreign_key_check failed after migration v${step.version}: ${violations.joinToString("; ")}",
                                            )
                                        }
                                    }
                                    try {
                                        c.createStatement().use { it.execute("PRAGMA user_version = ${step.version}") }
                                    } catch (e: SQLException) {
                                        throw TransactionFailureException(
                                            "Failed to set PRAGMA user_version = ${step.version}: ${e.message}",
                                            e,
                                            e.sqlState,
                                            e.errorCode,
                                        )
                                    }
                                },
                                onCleanupWarning = { meta.cleanupWarning = it },
                                onCommitted = { stepCommitted = true },
                            ) {
                                step.block(scope)
                            }
                            currentVersion = step.version
                            applied += step.version
                            meta.affectedRows = applied.size
                        } catch (t: Throwable) {
                            stepPrimaryFailure = t
                            throw t
                        } finally {
                            if (step.disableForeignKeys) {
                                withContext(NonCancellable) {
                                    restoreForeignKeysOn(activeLanes, slot, stepPrimaryFailure, committed = stepCommitted)
                                        ?.let { meta.cleanupWarning = it }
                                }
                            }
                        }
                    }
                    meta.fingerprint = "MIGRATE v$initialVersion->v$currentVersion"
                    MigrationReport(initialVersion, currentVersion, applied)
                }
            }
        }
    }

    private fun readUserVersion(connection: Connection): Int {
        connection.createStatement().use { st ->
            st.executeQuery("PRAGMA user_version").use { rs ->
                if (!rs.next()) throw MigrationException("SQLite did not return PRAGMA user_version")
                return rs.getInt(1)
            }
        }
    }

    private fun checkForeignKeys(connection: Connection): List<String> {
        val violations = mutableListOf<String>()
        connection.createStatement().use { st ->
            st.executeQuery("PRAGMA foreign_key_check").use { rs ->
                while (rs.next()) {
                    val table = rs.getString(1)
                    val rowId = rs.getObject(2)
                    val parent = rs.getString(3)
                    val fkId = rs.getInt(4)
                    violations += "table=$table rowid=$rowId parent=$parent fkid=$fkId"
                }
            }
        }
        return violations
    }

    private suspend fun restoreForeignKeysOn(
        activeLanes: ExecutionLanes,
        slot: ConnectionSlot,
        primaryFailure: Throwable?,
        committed: Boolean,
    ): String? {
        return try {
            activeLanes.runOnWriterLane(slot) { c, _ ->
                c.createStatement().use { it.execute("PRAGMA foreign_keys = ON") }
            }
            null
        } catch (cleanupEx: Throwable) {
            val wrapped = ConnectionFailureException(
                "Failed to restore PRAGMA foreign_keys = ON: ${cleanupEx.message}",
                cleanupEx,
                (cleanupEx as? SQLException)?.sqlState,
                (cleanupEx as? SQLException)?.errorCode,
            )
            transactionRunner.handleCleanupFailure(activeLanes, slot, wrapped, primaryFailure, committed = committed)
        }
    }
}
