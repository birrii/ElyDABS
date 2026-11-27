package elydabs.schema

import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SchemaTest {

    object Players : Table("players") {
        val id by uuid().primaryKey()
        val name by varchar(16)
        val balance by long().default(0L)
        val lastSeen by instant("last_seen").nullable()
    }

    object Homes : Table("homes") {
        val owner by uuid()
        val name by varchar(32)
        val world by varchar(64)
        val x by double()
        val y by double()
        val z by double()
        override val primaryKey = compositeKey(owner, name)
    }

    @Test
    fun `declares Players table with inferred names, explicit name, default, pk, and nullable`() {
        Players.freeze()

        assertEquals("players", Players.tableName)
        assertEquals(listOf("id", "name", "balance", "last_seen"), Players.columns.map { it.name })
        assertEquals(listOf(Players.id), Players.effectivePrimaryKey?.columns)

        assertFalse(Players.id.nullable)
        assertFalse(Players.name.nullable)
        assertFalse(Players.balance.nullable)
        assertTrue(Players.lastSeen.nullable)
        assertEquals(0L, Players.balance.defaultValue)
        assertNull(Players.name.defaultValue)
        assertEquals(Players, Players.id.owner)
    }

    @Test
    fun `declares Homes table with composite primary key`() {
        Homes.freeze()

        assertEquals("homes", Homes.tableName)
        assertEquals(listOf("owner", "name", "world", "x", "y", "z"), Homes.columns.map { it.name })
        assertEquals(listOf(Homes.owner, Homes.name), Homes.effectivePrimaryKey?.columns)
    }

    @Test
    fun `preserves camelCase property name verbatim when no explicit name given`() {
        val t = object : Table("camel_test") {
            val firstName by varchar(32)
        }
        t.freeze()
        assertEquals("firstName", t.firstName.name)
    }

    @Test
    fun `rejects duplicate column names on freeze`() {
        val bad = object : Table("dup_cols") {
            val a by varchar(10, "same")
            val b by varchar(10, "same")
        }
        assertFailsWith<SchemaException> { bad.freeze() }
    }

    @Test
    fun `rejects blank table or column name on freeze`() {
        val badTable = object : Table("   ") {
            val id by long().primaryKey()
        }
        assertFailsWith<SchemaException> { badTable.freeze() }

        val badCol = object : Table("valid_table") {
            val id by long("").primaryKey()
        }
        assertFailsWith<SchemaException> { badCol.freeze() }
    }

    @Test
    fun `rejects conflicting inline and composite primary keys on freeze`() {
        val bad = object : Table("conflict_pk") {
            val a by long().primaryKey()
            val b by long()
            override val primaryKey: PrimaryKey = compositeKey(a, b)
        }
        assertFailsWith<SchemaException> { bad.freeze() }
    }

    @Test
    fun `rejects empty composite key or foreign column in composite key`() {
        val emptyPk = object : Table("empty_pk") {
            val a by long()
            override val primaryKey = compositeKey()
        }
        assertFailsWith<SchemaException> { emptyPk.freeze() }

        val foreignPk = object : Table("foreign_pk") {
            val a by long()
            override val primaryKey = compositeKey(Players.id)
        }
        assertFailsWith<SchemaException> { foreignPk.freeze() }
    }

    @Test
    fun `sql types round-trip values and nullable null`() {
        val uuid = UUID.randomUUID()
        assertEquals(uuid, UuidSqlType.fromRaw(UuidSqlType.toRaw(uuid)))

        val now = Instant.ofEpochMilli(1_700_000_000_123L)
        assertEquals(now, InstantSqlType.fromRaw(InstantSqlType.toRaw(now)))

        assertEquals(true, BooleanSqlType.fromRaw(BooleanSqlType.toRaw(true)))
        assertEquals(false, BooleanSqlType.fromRaw(BooleanSqlType.toRaw(false)))

        val nullableInstant = NullableSqlType(InstantSqlType)
        assertNull(nullableInstant.toRaw(null))
        assertNull(nullableInstant.fromRaw(null))
        assertEquals(now, nullableInstant.fromRaw(nullableInstant.toRaw(now)))
    }
}
