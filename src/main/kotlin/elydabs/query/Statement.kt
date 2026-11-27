package elydabs.query

import elydabs.schema.Column
import elydabs.schema.SqlType
import elydabs.schema.Table

@DslMarker
annotation class ElyDabsDsl

class InvalidQueryException(message: String) : RuntimeException(message)

data class Assignment<T>(val column: Column<T>, val value: Expression<T>)

sealed interface Statement

data class CreateTableStatement(val table: Table, val ifNotExists: Boolean = true) : Statement
data class InsertStatement(val table: Table, val assignments: List<Assignment<*>>) : Statement
data class SelectStatement(
    val table: Table,
    val columns: List<Column<*>>,
    val where: Predicate?,
    val orderBy: List<OrderBy>,
    val limit: Int?,
) : Statement

data class UpdateStatement(
    val table: Table,
    val assignments: List<Assignment<*>>,
    val where: Predicate?,
) : Statement

data class DeleteStatement(val table: Table, val where: Predicate?) : Statement

data class Binding<T>(val value: T, val type: SqlType<T>)
data class CompiledStatement(val sql: String, val bindings: List<Binding<*>>)

interface Dialect {
    fun compile(statement: Statement): CompiledStatement
    fun quote(identifier: String): String
}

private fun requireOwned(table: Table, column: Column<*>) {
    if (column.owner !== table) {
        throw InvalidQueryException("Column '${column.owner.tableName}.${column.name}' does not belong to table '${table.tableName}'")
    }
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
    private val assignments = mutableListOf<Assignment<*>>()

    operator fun <T> set(column: Column<T>, value: T) {
        requireOwned(table, column)
        assignments += Assignment(column, Parameter(value, column.type))
    }

    internal fun build(): InsertStatement {
        if (assignments.isEmpty()) throw InvalidQueryException("Insert into '${table.tableName}' must assign at least one column")
        return InsertStatement(table, assignments.toList())
    }
}

@ElyDabsDsl
class SelectBuilder internal constructor(private val table: Table) {
    private var selected: List<Column<*>>? = null
    private var predicate: Predicate? = null
    private val orders = mutableListOf<OrderBy>()
    private var limitValue: Int? = null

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

    internal fun build(): SelectStatement {
        table.freeze()
        return SelectStatement(table, selected ?: table.columns, predicate, orders.toList(), limitValue)
    }
}

@ElyDabsDsl
class UpdateBuilder internal constructor(private val table: Table) {
    private val assignments = mutableListOf<Assignment<*>>()
    private var predicate: Predicate? = null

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

    internal fun build(allowUnfiltered: Boolean): UpdateStatement {
        if (assignments.isEmpty()) throw InvalidQueryException("Update on '${table.tableName}' must assign at least one column")
        if (!allowUnfiltered && predicate == null) {
            throw InvalidQueryException("Update on '${table.tableName}' requires a where predicate; use updateAll for full-table update")
        }
        return UpdateStatement(table, assignments.toList(), predicate)
    }
}

@ElyDabsDsl
class DeleteBuilder internal constructor(private val table: Table) {
    private var predicate: Predicate? = null

    fun where(block: () -> Predicate) {
        val p = block()
        validateExpression(table, p)
        predicate = predicate?.let { it and p } ?: p
    }

    internal fun build(allowUnfiltered: Boolean): DeleteStatement {
        if (!allowUnfiltered && predicate == null) {
            throw InvalidQueryException("Delete on '${table.tableName}' requires a where predicate; use deleteAll for full-table delete")
        }
        return DeleteStatement(table, predicate)
    }
}

fun buildInsert(table: Table, block: InsertBuilder.() -> Unit): InsertStatement {
    table.freeze()
    return InsertBuilder(table).apply(block).build()
}

fun buildSelect(table: Table, block: SelectBuilder.() -> Unit = {}): SelectStatement {
    table.freeze()
    return SelectBuilder(table).apply(block).build()
}

fun buildUpdate(table: Table, allowUnfiltered: Boolean = false, block: UpdateBuilder.() -> Unit): UpdateStatement {
    table.freeze()
    return UpdateBuilder(table).apply(block).build(allowUnfiltered)
}

fun buildDelete(table: Table, allowUnfiltered: Boolean = false, block: DeleteBuilder.() -> Unit): DeleteStatement {
    table.freeze()
    return DeleteBuilder(table).apply(block).build(allowUnfiltered)
}
