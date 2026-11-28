package elydabs.schema

import java.math.BigDecimal
import java.nio.ByteBuffer
import java.time.Instant
import java.util.UUID

interface SqlType<T> {
    val nullable: Boolean get() = false
    val sqlTypeName: String
    fun toRaw(value: T): Any?
    fun fromRaw(raw: Any?): T
}

object IntSqlType : SqlType<Int> {
    override val sqlTypeName: String get() = "INTEGER"
    override fun toRaw(value: Int): Any = value
    override fun fromRaw(raw: Any?): Int = (raw as Number).toInt()
}

object LongSqlType : SqlType<Long> {
    override val sqlTypeName: String get() = "INTEGER"
    override fun toRaw(value: Long): Any = value
    override fun fromRaw(raw: Any?): Long = (raw as Number).toLong()
}

object DoubleSqlType : SqlType<Double> {
    override val sqlTypeName: String get() = "REAL"
    override fun toRaw(value: Double): Any = value
    override fun fromRaw(raw: Any?): Double = (raw as Number).toDouble()
}

object BooleanSqlType : SqlType<Boolean> {
    override val sqlTypeName: String get() = "INTEGER"
    override fun toRaw(value: Boolean): Any = if (value) 1 else 0
    override fun fromRaw(raw: Any?): Boolean = (raw as Number).toInt() != 0
}

class StringSqlType(val maxLength: Int? = null) : SqlType<String> {
    override val sqlTypeName: String get() = "TEXT"
    override fun toRaw(value: String): Any = value
    override fun fromRaw(raw: Any?): String = raw as String
}

object UuidSqlType : SqlType<UUID> {
    override val sqlTypeName: String get() = "TEXT"
    override fun toRaw(value: UUID): Any = value.toString()
    override fun fromRaw(raw: Any?): UUID = UUID.fromString(raw as String)
}

object InstantSqlType : SqlType<Instant> {
    override val sqlTypeName: String get() = "INTEGER"
    // SQLite stores Instant as epoch milliseconds (millisecond precision).
    override fun toRaw(value: Instant): Any = value.toEpochMilli()
    override fun fromRaw(raw: Any?): Instant = Instant.ofEpochMilli((raw as Number).toLong())
}

object BlobSqlType : SqlType<ByteArray> {
    override val sqlTypeName: String get() = "BLOB"
    override fun toRaw(value: ByteArray): Any = value
    override fun fromRaw(raw: Any?): ByteArray = raw as ByteArray
}

object UuidBinarySqlType : SqlType<UUID> {
    override val sqlTypeName: String get() = "BLOB"
    override fun toRaw(value: UUID): Any =
        ByteBuffer.allocate(16).putLong(value.mostSignificantBits).putLong(value.leastSignificantBits).array()

    override fun fromRaw(raw: Any?): UUID {
        val bytes = raw as ByteArray
        require(bytes.size == 16) { "Expected 16-byte binary UUID, got ${bytes.size} bytes" }
        val buf = ByteBuffer.wrap(bytes)
        return UUID(buf.long, buf.long)
    }
}

class BigDecimalSqlType(val scale: Int) : SqlType<BigDecimal> {
    init {
        if (scale < 0) throw SchemaException("BigDecimal scale must be non-negative: $scale")
    }

    override val sqlTypeName: String get() = "INTEGER"
    // Stored as scaled 64-bit INTEGER for exact numeric comparisons and ORDER BY in SQLite (ADR-0004).
    override fun toRaw(value: BigDecimal): Any = value.movePointRight(scale).longValueExact()
    override fun fromRaw(raw: Any?): BigDecimal = BigDecimal.valueOf((raw as Number).toLong(), scale)
}

object NullSqlType : SqlType<Nothing?> {
    override val nullable: Boolean get() = true
    override val sqlTypeName: String get() = "NULL"
    override fun toRaw(value: Nothing?): Any? = null
    override fun fromRaw(raw: Any?): Nothing? = null
}

class NullableSqlType<T : Any>(val inner: SqlType<T>) : SqlType<T?> {
    override val nullable: Boolean get() = true
    override val sqlTypeName: String get() = inner.sqlTypeName
    override fun toRaw(value: T?): Any? = value?.let(inner::toRaw)
    override fun fromRaw(raw: Any?): T? = raw?.let(inner::fromRaw)
}

class MappedSqlType<T : Any, R : Any>(
    val base: SqlType<R>,
    private val encode: (T) -> R,
    private val decode: (R) -> T,
) : SqlType<T> {
    init {
        if (base.nullable) throw SchemaException("MappedSqlType base must be non-nullable; chain .nullable() on the column instead")
    }

    override val sqlTypeName: String get() = base.sqlTypeName
    override fun toRaw(value: T): Any? = base.toRaw(encode(value))
    override fun fromRaw(raw: Any?): T = decode(base.fromRaw(raw))
}

fun <T : Any, R : Any> mappedSqlType(
    base: SqlType<R>,
    encode: (T) -> R,
    decode: (R) -> T,
): SqlType<T> = MappedSqlType(base, encode, decode)
