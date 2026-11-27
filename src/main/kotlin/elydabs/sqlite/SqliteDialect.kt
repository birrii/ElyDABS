package elydabs.sqlite

import elydabs.query.Arithmetic
import elydabs.query.Binding
import elydabs.query.Comparison
import elydabs.query.CompiledStatement
import elydabs.query.CreateTableStatement
import elydabs.query.DeleteStatement
import elydabs.query.Dialect
import elydabs.query.Expression
import elydabs.query.InList
import elydabs.query.InsertStatement
import elydabs.query.InvalidQueryException
import elydabs.query.Like
import elydabs.query.Logical
import elydabs.query.NullCheck
import elydabs.query.Parameter
import elydabs.query.SelectStatement
import elydabs.query.Statement
import elydabs.query.UpdateStatement
import elydabs.schema.BlobSqlType
import elydabs.schema.BooleanSqlType
import elydabs.schema.Column
import elydabs.schema.DoubleSqlType
import elydabs.schema.InstantSqlType
import elydabs.schema.IntSqlType
import elydabs.schema.LongSqlType
import elydabs.schema.NullableSqlType
import elydabs.schema.SchemaException
import elydabs.schema.SqlType
import elydabs.schema.StringSqlType
import elydabs.schema.UuidSqlType

object SqliteDialect : Dialect {

    override fun quote(identifier: String): String {
        if (identifier.isBlank() || identifier.indexOf('\u0000') >= 0) {
            throw SchemaException("Invalid SQL identifier: '$identifier'")
        }
        return "\"${identifier.replace("\"", "\"\"")}\""
    }

    override fun compile(statement: Statement): CompiledStatement = when (statement) {
        is CreateTableStatement -> compileCreateTable(statement)
        is InsertStatement -> compileInsert(statement)
        is SelectStatement -> compileSelect(statement)
        is UpdateStatement -> compileUpdate(statement)
        is DeleteStatement -> compileDelete(statement)
    }

    private fun compileCreateTable(stmt: CreateTableStatement): CompiledStatement {
        stmt.table.freeze()
        val parts = mutableListOf<String>()
        for (col in stmt.table.columns) {
            val sb = StringBuilder()
            sb.append(quote(col.name)).append(' ').append(sqliteTypeName(col.type))
            if (!col.nullable) sb.append(" NOT NULL")
            if (col.hasDefault) sb.append(" DEFAULT ").append(formatDefaultLiteral(col))
            parts += sb.toString()
        }
        stmt.table.effectivePrimaryKey?.let { pk ->
            parts += "PRIMARY KEY (${pk.columns.joinToString(", ") { quote(it.name) }})"
        }
        val ifNotExists = if (stmt.ifNotExists) "IF NOT EXISTS " else ""
        return CompiledStatement(
            sql = "CREATE TABLE $ifNotExists${quote(stmt.table.tableName)} (${parts.joinToString(", ")})",
            bindings = emptyList(),
        )
    }

    private fun compileInsert(stmt: InsertStatement): CompiledStatement {
        val bindings = mutableListOf<Binding<*>>()
        val cols = stmt.assignments.joinToString(", ") { quote(it.column.name) }
        val vals = stmt.assignments.joinToString(", ") { renderExpr(it.value, bindings) }
        return CompiledStatement(
            sql = "INSERT INTO ${quote(stmt.table.tableName)} ($cols) VALUES ($vals)",
            bindings = bindings,
        )
    }

    private fun compileSelect(stmt: SelectStatement): CompiledStatement {
        val bindings = mutableListOf<Binding<*>>()
        val sb = StringBuilder("SELECT ")
        sb.append(stmt.columns.joinToString(", ") { qualified(it) })
        sb.append(" FROM ").append(quote(stmt.table.tableName))
        stmt.where?.let { sb.append(" WHERE ").append(renderExpr(it, bindings)) }
        if (stmt.orderBy.isNotEmpty()) {
            sb.append(" ORDER BY ")
            sb.append(stmt.orderBy.joinToString(", ") { "${qualified(it.column)} ${if (it.ascending) "ASC" else "DESC"}" })
        }
        stmt.limit?.let { sb.append(" LIMIT ").append(it) }
        return CompiledStatement(sb.toString(), bindings)
    }

    private fun compileUpdate(stmt: UpdateStatement): CompiledStatement {
        val bindings = mutableListOf<Binding<*>>()
        val sets = stmt.assignments.joinToString(", ") { "${quote(it.column.name)} = ${renderExpr(it.value, bindings)}" }
        val sb = StringBuilder("UPDATE ").append(quote(stmt.table.tableName)).append(" SET ").append(sets)
        stmt.where?.let { sb.append(" WHERE ").append(renderExpr(it, bindings)) }
        return CompiledStatement(sb.toString(), bindings)
    }

    private fun compileDelete(stmt: DeleteStatement): CompiledStatement {
        val bindings = mutableListOf<Binding<*>>()
        val sb = StringBuilder("DELETE FROM ").append(quote(stmt.table.tableName))
        stmt.where?.let { sb.append(" WHERE ").append(renderExpr(it, bindings)) }
        return CompiledStatement(sb.toString(), bindings)
    }

    private fun renderExpr(expr: Expression<*>, bindings: MutableList<Binding<*>>): String = when (expr) {
        is Column<*> -> qualified(expr)
        is Parameter<*> -> {
            @Suppress("UNCHECKED_CAST")
            bindings += Binding(expr.value, expr.type as SqlType<Any?>)
            "?"
        }
        is Arithmetic<*> -> "(${renderExpr(expr.left, bindings)} ${expr.op.sql} ${renderExpr(expr.right, bindings)})"
        is Comparison<*> -> "(${renderExpr(expr.left, bindings)} ${expr.op.sql} ${renderExpr(expr.right, bindings)})"
        is Logical -> "(${renderExpr(expr.left, bindings)} ${expr.op.sql} ${renderExpr(expr.right, bindings)})"
        is NullCheck -> "(${renderExpr(expr.expr, bindings)} ${if (expr.negated) "IS NOT NULL" else "IS NULL"})"
        is InList<*> -> {
            if (expr.values.isEmpty()) {
                "(1 = 0)"
            } else {
                @Suppress("UNCHECKED_CAST")
                val type = expr.left.type as SqlType<Any?>
                val placeholders = expr.values.joinToString(", ") { v ->
                    bindings += Binding(v, type)
                    "?"
                }
                "(${qualified(expr.left)} IN ($placeholders))"
            }
        }
        is Like -> {
            bindings += Binding(expr.pattern, StringSqlType())
            "(${qualified(expr.left)} LIKE ?)"
        }
        else -> throw InvalidQueryException("Unsupported expression node: ${expr::class.simpleName}")
    }

    private fun qualified(column: Column<*>): String = "${quote(column.owner.tableName)}.${quote(column.name)}"

    private fun sqliteTypeName(type: SqlType<*>): String = when (type) {
        is NullableSqlType<*> -> sqliteTypeName(type.inner)
        IntSqlType, LongSqlType, BooleanSqlType, InstantSqlType -> "INTEGER"
        DoubleSqlType -> "REAL"
        is StringSqlType, UuidSqlType -> "TEXT"
        BlobSqlType -> "BLOB"
        else -> throw SchemaException("Unsupported SqlType for SQLite: ${type::class.simpleName}")
    }

    private fun <T> formatDefaultLiteral(col: Column<T>): String {
        @Suppress("UNCHECKED_CAST")
        val raw = col.type.toRaw(col.defaultValue as T)
        return when (raw) {
            null -> "NULL"
            is Int, is Long, is Double -> raw.toString()
            is String -> "'${raw.replace("'", "''")}'"
            else -> throw SchemaException("Unsupported default literal type for column '${col.name}': ${raw::class.simpleName}")
        }
    }
}
