package elydabs.schema

import elydabs.query.Projection
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID
import kotlin.properties.ReadOnlyProperty
import kotlin.reflect.KProperty

class SchemaException(message: String) : RuntimeException(message)

data class PrimaryKey(val columns: List<Column<*>>)

class Column<T>(
    val name: String,
    val owner: Table,
    override val type: SqlType<T>,
    val defaultValue: T? = null,
    val hasDefault: Boolean = false,
) : Projection<T> {
    val nullable: Boolean get() = type.nullable
    override fun toString(): String = "${owner.tableName}.$name"
}

class ColumnBuilder<T> internal constructor(
    internal val explicitName: String?,
    internal val type: SqlType<T>,
    internal val isPrimaryKey: Boolean = false,
    internal val defaultValue: T? = null,
    internal val hasDefault: Boolean = false,
) {
    fun default(value: T): ColumnBuilder<T> =
        ColumnBuilder(explicitName, type, isPrimaryKey, value, hasDefault = true)

    operator fun provideDelegate(
        thisRef: Table,
        property: KProperty<*>,
    ): ReadOnlyProperty<Table, Column<T>> {
        val columnName = explicitName ?: property.name
        val column = Column(columnName, thisRef, type, defaultValue, hasDefault)
        thisRef.register(column, isPrimaryKey)
        return ReadOnlyProperty { _, _ -> column }
    }
}

abstract class Table(val tableName: String) {
    private val _columns = mutableListOf<Column<*>>()
    private val _inlinePrimaryKey = mutableListOf<Column<*>>()
    private var frozen = false
    private var _effectivePrimaryKey: PrimaryKey? = null

    open val primaryKey: PrimaryKey? = null

    val columns: List<Column<*>> get() = _columns.toList()
    val effectivePrimaryKey: PrimaryKey?
        get() {
            freeze()
            return _effectivePrimaryKey
        }

    internal fun register(column: Column<*>, isPrimaryKey: Boolean) {
        if (frozen) throw SchemaException("Table '$tableName' is already frozen")
        _columns += column
        if (isPrimaryKey) _inlinePrimaryKey += column
    }

    fun freeze() {
        if (frozen) return
        validateIdentifier(tableName, "Table")
        if (_columns.isEmpty()) throw SchemaException("Table '$tableName' has no columns")

        val seen = HashSet<String>(_columns.size)
        for (col in _columns) {
            validateIdentifier(col.name, "Column in '$tableName'")
            if (!seen.add(col.name)) {
                throw SchemaException("Duplicate column '${col.name}' in table '$tableName'")
            }
        }

        val declaredComposite = primaryKey
        if (declaredComposite != null && _inlinePrimaryKey.isNotEmpty()) {
            throw SchemaException("Table '$tableName' declares both inline primaryKey() and override primaryKey")
        }

        _effectivePrimaryKey = when {
            declaredComposite != null -> {
                if (declaredComposite.columns.isEmpty()) {
                    throw SchemaException("Composite primary key in table '$tableName' must have at least one column")
                }
                val pkNames = HashSet<String>()
                for (col in declaredComposite.columns) {
                    if (col.owner !== this) {
                        throw SchemaException("Primary key column '${col.name}' does not belong to table '$tableName'")
                    }
                    if (!pkNames.add(col.name)) {
                        throw SchemaException("Duplicate column '${col.name}' in primary key of '$tableName'")
                    }
                }
                declaredComposite
            }
            _inlinePrimaryKey.isNotEmpty() -> PrimaryKey(_inlinePrimaryKey.toList())
            else -> null
        }

        frozen = true
    }

    protected fun int(name: String? = null): ColumnBuilder<Int> = ColumnBuilder(name, IntSqlType)
    protected fun long(name: String? = null): ColumnBuilder<Long> = ColumnBuilder(name, LongSqlType)
    protected fun double(name: String? = null): ColumnBuilder<Double> = ColumnBuilder(name, DoubleSqlType)
    protected fun boolean(name: String? = null): ColumnBuilder<Boolean> = ColumnBuilder(name, BooleanSqlType)
    protected fun varchar(length: Int, name: String? = null): ColumnBuilder<String> {
        if (length <= 0) throw SchemaException("varchar length must be positive: $length")
        return ColumnBuilder(name, StringSqlType(length))
    }
    protected fun text(name: String? = null): ColumnBuilder<String> = ColumnBuilder(name, StringSqlType())
    protected fun uuid(name: String? = null): ColumnBuilder<UUID> = ColumnBuilder(name, UuidSqlType)
    protected fun uuidBinary(name: String? = null): ColumnBuilder<UUID> = ColumnBuilder(name, UuidBinarySqlType)
    protected fun instant(name: String? = null): ColumnBuilder<Instant> = ColumnBuilder(name, InstantSqlType)
    protected fun blob(name: String? = null): ColumnBuilder<ByteArray> = ColumnBuilder(name, BlobSqlType)
    protected fun bigDecimal(scale: Int = 2, name: String? = null): ColumnBuilder<BigDecimal> =
        ColumnBuilder(name, BigDecimalSqlType(scale))
    protected fun <T : Any> custom(type: SqlType<T>, name: String? = null): ColumnBuilder<T> {
        if (type.nullable) throw SchemaException("custom() requires a non-nullable SqlType; chain .nullable() on the column instead")
        return ColumnBuilder(name, type)
    }

    protected fun <T : Any> ColumnBuilder<T>.nullable(): ColumnBuilder<T?> =
        ColumnBuilder(explicitName, NullableSqlType(type), isPrimaryKey = false, defaultValue = defaultValue, hasDefault = hasDefault)

    protected fun <T : Any> ColumnBuilder<T>.primaryKey(): ColumnBuilder<T> =
        ColumnBuilder(explicitName, type, isPrimaryKey = true, defaultValue = defaultValue, hasDefault = hasDefault)

    protected fun compositeKey(vararg columns: Column<*>): PrimaryKey = PrimaryKey(columns.toList())
}

internal fun validateIdentifier(name: String, label: String) {
    if (name.isBlank() || name.indexOf('\u0000') >= 0) {
        throw SchemaException("$label name is invalid: '$name'")
    }
}
