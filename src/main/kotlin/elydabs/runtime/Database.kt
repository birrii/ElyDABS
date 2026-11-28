package elydabs.runtime

import elydabs.jdbc.JdbcAdapter
import elydabs.jdbc.StatementCancelSlot
import elydabs.query.BatchInsertStatement
import elydabs.query.CommitOutcomeUncertainException
import elydabs.query.CompiledStatement
import elydabs.query.ConnectionFailureException
import elydabs.query.CreateTableStatement
import elydabs.query.DatabaseClosedException
import elydabs.query.DeleteBuilder
import elydabs.query.DeleteStatement
import elydabs.query.Dialect
import elydabs.query.DropTableStatement
import elydabs.query.InsertBuilder
import elydabs.query.InsertStatement
import elydabs.query.InvalidQueryException
import elydabs.query.MigrationException
import elydabs.query.RawRow
import elydabs.query.Row
import elydabs.query.SelectBuilder
import elydabs.query.SelectStatement
import elydabs.query.TransactionFailureException
import elydabs.query.TransactionTimeoutException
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
import elydabs.schema.Column
import elydabs.schema.Table
import elydabs.sqlite.SqliteDialect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.sql.Connection
import java.sql.SQLException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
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
    private val activeFlowJobs = ConcurrentHashMap.newKeySet<Job>()

    @Volatile
    private var lanes: ExecutionLanes? = null

    @Volatile
    private var _dialect: Dialect = SqliteDialect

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
        try {
            val (dialect, builtLanes) = withContext(config.execution.dispatcher) {
                val rawWriter = JdbcAdapter.openSqliteConnection(
                    path = config.sqlite.path,
                    enableWal = config.sqlite.wal,
                    busyTimeout = config.sqlite.busyTimeout,
                    readOnly = false,
                    immediateTransactions = true,
                    initHook = initHook,
                )
                val writer = connectionAdapter?.invoke(rawWriter) ?: rawWriter
                opened += writer
                val version = JdbcAdapter.readSqliteVersion(writer)
                val resolvedDialect = SqliteDialect.forVersion(version)

                val readers = if (config.sqlite.wal) {
                    List(config.sqlite.readers) {
                        val rawReader = JdbcAdapter.openSqliteConnection(
                            path = config.sqlite.path,
                            enableWal = false, // WAL mode is already enabled on the database file
                            busyTimeout = config.sqlite.busyTimeout,
                            readOnly = true,
                            initHook = initHook,
                        )
                        val reader = connectionAdapter?.invoke(rawReader) ?: rawReader
                        opened += reader
                        reader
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
                        val raw = JdbcAdapter.openSqliteConnection(
                            path = config.sqlite.path,
                            enableWal = if (isWriter) config.sqlite.wal else false,
                            busyTimeout = config.sqlite.busyTimeout,
                            readOnly = !isWriter,
                            immediateTransactions = isWriter,
                            initHook = initHook,
                        )
                        connectionAdapter?.invoke(raw) ?: raw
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
            when (val cur = _state.get()) {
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

    suspend fun <R> transaction(block: suspend () -> R): R {
        currentCoroutineContext().ensureActive()
        ensureNotInFlowCollection("transaction()")
        val existingCtx = currentCoroutineContext()[TransactionContext]
        val existingTx = existingCtx?.get(this)
        if (existingTx != null) {
            if (!existingTx.isActive) {
                throw TransactionFailureException("Transaction is no longer active")
            }
            throw TransactionFailureException("Nested transactions on the same database are not supported")
        }
        val startMark = config.observability.timeSource.markNow()
        var txOutcome = OperationOutcome.SUCCESS
        var txErrorClass: String? = null
        var cleanupWarning: String? = null
        val activeLanes = try {
            requireOpenLanes()
        } catch (t: Throwable) {
            txOutcome = if (t is CancellationException) OperationOutcome.CANCELLED else OperationOutcome.FAILURE
            txErrorClass = t::class.simpleName
            emitEvent(
                DatabaseEvent(
                    kind = OperationKind.TRANSACTION,
                    lane = ExecutionLane.WRITER,
                    duration = startMark.elapsedNow(),
                    fingerprint = "TRANSACTION",
                    outcome = txOutcome,
                    errorClass = txErrorClass,
                ),
            )
            throw t
        }
        inFlight.incrementAndGet()
        try {
            if (_state.get() != DatabaseState.OPEN) {
                throw DatabaseClosedException("Database is ${_state.get()}")
            }
            return activeLanes.withWriterConnection { slot ->
                val txConn = slot.connection
                activeLanes.runOnWriterLane(slot) { c, _ ->
                    try {
                        c.autoCommit = false
                    } catch (e: SQLException) {
                        throw TransactionFailureException("Failed to start write transaction: ${e.message}", e, e.sqlState, e.errorCode)
                    }
                }
                val tx = ActiveTransaction(slot, isReadOnly = false, lanes = activeLanes)
                val nextCtx = existingCtx?.with(this, tx) ?: TransactionContext(mapOf(this to tx))
                var committed = false
                var primaryFailure: Throwable? = null
                try {
                    val result = withContext(nextCtx) {
                        runTransactionBody(tx) { block() }
                    }
                    currentCoroutineContext().ensureActive()
                    tx.deactivateAndAwait()
                    tx.poisonReason?.let { throw TransactionFailureException(it) }
                    activeLanes.runOnWriterLane(slot) { c, _ ->
                        try {
                            c.commit()
                            committed = true
                        } catch (e: SQLException) {
                            throw CommitOutcomeUncertainException(
                                "Commit failed; transaction outcome may be uncertain: ${e.message}",
                                e,
                                e.sqlState,
                                e.errorCode,
                            )
                        }
                    }
                    result
                } catch (t: Throwable) {
                    primaryFailure = t
                    throw t
                } finally {
                    if (!committed) {
                        rollbackCounter.incrementAndGet()
                    }
                    withContext(NonCancellable) {
                        tx.deactivateAndAwait()
                        cleanupWarning = cleanupTransaction(
                            activeLanes = activeLanes,
                            slot = slot,
                            txConn = txConn,
                            isWriter = true,
                            committed = committed,
                            primaryFailure = primaryFailure,
                        )
                    }
                }
            }
        } catch (e: CancellationException) {
            txOutcome = OperationOutcome.CANCELLED
            txErrorClass = e::class.simpleName
            throw e
        } catch (t: Throwable) {
            txOutcome = OperationOutcome.FAILURE
            txErrorClass = t::class.simpleName
            throw t
        } finally {
            if (inFlight.decrementAndGet() == 0 && _state.get() == DatabaseState.CLOSING) {
                drained.get()?.complete(Unit)
            }
            emitEvent(
                DatabaseEvent(
                    kind = OperationKind.TRANSACTION,
                    lane = ExecutionLane.WRITER,
                    duration = startMark.elapsedNow(),
                    fingerprint = "TRANSACTION",
                    outcome = txOutcome,
                    errorClass = txErrorClass,
                    cleanupWarning = cleanupWarning,
                ),
            )
        }
    }

    suspend fun <R> readTransaction(block: suspend () -> R): R {
        currentCoroutineContext().ensureActive()
        ensureNotInFlowCollection("readTransaction()")
        val existingCtx = currentCoroutineContext()[TransactionContext]
        val existingTx = existingCtx?.get(this)
        if (existingTx != null) {
            if (!existingTx.isActive) {
                throw TransactionFailureException("Transaction is no longer active")
            }
            throw TransactionFailureException("Nested transactions on the same database are not supported")
        }
        val startMark = config.observability.timeSource.markNow()
        var lane = if (config.sqlite.wal) ExecutionLane.READER else ExecutionLane.WRITER
        var outcome = OperationOutcome.SUCCESS
        var errorClass: String? = null
        val activeLanes = try {
            requireOpenLanes()
        } catch (t: Throwable) {
            outcome = if (t is CancellationException) OperationOutcome.CANCELLED else OperationOutcome.FAILURE
            errorClass = t::class.simpleName
            emitEvent(
                DatabaseEvent(
                    kind = OperationKind.READ_TRANSACTION,
                    lane = lane,
                    duration = startMark.elapsedNow(),
                    fingerprint = "READ_TRANSACTION",
                    outcome = outcome,
                    errorClass = errorClass,
                ),
            )
            throw t
        }
        lane = if (activeLanes.hasDedicatedReaders) ExecutionLane.READER else ExecutionLane.WRITER
        inFlight.incrementAndGet()
        try {
            if (_state.get() != DatabaseState.OPEN) {
                throw DatabaseClosedException("Database is ${_state.get()}")
            }
            return activeLanes.withReaderConnection { slot ->
                val txConn = slot.connection
                activeLanes.runOnReaderLane(slot) { c, _ ->
                    try {
                        c.autoCommit = false
                        // Establish WAL read snapshot immediately before block() executes
                        c.createStatement().use { st ->
                            st.executeQuery("SELECT 1 FROM sqlite_master LIMIT 1").close()
                        }
                    } catch (e: SQLException) {
                        val startErr = TransactionFailureException("Failed to start read transaction: ${e.message}", e, e.sqlState, e.errorCode)
                        try {
                            c.rollback()
                            c.autoCommit = true
                        } catch (cleanupEx: Throwable) {
                            startErr.addSuppressed(cleanupEx)
                            try {
                                activeLanes.replaceDirtyConnection(slot, startErr)
                            } catch (reopenEx: Throwable) {
                                reopenEx.addSuppressed(startErr)
                                throw reopenEx
                            }
                        }
                        throw startErr
                    }
                }
                val tx = ActiveTransaction(slot, isReadOnly = true, lanes = activeLanes)
                val nextCtx = existingCtx?.with(this, tx) ?: TransactionContext(mapOf(this to tx))
                var primaryFailure: Throwable? = null
                try {
                    val result = withContext(nextCtx) {
                        runTransactionBody(tx) { block() }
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
        } catch (e: CancellationException) {
            outcome = OperationOutcome.CANCELLED
            errorClass = e::class.simpleName
            throw e
        } catch (t: Throwable) {
            outcome = OperationOutcome.FAILURE
            errorClass = t::class.simpleName
            throw t
        } finally {
            if (inFlight.decrementAndGet() == 0 && _state.get() == DatabaseState.CLOSING) {
                drained.get()?.complete(Unit)
            }
            emitEvent(
                DatabaseEvent(
                    kind = OperationKind.READ_TRANSACTION,
                    lane = lane,
                    duration = startMark.elapsedNow(),
                    fingerprint = "READ_TRANSACTION",
                    outcome = outcome,
                    errorClass = errorClass,
                ),
            )
        }
    }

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
    ): MigrationReport {
        require(!timeout.isNegative()) { "migration timeout must be non-negative: $timeout" }
        currentCoroutineContext().ensureActive()
        ensureNotInFlowCollection("migrate()")
        val existingCtx = currentCoroutineContext()[TransactionContext]
        val existingTx = existingCtx?.get(this)
        if (existingTx != null) {
            if (!existingTx.isActive) {
                throw TransactionFailureException("Transaction is no longer active")
            }
            throw TransactionFailureException("migrate() cannot be called inside an active transaction")
        }
        val startMark = config.observability.timeSource.markNow()
        var outcome = OperationOutcome.SUCCESS
        var errorClass: String? = null
        var migFingerprint = "MIGRATE"
        var appliedCount = 0
        var cleanupWarning: String? = null
        val activeLanes = try {
            requireOpenLanes()
        } catch (t: Throwable) {
            outcome = if (t is CancellationException) OperationOutcome.CANCELLED else OperationOutcome.FAILURE
            errorClass = t::class.simpleName
            emitEvent(
                DatabaseEvent(
                    kind = OperationKind.MIGRATION,
                    lane = ExecutionLane.WRITER,
                    duration = startMark.elapsedNow(),
                    fingerprint = migFingerprint,
                    outcome = outcome,
                    errorClass = errorClass,
                ),
            )
            throw t
        }
        inFlight.incrementAndGet()
        try {
            if (_state.get() != DatabaseState.OPEN) {
                throw DatabaseClosedException("Database is ${_state.get()}")
            }
            return activeLanes.withWriterConnection { slot ->
                val initialVersion = activeLanes.runOnWriterLane(slot) { c, _ ->
                    readUserVersion(c)
                }
                if (initialVersion < 0) {
                    throw MigrationException("Invalid negative PRAGMA user_version: $initialVersion")
                }
                if (initialVersion > migrations.latestVersion) {
                    throw MigrationException(
                        "Database schema version ($initialVersion) is higher than latest known migration (${migrations.latestVersion}); downgrade is not supported",
                    )
                }
                val pending = migrations.steps.filter { it.version > initialVersion }
                if (pending.isEmpty()) {
                    migFingerprint = "MIGRATE v$initialVersion->v$initialVersion"
                    return@withWriterConnection MigrationReport(initialVersion, initialVersion, emptyList())
                }

                var currentVersion = initialVersion
                migFingerprint = "MIGRATE v$initialVersion->v${migrations.latestVersion}"
                val applied = mutableListOf<Int>()
                val scope = MigrationScope(this)
                for (step in pending) {
                    currentCoroutineContext().ensureActive()
                    if (_state.get() != DatabaseState.OPEN) {
                        throw DatabaseClosedException("Database is ${_state.get()}")
                    }
                    if (step.disableForeignKeys) {
                        activeLanes.runOnWriterLane(slot) { c, _ ->
                            c.createStatement().use { it.execute("PRAGMA foreign_keys = OFF") }
                        }
                    }
                    var stepPrimaryFailure: Throwable? = null
                    var stepCommitted = false
                    try {
                        val txConn = slot.connection
                        activeLanes.runOnWriterLane(slot) { c, _ ->
                            try {
                                c.autoCommit = false
                            } catch (e: SQLException) {
                                throw TransactionFailureException(
                                    "Failed to start migration transaction for v${step.version}: ${e.message}",
                                    e,
                                    e.sqlState,
                                    e.errorCode,
                                )
                            }
                        }
                        val tx = ActiveTransaction(slot, isReadOnly = false, lanes = activeLanes)
                        val nextCtx = existingCtx?.with(this, tx) ?: TransactionContext(mapOf(this to tx))
                        var committed = false
                        var txPrimaryFailure: Throwable? = null
                        try {
                            withContext(nextCtx) {
                                runTransactionBody(tx, timeout = timeout) { step.block(scope) }
                            }
                            currentCoroutineContext().ensureActive()
                            tx.deactivateAndAwait()
                            tx.poisonReason?.let { throw TransactionFailureException(it) }
                            activeLanes.runOnWriterLane(slot) { c, _ ->
                                if (step.disableForeignKeys) {
                                    val violations = try {
                                        checkForeignKeys(c)
                                    } catch (e: SQLException) {
                                        throw TransactionFailureException(
                                            "Failed to run PRAGMA foreign_key_check for migration v${step.version}: ${e.message}",
                                            e,
                                            e.sqlState,
                                            e.errorCode,
                                        )
                                    }
                                    if (violations.isNotEmpty()) {
                                        throw MigrationException(
                                            "PRAGMA foreign_key_check failed after migration v${step.version}: ${violations.joinToString("; ")}",
                                        )
                                    }
                                }
                                try {
                                    c.createStatement().use { it.execute("PRAGMA user_version = ${step.version}") }
                                } catch (e: SQLException) {
                                    throw TransactionFailureException(
                                        "Failed to set PRAGMA user_version = ${step.version}: ${e.message}",
                                        e,
                                        e.sqlState,
                                        e.errorCode,
                                    )
                                }
                                try {
                                    c.commit()
                                    committed = true
                                    stepCommitted = true
                                } catch (e: SQLException) {
                                    throw CommitOutcomeUncertainException(
                                        "Commit failed for migration v${step.version}; outcome may be uncertain: ${e.message}",
                                        e,
                                        e.sqlState,
                                        e.errorCode,
                                    )
                                }
                            }
                            currentVersion = step.version
                            applied += step.version
                            appliedCount = applied.size
                        } catch (t: Throwable) {
                            txPrimaryFailure = t
                            throw t
                        } finally {
                            if (!committed) {
                                rollbackCounter.incrementAndGet()
                            }
                            withContext(NonCancellable) {
                                tx.deactivateAndAwait()
                                cleanupTransaction(
                                    activeLanes = activeLanes,
                                    slot = slot,
                                    txConn = txConn,
                                    isWriter = true,
                                    committed = committed,
                                    primaryFailure = txPrimaryFailure,
                                )?.let { cleanupWarning = it }
                            }
                        }
                    } catch (t: Throwable) {
                        stepPrimaryFailure = t
                        throw t
                    } finally {
                        if (step.disableForeignKeys) {
                            withContext(NonCancellable) {
                                restoreForeignKeysOn(activeLanes, slot, stepPrimaryFailure, committed = stepCommitted)
                                    ?.let { cleanupWarning = it }
                            }
                        }
                    }
                }
                migFingerprint = "MIGRATE v$initialVersion->v$currentVersion"
                MigrationReport(initialVersion, currentVersion, applied)
            }
        } catch (e: CancellationException) {
            outcome = OperationOutcome.CANCELLED
            errorClass = e::class.simpleName
            throw e
        } catch (t: Throwable) {
            outcome = OperationOutcome.FAILURE
            errorClass = t::class.simpleName
            throw t
        } finally {
            if (inFlight.decrementAndGet() == 0 && _state.get() == DatabaseState.CLOSING) {
                drained.get()?.complete(Unit)
            }
            emitEvent(
                DatabaseEvent(
                    kind = OperationKind.MIGRATION,
                    lane = ExecutionLane.WRITER,
                    duration = startMark.elapsedNow(),
                    fingerprint = migFingerprint,
                    affectedRows = appliedCount,
                    outcome = outcome,
                    errorClass = errorClass,
                    cleanupWarning = cleanupWarning,
                ),
            )
        }
    }

    private fun readUserVersion(connection: Connection): Int {
        connection.createStatement().use { st ->
            st.executeQuery("PRAGMA user_version").use { rs ->
                if (!rs.next()) throw MigrationException("SQLite did not return PRAGMA user_version")
                return rs.getInt(1)
            }
        }
    }

    private fun checkForeignKeys(connection: Connection): List<String> {
        val violations = mutableListOf<String>()
        connection.createStatement().use { st ->
            st.executeQuery("PRAGMA foreign_key_check").use { rs ->
                while (rs.next()) {
                    val table = rs.getString(1)
                    val rowId = rs.getObject(2)
                    val parent = rs.getString(3)
                    val fkId = rs.getInt(4)
                    violations += "table=$table rowid=$rowId parent=$parent fkid=$fkId"
                }
            }
        }
        return violations
    }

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
        val compiled = compileRawSql(sql, *params)
        return runTracked(
            isWrite = true,
            kind = OperationKind.WRITE,
            fingerprint = fingerprintSql(compiled.sql),
            affectedRowsOf = { it },
        ) { conn, stmtRef ->
            JdbcAdapter.executeUpdate(conn, compiled, config.execution.queryTimeout, stmtRef)
        }
    }

    internal suspend fun executeWriteStatement(statement: elydabs.query.Statement): Int {
        rejectReturningInNonReturningWrite(statement)
        val compiled = dialect.compile(statement)
        return runTracked(
            isWrite = true,
            kind = OperationKind.WRITE,
            fingerprint = fingerprintSql(compiled.sql),
            affectedRowsOf = { it },
        ) { conn, stmtRef ->
            JdbcAdapter.executeUpdate(conn, compiled, config.execution.queryTimeout, stmtRef)
        }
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
        streamRows(
            compile = { dialect.compile(statement) },
            materialize = { rs -> JdbcAdapter.materializeRow(rs, statement.projections) },
            mapper = mapper,
        )

    internal fun <R> streamRawQuery(compiled: CompiledStatement, mapper: (RawRow) -> R): Flow<R> =
        streamRows(
            compile = { compiled },
            materialize = { rs -> JdbcAdapter.materializeRawRow(rs) },
            mapper = mapper,
        )

    private fun <S, R> streamRows(
        compile: () -> CompiledStatement,
        materialize: (java.sql.ResultSet) -> S,
        mapper: (S) -> R,
    ): Flow<R> {
        val delegate = flow {
            currentCoroutineContext().ensureActive()
            val existingTx = currentCoroutineContext()[TransactionContext]?.get(this@Database)
            if (existingTx != null) {
                if (!existingTx.isActive) {
                    throw TransactionFailureException("Transaction is no longer active")
                }
                throw TransactionFailureException("asFlow() is not supported inside a transaction or readTransaction")
            }
            val startMark = config.observability.timeSource.markNow()
            var lane = if (config.sqlite.wal) ExecutionLane.READER else ExecutionLane.WRITER
            var fingerprint = "STREAM"
            var emittedCount = 0
            var outcome = OperationOutcome.SUCCESS
            var errorClass: String? = null
            val activeLanes = try {
                requireOpenLanes()
            } catch (t: Throwable) {
                outcome = if (t is CancellationException) OperationOutcome.CANCELLED else OperationOutcome.FAILURE
                errorClass = t::class.simpleName
                emitEvent(
                    DatabaseEvent(
                        kind = OperationKind.STREAM,
                        lane = lane,
                        duration = startMark.elapsedNow(),
                        fingerprint = fingerprint,
                        affectedRows = emittedCount,
                        outcome = outcome,
                        errorClass = errorClass,
                    ),
                )
                throw t
            }
            lane = if (activeLanes.hasDedicatedReaders) ExecutionLane.READER else ExecutionLane.WRITER
            inFlight.incrementAndGet()
            try {
                if (_state.get() != DatabaseState.OPEN) {
                    throw DatabaseClosedException("Database is ${_state.get()}")
                }
                val compiled = compile()
                fingerprint = fingerprintSql(compiled.sql)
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
                    var ps: java.sql.PreparedStatement? = null
                    var rs: java.sql.ResultSet? = null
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
                                emittedCount++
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
                            try {
                                rs?.close()
                            } catch (t: Throwable) {
                                cleanupErrors += t
                            }
                            try {
                                ps?.close()
                            } catch (t: Throwable) {
                                cleanupErrors += t
                            }
                            if (queryOnlyEnabled && execSlot.connection === openedConn) {
                                try {
                                    openedConn.createStatement().use { it.execute("PRAGMA query_only = OFF") }
                                } catch (t: Throwable) {
                                    cleanupErrors += t
                                }
                            }
                            if (cleanupErrors.isNotEmpty()) {
                                val first = cleanupErrors.first()
                                for (i in 1 until cleanupErrors.size) {
                                    first.addSuppressed(cleanupErrors[i])
                                }
                                val wrapped = ConnectionFailureException(
                                    "Failed to clean up streaming query: ${first.message}",
                                    first,
                                    (first as? SQLException)?.sqlState,
                                    (first as? SQLException)?.errorCode,
                                )
                                try {
                                    activeLanes.replaceDirtyConnection(execSlot, wrapped)
                                } catch (reopenEx: Throwable) {
                                    if (primaryFailure is CancellationException) {
                                        primaryFailure.addSuppressed(reopenEx)
                                        return@withContext
                                    }
                                    primaryFailure?.let { reopenEx.addSuppressed(it) }
                                    throw reopenEx
                                }
                                if (primaryFailure != null) {
                                    primaryFailure.addSuppressed(wrapped)
                                } else {
                                    throw wrapped
                                }
                            } else if (execSlot.connection === openedConn && runCatching { openedConn.isClosed }.getOrDefault(true)) {
                                val closedCause = ConnectionFailureException("Streaming SQLite connection was closed")
                                try {
                                    activeLanes.replaceDirtyConnection(execSlot, closedCause)
                                } catch (reopenEx: Throwable) {
                                    if (primaryFailure is CancellationException) {
                                        primaryFailure.addSuppressed(reopenEx)
                                        return@withContext
                                    }
                                    primaryFailure?.let { reopenEx.addSuppressed(it) }
                                    throw reopenEx
                                }
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                outcome = OperationOutcome.CANCELLED
                errorClass = e::class.simpleName
                throw e
            } catch (t: Throwable) {
                outcome = OperationOutcome.FAILURE
                errorClass = t::class.simpleName
                throw t
            } finally {
                if (inFlight.decrementAndGet() == 0 && _state.get() == DatabaseState.CLOSING) {
                    drained.get()?.complete(Unit)
                }
                emitEvent(
                    DatabaseEvent(
                        kind = OperationKind.STREAM,
                        lane = lane,
                        duration = startMark.elapsedNow(),
                        fingerprint = fingerprint,
                        affectedRows = emittedCount,
                        outcome = outcome,
                        errorClass = errorClass,
                    ),
                )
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

    internal suspend fun <R> runOnWriterForTest(block: (Connection, StatementCancelSlot) -> R): R =
        runTracked(isWrite = true, block = block)

    internal suspend fun <R> runOnReaderForTest(block: (Connection, StatementCancelSlot) -> R): R =
        runTracked(isWrite = false, block = block)

    internal suspend fun <R> observeSchemaInspect(inTx: Boolean, block: suspend () -> R): R {
        val currentLanes = lanes
        val activeTx = currentCoroutineContext()[TransactionContext]?.get(this)
        val lane = when {
            inTx && activeTx != null ->
                if (activeTx.isReadOnly && currentLanes?.hasDedicatedReaders == true) ExecutionLane.READER else ExecutionLane.WRITER
            currentLanes?.hasDedicatedReaders == true || (currentLanes == null && config.sqlite.wal) -> ExecutionLane.READER
            else -> ExecutionLane.WRITER
        }
        return observeOperation(
            kind = OperationKind.SCHEMA_INSPECT,
            lane = lane,
            fingerprint = "SCHEMA_INSPECT",
            block = block,
        )
    }

    private suspend fun <R> runTracked(
        isWrite: Boolean,
        kind: OperationKind? = null,
        fingerprint: String = "",
        affectedRowsOf: (R) -> Int? = { null },
        block: (Connection, StatementCancelSlot) -> R,
    ): R {
        currentCoroutineContext().ensureActive()
        ensureNotInFlowCollection(if (isWrite) "write operation" else "read operation")
        val activeTx = currentCoroutineContext()[TransactionContext]?.get(this)
        val currentLanes = lanes
        val lane = when {
            activeTx != null ->
                if (activeTx.isReadOnly && currentLanes?.hasDedicatedReaders == true) ExecutionLane.READER else ExecutionLane.WRITER
            isWrite || (currentLanes?.hasDedicatedReaders != true && (currentLanes != null || !config.sqlite.wal)) -> ExecutionLane.WRITER
            else -> ExecutionLane.READER
        }
        return if (kind != null) {
            observeOperation(kind = kind, lane = lane, fingerprint = fingerprint, affectedRowsOf = affectedRowsOf) {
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
        val activeLanes = requireOpenLanes()
        inFlight.incrementAndGet()
        try {
            if (_state.get() != DatabaseState.OPEN) {
                throw DatabaseClosedException("Database is ${_state.get()}")
            }
            return if (isWrite) {
                activeLanes.withWriter(block)
            } else {
                activeLanes.withReader(block)
            }
        } finally {
            if (inFlight.decrementAndGet() == 0 && _state.get() == DatabaseState.CLOSING) {
                drained.get()?.complete(Unit)
            }
        }
    }

    private suspend inline fun <R> observeOperation(
        kind: OperationKind,
        lane: ExecutionLane,
        fingerprint: String,
        crossinline affectedRowsOf: (R) -> Int? = { null },
        crossinline block: suspend () -> R,
    ): R {
        val startMark = config.observability.timeSource.markNow()
        var outcome = OperationOutcome.SUCCESS
        var errorClass: String? = null
        var affectedRows: Int? = null
        try {
            val result = block()
            affectedRows = affectedRowsOf(result)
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
                    lane = lane,
                    duration = startMark.elapsedNow(),
                    fingerprint = fingerprint,
                    affectedRows = affectedRows,
                    outcome = outcome,
                    errorClass = errorClass,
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

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun ensureNotInFlowCollection(operation: String) {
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

    private suspend inline fun <R> runTransactionBody(
        tx: ActiveTransaction,
        timeout: Duration = config.execution.transactionTimeout,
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

    private suspend fun cleanupTransaction(
        activeLanes: ExecutionLanes,
        slot: ConnectionSlot,
        txConn: Connection,
        isWriter: Boolean,
        committed: Boolean,
        primaryFailure: Throwable?,
    ): String? {
        if (slot.connection !== txConn) return null
        val runOnLane: suspend (ConnectionSlot, (Connection, StatementCancelSlot) -> Unit) -> Unit =
            if (isWriter) { s, b -> activeLanes.runOnWriterLane(s, block = b) }
            else { s, b -> activeLanes.runOnReaderLane(s, block = b) }
        return try {
            runOnLane(slot) { c, _ ->
                val cleanupErrors = mutableListOf<Throwable>()
                if (!committed) {
                    try {
                        c.rollback()
                    } catch (t: Throwable) {
                        cleanupErrors += t
                    }
                }
                try {
                    c.autoCommit = true
                } catch (t: Throwable) {
                    cleanupErrors += t
                }
                if (cleanupErrors.isNotEmpty()) {
                    val first = cleanupErrors.first()
                    for (i in 1 until cleanupErrors.size) {
                        first.addSuppressed(cleanupErrors[i])
                    }
                    throw first
                }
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

    private suspend fun restoreForeignKeysOn(
        activeLanes: ExecutionLanes,
        slot: ConnectionSlot,
        primaryFailure: Throwable?,
        committed: Boolean,
    ): String? {
        return try {
            activeLanes.runOnWriterLane(slot) { c, _ ->
                c.createStatement().use { it.execute("PRAGMA foreign_keys = ON") }
            }
            null
        } catch (cleanupEx: Throwable) {
            val wrapped = ConnectionFailureException(
                "Failed to restore PRAGMA foreign_keys = ON: ${cleanupEx.message}",
                cleanupEx,
                (cleanupEx as? SQLException)?.sqlState,
                (cleanupEx as? SQLException)?.errorCode,
            )
            handleCleanupFailure(activeLanes, slot, wrapped, primaryFailure, committed = committed)
        }
    }

    private fun handleCleanupFailure(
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
            config.observability.warnLogger?.log(
                Level.WARNING,
                warning,
                wrappedCleanup,
            )
            try {
                activeLanes.replaceDirtyConnection(slot, wrappedCleanup)
            } catch (reopenEx: Throwable) {
                config.observability.warnLogger?.log(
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

        try {
            activeLanes.replaceDirtyConnection(slot, wrappedCleanup)
        } catch (reopenEx: Throwable) {
            if (primaryFailure is CancellationException) {
                primaryFailure.addSuppressed(reopenEx)
                return null
            }
            primaryFailure?.let { reopenEx.addSuppressed(it) }
            throw reopenEx
        }
        if (primaryFailure != null) {
            primaryFailure.addSuppressed(wrappedCleanup)
        } else {
            throw wrappedCleanup
        }
        return null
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

    private companion object {
        const val AS_FLOW_BATCH_SIZE = 256
    }
}
