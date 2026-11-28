package elydabs.jdbc

import elydabs.query.Binding
import elydabs.query.CompiledStatement
import elydabs.query.ConnectionFailureException
import elydabs.query.ConstraintViolationException
import elydabs.query.DatabaseException
import elydabs.query.InvalidQueryException
import elydabs.query.LockTimeoutException
import elydabs.query.Projection
import elydabs.query.QueryFailureException
import elydabs.query.RawRow
import elydabs.query.Row
import elydabs.schema.Column
import elydabs.schema.SqlType
import elydabs.sqlite.SqliteVersion
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.SQLException
import java.sql.Statement
import java.sql.Types
import java.util.Properties
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration

/**
 * Race-free cancellation slot shared between a coroutine cancellation callback and a blocking JDBC call.
 * If cancellation arrives before [attach], [attach] returns false so JDBC never enters native execution.
 */
internal class StatementCancelSlot {
    private val cancelled = AtomicBoolean(false)
    private val timedOut = AtomicBoolean(false)
    private val stmt = AtomicReference<Statement?>(null)

    val isCancelled: Boolean get() = cancelled.get()
    val isTimedOut: Boolean get() = timedOut.get()

    fun attach(statement: Statement): Boolean {
        stmt.set(statement)
        if (cancelled.get() || timedOut.get()) {
            runCatching { statement.cancel() }
            return false
        }
        return true
    }

    fun detach() {
        stmt.set(null)
    }

    fun cancel() {
        cancelled.set(true)
        runCatching { stmt.get()?.cancel() }
    }

    fun timeout() {
        timedOut.set(true)
        runCatching { stmt.get()?.cancel() }
    }
}

internal object JdbcAdapter {

    fun openSqliteConnection(
        path: Path,
        enableWal: Boolean,
        busyTimeout: Duration,
        readOnly: Boolean = false,
        immediateTransactions: Boolean = false,
        initHook: ((Connection) -> Unit)? = null,
    ): Connection {
        val props = Properties().apply {
            if (immediateTransactions) setProperty("transaction_mode", "IMMEDIATE")
        }
        val conn = try {
            DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath()}", props)
        } catch (e: SQLException) {
            throw ConnectionFailureException(
                message = "Failed to open SQLite connection: ${e.message}",
                cause = e,
                sqlState = e.sqlState,
                vendorCode = e.errorCode,
            )
        }
        try {
            conn.createStatement().use { st ->
                st.execute("PRAGMA foreign_keys = ON")
                st.execute("PRAGMA busy_timeout = ${busyTimeout.inWholeMilliseconds}")
                if (enableWal) {
                    st.execute("PRAGMA journal_mode = WAL")
                }
                if (readOnly) {
                    st.execute("PRAGMA query_only = ON")
                }
            }
            initHook?.invoke(conn)
            return conn
        } catch (e: Throwable) {
            runCatching { conn.close() }
            if (e is DatabaseException) throw e
            val sqlEx = e as? SQLException
            throw ConnectionFailureException(
                message = "Failed to initialize SQLite connection: ${e.message}",
                cause = e,
                sqlState = sqlEx?.sqlState,
                vendorCode = sqlEx?.errorCode,
            )
        }
    }

    fun readSqliteVersion(connection: Connection): SqliteVersion {
        try {
            connection.createStatement().use { st ->
                st.executeQuery("SELECT sqlite_version()").use { rs ->
                    if (!rs.next()) throw ConnectionFailureException("SQLite did not return version string")
                    return SqliteVersion.parse(rs.getString(1))
                }
            }
        } catch (e: SQLException) {
            throw ConnectionFailureException(
                message = "Failed to read sqlite_version(): ${e.message}",
                cause = e,
                sqlState = e.sqlState,
                vendorCode = e.errorCode,
            )
        }
    }

    fun executeUpdate(
        connection: Connection,
        compiled: CompiledStatement,
        queryTimeout: Duration,
        cancelSlot: StatementCancelSlot? = null,
    ): Int = withPreparedStatement(connection, compiled, queryTimeout, cancelSlot) { ps ->
        ps.executeUpdate()
    }

    fun executeInsertReturningGeneratedKey(
        connection: Connection,
        compiled: CompiledStatement,
        queryTimeout: Duration,
        cancelSlot: StatementCancelSlot? = null,
    ): Long? {
        if (cancelSlot?.isCancelled == true) throw kotlinx.coroutines.CancellationException("Query cancelled before execution")
        try {
            connection.prepareStatement(compiled.sql, Statement.RETURN_GENERATED_KEYS).use { ps ->
                configureAndBind(ps, compiled.bindings)
                if (cancelSlot != null && !cancelSlot.attach(ps)) {
                    throw kotlinx.coroutines.CancellationException("Query cancelled before execution")
                }
                try {
                    ps.executeUpdate()
                    ps.generatedKeys.use { rs ->
                        return if (rs.next()) rs.getLong(1) else null
                    }
                } finally {
                    cancelSlot?.detach()
                }
            }
        } catch (e: SQLException) {
            if (cancelSlot?.isTimedOut == true) throw QueryFailureException("Query timed out after $queryTimeout", e, e.sqlState, e.errorCode)
            if (cancelSlot?.isCancelled == true) throw kotlinx.coroutines.CancellationException("Query cancelled", e)
            throw mapSqlException(e, "executeInsertReturningGeneratedKey")
        }
    }

    fun executeQueryTyped(
        connection: Connection,
        compiled: CompiledStatement,
        projections: List<Projection<*>>,
        queryTimeout: Duration,
        cancelSlot: StatementCancelSlot? = null,
    ): List<Row> = withPreparedStatement(connection, compiled, queryTimeout, cancelSlot) { ps ->
        ps.executeQuery().use { rs ->
            val rows = mutableListOf<Row>()
            while (rs.next()) {
                rows += materializeRow(rs, projections)
            }
            rows
        }
    }

    internal fun materializeRow(
        rs: java.sql.ResultSet,
        projections: List<Projection<*>>,
    ): Row {
        val map = LinkedHashMap<Projection<*>, Any?>(projections.size)
        projections.forEachIndexed { idx, proj ->
            val raw = rs.getObject(idx + 1)
            map[proj] = if (raw == null) null else proj.type.fromRaw(raw)
        }
        return Row(map)
    }

    fun executeQueryRaw(
        connection: Connection,
        compiled: CompiledStatement,
        queryTimeout: Duration,
        cancelSlot: StatementCancelSlot? = null,
    ): List<RawRow> = withPreparedStatement(connection, compiled, queryTimeout, cancelSlot) { ps ->
        ps.executeQuery().use { rs ->
            val rows = mutableListOf<RawRow>()
            while (rs.next()) {
                rows += materializeRawRow(rs)
            }
            rows
        }
    }

    internal fun materializeRawRow(rs: java.sql.ResultSet): RawRow {
        val meta = rs.metaData
        val colCount = meta.columnCount
        val map = LinkedHashMap<String, Any?>(colCount)
        for (i in 1..colCount) {
            map[meta.getColumnLabel(i)] = rs.getObject(i)
        }
        return RawRow(map)
    }

    internal fun openStreamingQuery(
        connection: Connection,
        compiled: CompiledStatement,
        cancelSlot: StatementCancelSlot,
    ): Pair<PreparedStatement, java.sql.ResultSet> {
        if (cancelSlot.isCancelled) {
            throw kotlinx.coroutines.CancellationException("Query cancelled before execution")
        }
        var ps: PreparedStatement? = null
        try {
            ps = connection.prepareStatement(compiled.sql)
            configureAndBind(ps, compiled.bindings)
            if (!cancelSlot.attach(ps)) {
                runCatching { ps.close() }
                throw kotlinx.coroutines.CancellationException("Query cancelled before execution")
            }
            val rs = ps.executeQuery()
            return ps to rs
        } catch (e: SQLException) {
            cancelSlot.detach()
            runCatching { ps?.close() }
            if (cancelSlot.isCancelled) throw kotlinx.coroutines.CancellationException("Query cancelled", e)
            throw mapSqlException(e, "query")
        } catch (t: Throwable) {
            cancelSlot.detach()
            runCatching { ps?.close() }
            throw t
        }
    }

    internal fun <T> fetchStreamingBatch(
        rs: java.sql.ResultSet,
        cancelSlot: StatementCancelSlot,
        batchSize: Int,
        reader: (java.sql.ResultSet) -> T,
    ): List<T> {
        require(batchSize > 0) { "batchSize must be positive: $batchSize" }
        if (cancelSlot.isCancelled) {
            throw kotlinx.coroutines.CancellationException("Stream cancelled")
        }
        return try {
            val batch = ArrayList<T>(batchSize)
            while (batch.size < batchSize) {
                if (cancelSlot.isCancelled) {
                    throw kotlinx.coroutines.CancellationException("Stream cancelled")
                }
                if (!rs.next()) break
                batch.add(reader(rs))
            }
            batch
        } catch (e: SQLException) {
            if (cancelSlot.isCancelled) throw kotlinx.coroutines.CancellationException("Stream cancelled", e)
            throw mapSqlException(e, "query")
        }
    }

    private inline fun <R> withPreparedStatement(
        connection: Connection,
        compiled: CompiledStatement,
        queryTimeout: Duration,
        cancelSlot: StatementCancelSlot?,
        block: (PreparedStatement) -> R,
    ): R {
        if (cancelSlot?.isCancelled == true) throw kotlinx.coroutines.CancellationException("Query cancelled before execution")
        try {
            connection.prepareStatement(compiled.sql).use { ps ->
                configureAndBind(ps, compiled.bindings)
                if (cancelSlot != null && !cancelSlot.attach(ps)) {
                    throw kotlinx.coroutines.CancellationException("Query cancelled before execution")
                }
                try {
                    return block(ps)
                } finally {
                    cancelSlot?.detach()
                }
            }
        } catch (e: SQLException) {
            if (cancelSlot?.isTimedOut == true) throw QueryFailureException("Query timed out after $queryTimeout", e, e.sqlState, e.errorCode)
            if (cancelSlot?.isCancelled == true) throw kotlinx.coroutines.CancellationException("Query cancelled", e)
            throw mapSqlException(e, "query")
        }
    }

    private fun configureAndBind(ps: PreparedStatement, bindings: List<Binding<*>>) {
        // Do not call ps.setQueryTimeout: sqlite-jdbc maps it to PRAGMA busy_timeout (clobbering connection busy_timeout)
        // and does not interrupt CPU-bound queries; queryTimeout is enforced via StatementCancelSlot -> Statement.cancel().
        bindings.forEachIndexed { idx, binding ->
            @Suppress("UNCHECKED_CAST")
            val raw = (binding.type as SqlType<Any?>).toRaw(binding.value)
            val paramIndex = idx + 1
            when (raw) {
                null -> ps.setNull(paramIndex, Types.NULL)
                is Int -> ps.setInt(paramIndex, raw)
                is Long -> ps.setLong(paramIndex, raw)
                is Double -> ps.setDouble(paramIndex, raw)
                is String -> ps.setString(paramIndex, raw)
                is ByteArray -> ps.setBytes(paramIndex, raw)
                else -> throw IllegalArgumentException("Unsupported bound raw type: ${raw::class.simpleName}")
            }
        }
    }

    fun mapSqlException(e: SQLException, operation: String): DatabaseException {
        val baseCode = e.errorCode and 0xFF
        val sqlState = e.sqlState
        // Never include bound parameter values in exception messages.
        val msg = "SQLite $operation failed (code=${e.errorCode}, state=$sqlState): ${e.message}"
        return when {
            baseCode == 19 || sqlState?.startsWith("23") == true ->
                ConstraintViolationException(msg, e, sqlState, e.errorCode)
            baseCode == 5 || baseCode == 6 ->
                LockTimeoutException(msg, e, sqlState, e.errorCode)
            baseCode == 8 ->
                InvalidQueryException("Write operation rejected on read-only connection: $msg")
            else ->
                QueryFailureException(msg, e, sqlState, e.errorCode)
        }
    }
}
