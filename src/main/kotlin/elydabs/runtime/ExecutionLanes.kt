package elydabs.runtime

import elydabs.jdbc.StatementCancelSlot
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration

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
    private val writerConnection: Connection,
    private val readerConnections: List<Connection>,
    private val writeAcquireTimeout: Duration,
    private val readAcquireTimeout: Duration,
    private val queryTimeout: Duration,
    baseDispatcher: CoroutineDispatcher,
) {
    private val writerMutex = Mutex()
    private val writerDispatcher = baseDispatcher.limitedParallelism(1)

    private val readerSemaphore: Semaphore? =
        if (readerConnections.isNotEmpty()) Semaphore(readerConnections.size) else null
    private val idleReaders: ConcurrentLinkedQueue<Connection> = ConcurrentLinkedQueue(readerConnections)
    private val readerDispatcher: CoroutineDispatcher? =
        if (readerConnections.isNotEmpty()) baseDispatcher.limitedParallelism(readerConnections.size) else null

    private val activeSlots = ConcurrentHashMap.newKeySet<StatementCancelSlot>()

    val isWriterLocked: Boolean get() = writerMutex.isLocked
    val availableReaderPermits: Int get() = readerSemaphore?.availablePermits ?: 0
    val totalConnections: Int get() = 1 + readerConnections.size
    val hasDedicatedReaders: Boolean get() = readerDispatcher != null
    val readerExecutionDispatcher: CoroutineDispatcher get() = readerDispatcher ?: writerDispatcher

    fun registerActiveSlot(slot: StatementCancelSlot) {
        activeSlots.add(slot)
    }

    fun unregisterActiveSlot(slot: StatementCancelSlot) {
        activeSlots.remove(slot)
    }

    suspend fun <R> withWriter(block: (Connection, StatementCancelSlot) -> R): R =
        withWriterConnection { conn -> runOnLane(writerDispatcher, conn, enforceReadOnly = false, block = block) }

    suspend fun <R> withWriterConnection(block: suspend (Connection) -> R): R {
        currentCoroutineContext().ensureActive()
        try {
            withTimeout(writeAcquireTimeout) { writerMutex.lock() }
        } catch (e: TimeoutCancellationException) {
            if (!currentCoroutineContext().isActive) throw e
            throw LockTimeoutException("Timed out after $writeAcquireTimeout waiting for writer lane", e)
        }
        try {
            return block(writerConnection)
        } finally {
            writerMutex.unlock()
        }
    }

    suspend fun <R> withReader(block: (Connection, StatementCancelSlot) -> R): R =
        withReaderConnection { conn ->
            val disp = readerDispatcher ?: writerDispatcher
            runOnLane(disp, conn, enforceReadOnly = (readerDispatcher == null), block = block)
        }

    suspend fun <R> withReaderConnection(block: suspend (Connection) -> R): R {
        val sem = readerSemaphore ?: return withWriterConnection(block)
        currentCoroutineContext().ensureActive()
        try {
            withTimeout(readAcquireTimeout) { sem.acquire() }
        } catch (e: TimeoutCancellationException) {
            if (!currentCoroutineContext().isActive) throw e
            throw LockTimeoutException("Timed out after $readAcquireTimeout waiting for reader lane", e)
        }
        val conn = idleReaders.poll() ?: run {
            sem.release()
            throw IllegalStateException("Reader permit acquired but no idle reader connection available")
        }
        try {
            return block(conn)
        } finally {
            idleReaders.offer(conn)
            sem.release()
        }
    }

    suspend fun <R> runOnWriterLane(
        connection: Connection,
        enforceReadOnly: Boolean = false,
        block: (Connection, StatementCancelSlot) -> R,
    ): R = runOnLane(writerDispatcher, connection, enforceReadOnly = enforceReadOnly, block = block)

    suspend fun <R> runOnReaderLane(
        connection: Connection,
        enforceReadOnly: Boolean = false,
        block: (Connection, StatementCancelSlot) -> R,
    ): R = runOnLane(readerDispatcher ?: writerDispatcher, connection, enforceReadOnly = enforceReadOnly, block = block)

    private suspend fun <R> runOnLane(
        dispatcher: CoroutineDispatcher,
        connection: Connection,
        enforceReadOnly: Boolean = false,
        block: (Connection, StatementCancelSlot) -> R,
    ): R {
        val slot = StatementCancelSlot()
        activeSlots.add(slot)
        var queryOnlyEnabled = false
        return try {
            withImmediateCancelHook(onCancel = { slot.cancel() }) {
                coroutineScope {
                    val timeoutJob = if (queryTimeout.isPositive()) {
                        launch(Dispatchers.Default) {
                            delay(queryTimeout)
                            slot.timeout()
                        }
                    } else {
                        null
                    }
                    try {
                        withContext(dispatcher) {
                            if (enforceReadOnly) {
                                connection.createStatement().use { st ->
                                    st.execute("PRAGMA query_only = ON")
                                }
                                queryOnlyEnabled = true
                            }
                            block(connection, slot)
                        }
                    } finally {
                        timeoutJob?.cancel()
                    }
                }
            }
        } finally {
            activeSlots.remove(slot)
            if (queryOnlyEnabled) {
                withContext(NonCancellable + dispatcher) {
                    runCatching {
                        connection.createStatement().use { st ->
                            st.execute("PRAGMA query_only = OFF")
                        }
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
            runCatching { writerConnection.close() }
            for (reader in readerConnections) {
                runCatching { reader.close() }
            }
        }
    }
}
