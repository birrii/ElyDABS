package elydabs.schema

import java.math.BigDecimal
import java.nio.ByteBuffer
import java.time.Instant
import java.util.UUID

interface SqlType<T> {
    val nullable: Boolean get() = false
    fun toRaw(value: T): Any?
    fun fromRaw(raw: Any?): T
}

object IntSqlType : SqlType<Int> {
    override fun toRaw(value: Int): Any = value
    override fun fromRaw(raw: Any?): Int = (raw as Number).toInt()
}

object LongSqlType : SqlType<Long> {
    override fun toRaw(value: Long): Any = value
    override fun fromRaw(raw: Any?): Long = (raw as Number).toLong()
}

object DoubleSqlType : SqlType<Double> {
    override fun toRaw(value: Double): Any = value
    override fun fromRaw(raw: Any?): Double = (raw as Number).toDouble()
}

object BooleanSqlType : SqlType<Boolean> {
    override fun toRaw(value: Boolean): Any = if (value) 1 else 0
    override fun fromRaw(raw: Any?): Boolean = (raw as Number).toInt() != 0
}

class StringSqlType(val maxLength: Int? = null) : SqlType<String> {
    override fun toRaw(value: String): Any = value
    override fun fromRaw(raw: Any?): String = raw as String
}

object UuidSqlType : SqlType<UUID> {
    override fun toRaw(value: UUID): Any = value.toString()
    override fun fromRaw(raw: Any?): UUID = UUID.fromString(raw as String)
}

object InstantSqlType : SqlType<Instant> {
    // SQLite stores Instant as epoch milliseconds (millisecond precision).
    override fun toRaw(value: Instant): Any = value.toEpochMilli()
    override fun fromRaw(raw: Any?): Instant = Instant.ofEpochMilli((raw as Number).toLong())
}

object BlobSqlType : SqlType<ByteArray> {
    override fun toRaw(value: ByteArray): Any = value
    override fun fromRaw(raw: Any?): ByteArray = raw as ByteArray
}

object UuidBinarySqlType : SqlType<UUID> {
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

    // Stored as scaled 64-bit INTEGER for exact numeric comparisons and ORDER BY in SQLite (ADR-0004).
    override fun toRaw(value: BigDecimal): Any = value.movePointRight(scale).longValueExact()
    override fun fromRaw(raw: Any?): BigDecimal = BigDecimal.valueOf((raw as Number).toLong(), scale)
}

object NullSqlType : SqlType<Nothing?> {
    override val nullable: Boolean get() = true
    override fun toRaw(value: Nothing?): Any? = null
    override fun fromRaw(raw: Any?): Nothing? = null
}

class NullableSqlType<T : Any>(val inner: SqlType<T>) : SqlType<T?> {
    override val nullable: Boolean get() = true
    override fun toRaw(value: T?): Any? = value?.let(inner::toRaw)
    override fun fromRaw(raw: Any?): T? = raw?.let(inner::fromRaw)
}
