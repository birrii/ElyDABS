package elydabs.schema

import elydabs.query.CreateTableStatement
import elydabs.query.asc
import elydabs.query.eq
import elydabs.query.gt
import elydabs.query.isNull
import elydabs.runtime.database
import elydabs.sqlite.SqliteDialect
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

@JvmInline
value class AccountId(val raw: Long) : Comparable<AccountId> {
    override fun compareTo(other: AccountId): Int = raw.compareTo(other.raw)
}

@JvmInline
value class TagCode(val value: String)

object AccountIdSqlType : SqlType<AccountId> {
    override val sqlTypeName: String get() = "INTEGER"
    override fun toRaw(value: AccountId): Any = value.raw
    override fun fromRaw(raw: Any?): AccountId = AccountId((raw as Number).toLong())
}

val TagCodeSqlType: SqlType<TagCode> = mappedSqlType(
    base = StringSqlType(maxLength = 12),
    encode = { it.value },
    decode = { TagCode(it) },
)

class CustomSqlTypeTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `custom SqlType value class AccountId round-trips NULL boundaries defaults and predicates`() = runTest {
        val AccountsTable = object : Table("custom_accounts") {
            val id by custom(AccountIdSqlType).primaryKey()
            val parentId by custom(AccountIdSqlType, "parent_id").nullable()
            val tag by custom(TagCodeSqlType).default(TagCode("default"))
        }

        val ddl = SqliteDialect.compile(CreateTableStatement(AccountsTable)).sql
        assertEquals(
            """CREATE TABLE IF NOT EXISTS "custom_accounts" ("id" INTEGER NOT NULL, "parent_id" INTEGER, "tag" TEXT NOT NULL DEFAULT 'default' CHECK (length("tag") <= 12), PRIMARY KEY ("id"))""",
            ddl,
        )

        val db = database { sqlite(tempDir.resolve("custom-codec.db")) }
        db.open()
        try {
            val accounts = db.table(AccountsTable)
            accounts.createIfAbsent()

            val minId = AccountId(Long.MIN_VALUE)
            val zeroId = AccountId(0L)
            val maxId = AccountId(Long.MAX_VALUE)

            accounts.insert {
                this[AccountsTable.id] = minId
                this[AccountsTable.parentId] = null
                this[AccountsTable.tag] = TagCode("min")
            }
            accounts.insert {
                this[AccountsTable.id] = zeroId
                this[AccountsTable.parentId] = minId
            }
            accounts.insert {
                this[AccountsTable.id] = maxId
                this[AccountsTable.parentId] = zeroId
                this[AccountsTable.tag] = TagCode("max-12345678")
            }

            val all = accounts.select { orderBy(AccountsTable.id.asc()) }.toList()
            assertEquals(3, all.size)

            assertEquals(minId, all[0][AccountsTable.id])
            assertNull(all[0][AccountsTable.parentId])
            assertEquals(TagCode("min"), all[0][AccountsTable.tag])

            assertEquals(zeroId, all[1][AccountsTable.id])
            assertEquals(minId, all[1][AccountsTable.parentId])
            assertEquals(TagCode("default"), all[1][AccountsTable.tag])

            assertEquals(maxId, all[2][AccountsTable.id])
            assertEquals(zeroId, all[2][AccountsTable.parentId])
            assertEquals(TagCode("max-12345678"), all[2][AccountsTable.tag])

            // Predicates using custom value class and NULL
            val rootRows = accounts.select { where { AccountsTable.parentId.isNull() } }.toList()
            assertEquals(listOf(minId), rootRows.map { it[AccountsTable.id] })

            val aboveZero = accounts.select { where { AccountsTable.id gt zeroId } }.toList()
            assertEquals(listOf(maxId), aboveZero.map { it[AccountsTable.id] })

            val byParent = accounts.select { where { AccountsTable.parentId eq minId } }.singleOrNull()
            assertEquals(zeroId, byParent?.get(AccountsTable.id))

            // RawRow custom codec reader
            val rawRead = db.query("SELECT id, parent_id FROM custom_accounts WHERE id = ?", Long.MIN_VALUE).singleOrNull()!!
            assertEquals(minId, rawRead.get("id", AccountIdSqlType))
            assertNull(rawRead.getOrNull("parent_id", AccountIdSqlType))
        } finally {
            db.close()
        }
    }

    @Test
    fun `custom SqlType rejects unsafe SQL type names and nullable base in custom()`() {
        val BadSqlType = object : SqlType<String> {
            override val sqlTypeName: String get() = "TEXT; DROP TABLE users"
            override fun toRaw(value: String): Any = value
            override fun fromRaw(raw: Any?): String = raw as String
        }
        val BadTable = object : Table("bad") {
            val x by custom(BadSqlType)
        }
        assertFailsWith<SchemaException> {
            SqliteDialect.compile(CreateTableStatement(BadTable))
        }

        assertFailsWith<SchemaException> {
            object : Table("bad2") {
                @Suppress("UNCHECKED_CAST")
                val x by custom(NullableSqlType(LongSqlType) as SqlType<Any>)
            }
        }
    }
}
