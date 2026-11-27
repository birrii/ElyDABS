package elydabs.runtime

import elydabs.jdbc.StatementCancelSlot
import elydabs.query.TransactionFailureException
import java.sql.Connection
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal class ActiveTransaction(
    val connection: Connection,
    val isReadOnly: Boolean,
    private val lanes: ExecutionLanes,
) {
    private val active = AtomicBoolean(true)
    private val inUse = AtomicBoolean(false)

    fun markInactive() {
        active.set(false)
    }

    suspend fun <R> execute(
        isWrite: Boolean,
        block: (Connection, StatementCancelSlot) -> R,
    ): R {
        if (!active.get()) {
            throw TransactionFailureException("Transaction is no longer active")
        }
        if (isWrite && isReadOnly) {
            throw TransactionFailureException("Write operation is not allowed inside readTransaction")
        }
        if (!inUse.compareAndSet(false, true)) {
            throw TransactionFailureException("Concurrent operations on the same transaction connection are not allowed")
        }
        try {
            return if (isReadOnly) {
                lanes.runOnReaderLane(connection, enforceReadOnly = !lanes.hasDedicatedReaders, block = block)
            } else {
                lanes.runOnWriterLane(connection, enforceReadOnly = !isWrite, block = block)
            }
        } finally {
            inUse.set(false)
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
