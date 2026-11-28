package elydabs.runtime

import elydabs.jdbc.JdbcAdapter
import elydabs.jdbc.StatementCancelSlot
import elydabs.query.BatchInsertStatement
import elydabs.query.CompiledStatement
import elydabs.query.DatabaseClosedException
import elydabs.query.DeleteBuilder
import elydabs.query.DeleteStatement
import elydabs.query.Dialect
import elydabs.query.DropTableStatement
import elydabs.query.InsertBuilder
import elydabs.query.InsertStatement
import elydabs.query.InvalidQueryException
import elydabs.query.RawRow
import elydabs.query.Row
import elydabs.query.SelectBuilder
import elydabs.query.SelectStatement
import elydabs.query.TransactionFailureException
import elydabs.query.TruncateTableStatement
import elydabs.query.UnsupportedCapabilityException
import elydabs.query.UpdateBuilder
import elydabs.query.UpdateStatement
import elydabs.query.UpsertBuilder
import elydabs.query.UpsertStatement
import elydabs.query.buildDelete
import elydabs.query.buildDeleteAll
import elydabs.query.buildInsert
import elydabs.query.buildInsertAll
import elydabs.query.buildInsertOrIgnore
import elydabs.query.buildSelect
import elydabs.query.buildUpdate
import elydabs.query.buildUpdateAll
import elydabs.query.buildUpsert
import elydabs.query.compileRawSql
import elydabs.query.CreateTableStatement
import elydabs.schema.Column
import elydabs.schema.Table
import elydabs.sqlite.SqliteDialect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.sql.Connection
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.logging.Level
import kotlin.time.Duration

fun database(block: DatabaseConfigBuilder.() -> Unit): Database =
    Database(DatabaseConfigBuilder().apply(block).build())

data class Page<R>(
    val items: List<R>,
    val page: Int,
    val pageSize: Int,
    val hasNext: Boolean,
)

class Query<R> internal constructor(
    private val db: Database,
    private val statement: SelectStatement,
    private val mapper: (Row) -> R,
) {
    fun compile(): CompiledStatement = db.dialect.compile(statement)

    fun <U> map(transform: (R) -> U): Query<U> =
        Query(db, statement) { row -> transform(mapper(row)) }

    fun limit(n: Int): Query<R> {
        if (n < 0) throw InvalidQueryException("Limit must be non-negative: $n")
        return Query(db, statement.copy(limit = n), mapper)
    }

    fun offset(n: Int): Query<R> {
        if (n < 0) throw InvalidQueryException("Offset must be non-negative: $n")
        return Query(db, statement.copy(offset = n), mapper)
    }

    suspend fun page(page: Int, pageSize: Int): Page<R> {
        if (page < 1) throw InvalidQueryException("page must be >= 1, got $page")
        if (pageSize < 1) throw InvalidQueryException("pageSize must be >= 1, got $pageSize")
        val computedOffset = try {
            Math.multiplyExact(page - 1, pageSize)
        } catch (e: ArithmeticException) {
            throw InvalidQueryException("Pagination offset overflow for page=$page, pageSize=$pageSize")
        }
        val fetchLimit = try {
            Math.addExact(pageSize, 1)
        } catch (e: ArithmeticException) {
            throw InvalidQueryException("Pagination pageSize overflow: $pageSize")
        }
        val rows = db.executeSelect(statement.copy(limit = fetchLimit, offset = computedOffset))
        val hasNext = rows.size > pageSize
        val items = (if (hasNext) rows.subList(0, pageSize) else rows).map(mapper)
        return Page(items = items, page = page, pageSize = pageSize, hasNext = hasNext)
    }

    suspend fun toList(): List<R> = db.executeSelect(statement).map(mapper)

    suspend fun firstOrNull(): R? = db.executeSelect(statement.copy(limit = 1)).firstOrNull()?.let(mapper)

    suspend fun singleOrNull(): R? {
        val rows = db.executeSelect(statement.copy(limit = 2))
        if (rows.size > 1) {
            throw InvalidQueryException("Expected at most 1 row from '${statement.table.tableName}', got more than 1")
        }
        return rows.firstOrNull()?.let(mapper)
    }

    suspend fun count(): Long {
        if (statement.limit != null || statement.offset != null || statement.groupBy.isNotEmpty()) {
            throw InvalidQueryException("count() is not supported on a query with limit(), offset(), or groupBy()")
        }
        val compiled = db.dialect.compile(statement.copy(projections = listOf(statement.table.columns.first()), orderBy = emptyList()))
        val fromIdx = compiled.sql.indexOf(" FROM ")
        val countSql = "SELECT COUNT(*)${compiled.sql.substring(fromIdx)}"
        return db.executeRawQuery(CompiledStatement(countSql, compiled.bindings)).single().long("COUNT(*)")
    }

    suspend fun exists(): Boolean = firstOrNull() != null

    fun asFlow(): Flow<R> = db.streamSelect(statement, mapper)
}

class RawQuery<R> internal constructor(
    private val db: Database,
    private val compiled: CompiledStatement,
    private val mapper: (RawRow) -> R,
) {
    fun compile(): CompiledStatement = compiled

    fun <U> map(transform: (R) -> U): RawQuery<U> =
        RawQuery(db, compiled) { row -> transform(mapper(row)) }

    suspend fun toList(): List<R> = db.executeRawQuery(compiled).map(mapper)

    suspend fun firstOrNull(): R? = toList().firstOrNull()

    suspend fun singleOrNull(): R? {
        val rows = toList()
        if (rows.size > 1) throw InvalidQueryException("Expected at most 1 row from raw query, got ${rows.size}")
        return rows.firstOrNull()
    }

    fun asFlow(): Flow<R> = db.streamRawQuery(compiled, mapper)
}

class BoundTable<T : Table> internal constructor(
    private val db: Database,
    val table: T,
) {
    suspend fun createIfAbsent() {
        db.executeWriteStatement(CreateTableStatement(table, ifNotExists = true))
    }

    suspend fun drop(ifExists: Boolean = true) {
        db.executeWriteStatement(DropTableStatement(table, ifExists = ifExists))
    }

    suspend fun truncate() {
        db.executeWriteStatement(TruncateTableStatement(table))
    }

    suspend fun insert(block: InsertBuilder.() -> Unit): Int =
        db.executeWriteStatement(buildInsert(table, block))

    suspend fun insertReturning(block: InsertBuilder.() -> Unit): List<Row> {
        val stmt = buildInsert(table, block)
        if (stmt.returning.isEmpty()) throw InvalidQueryException("insertReturning requires returning(...) columns")
        return db.executeWriteReturning(stmt, stmt.returning)
    }

    suspend fun insertAndGetKey(block: InsertBuilder.() -> Unit): Long? {
        val stmt = buildInsert(table, block)
        return db.executeInsertGeneratedKey(stmt)
    }

    suspend fun insertOrIgnore(block: InsertBuilder.() -> Unit): Int =
        db.executeWriteStatement(buildInsertOrIgnore(table, block))

    suspend fun upsert(vararg conflictOn: Column<*>, block: UpsertBuilder.() -> Unit): Int =
        db.executeWriteStatement(buildUpsert(table, *conflictOn, block = block))

    suspend fun upsertReturning(vararg conflictOn: Column<*>, block: UpsertBuilder.() -> Unit): List<Row> {
        val stmt = buildUpsert(table, *conflictOn, block = block)
        if (stmt.returning.isEmpty()) throw InvalidQueryException("upsertReturning requires returning(...) columns")
        return db.executeWriteReturning(stmt, stmt.returning)
    }

    suspend fun <E> insertAll(items: Iterable<E>, block: InsertBuilder.(E) -> Unit): Int =
        db.executeWriteStatement(buildInsertAll(table, items, block = block))

    fun select(block: SelectBuilder.() -> Unit = {}): Query<Row> =
        Query(db, buildSelect(table, block)) { it }

    suspend fun update(block: UpdateBuilder.() -> Unit): Int =
        db.executeWriteStatement(buildUpdate(table, allowUnfiltered = false, block))

    suspend fun updateReturning(block: UpdateBuilder.() -> Unit): List<Row> {
        val stmt = buildUpdate(table, allowUnfiltered = false, block)
        if (stmt.returning.isEmpty()) throw InvalidQueryException("updateReturning requires returning(...) columns")
        return db.executeWriteReturning(stmt, stmt.returning)
    }

    suspend fun updateAll(block: UpdateBuilder.() -> Unit): Int =
        db.executeWriteStatement(buildUpdateAll(table, block))

    suspend fun delete(block: DeleteBuilder.() -> Unit): Int =
        db.executeWriteStatement(buildDelete(table, allowUnfiltered = false, block))

    suspend fun deleteReturning(block: DeleteBuilder.() -> Unit): List<Row> {
        val stmt = buildDelete(table, allowUnfiltered = false, block)
        if (stmt.returning.isEmpty()) throw InvalidQueryException("deleteReturning requires returning(...) columns")
        return db.executeWriteReturning(stmt, stmt.returning)
    }

    suspend fun deleteAll(): Int =
        db.executeWriteStatement(buildDeleteAll(table))
}

class Database internal constructor(val config: DatabaseConfig) {
    private val _state = AtomicReference(DatabaseState.NEW)
    private val inFlight = AtomicInteger(0)
    private val rollbackCounter = AtomicLong(0)
    private val slowQueryCounter = AtomicLong(0)
    private val drained = AtomicReference<CompletableDeferred<Unit>?>(null)
    private val closeCompletion = AtomicReference<CompletableDeferred<Unit>?>(null)

    @Volatile
    private var lanes: ExecutionLanes? = null

    @Volatile
    private var _dialect: Dialect = SqliteDialect

    private val streamingRunner = StreamingRunner(this)
    private val transactionRunner = TransactionRunner(this, streamingRunner)
    private val migrationRunner = MigrationRunner(this, transactionRunner, streamingRunner)

    val state: DatabaseState get() = _state.get()
    val dialect: Dialect get() = _dialect
    val schema: SchemaInspector = SchemaInspector(this)

    internal val activeOperations: Int get() = inFlight.get()
    internal val isWriterLocked: Boolean get() = lanes?.isWriterLocked ?: false
    internal val availableReaderPermits: Int get() = lanes?.availableReaderPermits ?: 0
    internal val totalConnections: Int get() = lanes?.totalConnections ?: 0

    fun metrics(): DatabaseMetrics = DatabaseMetrics(
        activeOperations = inFlight.get(),
        writerQueueLength = lanes?.writerQueueLength ?: 0,
        rollbackCount = rollbackCounter.get(),
        slowQueryCount = slowQueryCounter.get(),
    )

    suspend fun open() = openInternal(initHook = null)

    internal suspend fun openInternal(initHook: ((Connection) -> Unit)? = null) =
        openInternalWithAdapter(initHook = initHook, connectionAdapter = null)

    internal suspend fun openInternalWithAdapter(
        initHook: ((Connection) -> Unit)? = null,
        connectionAdapter: ((Connection) -> Connection)? = null,
    ) {
        currentCoroutineContext().ensureActive()
        if (!_state.compareAndSet(DatabaseState.NEW, DatabaseState.OPENING)) {
            when (_state.get()) {
                DatabaseState.CLOSING, DatabaseState.CLOSED ->
                    throw DatabaseClosedException("Cannot reopen a closed database")
                else ->
                    throw IllegalStateException("Database is already ${_state.get()}")
            }
        }

        val opened = mutableListOf<Connection>()
        fun openManagedConnection(isWriter: Boolean, enableWal: Boolean): Connection {
            val raw = JdbcAdapter.openSqliteConnection(
                path = config.sqlite.path,
                enableWal = enableWal,
                busyTimeout = config.sqlite.busyTimeout,
                readOnly = !isWriter,
                immediateTransactions = isWriter,
                initHook = initHook,
            )
            return connectionAdapter?.invoke(raw) ?: raw
        }
        try {
            val (dialect, builtLanes) = withContext(config.execution.dispatcher) {
                val writer = openManagedConnection(isWriter = true, enableWal = config.sqlite.wal).also { opened += it }
                val version = JdbcAdapter.readSqliteVersion(writer)
                val resolvedDialect = SqliteDialect.forVersion(version)

                val readers = if (config.sqlite.wal) {
                    List(config.sqlite.readers) {
                        // WAL mode is already enabled on the database file
                        openManagedConnection(isWriter = false, enableWal = false).also { opened += it }
                    }
                } else {
                    emptyList()
                }

                val execLanes = ExecutionLanes(
                    writerConnection = writer,
                    readerConnections = readers,
                    writeAcquireTimeout = config.execution.writeAcquireTimeout,
                    readAcquireTimeout = config.execution.readAcquireTimeout,
                    queryTimeout = config.execution.queryTimeout,
                    baseDispatcher = config.execution.dispatcher,
                    reopenConnection = { isWriter ->
                        openManagedConnection(
                            isWriter = isWriter,
                            enableWal = if (isWriter) config.sqlite.wal else false,
                        )
                    },
                    canReopen = { _state.get() == DatabaseState.OPEN },
                    onFatalConnectionFailure = { handleFatalConnectionFailure() },
                )
                resolvedDialect to execLanes
            }

            _dialect = dialect
            lanes = builtLanes
            _state.set(DatabaseState.OPEN)
        } catch (e: Throwable) {
            withContext(NonCancellable + config.execution.dispatcher) {
                opened.forEach { runCatching { it.close() } }
            }
            _state.set(DatabaseState.CLOSED)
            throw e
        }
    }

    suspend fun close() {
        while (true) {
            when (_state.get()) {
                DatabaseState.CLOSED -> return
                DatabaseState.NEW -> {
                    if (_state.compareAndSet(DatabaseState.NEW, DatabaseState.CLOSED)) return
                }
                DatabaseState.CLOSING -> {
                    closeCompletion.get()?.await()
                    return
                }
                DatabaseState.OPENING -> {
                    throw IllegalStateException("Cannot close database while open() is still in progress")
                }
                DatabaseState.OPEN -> {
                    val done = CompletableDeferred<Unit>()
                    closeCompletion.compareAndSet(null, done)
                    val drainSignal = CompletableDeferred<Unit>()
                    drained.compareAndSet(null, drainSignal)
                    if (_state.compareAndSet(DatabaseState.OPEN, DatabaseState.CLOSING)) {
                        try {
                            withContext(NonCancellable) {
                                if (inFlight.get() > 0) {
                                    val completed = withTimeoutOrNull(config.execution.closeTimeout) {
                                        drainSignal.await()
                                    }
                                    if (completed == null) {
                                        lanes?.cancelAllActiveStatements()
                                    }
                                }
                                lanes?.closeAllConnections()
                                lanes = null
                                _state.set(DatabaseState.CLOSED)
                            }
                        } finally {
                            closeCompletion.get()?.complete(Unit)
                        }
                        return
                    }
                }
            }
        }
    }

    suspend fun <R> transaction(block: suspend () -> R): R =
        transactionRunner.transaction(block)

    suspend fun <R> readTransaction(block: suspend () -> R): R =
        transactionRunner.readTransaction(block)

    /**
     * Applies pending forward-only schema migrations using `PRAGMA user_version`.
     *
     * [timeout] applies **per migration step (version)** rather than across the entire catchup run,
     * so multi-step catchups are not starved and large schema upgrades are not cut off by
     * `ExecutionConfig.transactionTimeout`. Defaults to `config.execution.migrationTimeout` (`5.minutes`);
     * pass `Duration.ZERO` to disable the per-step timeout.
     */
    suspend fun migrate(
        migrations: Migrations,
        timeout: Duration = config.execution.migrationTimeout,
    ): MigrationReport = migrationRunner.migrate(migrations, timeout)

    fun <T : Table> table(table: T): BoundTable<T> {
        table.freeze()
        return BoundTable(this, table)
    }

    fun query(sql: String, vararg params: Any?): RawQuery<RawRow> {
        ReadOnlySqlGuard.rejectWriteSqlInQuery(sql)
        return RawQuery(this, compileRawSql(sql, *params)) { it }
    }

    suspend fun execute(sql: String, vararg params: Any?): Int {
        ExecutionSqlGuard.validateExecutionSql(sql)
        return executeCompiledWrite(compileRawSql(sql, *params))
    }

    internal suspend fun executeWriteStatement(statement: elydabs.query.Statement): Int {
        rejectReturningInNonReturningWrite(statement)
        return executeCompiledWrite(dialect.compile(statement))
    }

    private suspend fun executeCompiledWrite(compiled: CompiledStatement): Int =
        runTracked(
            isWrite = true,
            kind = OperationKind.WRITE,
            fingerprint = fingerprintSql(compiled.sql),
            affectedRowsOf = { it },
        ) { conn, stmtRef ->
            JdbcAdapter.executeUpdate(conn, compiled, config.execution.queryTimeout, stmtRef)
        }

    internal suspend fun executeWriteReturning(statement: elydabs.query.Statement, columns: List<Column<*>>): List<Row> {
        val compiled = dialect.compile(statement)
        return runTracked(
            isWrite = true,
            kind = OperationKind.WRITE,
            fingerprint = fingerprintSql(compiled.sql),
            affectedRowsOf = { it.size },
        ) { conn, stmtRef ->
            JdbcAdapter.executeQueryTyped(conn, compiled, columns, config.execution.queryTimeout, stmtRef)
        }
    }

    internal suspend fun executeInsertGeneratedKey(statement: elydabs.query.Statement): Long? {
        rejectReturningInNonReturningWrite(statement)
        if (!dialect.capabilities.supportsGeneratedKeys) {
            throw UnsupportedCapabilityException("Dialect does not support generated keys")
        }
        val compiled = dialect.compile(statement)
        return runTracked(
            isWrite = true,
            kind = OperationKind.WRITE,
            fingerprint = fingerprintSql(compiled.sql),
            affectedRowsOf = { if (it != null) 1 else 0 },
        ) { conn, stmtRef ->
            JdbcAdapter.executeInsertReturningGeneratedKey(conn, compiled, config.execution.queryTimeout, stmtRef)
        }
    }

    private fun rejectReturningInNonReturningWrite(statement: elydabs.query.Statement) {
        val hasReturning = when (statement) {
            is InsertStatement -> statement.returning.isNotEmpty()
            is UpsertStatement -> statement.returning.isNotEmpty()
            is BatchInsertStatement -> statement.returning.isNotEmpty()
            is UpdateStatement -> statement.returning.isNotEmpty()
            is DeleteStatement -> statement.returning.isNotEmpty()
            else -> false
        }
        if (hasReturning) {
            throw InvalidQueryException(
                "returning(...) is not allowed on Int/key-returning write operations; use *Returning() instead",
            )
        }
    }

    internal fun overrideDialectForTest(dialect: Dialect) {
        _dialect = dialect
    }

    internal suspend fun executeSelect(statement: SelectStatement): List<Row> {
        val compiled = dialect.compile(statement)
        return runTracked(
            isWrite = false,
            kind = OperationKind.QUERY,
            fingerprint = fingerprintSql(compiled.sql),
        ) { conn, stmtRef ->
            JdbcAdapter.executeQueryTyped(conn, compiled, statement.projections, config.execution.queryTimeout, stmtRef)
        }
    }

    internal suspend fun executeRawQuery(compiled: CompiledStatement): List<RawRow> =
        runTracked(
            isWrite = false,
            kind = OperationKind.QUERY,
            fingerprint = fingerprintSql(compiled.sql),
        ) { conn, stmtRef ->
            JdbcAdapter.executeQueryRaw(conn, compiled, config.execution.queryTimeout, stmtRef)
        }

    internal fun <R> streamSelect(statement: SelectStatement, mapper: (Row) -> R): Flow<R> =
        streamingRunner.streamSelect(statement, mapper)

    internal fun <R> streamRawQuery(compiled: CompiledStatement, mapper: (RawRow) -> R): Flow<R> =
        streamingRunner.streamRawQuery(compiled, mapper)

    internal suspend fun <R> runOnWriterForTest(block: (Connection, StatementCancelSlot) -> R): R =
        runTracked(isWrite = true, block = block)

    internal suspend fun <R> runOnReaderForTest(block: (Connection, StatementCancelSlot) -> R): R =
        runTracked(isWrite = false, block = block)

    internal suspend fun <R> observeSchemaInspect(inTx: Boolean, block: suspend () -> R): R {
        val activeTx = if (inTx) currentCoroutineContext()[TransactionContext]?.get(this) else null
        val meta = OperationMeta(
            lane = resolveLane(isWrite = false, activeTx = activeTx),
            fingerprint = "SCHEMA_INSPECT",
        )
        return observeOperation(kind = OperationKind.SCHEMA_INSPECT, meta = meta, block = block)
    }

    internal fun resolveLane(isWrite: Boolean, activeTx: ActiveTransaction?): ExecutionLane {
        val currentLanes = lanes
        return when {
            activeTx != null ->
                if (activeTx.isReadOnly && currentLanes?.hasDedicatedReaders == true) ExecutionLane.READER else ExecutionLane.WRITER
            isWrite || (currentLanes?.hasDedicatedReaders != true && (currentLanes != null || !config.sqlite.wal)) -> ExecutionLane.WRITER
            else -> ExecutionLane.READER
        }
    }

    internal suspend fun ensureNoActiveTransaction(nestedMessage: String): TransactionContext? {
        val existingCtx = currentCoroutineContext()[TransactionContext]
        val existingTx = existingCtx?.get(this)
        if (existingTx != null) {
            if (!existingTx.isActive) {
                throw TransactionFailureException("Transaction is no longer active")
            }
            throw TransactionFailureException(nestedMessage)
        }
        return existingCtx
    }

    internal fun ensureOpen() {
        val cur = _state.get()
        if (cur != DatabaseState.OPEN) {
            throw DatabaseClosedException("Database is $cur")
        }
    }

    internal suspend inline fun <R> withInFlight(
        crossinline block: suspend (ExecutionLanes) -> R,
    ): R {
        val activeLanes = requireOpenLanes()
        inFlight.incrementAndGet()
        try {
            ensureOpen()
            return block(activeLanes)
        } finally {
            if (inFlight.decrementAndGet() == 0 && _state.get() == DatabaseState.CLOSING) {
                drained.get()?.complete(Unit)
            }
        }
    }

    internal fun incrementRollbackCount() {
        rollbackCounter.incrementAndGet()
    }

    private suspend fun <R> runTracked(
        isWrite: Boolean,
        kind: OperationKind? = null,
        fingerprint: String = "",
        affectedRowsOf: (R) -> Int? = { null },
        block: (Connection, StatementCancelSlot) -> R,
    ): R {
        currentCoroutineContext().ensureActive()
        streamingRunner.ensureNotInFlowCollection(if (isWrite) "write operation" else "read operation")
        val activeTx = currentCoroutineContext()[TransactionContext]?.get(this)
        return if (kind != null) {
            val meta = OperationMeta(
                lane = resolveLane(isWrite = isWrite, activeTx = activeTx),
                fingerprint = fingerprint,
            )
            observeOperation(
                kind = kind,
                meta = meta,
                onSuccess = { meta.affectedRows = affectedRowsOf(it) },
            ) {
                executeOnLaneOrTx(isWrite, activeTx, block)
            }
        } else {
            executeOnLaneOrTx(isWrite, activeTx, block)
        }
    }

    private suspend fun <R> executeOnLaneOrTx(
        isWrite: Boolean,
        activeTx: ActiveTransaction?,
        block: (Connection, StatementCancelSlot) -> R,
    ): R {
        if (activeTx != null) {
            return activeTx.execute(isWrite = isWrite, block = block)
        }
        return withInFlight { activeLanes ->
            if (isWrite) {
                activeLanes.withWriter(block)
            } else {
                activeLanes.withReader(block)
            }
        }
    }

    internal suspend inline fun <R> observeOperation(
        kind: OperationKind,
        meta: OperationMeta,
        crossinline onSuccess: (R) -> Unit = {},
        crossinline block: suspend () -> R,
    ): R {
        val startMark = config.observability.timeSource.markNow()
        var outcome = OperationOutcome.SUCCESS
        var errorClass: String? = null
        try {
            val result = block()
            onSuccess(result)
            return result
        } catch (e: CancellationException) {
            outcome = OperationOutcome.CANCELLED
            errorClass = e::class.simpleName
            throw e
        } catch (t: Throwable) {
            outcome = OperationOutcome.FAILURE
            errorClass = t::class.simpleName
            throw t
        } finally {
            emitEvent(
                DatabaseEvent(
                    kind = kind,
                    lane = meta.lane,
                    duration = startMark.elapsedNow(),
                    fingerprint = meta.fingerprint,
                    affectedRows = meta.affectedRows,
                    outcome = outcome,
                    errorClass = errorClass,
                    cleanupWarning = meta.cleanupWarning,
                ),
            )
        }
    }

    private fun emitEvent(event: DatabaseEvent) {
        val obs = config.observability
        val isSlow = event.slow || (obs.slowQueryThreshold.isPositive() && event.duration >= obs.slowQueryThreshold)
        val finalEvent = if (isSlow == event.slow) event else event.copy(slow = isSlow)
        if (finalEvent.slow) {
            slowQueryCounter.incrementAndGet()
            obs.warnLogger?.log(
                Level.WARNING,
                "Slow ${finalEvent.kind} on ${finalEvent.lane} (${finalEvent.duration}): ${finalEvent.fingerprint}",
            )
        }
        val listener = obs.listener ?: return
        try {
            listener.onEvent(finalEvent)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            obs.warnLogger?.log(
                Level.WARNING,
                "DatabaseEventListener threw exception on ${finalEvent.kind}: ${t.message}",
                t,
            )
        }
    }

    private fun handleFatalConnectionFailure() {
        _state.set(DatabaseState.CLOSED)
        lanes?.cancelAllActiveStatements()
        lanes?.closeAllConnectionsBlocking()
        closeCompletion.get()?.complete(Unit)
    }

    private fun requireOpenLanes(): ExecutionLanes {
        val cur = _state.get()
        if (cur != DatabaseState.OPEN) {
            throw DatabaseClosedException("Database is not open (state=$cur)")
        }
        return lanes ?: throw DatabaseClosedException("Database is closed")
    }
}
