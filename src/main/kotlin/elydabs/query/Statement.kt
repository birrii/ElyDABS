package elydabs.query

import elydabs.schema.Column
import elydabs.schema.SqlType
import elydabs.schema.Table

@DslMarker
annotation class ElyDabsDsl

data class DialectCapabilities(
    val supportsUpsert: Boolean,
    val supportsReturning: Boolean,
    val supportsGeneratedKeys: Boolean,
    val supportsTruncate: Boolean,
)

data class Assignment<T>(val column: Column<T>, val value: Expression<T>)

sealed interface Statement

data class CreateTableStatement(val table: Table, val ifNotExists: Boolean = true) : Statement
data class DropTableStatement(val table: Table, val ifExists: Boolean = true) : Statement
data class TruncateTableStatement(val table: Table) : Statement

data class InsertStatement(
    val table: Table,
    val assignments: List<Assignment<*>>,
    val orIgnore: Boolean = false,
    val returning: List<Column<*>> = emptyList(),
) : Statement

data class UpsertStatement(
    val table: Table,
    val assignments: List<Assignment<*>>,
    val conflictOn: List<Column<*>>,
    val onConflictUpdate: List<Assignment<*>>,
    val returning: List<Column<*>> = emptyList(),
) : Statement

data class BatchInsertStatement(
    val table: Table,
    val columns: List<Column<*>>,
    val rows: List<List<Expression<*>>>,
    val returning: List<Column<*>> = emptyList(),
) : Statement

data class SelectStatement(
    val table: Table,
    val columns: List<Column<*>>,
    val where: Predicate?,
    val orderBy: List<OrderBy>,
    val limit: Int?,
    val offset: Int? = null,
) : Statement

data class UpdateStatement(
    val table: Table,
    val assignments: List<Assignment<*>>,
    val where: Predicate?,
    val returning: List<Column<*>> = emptyList(),
) : Statement

data class DeleteStatement(
    val table: Table,
    val where: Predicate?,
    val returning: List<Column<*>> = emptyList(),
) : Statement

data class Binding<T>(val value: T, val type: SqlType<T>)
data class CompiledStatement(val sql: String, val bindings: List<Binding<*>>)

interface Dialect {
    val capabilities: DialectCapabilities
    fun compile(statement: Statement): CompiledStatement
    fun quote(identifier: String): String
}

private fun requireOwned(table: Table, column: Column<*>) {
    if (column.owner !== table) {
        throw InvalidQueryException("Column '${column.owner.tableName}.${column.name}' does not belong to table '${table.tableName}'")
    }
}

private fun validateReturning(table: Table, cols: Array<out Column<*>>): List<Column<*>> {
    if (cols.isEmpty()) throw InvalidQueryException("returning() requires at least one column")
    cols.forEach { requireOwned(table, it) }
    return cols.toList()
}

private fun validateExpression(table: Table, expr: Expression<*>) {
    when (expr) {
        is Column<*> -> requireOwned(table, expr)
        is Parameter<*> -> Unit
        is Arithmetic<*> -> {
            validateExpression(table, expr.left)
            validateExpression(table, expr.right)
        }
        is Comparison<*> -> {
            validateExpression(table, expr.left)
            validateExpression(table, expr.right)
        }
        is Logical -> {
            validateExpression(table, expr.left)
            validateExpression(table, expr.right)
        }
        is NullCheck -> validateExpression(table, expr.expr)
        is InList<*> -> requireOwned(table, expr.left)
        is Like -> requireOwned(table, expr.left)
        else -> throw InvalidQueryException("Unsupported expression node: ${expr::class.simpleName}")
    }
}

@ElyDabsDsl
class InsertBuilder internal constructor(private val table: Table) {
    internal val assignments = mutableListOf<Assignment<*>>()
    private var returningCols: List<Column<*>> = emptyList()

    operator fun <T> set(column: Column<T>, value: T) {
        requireOwned(table, column)
        assignments += Assignment(column, Parameter(value, column.type))
    }

    fun returning(vararg cols: Column<*>) {
        returningCols = validateReturning(table, cols)
    }

    internal fun build(orIgnore: Boolean = false): InsertStatement {
        if (assignments.isEmpty()) throw InvalidQueryException("Insert into '${table.tableName}' must assign at least one column")
        return InsertStatement(table, assignments.toList(), orIgnore = orIgnore, returning = returningCols)
    }
}

@ElyDabsDsl
class ConflictUpdateBuilder internal constructor(private val table: Table) {
    internal val assignments = mutableListOf<Assignment<*>>()

    operator fun <T> set(column: Column<T>, value: T) {
        requireOwned(table, column)
        assignments += Assignment(column, Parameter(value, column.type))
    }

    operator fun <T> set(column: Column<T>, expr: Expression<T>) {
        requireOwned(table, column)
        validateExpression(table, expr)
        assignments += Assignment(column, expr)
    }
}

@ElyDabsDsl
class UpsertBuilder internal constructor(
    private val table: Table,
    private val conflictOn: List<Column<*>>,
) {
    private val assignments = mutableListOf<Assignment<*>>()
    private var conflictUpdates: List<Assignment<*>> = emptyList()
    private var returningCols: List<Column<*>> = emptyList()

    operator fun <T> set(column: Column<T>, value: T) {
        requireOwned(table, column)
        assignments += Assignment(column, Parameter(value, column.type))
    }

    fun onConflictUpdate(block: ConflictUpdateBuilder.() -> Unit) {
        val builder = ConflictUpdateBuilder(table).apply(block)
        if (builder.assignments.isEmpty()) {
            throw InvalidQueryException("onConflictUpdate on '${table.tableName}' must assign at least one column")
        }
        conflictUpdates = builder.assignments.toList()
    }

    fun returning(vararg cols: Column<*>) {
        returningCols = validateReturning(table, cols)
    }

    internal fun build(): UpsertStatement {
        if (conflictOn.isEmpty()) throw InvalidQueryException("Upsert on '${table.tableName}' requires at least one conflictOn column")
        conflictOn.forEach { requireOwned(table, it) }
        if (assignments.isEmpty()) throw InvalidQueryException("Upsert into '${table.tableName}' must assign at least one column")
        if (conflictUpdates.isEmpty()) throw InvalidQueryException("Upsert on '${table.tableName}' requires onConflictUpdate")
        return UpsertStatement(table, assignments.toList(), conflictOn, conflictUpdates, returningCols)
    }
}

@ElyDabsDsl
class SelectBuilder internal constructor(private val table: Table) {
    private var selected: List<Column<*>>? = null
    private var predicate: Predicate? = null
    private val orders = mutableListOf<OrderBy>()
    private var limitValue: Int? = null
    private var offsetValue: Int? = null

    fun columns(vararg cols: Column<*>) {
        if (cols.isEmpty()) throw InvalidQueryException("Select columns cannot be empty")
        cols.forEach { requireOwned(table, it) }
        selected = cols.toList()
    }

    fun where(block: () -> Predicate) {
        val p = block()
        validateExpression(table, p)
        predicate = predicate?.let { it and p } ?: p
    }

    fun orderBy(vararg order: OrderBy) {
        order.forEach { requireOwned(table, it.column) }
        orders += order
    }

    fun limit(n: Int) {
        if (n < 0) throw InvalidQueryException("Limit must be non-negative: $n")
        limitValue = n
    }

    fun offset(n: Int) {
        if (n < 0) throw InvalidQueryException("Offset must be non-negative: $n")
        offsetValue = n
    }

    internal fun build(): SelectStatement {
        table.freeze()
        return SelectStatement(table, selected ?: table.columns, predicate, orders.toList(), limitValue, offsetValue)
    }
}

@ElyDabsDsl
class UpdateBuilder internal constructor(private val table: Table) {
    private val assignments = mutableListOf<Assignment<*>>()
    private var predicate: Predicate? = null
    private var returningCols: List<Column<*>> = emptyList()

    operator fun <T> set(column: Column<T>, value: T) {
        requireOwned(table, column)
        assignments += Assignment(column, Parameter(value, column.type))
    }

    operator fun <T> set(column: Column<T>, expr: Expression<T>) {
        requireOwned(table, column)
        validateExpression(table, expr)
        assignments += Assignment(column, expr)
    }

    fun where(block: () -> Predicate) {
        val p = block()
        validateExpression(table, p)
        predicate = predicate?.let { it and p } ?: p
    }

    fun returning(vararg cols: Column<*>) {
        returningCols = validateReturning(table, cols)
    }

    internal fun build(allowUnfiltered: Boolean): UpdateStatement {
        if (assignments.isEmpty()) throw InvalidQueryException("Update on '${table.tableName}' must assign at least one column")
        if (!allowUnfiltered && predicate == null) {
            throw InvalidQueryException("Update on '${table.tableName}' requires a where predicate; use updateAll for full-table update")
        }
        return UpdateStatement(table, assignments.toList(), predicate, returningCols)
    }
}

@ElyDabsDsl
class DeleteBuilder internal constructor(private val table: Table) {
    private var predicate: Predicate? = null
    private var returningCols: List<Column<*>> = emptyList()

    fun where(block: () -> Predicate) {
        val p = block()
        validateExpression(table, p)
        predicate = predicate?.let { it and p } ?: p
    }

    fun returning(vararg cols: Column<*>) {
        returningCols = validateReturning(table, cols)
    }

    internal fun build(allowUnfiltered: Boolean): DeleteStatement {
        if (!allowUnfiltered && predicate == null) {
            throw InvalidQueryException("Delete on '${table.tableName}' requires a where predicate; use deleteAll for full-table delete")
        }
        return DeleteStatement(table, predicate, returningCols)
    }
}

fun buildInsert(table: Table, block: InsertBuilder.() -> Unit): InsertStatement {
    table.freeze()
    return InsertBuilder(table).apply(block).build(orIgnore = false)
}

fun buildInsertOrIgnore(table: Table, block: InsertBuilder.() -> Unit): InsertStatement {
    table.freeze()
    return InsertBuilder(table).apply(block).build(orIgnore = true)
}

fun buildUpsert(table: Table, vararg conflictOn: Column<*>, block: UpsertBuilder.() -> Unit): UpsertStatement {
    table.freeze()
    return UpsertBuilder(table, conflictOn.toList()).apply(block).build()
}

fun <E> buildInsertAll(
    table: Table,
    items: Iterable<E>,
    returning: List<Column<*>> = emptyList(),
    block: InsertBuilder.(E) -> Unit,
): BatchInsertStatement {
    table.freeze()
    returning.forEach { requireOwned(table, it) }
    val itemList = items.toList()
    if (itemList.isEmpty()) throw InvalidQueryException("insertAll into '${table.tableName}' requires at least one item")

    var expectedColumns: List<Column<*>>? = null
    val rows = mutableListOf<List<Expression<*>>>()
    for (item in itemList) {
        val builder = InsertBuilder(table).apply { block(item) }
        if (builder.assignments.isEmpty()) {
            throw InvalidQueryException("insertAll row into '${table.tableName}' must assign at least one column")
        }
        val cols = builder.assignments.map { it.column }
        if (expectedColumns == null) {
            expectedColumns = cols
        } else if (cols != expectedColumns) {
            throw InvalidQueryException(
                "insertAll rows for '${table.tableName}' must assign identical columns in the same order: expected ${expectedColumns.map { it.name }}, got ${cols.map { it.name }}",
            )
        }
        rows += builder.assignments.map { it.value }
    }
    return BatchInsertStatement(table, expectedColumns!!, rows, returning)
}

fun buildSelect(table: Table, block: SelectBuilder.() -> Unit = {}): SelectStatement {
    table.freeze()
    return SelectBuilder(table).apply(block).build()
}

fun buildUpdate(table: Table, allowUnfiltered: Boolean = false, block: UpdateBuilder.() -> Unit): UpdateStatement {
    table.freeze()
    return UpdateBuilder(table).apply(block).build(allowUnfiltered)
}

fun buildUpdateAll(table: Table, block: UpdateBuilder.() -> Unit): UpdateStatement =
    buildUpdate(table, allowUnfiltered = true, block)

fun buildDelete(table: Table, allowUnfiltered: Boolean = false, block: DeleteBuilder.() -> Unit): DeleteStatement {
    table.freeze()
    return DeleteBuilder(table).apply(block).build(allowUnfiltered)
}

fun buildDeleteAll(table: Table, block: DeleteBuilder.() -> Unit = {}): DeleteStatement =
    buildDelete(table, allowUnfiltered = true, block)
