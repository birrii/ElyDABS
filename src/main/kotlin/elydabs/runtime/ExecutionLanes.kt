package elydabs.runtime

import elydabs.query.LockTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.sql.Connection
import java.sql.Statement
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration

@OptIn(ExperimentalCoroutinesApi::class)
internal class ExecutionLanes(
    private val writerConnection: Connection,
    private val readerConnections: List<Connection>,
    private val writeAcquireTimeout: Duration,
    private val readAcquireTimeout: Duration,
    baseDispatcher: CoroutineDispatcher,
) {
    private val writerMutex = Mutex()
    private val writerDispatcher = baseDispatcher.limitedParallelism(1)

    private val readerSemaphore: Semaphore? =
        if (readerConnections.isNotEmpty()) Semaphore(readerConnections.size) else null
    private val idleReaders: ConcurrentLinkedQueue<Connection> = ConcurrentLinkedQueue(readerConnections)
    private val readerDispatcher: CoroutineDispatcher? =
        if (readerConnections.isNotEmpty()) baseDispatcher.limitedParallelism(readerConnections.size) else null

    private val activeStatements = ConcurrentHashMap.newKeySet<AtomicReference<Statement?>>()

    val isWriterLocked: Boolean get() = writerMutex.isLocked
    val availableReaderPermits: Int get() = readerSemaphore?.availablePermits ?: 0
    val totalConnections: Int get() = 1 + readerConnections.size

    suspend fun <R> withWriter(block: (Connection, AtomicReference<Statement?>) -> R): R {
        currentCoroutineContext().ensureActive()
        try {
            withTimeout(writeAcquireTimeout) { writerMutex.lock() }
        } catch (e: TimeoutCancellationException) {
            if (!currentCoroutineContext().isActive) throw e
            throw LockTimeoutException("Timed out after $writeAcquireTimeout waiting for writer lane", e)
        }
        try {
            return runOnLane(writerDispatcher, writerConnection, block)
        } finally {
            writerMutex.unlock()
        }
    }

    suspend fun <R> withReader(block: (Connection, AtomicReference<Statement?>) -> R): R {
        val sem = readerSemaphore ?: return withWriter(block)
        val disp = readerDispatcher ?: return withWriter(block)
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
            return runOnLane(disp, conn, block)
        } finally {
            idleReaders.offer(conn)
            sem.release()
        }
    }

    private suspend fun <R> runOnLane(
        dispatcher: CoroutineDispatcher,
        connection: Connection,
        block: (Connection, AtomicReference<Statement?>) -> R,
    ): R {
        val stmtRef = AtomicReference<Statement?>(null)
        activeStatements.add(stmtRef)
        val cancelHandle = currentCoroutineContext().job.invokeOnCompletion { cause ->
            if (cause is CancellationException) {
                runCatching { stmtRef.get()?.cancel() }
            }
        }
        return try {
            withContext(dispatcher) {
                block(connection, stmtRef)
            }
        } finally {
            cancelHandle.dispose()
            activeStatements.remove(stmtRef)
        }
    }

    fun cancelAllActiveStatements() {
        for (ref in activeStatements) {
            runCatching { ref.get()?.cancel() }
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
