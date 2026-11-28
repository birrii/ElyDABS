package elydabs.runtime

import elydabs.jdbc.StatementCancelSlot
import elydabs.query.DatabaseException
import elydabs.query.TransactionFailureException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import java.sql.Connection
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal class ActiveTransaction(
    val slot: ConnectionSlot,
    val isReadOnly: Boolean,
    private val lanes: ExecutionLanes,
) {
    private enum class State { IDLE, IN_USE, CLOSING, CLOSED }

    private val state = AtomicReference(State.IDLE)
    private val drained = CompletableDeferred<Unit>()
    private val poisonedReason = AtomicReference<String?>(null)

    val isActive: Boolean
        get() = state.get().let { it == State.IDLE || it == State.IN_USE }

    val poisonReason: String?
        get() = poisonedReason.get()

    val isPoisoned: Boolean
        get() = poisonedReason.get() != null

    fun poison(reason: String) {
        poisonedReason.compareAndSet(null, reason)
    }

    suspend fun deactivateAndAwait() {
        while (true) {
            when (state.get()) {
                State.CLOSED -> return
                State.IDLE -> {
                    if (state.compareAndSet(State.IDLE, State.CLOSED)) {
                        drained.complete(Unit)
                        return
                    }
                }
                State.IN_USE -> {
                    if (state.compareAndSet(State.IN_USE, State.CLOSING)) {
                        drained.await()
                        return
                    }
                }
                State.CLOSING -> {
                    drained.await()
                    return
                }
            }
        }
    }

    suspend fun <R> execute(
        isWrite: Boolean,
        block: (Connection, StatementCancelSlot) -> R,
    ): R {
        if (!isActive) {
            throw TransactionFailureException("Transaction is no longer active")
        }
        poisonedReason.get()?.let { throw TransactionFailureException(it) }
        if (isWrite && isReadOnly) {
            throw TransactionFailureException("Write operation is not allowed inside readTransaction")
        }
        if (!state.compareAndSet(State.IDLE, State.IN_USE)) {
            if (!isActive) {
                throw TransactionFailureException("Transaction is no longer active")
            }
            throw TransactionFailureException("Concurrent operations on the same transaction connection are not allowed")
        }
        var slotRef: StatementCancelSlot? = null
        try {
            val guardedBlock: (Connection, StatementCancelSlot) -> R = { conn, slot ->
                slotRef = slot
                if (state.get() != State.IN_USE) {
                    throw TransactionFailureException("Transaction is no longer active")
                }
                poisonedReason.get()?.let { throw TransactionFailureException(it) }
                block(conn, slot)
            }
            val result = try {
                if (isReadOnly) {
                    lanes.runOnReaderLane(slot, enforceReadOnly = !lanes.hasDedicatedReaders, block = guardedBlock)
                } else {
                    lanes.runOnWriterLane(slot, enforceReadOnly = !isWrite, block = guardedBlock)
                }
            } catch (t: Throwable) {
                when {
                    slotRef?.isCancelled == true || t is CancellationException ->
                        poison("Transaction aborted after cancellation; rollback required")
                    slotRef?.isTimedOut == true ->
                        poison("Transaction aborted after statement timeout; rollback required")
                    t is DatabaseException && ((t.vendorCode ?: 0) and 0xFF) == 9 ->
                        poison("Transaction aborted after SQLite interrupt (SQLITE_INTERRUPT); rollback required")
                }
                throw t
            }
            when {
                slotRef?.isCancelled == true ->
                    poison("Transaction aborted after cancellation; rollback required")
                slotRef?.isTimedOut == true ->
                    poison("Transaction aborted after statement timeout; rollback required")
            }
            return result
        } finally {
            while (true) {
                when (state.get()) {
                    State.IN_USE -> {
                        if (state.compareAndSet(State.IN_USE, State.IDLE)) break
                    }
                    State.CLOSING -> {
                        if (state.compareAndSet(State.CLOSING, State.CLOSED)) {
                            drained.complete(Unit)
                            break
                        }
                    }
                    else -> break
                }
            }
        }
    }
}

internal class TransactionContext(
    private val transactions: Map<Database, ActiveTransaction>,
) : AbstractCoroutineContextElement(Key) {

    operator fun get(db: Database): ActiveTransaction? = transactions[db]

    fun with(db: Database, tx: ActiveTransaction): TransactionContext =
        TransactionContext(transactions + (db to tx))

    companion object Key : CoroutineContext.Key<TransactionContext>
}

internal fun TransactionContext?.withTransaction(db: Database, tx: ActiveTransaction): TransactionContext =
    this?.with(db, tx) ?: TransactionContext(mapOf(db to tx))
