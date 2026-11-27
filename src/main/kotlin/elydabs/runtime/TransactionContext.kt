package elydabs.runtime

import elydabs.jdbc.StatementCancelSlot
import elydabs.query.TransactionFailureException
import kotlinx.coroutines.CompletableDeferred
import java.sql.Connection
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal class ActiveTransaction(
    val connection: Connection,
    val isReadOnly: Boolean,
    private val lanes: ExecutionLanes,
) {
    private enum class State { IDLE, IN_USE, CLOSING, CLOSED }

    private val state = AtomicReference(State.IDLE)
    private val drained = CompletableDeferred<Unit>()

    val isActive: Boolean
        get() = state.get().let { it == State.IDLE || it == State.IN_USE }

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
        if (isWrite && isReadOnly) {
            throw TransactionFailureException("Write operation is not allowed inside readTransaction")
        }
        if (!state.compareAndSet(State.IDLE, State.IN_USE)) {
            if (!isActive) {
                throw TransactionFailureException("Transaction is no longer active")
            }
            throw TransactionFailureException("Concurrent operations on the same transaction connection are not allowed")
        }
        try {
            val guardedBlock: (Connection, StatementCancelSlot) -> R = { conn, slot ->
                if (state.get() != State.IN_USE) {
                    throw TransactionFailureException("Transaction is no longer active")
                }
                block(conn, slot)
            }
            return if (isReadOnly) {
                lanes.runOnReaderLane(connection, enforceReadOnly = !lanes.hasDedicatedReaders, block = guardedBlock)
            } else {
                lanes.runOnWriterLane(connection, enforceReadOnly = !isWrite, block = guardedBlock)
            }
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
