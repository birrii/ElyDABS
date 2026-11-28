package elydabs.sqlite

import elydabs.query.Aggregate
import elydabs.query.AliasedProjection
import elydabs.query.Arithmetic
import elydabs.query.BatchInsertStatement
import elydabs.query.Binding
import elydabs.query.Comparison
import elydabs.query.CompiledStatement
import elydabs.query.CreateTableStatement
import elydabs.query.DeleteStatement
import elydabs.query.Dialect
import elydabs.query.DialectCapabilities
import elydabs.query.DropTableStatement
import elydabs.query.Expression
import elydabs.query.InList
import elydabs.query.InsertStatement
import elydabs.query.InvalidQueryException
import elydabs.query.Like
import elydabs.query.Logical
import elydabs.query.NullCheck
import elydabs.query.Parameter
import elydabs.query.Projection
import elydabs.query.SelectStatement
import elydabs.query.Statement
import elydabs.query.TruncateTableStatement
import elydabs.query.UnsupportedCapabilityException
import elydabs.query.UpdateStatement
import elydabs.query.UpsertStatement
import elydabs.schema.BigDecimalSqlType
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
import elydabs.schema.UuidBinarySqlType
import elydabs.schema.UuidSqlType

data class SqliteVersion(val major: Int, val minor: Int, val patch: Int) : Comparable<SqliteVersion> {
    override fun compareTo(other: SqliteVersion): Int =
        compareValuesBy(this, other, SqliteVersion::major, SqliteVersion::minor, SqliteVersion::patch)

    override fun toString(): String = "$major.$minor.$patch"

    companion object {
        val UPSERT_MIN = SqliteVersion(3, 24, 0)
        val RETURNING_MIN = SqliteVersion(3, 35, 0)

        fun parse(raw: String): SqliteVersion {
            val parts = raw.trim().split('.')
            require(parts.size >= 3) { "Invalid SQLite version string: '$raw'" }
            return SqliteVersion(parts[0].toInt(), parts[1].toInt(), parts[2].takeWhile { it.isDigit() }.toInt())
        }
    }
}

open class SqliteDialect(
    val sqliteVersion: SqliteVersion = SqliteVersion(3, 54, 1),
) : Dialect {

    override val capabilities: DialectCapabilities = DialectCapabilities(
        supportsUpsert = sqliteVersion >= SqliteVersion.UPSERT_MIN,
        supportsReturning = sqliteVersion >= SqliteVersion.RETURNING_MIN,
        supportsGeneratedKeys = true,
        supportsTruncate = false,
    )

    override fun quote(identifier: String): String {
        if (identifier.isBlank() || identifier.indexOf('\u0000') >= 0) {
            throw SchemaException("Invalid SQL identifier: '$identifier'")
        }
        return "\"${identifier.replace("\"", "\"\"")}\""
    }

    override fun compile(statement: Statement): CompiledStatement = when (statement) {
        is CreateTableStatement -> compileCreateTable(statement)
        is DropTableStatement -> compileDropTable(statement)
        is TruncateTableStatement -> throw UnsupportedCapabilityException(
            "SQLite does not support TRUNCATE TABLE; use explicit deleteAll() on '${statement.table.tableName}'",
        )
        is InsertStatement -> compileInsert(statement)
        is UpsertStatement -> compileUpsert(statement)
        is BatchInsertStatement -> compileBatchInsert(statement)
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
            maxLengthOf(col.type)?.let { maxLen ->
                sb.append(" CHECK (length(").append(quote(col.name)).append(") <= ").append(maxLen).append(')')
            }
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

    private fun compileDropTable(stmt: DropTableStatement): CompiledStatement {
        stmt.table.freeze()
        val ifExists = if (stmt.ifExists) "IF EXISTS " else ""
        return CompiledStatement("DROP TABLE $ifExists${quote(stmt.table.tableName)}", emptyList())
    }

    private fun compileInsert(stmt: InsertStatement): CompiledStatement {
        val bindings = mutableListOf<Binding<*>>()
        val cols = stmt.assignments.joinToString(", ") { quote(it.column.name) }
        val vals = stmt.assignments.joinToString(", ") { renderExpr(it.value, bindings) }
        val orIgnore = if (stmt.orIgnore) "OR IGNORE " else ""
        val sb = StringBuilder("INSERT ${orIgnore}INTO ${quote(stmt.table.tableName)} ($cols) VALUES ($vals)")
        appendReturning(sb, stmt.returning)
        return CompiledStatement(sb.toString(), bindings)
    }

    private fun compileUpsert(stmt: UpsertStatement): CompiledStatement {
        if (!capabilities.supportsUpsert) {
            throw UnsupportedCapabilityException("UPSERT requires SQLite >= ${SqliteVersion.UPSERT_MIN}, current: $sqliteVersion")
        }
        val bindings = mutableListOf<Binding<*>>()
        val cols = stmt.assignments.joinToString(", ") { quote(it.column.name) }
        val vals = stmt.assignments.joinToString(", ") { renderExpr(it.value, bindings) }
        val conflictCols = stmt.conflictOn.joinToString(", ") { quote(it.name) }
        val updates = stmt.onConflictUpdate.joinToString(", ") { "${quote(it.column.name)} = ${renderExpr(it.value, bindings)}" }
        val sb = StringBuilder(
            "INSERT INTO ${quote(stmt.table.tableName)} ($cols) VALUES ($vals) ON CONFLICT ($conflictCols) DO UPDATE SET $updates",
        )
        appendReturning(sb, stmt.returning)
        return CompiledStatement(sb.toString(), bindings)
    }

    private fun compileBatchInsert(stmt: BatchInsertStatement): CompiledStatement {
        val bindings = mutableListOf<Binding<*>>()
        val cols = stmt.columns.joinToString(", ") { quote(it.name) }
        val valueTuples = stmt.rows.joinToString(", ") { row ->
            "(${row.joinToString(", ") { renderExpr(it, bindings) }})"
        }
        val sb = StringBuilder("INSERT INTO ${quote(stmt.table.tableName)} ($cols) VALUES $valueTuples")
        appendReturning(sb, stmt.returning)
        return CompiledStatement(sb.toString(), bindings)
    }

    private fun compileSelect(stmt: SelectStatement): CompiledStatement {
        val bindings = mutableListOf<Binding<*>>()
        val sb = StringBuilder("SELECT ")
        sb.append(stmt.projections.joinToString(", ") { renderProjection(it) })
        sb.append(" FROM ").append(quote(stmt.table.tableName))
        stmt.join?.let { j ->
            sb.append(' ').append(j.type.sql).append(' ').append(quote(j.table.tableName))
                .append(" ON ").append(renderExpr(j.on, bindings))
        }
        stmt.where?.let { sb.append(" WHERE ").append(renderExpr(it, bindings)) }
        if (stmt.groupBy.isNotEmpty()) {
            sb.append(" GROUP BY ").append(stmt.groupBy.joinToString(", ") { qualified(it) })
        }
        if (stmt.orderBy.isNotEmpty()) {
            sb.append(" ORDER BY ")
            sb.append(
                stmt.orderBy.joinToString(", ") {
                    "${renderOrderExpr(it.expression)} ${if (it.ascending) "ASC" else "DESC"}"
                },
            )
        }
        when {
            stmt.limit != null && stmt.offset != null -> sb.append(" LIMIT ").append(stmt.limit).append(" OFFSET ").append(stmt.offset)
            stmt.limit != null -> sb.append(" LIMIT ").append(stmt.limit)
            stmt.offset != null -> sb.append(" LIMIT -1 OFFSET ").append(stmt.offset)
        }
        return CompiledStatement(sb.toString(), bindings)
    }

    private fun renderProjection(projection: Projection<*>): String = when (projection) {
        is Column<*> -> qualified(projection)
        is Aggregate<*> -> {
            val arg = projection.column?.let { qualified(it) } ?: "*"
            "${projection.function.sql}($arg)"
        }
        is AliasedProjection<*> -> "${renderProjection(projection.target)} AS ${quote(projection.alias)}"
        else -> throw InvalidQueryException("Unsupported projection node: ${projection::class.simpleName}")
    }

    private fun renderOrderExpr(projection: Projection<*>): String = when (projection) {
        is AliasedProjection<*> -> quote(projection.alias)
        else -> renderProjection(projection)
    }

    private fun compileUpdate(stmt: UpdateStatement): CompiledStatement {
        val bindings = mutableListOf<Binding<*>>()
        val sets = stmt.assignments.joinToString(", ") { "${quote(it.column.name)} = ${renderExpr(it.value, bindings)}" }
        val sb = StringBuilder("UPDATE ").append(quote(stmt.table.tableName)).append(" SET ").append(sets)
        stmt.where?.let { sb.append(" WHERE ").append(renderExpr(it, bindings)) }
        appendReturning(sb, stmt.returning)
        return CompiledStatement(sb.toString(), bindings)
    }

    private fun compileDelete(stmt: DeleteStatement): CompiledStatement {
        val bindings = mutableListOf<Binding<*>>()
        val sb = StringBuilder("DELETE FROM ").append(quote(stmt.table.tableName))
        stmt.where?.let { sb.append(" WHERE ").append(renderExpr(it, bindings)) }
        appendReturning(sb, stmt.returning)
        return CompiledStatement(sb.toString(), bindings)
    }

    private fun appendReturning(sb: StringBuilder, returning: List<Column<*>>) {
        if (returning.isEmpty()) return
        if (!capabilities.supportsReturning) {
            throw UnsupportedCapabilityException("RETURNING requires SQLite >= ${SqliteVersion.RETURNING_MIN}, current: $sqliteVersion")
        }
        sb.append(" RETURNING ").append(returning.joinToString(", ") { qualified(it) })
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

    private fun maxLengthOf(type: SqlType<*>): Int? = when (type) {
        is NullableSqlType<*> -> maxLengthOf(type.inner)
        is elydabs.schema.MappedSqlType<*, *> -> maxLengthOf(type.base)
        is StringSqlType -> type.maxLength
        else -> null
    }

    private fun sqliteTypeName(type: SqlType<*>): String {
        val raw = type.sqlTypeName.trim().uppercase()
        if (raw !in ALLOWED_SQLITE_TYPE_NAMES) {
            throw SchemaException("Unsupported SQLite column type '${type.sqlTypeName}' from ${type::class.simpleName}; allowed: $ALLOWED_SQLITE_TYPE_NAMES")
        }
        return raw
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

    companion object : SqliteDialect() {
        private val ALLOWED_SQLITE_TYPE_NAMES = setOf("INTEGER", "REAL", "TEXT", "BLOB", "NUMERIC")
        fun forVersion(version: SqliteVersion): SqliteDialect = SqliteDialect(version)
    }
}
