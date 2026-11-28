package elydabs.runtime

import elydabs.jdbc.StatementCancelSlot
import elydabs.query.ConnectionFailureException
import elydabs.query.LockTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.sql.Connection
import java.sql.SQLException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration

internal class ConnectionSlot(
    @Volatile var connection: Connection,
    val isWriter: Boolean,
)

/**
 * Runs [block] and invokes [onCancel] immediately when the enclosing coroutine enters the
 * cancelling state (unlike `Job.invokeOnCompletion`, which waits until blocking children finish).
 */
internal suspend inline fun <R> withImmediateCancelHook(
    crossinline onCancel: () -> Unit,
    crossinline block: suspend () -> R,
): R = coroutineScope {
    val finished = AtomicBoolean(false)
    val watcher = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } catch (e: CancellationException) {
            if (!finished.get()) {
                onCancel()
            }
            throw e
        }
    }
    try {
        block()
    } finally {
        finished.set(true)
        watcher.cancel()
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class ExecutionLanes(
    writerConnection: Connection,
    readerConnections: List<Connection>,
    private val writeAcquireTimeout: Duration,
    private val readAcquireTimeout: Duration,
    private val queryTimeout: Duration,
    baseDispatcher: CoroutineDispatcher,
    private val reopenConnection: (isWriter: Boolean) -> Connection = {
        throw ConnectionFailureException("Connection reopening is not configured")
    },
    private val canReopen: () -> Boolean = { false },
    private val onFatalConnectionFailure: () -> Unit = {},
) {
    private val writerSlot = ConnectionSlot(writerConnection, isWriter = true)
    private val readerSlots = readerConnections.map { ConnectionSlot(it, isWriter = false) }
    private val writerMutex = Mutex()
    private val writerDispatcher = baseDispatcher.limitedParallelism(1)

    private val readerSemaphore: Semaphore? =
        if (readerSlots.isNotEmpty()) Semaphore(readerSlots.size) else null
    private val idleReaders: ConcurrentLinkedQueue<ConnectionSlot> = ConcurrentLinkedQueue(readerSlots)
    private val readerDispatcher: CoroutineDispatcher? =
        if (readerSlots.isNotEmpty()) baseDispatcher.limitedParallelism(readerSlots.size) else null

    private val activeSlots = ConcurrentHashMap.newKeySet<StatementCancelSlot>()
    private val writerWaiters = AtomicInteger(0)

    val isWriterLocked: Boolean get() = writerMutex.isLocked
    val writerQueueLength: Int get() = writerWaiters.get()
    val availableReaderPermits: Int get() = readerSemaphore?.availablePermits ?: 0
    val totalConnections: Int get() = 1 + readerSlots.size
    val hasDedicatedReaders: Boolean get() = readerDispatcher != null
    val readerExecutionDispatcher: CoroutineDispatcher get() = readerDispatcher ?: writerDispatcher

    fun registerActiveSlot(slot: StatementCancelSlot) {
        activeSlots.add(slot)
    }

    fun unregisterActiveSlot(slot: StatementCancelSlot) {
        activeSlots.remove(slot)
    }

    suspend fun <R> withWriter(block: (Connection, StatementCancelSlot) -> R): R =
        withWriterConnection { slot -> runOnLane(writerDispatcher, slot, enforceReadOnly = false, block = block) }

    suspend fun <R> withWriterConnection(block: suspend (ConnectionSlot) -> R): R {
        currentCoroutineContext().ensureActive()
        writerWaiters.incrementAndGet()
        try {
            try {
                withTimeout(writeAcquireTimeout) { writerMutex.lock() }
            } catch (e: TimeoutCancellationException) {
                if (!currentCoroutineContext().isActive) throw e
                throw LockTimeoutException("Timed out after $writeAcquireTimeout waiting for writer lane", e)
            }
        } finally {
            writerWaiters.decrementAndGet()
        }
        try {
            return block(writerSlot)
        } finally {
            writerMutex.unlock()
        }
    }

    suspend fun <R> withReader(block: (Connection, StatementCancelSlot) -> R): R =
        withReaderConnection { slot ->
            val disp = readerDispatcher ?: writerDispatcher
            runOnLane(disp, slot, enforceReadOnly = (readerDispatcher == null), block = block)
        }

    suspend fun <R> withReaderConnection(block: suspend (ConnectionSlot) -> R): R {
        val sem = readerSemaphore ?: return withWriterConnection(block)
        currentCoroutineContext().ensureActive()
        try {
            withTimeout(readAcquireTimeout) { sem.acquire() }
        } catch (e: TimeoutCancellationException) {
            if (!currentCoroutineContext().isActive) throw e
            throw LockTimeoutException("Timed out after $readAcquireTimeout waiting for reader lane", e)
        }
        val slot = idleReaders.poll() ?: run {
            sem.release()
            throw IllegalStateException("Reader permit acquired but no idle reader connection available")
        }
        try {
            return block(slot)
        } finally {
            idleReaders.offer(slot)
            sem.release()
        }
    }

    suspend fun <R> runOnWriterLane(
        slot: ConnectionSlot,
        enforceReadOnly: Boolean = false,
        block: (Connection, StatementCancelSlot) -> R,
    ): R = runOnLane(writerDispatcher, slot, enforceReadOnly = enforceReadOnly, block = block)

    suspend fun <R> runOnReaderLane(
        slot: ConnectionSlot,
        enforceReadOnly: Boolean = false,
        block: (Connection, StatementCancelSlot) -> R,
    ): R = runOnLane(readerDispatcher ?: writerDispatcher, slot, enforceReadOnly = enforceReadOnly, block = block)

    internal fun replaceDirtyConnection(slot: ConnectionSlot, cause: Throwable) {
        runCatching { slot.connection.close() }.onFailure { cause.addSuppressed(it) }
        if (!canReopen()) {
            return
        }
        val fresh = try {
            reopenConnection(slot.isWriter)
        } catch (reopenEx: Throwable) {
            reopenEx.addSuppressed(cause)
            onFatalConnectionFailure()
            throw if (reopenEx is ConnectionFailureException) {
                reopenEx
            } else {
                ConnectionFailureException("Failed to reopen SQLite connection: ${reopenEx.message}", reopenEx)
            }
        }
        slot.connection = fresh
    }

    private suspend fun <R> runOnLane(
        dispatcher: CoroutineDispatcher,
        slot: ConnectionSlot,
        enforceReadOnly: Boolean = false,
        block: (Connection, StatementCancelSlot) -> R,
    ): R {
        val cancelSlot = StatementCancelSlot()
        activeSlots.add(cancelSlot)
        var queryOnlyEnabled = false
        val initialConn = slot.connection
        var primaryFailure: Throwable? = null
        return try {
            withImmediateCancelHook(onCancel = { cancelSlot.cancel() }) {
                coroutineScope {
                    val timeoutJob = if (queryTimeout.isPositive()) {
                        launch(Dispatchers.Default) {
                            delay(queryTimeout)
                            cancelSlot.timeout()
                        }
                    } else {
                        null
                    }
                    try {
                        withContext(dispatcher) {
                            if (enforceReadOnly) {
                                initialConn.createStatement().use { st ->
                                    st.execute("PRAGMA query_only = ON")
                                }
                                queryOnlyEnabled = true
                            }
                            block(initialConn, cancelSlot)
                        }
                    } finally {
                        timeoutJob?.cancel()
                    }
                }
            }
        } catch (t: Throwable) {
            primaryFailure = t
            throw t
        } finally {
            activeSlots.remove(cancelSlot)
            if (queryOnlyEnabled && slot.connection === initialConn) {
                withContext(NonCancellable + dispatcher) {
                    try {
                        initialConn.createStatement().use { st ->
                            st.execute("PRAGMA query_only = OFF")
                        }
                    } catch (cleanupEx: Throwable) {
                        val wrapped = ConnectionFailureException(
                            "Failed to restore PRAGMA query_only = OFF: ${cleanupEx.message}",
                            cleanupEx,
                            (cleanupEx as? SQLException)?.sqlState,
                            (cleanupEx as? SQLException)?.errorCode,
                        )
                        replaceDirtyConnectionWithPrimary(slot, wrapped, primaryFailure)
                    }
                }
            }
        }
    }

    fun cancelAllActiveStatements() {
        for (slot in activeSlots) {
            slot.cancel()
        }
    }

    suspend fun closeAllConnections() {
        withContext(NonCancellable + writerDispatcher) {
            closeAllConnectionsBlocking()
        }
    }

    internal fun closeAllConnectionsBlocking() {
        runCatching { writerSlot.connection.close() }
        for (readerSlot in readerSlots) {
            runCatching { readerSlot.connection.close() }
        }
    }
}

internal fun ExecutionLanes.replaceDirtyConnectionWithPrimary(
    slot: ConnectionSlot,
    cause: Throwable,
    primaryFailure: Throwable?,
    throwCauseWhenNoPrimaryFailure: Boolean = true,
) {
    try {
        replaceDirtyConnection(slot, cause)
    } catch (reopenEx: Throwable) {
        if (primaryFailure is CancellationException) {
            primaryFailure.addSuppressed(reopenEx)
            return
        }
        primaryFailure?.let { reopenEx.addSuppressed(it) }
        throw reopenEx
    }
    if (throwCauseWhenNoPrimaryFailure) {
        if (primaryFailure != null) {
            primaryFailure.addSuppressed(cause)
        } else {
            throw cause
        }
    }
}

internal inline fun collectCleanupError(errors: MutableList<Throwable>, block: () -> Unit) {
    try {
        block()
    } catch (t: Throwable) {
        errors += t
    }
}

internal fun collapseCleanupErrors(errors: List<Throwable>): Throwable? {
    if (errors.isEmpty()) return null
    val first = errors.first()
    for (i in 1 until errors.size) {
        first.addSuppressed(errors[i])
    }
    return first
}
