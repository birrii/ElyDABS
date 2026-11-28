package elydabs.query

import elydabs.schema.BigDecimalSqlType
import elydabs.schema.BlobSqlType
import elydabs.schema.BooleanSqlType
import elydabs.schema.Column
import elydabs.schema.DoubleSqlType
import elydabs.schema.InstantSqlType
import elydabs.schema.IntSqlType
import elydabs.schema.LongSqlType
import elydabs.schema.StringSqlType
import elydabs.schema.UuidSqlType
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

/** Materialized immutable snapshot of a typed query row; never retains a JDBC ResultSet. */
class Row internal constructor(private val values: Map<Projection<*>, Any?>) {
    @Suppress("UNCHECKED_CAST")
    operator fun <T> get(projection: Projection<T>): T {
        if (!values.containsKey(projection)) {
            throw MissingColumnException("Projection '${describeProjection(projection)}' was not selected")
        }
        val value = values[projection]
        if (value == null && !projection.type.nullable) {
            throw InvalidQueryException(
                "Projection '${describeProjection(projection)}' returned NULL (e.g., unmatched LEFT JOIN); use row.getOrNull(...) instead",
            )
        }
        return value as T
    }

    @Suppress("UNCHECKED_CAST")
    fun <T : Any> getOrNull(projection: Projection<T>): T? {
        if (!values.containsKey(projection)) {
            throw MissingColumnException("Projection '${describeProjection(projection)}' was not selected")
        }
        return values[projection] as T?
    }

    private fun describeProjection(projection: Projection<*>): String = when (projection) {
        is Column<*> -> "${projection.owner.tableName}.${projection.name}"
        is AliasedProjection<*> -> projection.alias
        is Aggregate<*> -> "${projection.function.sql}(${projection.column ?: "*"})"
        else -> projection.toString()
    }
}

/** Materialized immutable snapshot of a raw SQL query row; never retains a JDBC ResultSet. */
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
    fun <T> get(name: String, type: elydabs.schema.SqlType<T>): T = type.fromRaw(raw(name))
    fun <T : Any> getOrNull(name: String, type: elydabs.schema.SqlType<T>): T? = raw(name)?.let(type::fromRaw)
}
