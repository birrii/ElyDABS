package elydabs.runtime

import elydabs.jdbc.JdbcAdapter
import elydabs.jdbc.StatementCancelSlot
import elydabs.query.CompiledStatement
import elydabs.query.ConnectionFailureException
import elydabs.query.InvalidQueryException
import elydabs.query.RawRow
import elydabs.query.Row
import elydabs.query.SelectStatement
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.util.concurrent.ConcurrentHashMap

/**
 * Manages batched `Flow` streaming queries and guards against re-entrant DB operations inside active `asFlow()` collection.
 */
internal class StreamingRunner(
    private val db: Database,
) {
    private val activeFlowJobs = ConcurrentHashMap.newKeySet<Job>()

    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun ensureNotInFlowCollection(operation: String) {
        if (activeFlowJobs.isEmpty()) return
        var job: Job? = currentCoroutineContext()[Job]
        while (job != null) {
            if (job in activeFlowJobs) {
                throw InvalidQueryException(
                    "Cannot execute $operation on this Database inside an active asFlow() collection on the same Database (would deadlock holding the lane/reader permit)",
                )
            }
            job = job.parent
        }
    }

    fun <R> streamSelect(statement: SelectStatement, mapper: (Row) -> R): Flow<R> =
        streamRows(
            compile = { db.dialect.compile(statement) },
            materialize = { rs -> JdbcAdapter.materializeRow(rs, statement.projections) },
            mapper = mapper,
        )

    fun <R> streamRawQuery(compiled: CompiledStatement, mapper: (RawRow) -> R): Flow<R> =
        streamRows(
            compile = { compiled },
            materialize = { rs -> JdbcAdapter.materializeRawRow(rs) },
            mapper = mapper,
        )

    private fun <S, R> streamRows(
        compile: () -> CompiledStatement,
        materialize: (ResultSet) -> S,
        mapper: (S) -> R,
    ): Flow<R> {
        val delegate = flow {
            currentCoroutineContext().ensureActive()
            db.ensureNoActiveTransaction("asFlow() is not supported inside a transaction or readTransaction")
            val meta = OperationMeta(
                lane = db.resolveLane(isWrite = false, activeTx = null),
                fingerprint = "STREAM",
                affectedRows = 0,
            )
            db.observeOperation(kind = OperationKind.STREAM, meta = meta) {
                db.withInFlight { activeLanes ->
                    meta.lane = if (activeLanes.hasDedicatedReaders) ExecutionLane.READER else ExecutionLane.WRITER
                    val compiled = compile()
                    meta.fingerprint = fingerprintSql(compiled.sql)
                    activeLanes.withReaderConnection { execSlot ->
                        val disp = activeLanes.readerExecutionDispatcher
                        val enforceReadOnly = !activeLanes.hasDedicatedReaders
                        val slot = StatementCancelSlot()
                        activeLanes.registerActiveSlot(slot)
                        val cancelHandle = currentCoroutineContext().job.invokeOnCompletion { cause ->
                            if (cause is CancellationException) {
                                slot.cancel()
                            }
                        }
                        var queryOnlyEnabled = false
                        val openedConn = execSlot.connection
                        var ps: PreparedStatement? = null
                        var rs: ResultSet? = null
                        var primaryFailure: Throwable? = null
                        try {
                            val opened = withContext(disp) {
                                if (enforceReadOnly) {
                                    openedConn.createStatement().use { it.execute("PRAGMA query_only = ON") }
                                    queryOnlyEnabled = true
                                }
                                JdbcAdapter.openStreamingQuery(openedConn, compiled, slot)
                            }
                            ps = opened.first
                            rs = opened.second
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val batch = withContext(disp) {
                                    JdbcAdapter.fetchStreamingBatch(rs, slot, AS_FLOW_BATCH_SIZE, materialize)
                                }
                                if (batch.isEmpty()) break
                                for (snapshot in batch) {
                                    currentCoroutineContext().ensureActive()
                                    val mapped = mapper(snapshot)
                                    meta.affectedRows = (meta.affectedRows ?: 0) + 1
                                    emit(mapped)
                                }
                                if (batch.size < AS_FLOW_BATCH_SIZE) break
                            }
                        } catch (t: Throwable) {
                            primaryFailure = t
                            throw t
                        } finally {
                            cancelHandle.dispose()
                            activeLanes.unregisterActiveSlot(slot)
                            withContext(NonCancellable + disp) {
                                slot.detach()
                                val cleanupErrors = mutableListOf<Throwable>()
                                collectCleanupError(cleanupErrors) { rs?.close() }
                                collectCleanupError(cleanupErrors) { ps?.close() }
                                if (queryOnlyEnabled && execSlot.connection === openedConn) {
                                    collectCleanupError(cleanupErrors) {
                                        openedConn.createStatement().use { it.execute("PRAGMA query_only = OFF") }
                                    }
                                }
                                val firstCleanupError = collapseCleanupErrors(cleanupErrors)
                                if (firstCleanupError != null) {
                                    val wrapped = ConnectionFailureException(
                                        "Failed to clean up streaming query: ${firstCleanupError.message}",
                                        firstCleanupError,
                                        (firstCleanupError as? SQLException)?.sqlState,
                                        (firstCleanupError as? SQLException)?.errorCode,
                                    )
                                    activeLanes.replaceDirtyConnectionWithPrimary(execSlot, wrapped, primaryFailure)
                                } else if (execSlot.connection === openedConn && runCatching { openedConn.isClosed }.getOrDefault(true)) {
                                    val closedCause = ConnectionFailureException("Streaming SQLite connection was closed")
                                    activeLanes.replaceDirtyConnectionWithPrimary(
                                        execSlot,
                                        closedCause,
                                        primaryFailure,
                                        throwCauseWhenNoPrimaryFailure = false,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        return object : Flow<R> {
            override suspend fun collect(collector: FlowCollector<R>) {
                currentCoroutineContext().ensureActive()
                ensureNotInFlowCollection("asFlow()")
                coroutineScope {
                    val flowJob = coroutineContext[Job]!!
                    activeFlowJobs.add(flowJob)
                    try {
                        delegate.collect(collector)
                    } finally {
                        activeFlowJobs.remove(flowJob)
                    }
                }
            }
        }
    }

    private companion object {
        const val AS_FLOW_BATCH_SIZE = 256
    }
}
