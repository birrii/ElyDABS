package elydabs.runtime

import elydabs.jdbc.JdbcAdapter
import elydabs.jdbc.StatementCancelSlot
import elydabs.query.CommitOutcomeUncertainException
import elydabs.query.CompiledStatement
import elydabs.query.CreateTableStatement
import elydabs.query.DatabaseClosedException
import elydabs.query.DeleteBuilder
import elydabs.query.Dialect
import elydabs.query.DropTableStatement
import elydabs.query.InsertBuilder
import elydabs.query.InvalidQueryException
import elydabs.query.MigrationException
import elydabs.query.RawRow
import elydabs.query.Row
import elydabs.query.SelectBuilder
import elydabs.query.SelectStatement
import elydabs.query.TransactionFailureException
import elydabs.query.TruncateTableStatement
import elydabs.query.UnsupportedCapabilityException
import elydabs.query.UpdateBuilder
import elydabs.query.UpsertBuilder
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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.sql.Connection
import java.sql.SQLException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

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

    suspend fun updateAll(block: UpdateBuilder.() -> Unit): Int =
        db.executeWriteStatement(buildUpdateAll(table, block))

    suspend fun delete(block: DeleteBuilder.() -> Unit): Int =
        db.executeWriteStatement(buildDelete(table, allowUnfiltered = false, block))

    suspend fun deleteAll(): Int =
        db.executeWriteStatement(buildDeleteAll(table))
}

class Database internal constructor(val config: DatabaseConfig) {
    private val _state = AtomicReference(DatabaseState.NEW)
    private val inFlight = AtomicInteger(0)
    private val drained = AtomicReference<CompletableDeferred<Unit>?>(null)
    private val closeCompletion = AtomicReference<CompletableDeferred<Unit>?>(null)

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

    suspend fun open() = openInternal(initHook = null)

    internal suspend fun openInternal(initHook: ((Connection) -> Unit)? = null) {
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
                val writer = JdbcAdapter.openSqliteConnection(
                    path = config.sqlite.path,
                    enableWal = config.sqlite.wal,
                    busyTimeout = config.sqlite.busyTimeout,
                    readOnly = false,
                    immediateTransactions = true,
                    initHook = initHook,
                )
                opened += writer
                val version = JdbcAdapter.readSqliteVersion(writer)
                val resolvedDialect = SqliteDialect.forVersion(version)

                val readers = if (config.sqlite.wal) {
                    List(config.sqlite.readers) {
                        val reader = JdbcAdapter.openSqliteConnection(
                            path = config.sqlite.path,
                            enableWal = false, // WAL mode is already enabled on the database file
                            busyTimeout = config.sqlite.busyTimeout,
                            readOnly = true,
                            initHook = initHook,
                        )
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
        val existingCtx = currentCoroutineContext()[TransactionContext]
        val existingTx = existingCtx?.get(this)
        if (existingTx != null) {
            if (!existingTx.isActive) {
                throw TransactionFailureException("Transaction is no longer active")
            }
            throw TransactionFailureException("Nested transactions on the same database are not supported")
        }
        val activeLanes = requireOpenLanes()
        inFlight.incrementAndGet()
        try {
            if (_state.get() != DatabaseState.OPEN) {
                throw DatabaseClosedException("Database is ${_state.get()}")
            }
            return activeLanes.withWriterConnection { conn ->
                activeLanes.runOnWriterLane(conn) { c, _ ->
                    try {
                        c.autoCommit = false
                    } catch (e: SQLException) {
                        throw TransactionFailureException("Failed to start write transaction: ${e.message}", e, e.sqlState, e.errorCode)
                    }
                }
                val tx = ActiveTransaction(conn, isReadOnly = false, lanes = activeLanes)
                val nextCtx = existingCtx?.with(this, tx) ?: TransactionContext(mapOf(this to tx))
                var committed = false
                try {
                    val result = withContext(nextCtx) { block() }
                    currentCoroutineContext().ensureActive()
                    tx.deactivateAndAwait()
                    activeLanes.runOnWriterLane(conn) { c, _ ->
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
                } finally {
                    withContext(NonCancellable) {
                        tx.deactivateAndAwait()
                        activeLanes.runOnWriterLane(conn) { c, _ ->
                            if (!committed) {
                                runCatching { c.rollback() }
                            }
                            runCatching { c.autoCommit = true }
                        }
                    }
                }
            }
        } finally {
            if (inFlight.decrementAndGet() == 0 && _state.get() == DatabaseState.CLOSING) {
                drained.get()?.complete(Unit)
            }
        }
    }

    suspend fun <R> readTransaction(block: suspend () -> R): R {
        currentCoroutineContext().ensureActive()
        val existingCtx = currentCoroutineContext()[TransactionContext]
        val existingTx = existingCtx?.get(this)
        if (existingTx != null) {
            if (!existingTx.isActive) {
                throw TransactionFailureException("Transaction is no longer active")
            }
            throw TransactionFailureException("Nested transactions on the same database are not supported")
        }
        val activeLanes = requireOpenLanes()
        inFlight.incrementAndGet()
        try {
            if (_state.get() != DatabaseState.OPEN) {
                throw DatabaseClosedException("Database is ${_state.get()}")
            }
            return activeLanes.withReaderConnection { conn ->
                activeLanes.runOnReaderLane(conn) { c, _ ->
                    try {
                        c.autoCommit = false
                        // Establish WAL read snapshot immediately before block() executes
                        c.createStatement().use { st ->
                            st.executeQuery("SELECT 1 FROM sqlite_master LIMIT 1").close()
                        }
                    } catch (e: SQLException) {
                        runCatching { c.rollback() }
                        runCatching { c.autoCommit = true }
                        throw TransactionFailureException("Failed to start read transaction: ${e.message}", e, e.sqlState, e.errorCode)
                    }
                }
                val tx = ActiveTransaction(conn, isReadOnly = true, lanes = activeLanes)
                val nextCtx = existingCtx?.with(this, tx) ?: TransactionContext(mapOf(this to tx))
                try {
                    withContext(nextCtx) { block() }
                } finally {
                    withContext(NonCancellable) {
                        tx.deactivateAndAwait()
                        activeLanes.runOnReaderLane(conn) { c, _ ->
                            runCatching { c.rollback() }
                            runCatching { c.autoCommit = true }
                        }
                    }
                }
            }
        } finally {
            if (inFlight.decrementAndGet() == 0 && _state.get() == DatabaseState.CLOSING) {
                drained.get()?.complete(Unit)
            }
        }
    }

    suspend fun migrate(migrations: Migrations): MigrationReport {
        currentCoroutineContext().ensureActive()
        val existingCtx = currentCoroutineContext()[TransactionContext]
        val existingTx = existingCtx?.get(this)
        if (existingTx != null) {
            if (!existingTx.isActive) {
                throw TransactionFailureException("Transaction is no longer active")
            }
            throw TransactionFailureException("migrate() cannot be called inside an active transaction")
        }
        val activeLanes = requireOpenLanes()
        inFlight.incrementAndGet()
        try {
            if (_state.get() != DatabaseState.OPEN) {
                throw DatabaseClosedException("Database is ${_state.get()}")
            }
            return activeLanes.withWriterConnection { conn ->
                val initialVersion = activeLanes.runOnWriterLane(conn) { c, _ ->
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
                    return@withWriterConnection MigrationReport(initialVersion, initialVersion, emptyList())
                }

                var currentVersion = initialVersion
                val applied = mutableListOf<Int>()
                val scope = MigrationScope(this)
                for (step in pending) {
                    currentCoroutineContext().ensureActive()
                    if (step.disableForeignKeys) {
                        activeLanes.runOnWriterLane(conn) { c, _ ->
                            c.createStatement().use { it.execute("PRAGMA foreign_keys = OFF") }
                        }
                    }
                    try {
                        activeLanes.runOnWriterLane(conn) { c, _ ->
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
                        val tx = ActiveTransaction(conn, isReadOnly = false, lanes = activeLanes)
                        val nextCtx = existingCtx?.with(this, tx) ?: TransactionContext(mapOf(this to tx))
                        var committed = false
                        try {
                            withContext(nextCtx) { step.block(scope) }
                            currentCoroutineContext().ensureActive()
                            tx.deactivateAndAwait()
                            activeLanes.runOnWriterLane(conn) { c, _ ->
                                if (step.disableForeignKeys) {
                                    val violations = checkForeignKeys(c)
                                    if (violations.isNotEmpty()) {
                                        throw MigrationException(
                                            "PRAGMA foreign_key_check failed after migration v${step.version}: ${violations.joinToString("; ")}",
                                        )
                                    }
                                }
                                c.createStatement().use { it.execute("PRAGMA user_version = ${step.version}") }
                                try {
                                    c.commit()
                                    committed = true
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
                        } finally {
                            withContext(NonCancellable) {
                                tx.deactivateAndAwait()
                                activeLanes.runOnWriterLane(conn) { c, _ ->
                                    if (!committed) {
                                        runCatching { c.rollback() }
                                    }
                                    runCatching { c.autoCommit = true }
                                }
                            }
                        }
                    } finally {
                        if (step.disableForeignKeys) {
                            withContext(NonCancellable) {
                                activeLanes.runOnWriterLane(conn) { c, _ ->
                                    runCatching {
                                        c.createStatement().use { it.execute("PRAGMA foreign_keys = ON") }
                                    }
                                }
                            }
                        }
                    }
                }
                MigrationReport(initialVersion, currentVersion, applied)
            }
        } finally {
            if (inFlight.decrementAndGet() == 0 && _state.get() == DatabaseState.CLOSING) {
                drained.get()?.complete(Unit)
            }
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
        rejectWriteSqlInQuery(sql)
        return RawQuery(this, compileRawSql(sql, *params)) { it }
    }

    private fun rejectWriteSqlInQuery(sql: String) {
        var i = 0
        var parenDepth = 0
        var firstWord: String? = null
        val n = sql.length
        while (i < n) {
            i = skipWhitespaceAndComments(sql, i)
            if (i >= n) return
            val ch = sql[i]
            when {
                ch == '\'' || ch == '"' || ch == '`' -> i = skipQuotedSpan(sql, i)
                ch == '[' -> i = skipBracketedSpan(sql, i)
                ch == '(' -> {
                    parenDepth++
                    i++
                }
                ch == ')' -> {
                    if (parenDepth > 0) parenDepth--
                    i++
                }
                ch.isLetter() || ch == '_' -> {
                    val start = i
                    while (i < n && (sql[i].isLetterOrDigit() || sql[i] == '_')) i++
                    val word = sql.substring(start, i).uppercase()
                    if (firstWord == null) {
                        firstWord = word
                        if (word in WRITE_KEYWORDS) {
                            throw InvalidQueryException("Write SQL ('$word') is not allowed in db.query(); use db.execute()")
                        }
                        if (word == "PRAGMA") {
                            validateReadOnlyPragma(sql, i)
                            return
                        }
                        if (word == "EXPLAIN") {
                            var afterExplain = skipWhitespaceAndComments(sql, i)
                            val next = readUnquotedWord(sql, afterExplain)
                            if (next != null && next.first == "QUERY") {
                                val afterQuery = skipWhitespaceAndComments(sql, next.second)
                                val plan = readUnquotedWord(sql, afterQuery)
                                if (plan != null && plan.first == "PLAN") {
                                    afterExplain = skipWhitespaceAndComments(sql, plan.second)
                                }
                            }
                            val target = readUnquotedWord(sql, afterExplain)
                            if (target != null && target.first == "PRAGMA") {
                                validateReadOnlyPragma(sql, target.second)
                            }
                            return
                        }
                        if (word != "WITH") return
                    } else if (parenDepth == 0 && word in WRITE_KEYWORDS) {
                        if (word == "REPLACE" && isFunctionCallNext(sql, i)) continue
                        throw InvalidQueryException("Write SQL ('$word') is not allowed in db.query(); use db.execute()")
                    }
                }
                else -> i++
            }
        }
    }

    private fun validateReadOnlyPragma(sql: String, startIndex: Int) {
        val n = sql.length
        var i = skipWhitespaceAndComments(sql, startIndex)
        val (firstName, afterFirst) = readPragmaIdentifier(sql, i)
            ?: throw InvalidQueryException("Malformed or mutating PRAGMA is not allowed in db.query(); use db.execute()")
        i = skipWhitespaceAndComments(sql, afterFirst)
        val pragmaName = if (i < n && sql[i] == '.') {
            i = skipWhitespaceAndComments(sql, i + 1)
            val (secondName, afterSecond) = readPragmaIdentifier(sql, i)
                ?: throw InvalidQueryException("Malformed or mutating PRAGMA is not allowed in db.query(); use db.execute()")
            i = skipWhitespaceAndComments(sql, afterSecond)
            secondName
        } else {
            firstName
        }

        if (i >= n) {
            if (pragmaName in NON_READONLY_NOARG_PRAGMAS) {
                throw InvalidQueryException("Mutating PRAGMA ('$pragmaName') is not allowed in db.query(); use db.execute()")
            }
            return
        }

        if (sql[i] == ';') {
            val tail = skipWhitespaceAndComments(sql, i + 1)
            if (tail < n) {
                throw InvalidQueryException("Multiple statements are not allowed with PRAGMA in db.query()")
            }
            if (pragmaName in NON_READONLY_NOARG_PRAGMAS) {
                throw InvalidQueryException("Mutating PRAGMA ('$pragmaName') is not allowed in db.query(); use db.execute()")
            }
            return
        }

        if (sql[i] == '(') {
            if (pragmaName !in READONLY_ARG_PRAGMAS) {
                throw InvalidQueryException("Mutating or parameterized PRAGMA ('$pragmaName') is not allowed in db.query(); use db.execute()")
            }
            val afterParens = skipBalancedParens(sql, i)
                ?: throw InvalidQueryException("Malformed PRAGMA ('$pragmaName') is not allowed in db.query()")
            var tail = skipWhitespaceAndComments(sql, afterParens)
            if (tail < n && sql[tail] == ';') {
                tail = skipWhitespaceAndComments(sql, tail + 1)
            }
            if (tail < n) {
                throw InvalidQueryException("Mutating or malformed PRAGMA ('$pragmaName') is not allowed in db.query(); use db.execute()")
            }
            return
        }

        throw InvalidQueryException("Mutating PRAGMA ('$pragmaName') is not allowed in db.query(); use db.execute()")
    }

    private fun isFunctionCallNext(sql: String, index: Int): Boolean {
        val next = skipWhitespaceAndComments(sql, index)
        return next < sql.length && sql[next] == '('
    }

    private fun skipWhitespaceAndComments(sql: String, start: Int): Int {
        val n = sql.length
        var i = start
        while (i < n) {
            val ch = sql[i]
            when {
                ch.isWhitespace() -> i++
                ch == '-' && i + 1 < n && sql[i + 1] == '-' -> {
                    i += 2
                    while (i < n && sql[i] != '\n') i++
                }
                ch == '/' && i + 1 < n && sql[i + 1] == '*' -> {
                    i += 2
                    while (i + 1 < n && !(sql[i] == '*' && sql[i + 1] == '/')) i++
                    i = (i + 2).coerceAtMost(n)
                }
                else -> return i
            }
        }
        return i
    }

    private fun skipQuotedSpan(sql: String, start: Int): Int {
        val n = sql.length
        val quote = sql[start]
        var i = start + 1
        while (i < n) {
            if (sql[i] == quote) {
                i++
                if (i < n && sql[i] == quote) i++ else break
            } else {
                i++
            }
        }
        return i
    }

    private fun skipBracketedSpan(sql: String, start: Int): Int {
        val n = sql.length
        var i = start + 1
        while (i < n && sql[i] != ']') i++
        return if (i < n) i + 1 else n
    }

    private fun skipBalancedParens(sql: String, openParenIndex: Int): Int? {
        val n = sql.length
        var i = openParenIndex + 1
        var depth = 1
        while (i < n) {
            val ch = sql[i]
            when {
                ch.isWhitespace() -> i++
                ch == '-' && i + 1 < n && sql[i + 1] == '-' -> {
                    i += 2
                    while (i < n && sql[i] != '\n') i++
                }
                ch == '/' && i + 1 < n && sql[i + 1] == '*' -> {
                    i += 2
                    while (i + 1 < n && !(sql[i] == '*' && sql[i + 1] == '/')) i++
                    if (i + 1 >= n) return null
                    i += 2
                }
                ch == '\'' || ch == '"' || ch == '`' -> i = skipQuotedSpan(sql, i)
                ch == '[' -> i = skipBracketedSpan(sql, i)
                ch == '(' -> {
                    depth++
                    i++
                }
                ch == ')' -> {
                    depth--
                    i++
                    if (depth == 0) return i
                }
                else -> i++
            }
        }
        return null
    }

    private fun readUnquotedWord(sql: String, start: Int): Pair<String, Int>? {
        if (start >= sql.length || !(sql[start].isLetter() || sql[start] == '_')) return null
        var i = start
        while (i < sql.length && (sql[i].isLetterOrDigit() || sql[i] == '_')) i++
        return sql.substring(start, i).uppercase() to i
    }

    private fun readPragmaIdentifier(sql: String, start: Int): Pair<String, Int>? {
        val n = sql.length
        if (start >= n) return null
        val ch = sql[start]
        if (ch == '\'' || ch == '"' || ch == '`') {
            var i = start + 1
            val sb = StringBuilder()
            while (i < n) {
                val c = sql[i]
                if (c == ch) {
                    i++
                    if (i < n && sql[i] == ch) {
                        sb.append(ch)
                        i++
                    } else {
                        val name = sb.toString().uppercase()
                        return if (name.isEmpty()) null else name to i
                    }
                } else {
                    sb.append(c)
                    i++
                }
            }
            return null
        }
        if (ch == '[') {
            var i = start + 1
            while (i < n && sql[i] != ']') i++
            if (i >= n) return null
            val name = sql.substring(start + 1, i).uppercase()
            return if (name.isEmpty()) null else name to (i + 1)
        }
        return readUnquotedWord(sql, start)
    }

    suspend fun execute(sql: String, vararg params: Any?): Int {
        val compiled = compileRawSql(sql, *params)
        return runTracked(isWrite = true) { conn, stmtRef ->
            JdbcAdapter.executeUpdate(conn, compiled, config.execution.queryTimeout, stmtRef)
        }
    }

    internal suspend fun executeWriteStatement(statement: elydabs.query.Statement): Int {
        val compiled = dialect.compile(statement)
        return runTracked(isWrite = true) { conn, stmtRef ->
            JdbcAdapter.executeUpdate(conn, compiled, config.execution.queryTimeout, stmtRef)
        }
    }

    internal suspend fun executeWriteReturning(statement: elydabs.query.Statement, columns: List<Column<*>>): List<Row> {
        val compiled = dialect.compile(statement)
        return runTracked(isWrite = true) { conn, stmtRef ->
            JdbcAdapter.executeQueryTyped(conn, compiled, columns, config.execution.queryTimeout, stmtRef)
        }
    }

    internal suspend fun executeInsertGeneratedKey(statement: elydabs.query.Statement): Long? {
        if (!dialect.capabilities.supportsGeneratedKeys) {
            throw UnsupportedCapabilityException("Dialect does not support generated keys")
        }
        val compiled = dialect.compile(statement)
        return runTracked(isWrite = true) { conn, stmtRef ->
            JdbcAdapter.executeInsertReturningGeneratedKey(conn, compiled, config.execution.queryTimeout, stmtRef)
        }
    }

    internal suspend fun executeSelect(statement: SelectStatement): List<Row> {
        val compiled = dialect.compile(statement)
        return runTracked(isWrite = false) { conn, stmtRef ->
            JdbcAdapter.executeQueryTyped(conn, compiled, statement.projections, config.execution.queryTimeout, stmtRef)
        }
    }

    internal suspend fun executeRawQuery(compiled: CompiledStatement): List<RawRow> =
        runTracked(isWrite = false) { conn, stmtRef ->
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
    ): Flow<R> = flow {
        currentCoroutineContext().ensureActive()
        val existingTx = currentCoroutineContext()[TransactionContext]?.get(this@Database)
        if (existingTx != null) {
            if (!existingTx.isActive) {
                throw TransactionFailureException("Transaction is no longer active")
            }
            throw TransactionFailureException("asFlow() is not supported inside a transaction or readTransaction")
        }
        val activeLanes = requireOpenLanes()
        inFlight.incrementAndGet()
        try {
            if (_state.get() != DatabaseState.OPEN) {
                throw DatabaseClosedException("Database is ${_state.get()}")
            }
            val compiled = compile()
            activeLanes.withReaderConnection { conn ->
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
                var ps: java.sql.PreparedStatement? = null
                var rs: java.sql.ResultSet? = null
                try {
                    val opened = withContext(disp) {
                        if (enforceReadOnly) {
                            conn.createStatement().use { it.execute("PRAGMA query_only = ON") }
                            queryOnlyEnabled = true
                        }
                        JdbcAdapter.openStreamingQuery(conn, compiled, slot)
                    }
                    ps = opened.first
                    rs = opened.second
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val snapshot = withContext(disp) {
                            JdbcAdapter.fetchNextStreamingRow(rs, slot, materialize)
                        } ?: break
                        emit(mapper(snapshot))
                    }
                } finally {
                    cancelHandle.dispose()
                    activeLanes.unregisterActiveSlot(slot)
                    withContext(NonCancellable + disp) {
                        slot.detach()
                        runCatching { rs?.close() }
                        runCatching { ps?.close() }
                        if (queryOnlyEnabled) {
                            runCatching {
                                conn.createStatement().use { it.execute("PRAGMA query_only = OFF") }
                            }
                        }
                    }
                }
            }
        } finally {
            if (inFlight.decrementAndGet() == 0 && _state.get() == DatabaseState.CLOSING) {
                drained.get()?.complete(Unit)
            }
        }
    }

    internal suspend fun <R> runOnWriterForTest(block: (Connection, StatementCancelSlot) -> R): R =
        runTracked(isWrite = true, block = block)

    internal suspend fun <R> runOnReaderForTest(block: (Connection, StatementCancelSlot) -> R): R =
        runTracked(isWrite = false, block = block)

    private suspend fun <R> runTracked(
        isWrite: Boolean,
        block: (Connection, StatementCancelSlot) -> R,
    ): R {
        currentCoroutineContext().ensureActive()
        val activeTx = currentCoroutineContext()[TransactionContext]?.get(this)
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

    private fun requireOpenLanes(): ExecutionLanes {
        val cur = _state.get()
        if (cur != DatabaseState.OPEN) {
            throw DatabaseClosedException("Database is not open (state=$cur)")
        }
        return lanes ?: throw DatabaseClosedException("Database is closed")
    }

    companion object {
        private val WRITE_KEYWORDS = setOf(
            "INSERT", "UPDATE", "DELETE", "REPLACE", "CREATE", "DROP", "ALTER", "VACUUM", "REINDEX", "ATTACH", "DETACH",
        )
        private val READONLY_ARG_PRAGMAS = setOf(
            "TABLE_INFO",
            "TABLE_XINFO",
            "TABLE_LIST",
            "INDEX_LIST",
            "INDEX_INFO",
            "INDEX_XINFO",
            "FOREIGN_KEY_LIST",
            "FOREIGN_KEY_CHECK",
            "INTEGRITY_CHECK",
            "QUICK_CHECK",
        )
        private val NON_READONLY_NOARG_PRAGMAS = setOf(
            "WAL_CHECKPOINT",
            "INCREMENTAL_VACUUM",
            "OPTIMIZE",
            "SHRINK_MEMORY",
        )
    }
}
