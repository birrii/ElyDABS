package elydabs.runtime

import elydabs.query.CommitOutcomeUncertainException
import elydabs.query.TransactionFailureException
import elydabs.query.TransactionTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.sql.Connection
import java.sql.SQLException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Level
import kotlin.time.Duration

/**
 * Coordinates write and read transactions, timeout enforcement, and transaction cleanup/connection healing.
 */
internal class TransactionRunner(
    private val db: Database,
    private val streamingRunner: StreamingRunner,
) {
    suspend fun <R> transaction(block: suspend () -> R): R {
        currentCoroutineContext().ensureActive()
        streamingRunner.ensureNotInFlowCollection("transaction()")
        val existingCtx = db.ensureNoActiveTransaction("Nested transactions on the same database are not supported")
        val meta = OperationMeta(lane = ExecutionLane.WRITER, fingerprint = "TRANSACTION")
        return db.observeOperation(kind = OperationKind.TRANSACTION, meta = meta) {
            db.withInFlight { activeLanes ->
                activeLanes.withWriterConnection { slot ->
                    executeWriteInSlot(
                        activeLanes = activeLanes,
                        slot = slot,
                        existingCtx = existingCtx,
                        timeout = db.config.execution.transactionTimeout,
                        onCleanupWarning = { meta.cleanupWarning = it },
                        block = block,
                    )
                }
            }
        }
    }

    suspend fun <R> readTransaction(block: suspend () -> R): R {
        currentCoroutineContext().ensureActive()
        streamingRunner.ensureNotInFlowCollection("readTransaction()")
        val existingCtx = db.ensureNoActiveTransaction("Nested transactions on the same database are not supported")
        val meta = OperationMeta(
            lane = db.resolveLane(isWrite = false, activeTx = null),
            fingerprint = "READ_TRANSACTION",
        )
        return db.observeOperation(kind = OperationKind.READ_TRANSACTION, meta = meta) {
            db.withInFlight { activeLanes ->
                meta.lane = if (activeLanes.hasDedicatedReaders) ExecutionLane.READER else ExecutionLane.WRITER
                activeLanes.withReaderConnection { slot ->
                    val txConn = slot.connection
                    activeLanes.runOnReaderLane(slot) { c, _ ->
                        try {
                            c.autoCommit = false
                            // Establish WAL read snapshot immediately before block() executes
                            c.createStatement().use { st ->
                                st.executeQuery("SELECT 1 FROM sqlite_master LIMIT 1").close()
                            }
                        } catch (e: SQLException) {
                            val startErr = TransactionFailureException(
                                "Failed to start read transaction: ${e.message}",
                                e,
                                e.sqlState,
                                e.errorCode,
                            )
                            try {
                                c.rollback()
                                c.autoCommit = true
                            } catch (cleanupEx: Throwable) {
                                startErr.addSuppressed(cleanupEx)
                                activeLanes.replaceDirtyConnectionWithPrimary(slot, startErr, primaryFailure = null)
                            }
                            throw startErr
                        }
                    }
                    val tx = ActiveTransaction(slot, isReadOnly = true, lanes = activeLanes)
                    val nextCtx = existingCtx.withTransaction(db, tx)
                    var primaryFailure: Throwable? = null
                    try {
                        val result = withContext(nextCtx) {
                            runTransactionBody(tx, db.config.execution.transactionTimeout) { block() }
                        }
                        currentCoroutineContext().ensureActive()
                        tx.deactivateAndAwait()
                        tx.poisonReason?.let { throw TransactionFailureException(it) }
                        result
                    } catch (t: Throwable) {
                        primaryFailure = t
                        throw t
                    } finally {
                        withContext(NonCancellable) {
                            tx.deactivateAndAwait()
                            cleanupTransaction(
                                activeLanes = activeLanes,
                                slot = slot,
                                txConn = txConn,
                                isWriter = !activeLanes.hasDedicatedReaders,
                                committed = false,
                                primaryFailure = primaryFailure,
                            )
                        }
                    }
                }
            }
        }
    }

    suspend fun <R> executeWriteInSlot(
        activeLanes: ExecutionLanes,
        slot: ConnectionSlot,
        existingCtx: TransactionContext?,
        timeout: Duration,
        startFailureMessage: (SQLException) -> String = { "Failed to start write transaction: ${it.message}" },
        commitFailureMessage: (SQLException) -> String = { "Commit failed; transaction outcome may be uncertain: ${it.message}" },
        beforeCommitOnWriterLane: (Connection) -> Unit = {},
        onCleanupWarning: (String) -> Unit = {},
        onCommitted: () -> Unit = {},
        block: suspend () -> R,
    ): R {
        val txConn = slot.connection
        activeLanes.runOnWriterLane(slot) { c, _ ->
            try {
                c.autoCommit = false
            } catch (e: SQLException) {
                throw TransactionFailureException(startFailureMessage(e), e, e.sqlState, e.errorCode)
            }
        }
        val tx = ActiveTransaction(slot, isReadOnly = false, lanes = activeLanes)
        val nextCtx = existingCtx.withTransaction(db, tx)
        var committed = false
        var primaryFailure: Throwable? = null
        try {
            val result = withContext(nextCtx) {
                runTransactionBody(tx, timeout) { block() }
            }
            currentCoroutineContext().ensureActive()
            tx.deactivateAndAwait()
            tx.poisonReason?.let { throw TransactionFailureException(it) }
            activeLanes.runOnWriterLane(slot) { c, _ ->
                beforeCommitOnWriterLane(c)
                try {
                    c.commit()
                    committed = true
                    onCommitted()
                } catch (e: SQLException) {
                    throw CommitOutcomeUncertainException(
                        commitFailureMessage(e),
                        e,
                        e.sqlState,
                        e.errorCode,
                    )
                }
            }
            return result
        } catch (t: Throwable) {
            primaryFailure = t
            throw t
        } finally {
            if (!committed) {
                db.incrementRollbackCount()
            }
            withContext(NonCancellable) {
                tx.deactivateAndAwait()
                cleanupTransaction(
                    activeLanes = activeLanes,
                    slot = slot,
                    txConn = txConn,
                    isWriter = true,
                    committed = committed,
                    primaryFailure = primaryFailure,
                )?.let(onCleanupWarning)
            }
        }
    }

    fun handleCleanupFailure(
        activeLanes: ExecutionLanes,
        slot: ConnectionSlot,
        wrappedCleanup: Throwable,
        primaryFailure: Throwable?,
        committed: Boolean,
    ): String? {
        if (committed) {
            // Once SQLite COMMIT succeeded, throwing a cleanup error would falsely signal rollback to callers.
            // Heal/replace the dirty connection silently and record the warning instead.
            val warning = "Post-commit cleanup failed after SQLite commit succeeded; replacing dirty connection: ${wrappedCleanup.message}"
            db.config.observability.warnLogger?.log(Level.WARNING, warning, wrappedCleanup)
            try {
                activeLanes.replaceDirtyConnection(slot, wrappedCleanup)
            } catch (reopenEx: Throwable) {
                db.config.observability.warnLogger?.log(
                    Level.SEVERE,
                    "Fatal error replacing dirty connection after committed transaction; database closed: ${reopenEx.message}",
                    reopenEx,
                )
                if (primaryFailure != null) {
                    primaryFailure.addSuppressed(wrappedCleanup)
                    primaryFailure.addSuppressed(reopenEx)
                }
                return "$warning (reopen failed fatally: ${reopenEx.message})"
            }
            primaryFailure?.addSuppressed(wrappedCleanup)
            return warning
        }

        activeLanes.replaceDirtyConnectionWithPrimary(slot, wrappedCleanup, primaryFailure)
        return null
    }

    private suspend fun cleanupTransaction(
        activeLanes: ExecutionLanes,
        slot: ConnectionSlot,
        txConn: Connection,
        isWriter: Boolean,
        committed: Boolean,
        primaryFailure: Throwable?,
    ): String? {
        if (slot.connection !== txConn) return null
        val runOnLane: suspend (ConnectionSlot, (Connection, elydabs.jdbc.StatementCancelSlot) -> Unit) -> Unit =
            if (isWriter) { s, b -> activeLanes.runOnWriterLane(s, block = b) }
            else { s, b -> activeLanes.runOnReaderLane(s, block = b) }
        return try {
            runOnLane(slot) { c, _ ->
                val cleanupErrors = mutableListOf<Throwable>()
                if (!committed) {
                    collectCleanupError(cleanupErrors) { c.rollback() }
                }
                collectCleanupError(cleanupErrors) { c.autoCommit = true }
                collapseCleanupErrors(cleanupErrors)?.let { throw it }
            }
            null
        } catch (cleanupEx: Throwable) {
            val wrapped = TransactionFailureException(
                "Failed to clean up ${if (isWriter) "write" else "read"} transaction: ${cleanupEx.message}",
                cleanupEx,
                (cleanupEx as? SQLException)?.sqlState,
                (cleanupEx as? SQLException)?.errorCode,
            )
            handleCleanupFailure(activeLanes, slot, wrapped, primaryFailure, committed = committed)
        }
    }

    private suspend inline fun <R> runTransactionBody(
        tx: ActiveTransaction,
        timeout: Duration,
        crossinline block: suspend () -> R,
    ): R {
        val cancelReason = "Transaction aborted after cancellation; rollback required"
        if (!timeout.isPositive()) {
            return withImmediateCancelHook(onCancel = { tx.poison(cancelReason) }) {
                block()
            }
        }
        val timedOut = AtomicBoolean(false)
        return try {
            coroutineScope {
                val bodyJob = coroutineContext.job
                val timeoutJob = launch(Dispatchers.Default) {
                    delay(timeout)
                    timedOut.set(true)
                    tx.poison("Transaction timed out after $timeout; rollback required")
                    bodyJob.cancel(CancellationException("Transaction timed out after $timeout"))
                }
                try {
                    withImmediateCancelHook(onCancel = { tx.poison(cancelReason) }) {
                        block()
                    }
                } finally {
                    timeoutJob.cancel()
                }
            }
        } catch (e: CancellationException) {
            if (timedOut.get()) {
                currentCoroutineContext().ensureActive()
                throw TransactionTimeoutException("Transaction timed out after $timeout", e)
            }
            throw e
        }
    }
}
