package elydabs.query

import elydabs.schema.BigDecimalSqlType
import elydabs.schema.BlobSqlType
import elydabs.schema.BooleanSqlType
import elydabs.schema.DoubleSqlType
import elydabs.schema.InstantSqlType
import elydabs.schema.IntSqlType
import elydabs.schema.LongSqlType
import elydabs.schema.NullSqlType
import elydabs.schema.StringSqlType
import elydabs.schema.UuidSqlType
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

class UnsupportedParameterTypeException(message: String) : RuntimeException(message)

fun bindRawParameter(value: Any?): Binding<*> = when (value) {
    null -> Binding(null, NullSqlType)
    is Int -> Binding(value, IntSqlType)
    is Long -> Binding(value, LongSqlType)
    is Boolean -> Binding(value, BooleanSqlType)
    is String -> Binding(value, StringSqlType())
    is UUID -> Binding(value, UuidSqlType)
    is Instant -> Binding(value, InstantSqlType)
    is Double -> Binding(value, DoubleSqlType)
    is ByteArray -> Binding(value, BlobSqlType)
    is BigDecimal -> Binding(value, BigDecimalSqlType)
    else -> throw UnsupportedParameterTypeException(
        "Unsupported raw SQL parameter type '${value::class.qualifiedName}'; supported types: Int, Long, Boolean, String, UUID, Instant, Double, ByteArray, BigDecimal, null",
    )
}

fun compileRawSql(sql: String, vararg params: Any?): CompiledStatement {
    if (sql.isBlank()) throw InvalidQueryException("Raw SQL must not be blank")
    return CompiledStatement(sql, params.map(::bindRawParameter))
}
