package elydabs.jdbc

import elydabs.query.Binding
import elydabs.query.CompiledStatement
import elydabs.query.CreateTableStatement
import elydabs.query.DeleteBuilder
import elydabs.query.Dialect
import elydabs.query.InsertBuilder
import elydabs.query.SelectBuilder
import elydabs.query.SelectStatement
import elydabs.query.UpdateBuilder
import elydabs.query.buildDelete
import elydabs.query.buildInsert
import elydabs.query.buildSelect
import elydabs.query.buildUpdate
import elydabs.query.compileRawSql
import elydabs.schema.BigDecimalSqlType
import elydabs.schema.BlobSqlType
import elydabs.schema.BooleanSqlType
import elydabs.schema.Column
import elydabs.schema.DoubleSqlType
import elydabs.schema.InstantSqlType
import elydabs.schema.IntSqlType
import elydabs.schema.LongSqlType
import elydabs.schema.SqlType
import elydabs.schema.StringSqlType
import elydabs.schema.Table
import elydabs.schema.UuidSqlType
import elydabs.sqlite.SqliteDialect
import java.math.BigDecimal
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.Types
import java.time.Instant
import java.util.UUID

class MissingColumnException(message: String) : RuntimeException(message)

class RawRow internal constructor(private val values: Map<String, Any?>) {
    private fun raw(name: String): Any? {
        if (!values.containsKey(name)) throw MissingColumnException("Column '$name' was not present in result")
        return values[name]
    }

    fun int(name: String): Int = IntSqlType.fromRaw(raw(name))
    fun intOrNull(name: String): Int? = raw(name)?.let(IntSqlType::fromRaw)
    fun long(name: String): Long = LongSqlType.fromRaw(raw(name))
    fun longOrNull(name: String): Long? = raw(name)?.let(LongSqlType::fromRaw)
    fun double(name: String): Double = DoubleSqlType.fromRaw(raw(name))
    fun doubleOrNull(name: String): Double? = raw(name)?.let(DoubleSqlType::fromRaw)
    fun boolean(name: String): Boolean = BooleanSqlType.fromRaw(raw(name))
    fun booleanOrNull(name: String): Boolean? = raw(name)?.let(BooleanSqlType::fromRaw)
    fun string(name: String): String = StringSqlType().fromRaw(raw(name))
    fun stringOrNull(name: String): String? = raw(name)?.let(StringSqlType()::fromRaw)
    fun uuid(name: String): UUID = UuidSqlType.fromRaw(raw(name))
    fun uuidOrNull(name: String): UUID? = raw(name)?.let(UuidSqlType::fromRaw)
    fun instant(name: String): Instant = InstantSqlType.fromRaw(raw(name))
    fun instantOrNull(name: String): Instant? = raw(name)?.let(InstantSqlType::fromRaw)
    fun blob(name: String): ByteArray = BlobSqlType.fromRaw(raw(name))
    fun blobOrNull(name: String): ByteArray? = raw(name)?.let(BlobSqlType::fromRaw)
    fun bigDecimal(name: String, scale: Int = 2): BigDecimal = BigDecimalSqlType(scale).fromRaw(raw(name))
    fun bigDecimalOrNull(name: String, scale: Int = 2): BigDecimal? = raw(name)?.let(BigDecimalSqlType(scale)::fromRaw)
}

class SpikeRawQuery<R> internal constructor(
    private val db: SpikeDatabase,
    private val compiled: CompiledStatement,
    private val mapper: (RawRow) -> R,
) {
    fun <U> map(transform: (R) -> U): SpikeRawQuery<U> =
        SpikeRawQuery(db, compiled) { row -> transform(mapper(row)) }

    fun toList(): List<R> = db.queryRawRows(compiled).map(mapper)

    fun firstOrNull(): R? = toList().firstOrNull()
}

class Row internal constructor(private val values: Map<Column<*>, Any?>) {
    @Suppress("UNCHECKED_CAST")
    operator fun <T> get(column: Column<T>): T {
        if (!values.containsKey(column)) {
            throw MissingColumnException("Column '${column.owner.tableName}.${column.name}' was not selected")
        }
        return values[column] as T
    }
}

class SpikeQuery<R> internal constructor(
    private val db: SpikeDatabase,
    private val statement: SelectStatement,
    private val mapper: (Row) -> R,
) {
    fun compile(): CompiledStatement = db.dialect.compile(statement)

    fun <U> map(transform: (R) -> U): SpikeQuery<U> =
        SpikeQuery(db, statement) { row -> transform(mapper(row)) }

    fun toList(): List<R> = db.queryRows(statement).map(mapper)

    fun firstOrNull(): R? = db.queryRows(statement.copy(limit = 1)).firstOrNull()?.let(mapper)
}

class BoundTable<T : Table> internal constructor(
    private val db: SpikeDatabase,
    val table: T,
) {
    fun createIfAbsent() {
        db.execute(db.dialect.compile(CreateTableStatement(table, ifNotExists = true)))
    }

    fun insert(block: InsertBuilder.() -> Unit): Int =
        db.execute(db.dialect.compile(buildInsert(table, block)))

    fun select(block: SelectBuilder.() -> Unit = {}): SpikeQuery<Row> =
        SpikeQuery(db, buildSelect(table, block)) { it }

    fun update(block: UpdateBuilder.() -> Unit): Int =
        db.execute(db.dialect.compile(buildUpdate(table, allowUnfiltered = false, block)))

    fun delete(block: DeleteBuilder.() -> Unit): Int =
        db.execute(db.dialect.compile(buildDelete(table, allowUnfiltered = false, block)))
}

// shortcut: single blocking JDBC connection for Phase 0 spike; replace with coroutine writer/reader lanes in Phase 2
class SpikeDatabase private constructor(
    private val connection: Connection,
    val dialect: Dialect,
) : AutoCloseable {

    fun <T : Table> table(table: T): BoundTable<T> {
        table.freeze()
        return BoundTable(this, table)
    }

    fun query(sql: String, vararg params: Any?): SpikeRawQuery<RawRow> =
        SpikeRawQuery(this, compileRawSql(sql, *params)) { it }

    fun execute(sql: String, vararg params: Any?): Int =
        execute(compileRawSql(sql, *params))

    internal fun execute(compiled: CompiledStatement): Int =
        connection.prepareStatement(compiled.sql).use { ps ->
            bindAll(ps, compiled.bindings)
            ps.executeUpdate()
        }

    internal fun queryRawRows(compiled: CompiledStatement): List<RawRow> =
        connection.prepareStatement(compiled.sql).use { ps ->
            bindAll(ps, compiled.bindings)
            ps.executeQuery().use { rs ->
                val meta = rs.metaData
                val colCount = meta.columnCount
                val rows = mutableListOf<RawRow>()
                while (rs.next()) {
                    val map = LinkedHashMap<String, Any?>(colCount)
                    for (i in 1..colCount) {
                        map[meta.getColumnLabel(i)] = rs.getObject(i)
                    }
                    rows += RawRow(map)
                }
                rows
            }
        }

    internal fun queryRows(statement: SelectStatement): List<Row> {
        val compiled = dialect.compile(statement)
        return connection.prepareStatement(compiled.sql).use { ps ->
            bindAll(ps, compiled.bindings)
            ps.executeQuery().use { rs ->
                val rows = mutableListOf<Row>()
                while (rs.next()) {
                    val map = LinkedHashMap<Column<*>, Any?>(statement.columns.size)
                    statement.columns.forEachIndexed { idx, col ->
                        val raw = rs.getObject(idx + 1)
                        map[col] = col.type.fromRaw(raw)
                    }
                    rows += Row(map)
                }
                rows
            }
        }
    }

    private fun bindAll(ps: PreparedStatement, bindings: List<Binding<*>>) {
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

    override fun close() {
        connection.close()
    }

    companion object {
        fun openSqlite(path: Path): SpikeDatabase {
            val conn = DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath()}")
            conn.createStatement().use { it.execute("PRAGMA foreign_keys = ON") }
            return SpikeDatabase(conn, SqliteDialect)
        }
    }
}
