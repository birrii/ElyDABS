package elydabs.query

import elydabs.schema.Column
import elydabs.schema.DoubleSqlType
import elydabs.schema.IntSqlType
import elydabs.schema.LongSqlType
import elydabs.schema.NullableSqlType
import elydabs.schema.SchemaException
import elydabs.schema.SqlType

interface Expression<out T>

interface Projection<T> : Expression<T> {
    val type: SqlType<T>
}

enum class AggregateFunction(val sql: String) {
    COUNT("COUNT"),
    SUM("SUM"),
    MIN("MIN"),
    MAX("MAX"),
    AVG("AVG"),
}

data class Aggregate<T>(
    val function: AggregateFunction,
    val column: Column<*>?,
    override val type: SqlType<T>,
) : Projection<T>

data class AliasedProjection<T>(
    val target: Projection<T>,
    val alias: String,
) : Projection<T> {
    init {
        if (alias.isBlank() || alias.indexOf('\u0000') >= 0) {
            throw SchemaException("Alias name is invalid: '$alias'")
        }
    }

    override val type: SqlType<T> get() = target.type
}

sealed interface Predicate : Expression<Boolean>

data class Parameter<T>(val value: T, val type: SqlType<T>) : Expression<T>

enum class ComparisonOp(val sql: String) {
    EQ("="), NEQ("<>"), GT(">"), GTE(">="), LT("<"), LTE("<="),
}

data class Comparison<T>(
    val left: Expression<T>,
    val op: ComparisonOp,
    val right: Expression<T>,
) : Predicate

enum class LogicalOp(val sql: String) { AND("AND"), OR("OR") }

data class Logical(val left: Predicate, val op: LogicalOp, val right: Predicate) : Predicate

data class NullCheck(val expr: Expression<*>, val negated: Boolean) : Predicate

data class InList<T>(val left: Column<T>, val values: List<T>) : Predicate

data class Like(val left: Column<String>, val pattern: String) : Predicate

enum class ArithmeticOp(val sql: String) { ADD("+"), SUB("-") }

data class Arithmetic<T : Number>(
    val left: Expression<T>,
    val op: ArithmeticOp,
    val right: Expression<T>,
) : Expression<T>

data class OrderBy(val expression: Projection<*>, val ascending: Boolean)

infix fun <T : Any> Column<T>.eq(value: T): Predicate = Comparison(this, ComparisonOp.EQ, Parameter(value, type))
infix fun <T : Any> Column<T>.neq(value: T): Predicate = Comparison(this, ComparisonOp.NEQ, Parameter(value, type))
infix fun <T : Any> Column<T>.eq(other: Column<T>): Predicate = Comparison(this, ComparisonOp.EQ, other)
infix fun <T : Any> Column<T>.neq(other: Column<T>): Predicate = Comparison(this, ComparisonOp.NEQ, other)

@JvmName("eqColumnNullableRight")
infix fun <T : Any> Column<T>.eq(other: Column<T?>): Predicate = Comparison<T?>(this, ComparisonOp.EQ, other)

@JvmName("eqColumnNullableLeft")
infix fun <T : Any> Column<T?>.eq(other: Column<T>): Predicate = Comparison<T?>(this, ComparisonOp.EQ, other)

@JvmName("eqColumnBothNullable")
infix fun <T : Any> Column<T?>.eq(other: Column<T?>): Predicate = Comparison<T?>(this, ComparisonOp.EQ, other)

infix fun <T : Comparable<T>> Column<T>.gt(value: T): Predicate = Comparison(this, ComparisonOp.GT, Parameter(value, type))
infix fun <T : Comparable<T>> Column<T>.gte(value: T): Predicate = Comparison(this, ComparisonOp.GTE, Parameter(value, type))
infix fun <T : Comparable<T>> Column<T>.lt(value: T): Predicate = Comparison(this, ComparisonOp.LT, Parameter(value, type))
infix fun <T : Comparable<T>> Column<T>.lte(value: T): Predicate = Comparison(this, ComparisonOp.LTE, Parameter(value, type))

@JvmName("eqNullable")
infix fun <T : Any> Column<T?>.eq(value: T): Predicate = Comparison(this, ComparisonOp.EQ, Parameter(value, type))

@JvmName("neqNullable")
infix fun <T : Any> Column<T?>.neq(value: T): Predicate = Comparison(this, ComparisonOp.NEQ, Parameter(value, type))

@JvmName("gtNullable")
infix fun <T : Comparable<T>> Column<T?>.gt(value: T): Predicate = Comparison(this, ComparisonOp.GT, Parameter(value, type))

@JvmName("gteNullable")
infix fun <T : Comparable<T>> Column<T?>.gte(value: T): Predicate = Comparison(this, ComparisonOp.GTE, Parameter(value, type))

@JvmName("ltNullable")
infix fun <T : Comparable<T>> Column<T?>.lt(value: T): Predicate = Comparison(this, ComparisonOp.LT, Parameter(value, type))

@JvmName("lteNullable")
infix fun <T : Comparable<T>> Column<T?>.lte(value: T): Predicate = Comparison(this, ComparisonOp.LTE, Parameter(value, type))

infix fun Column<String>.like(pattern: String): Predicate = Like(this, pattern)
infix fun <T : Any> Column<T>.inList(values: Collection<T>): Predicate = InList(this, values.toList())

fun Column<*>.isNull(): Predicate = NullCheck(this, negated = false)
fun Column<*>.isNotNull(): Predicate = NullCheck(this, negated = true)

infix fun Predicate.and(other: Predicate): Predicate = Logical(this, LogicalOp.AND, other)
infix fun Predicate.or(other: Predicate): Predicate = Logical(this, LogicalOp.OR, other)

operator fun Expression<Long>.plus(value: Long): Expression<Long> = Arithmetic(this, ArithmeticOp.ADD, Parameter(value, LongSqlType))
operator fun Expression<Long>.minus(value: Long): Expression<Long> = Arithmetic(this, ArithmeticOp.SUB, Parameter(value, LongSqlType))
operator fun Expression<Int>.plus(value: Int): Expression<Int> = Arithmetic(this, ArithmeticOp.ADD, Parameter(value, IntSqlType))
operator fun Expression<Int>.minus(value: Int): Expression<Int> = Arithmetic(this, ArithmeticOp.SUB, Parameter(value, IntSqlType))
operator fun Expression<Double>.plus(value: Double): Expression<Double> = Arithmetic(this, ArithmeticOp.ADD, Parameter(value, DoubleSqlType))
operator fun Expression<Double>.minus(value: Double): Expression<Double> = Arithmetic(this, ArithmeticOp.SUB, Parameter(value, DoubleSqlType))

fun Projection<*>.asc(): OrderBy = OrderBy(this, ascending = true)
fun Projection<*>.desc(): OrderBy = OrderBy(this, ascending = false)

infix fun <T> Projection<T>.alias(name: String): AliasedProjection<T> = AliasedProjection(this, name)

fun countAll(): Aggregate<Long> = Aggregate(AggregateFunction.COUNT, null, LongSqlType)
fun count(column: Column<*>): Aggregate<Long> = Aggregate(AggregateFunction.COUNT, column, LongSqlType)

fun sum(column: Column<Long>): Aggregate<Long?> = Aggregate(AggregateFunction.SUM, column, NullableSqlType(LongSqlType))

@JvmName("sumInt")
fun sum(column: Column<Int>): Aggregate<Long?> = Aggregate(AggregateFunction.SUM, column, NullableSqlType(LongSqlType))

@JvmName("sumDouble")
fun sum(column: Column<Double>): Aggregate<Double?> = Aggregate(AggregateFunction.SUM, column, NullableSqlType(DoubleSqlType))

fun <T : Comparable<T>> min(column: Column<T>): Aggregate<T?> =
    Aggregate(AggregateFunction.MIN, column, NullableSqlType(column.type))

@JvmName("minNullable")
fun <T : Comparable<T>> min(column: Column<T?>): Aggregate<T?> =
    Aggregate(AggregateFunction.MIN, column, column.type)

fun <T : Comparable<T>> max(column: Column<T>): Aggregate<T?> =
    Aggregate(AggregateFunction.MAX, column, NullableSqlType(column.type))

@JvmName("maxNullable")
fun <T : Comparable<T>> max(column: Column<T?>): Aggregate<T?> =
    Aggregate(AggregateFunction.MAX, column, column.type)

fun <T : Number> avg(column: Column<T>): Aggregate<Double?> =
    Aggregate(AggregateFunction.AVG, column, NullableSqlType(DoubleSqlType))

@JvmName("avgNullable")
fun <T : Number> avg(column: Column<T?>): Aggregate<Double?> =
    Aggregate(AggregateFunction.AVG, column, NullableSqlType(DoubleSqlType))
