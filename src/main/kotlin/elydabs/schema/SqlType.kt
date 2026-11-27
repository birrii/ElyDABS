package elydabs.schema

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

class NullableSqlType<T : Any>(val inner: SqlType<T>) : SqlType<T?> {
    override val nullable: Boolean get() = true
    override fun toRaw(value: T?): Any? = value?.let(inner::toRaw)
    override fun fromRaw(raw: Any?): T? = raw?.let(inner::fromRaw)
}
