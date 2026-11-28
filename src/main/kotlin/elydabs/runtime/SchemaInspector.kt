package elydabs.runtime

import elydabs.schema.Table
import kotlinx.coroutines.currentCoroutineContext

data class InspectedColumn(
    val name: String,
    val sqlType: String,
    val notNull: Boolean,
    val defaultValue: String?,
    val primaryKeyPosition: Int,
)

data class InspectedIndex(
    val name: String,
    val unique: Boolean,
    val origin: String,
    val partial: Boolean,
    val columns: List<String>,
)

data class InspectedForeignKey(
    val id: Int,
    val table: String,
    val fromColumn: String,
    val toColumn: String?,
    val onUpdate: String,
    val onDelete: String,
)

data class InspectedTable(
    val name: String,
    val columns: List<InspectedColumn>,
    val indexes: List<InspectedIndex>,
    val foreignKeys: List<InspectedForeignKey>,
) {
    val primaryKeyColumns: List<String>
        get() = columns
            .filter { it.primaryKeyPosition > 0 }
            .sortedBy { it.primaryKeyPosition }
            .map { it.name }
}

data class InspectedSchema(
    val tables: Map<String, InspectedTable>,
)

sealed interface SchemaDrift {
    val tableName: String

    data class MissingTable(override val tableName: String) : SchemaDrift

    data class MissingColumn(
        override val tableName: String,
        val columnName: String,
    ) : SchemaDrift

    data class ExtraColumn(
        override val tableName: String,
        val columnName: String,
    ) : SchemaDrift

    data class TypeMismatch(
        override val tableName: String,
        val columnName: String,
        val expected: String,
        val actual: String,
    ) : SchemaDrift

    data class NullabilityMismatch(
        override val tableName: String,
        val columnName: String,
        val expectedNullable: Boolean,
        val actualNullable: Boolean,
    ) : SchemaDrift

    data class PrimaryKeyMismatch(
        override val tableName: String,
        val expected: List<String>,
        val actual: List<String>,
    ) : SchemaDrift
}

data class SchemaCheckReport(
    val drifts: List<SchemaDrift>,
    val inspected: InspectedSchema,
) {
    val isClean: Boolean get() = drifts.isEmpty()
}

class SchemaInspector internal constructor(
    private val db: Database,
) {
    /**
     * Strictly read-only inspection of SQLite tables, columns, indexes, and foreign keys
     * via `sqlite_master` and read-only PRAGMAs (`table_info`, `index_list`, `index_info`, `foreign_key_list`).
     */
    suspend fun inspect(): InspectedSchema {
        val inTx = currentCoroutineContext()[TransactionContext]?.get(db) != null
        return db.observeSchemaInspect(inTx) {
            if (inTx) {
                inspectOnCurrentContext()
            } else {
                db.readTransaction { inspectOnCurrentContext() }
            }
        }
    }

    /**
     * Strictly read-only drift comparison between declared [tables] and the live SQLite schema.
     * Never mutates the database.
     */
    suspend fun check(tables: Collection<Table>): SchemaCheckReport {
        tables.forEach { it.freeze() }
        val inspected = inspect()
        val drifts = mutableListOf<SchemaDrift>()

        for (table in tables) {
            val actual = inspected.tables[table.tableName]
            if (actual == null) {
                drifts += SchemaDrift.MissingTable(table.tableName)
                continue
            }

            val actualColsByName = actual.columns.associateBy { it.name }
            val expectedColsByName = table.columns.associateBy { it.name }

            for (expectedCol in table.columns) {
                val actualCol = actualColsByName[expectedCol.name]
                if (actualCol == null) {
                    drifts += SchemaDrift.MissingColumn(table.tableName, expectedCol.name)
                    continue
                }
                val expectedType = expectedCol.type.sqlTypeName.trim().uppercase()
                val actualType = actualCol.sqlType.trim().uppercase()
                if (actualType != expectedType) {
                    drifts += SchemaDrift.TypeMismatch(
                        tableName = table.tableName,
                        columnName = expectedCol.name,
                        expected = expectedType,
                        actual = actualType,
                    )
                }
                val actualNullable = !actualCol.notNull
                if (actualNullable != expectedCol.nullable) {
                    drifts += SchemaDrift.NullabilityMismatch(
                        tableName = table.tableName,
                        columnName = expectedCol.name,
                        expectedNullable = expectedCol.nullable,
                        actualNullable = actualNullable,
                    )
                }
            }

            for (actualCol in actual.columns) {
                if (actualCol.name !in expectedColsByName) {
                    drifts += SchemaDrift.ExtraColumn(table.tableName, actualCol.name)
                }
            }

            val expectedPk = table.effectivePrimaryKey?.columns?.map { it.name } ?: emptyList()
            val actualPk = actual.primaryKeyColumns
            if (actualPk != expectedPk) {
                drifts += SchemaDrift.PrimaryKeyMismatch(
                    tableName = table.tableName,
                    expected = expectedPk,
                    actual = actualPk,
                )
            }
        }

        return SchemaCheckReport(drifts = drifts, inspected = inspected)
    }

    suspend fun check(vararg tables: Table): SchemaCheckReport = check(tables.toList())

    private suspend fun inspectOnCurrentContext(): InspectedSchema {
        val tableNames = db.query(
            "SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' ORDER BY name ASC",
        ).toList().map { it.string("name") }

        val result = LinkedHashMap<String, InspectedTable>(tableNames.size)
        for (tableName in tableNames) {
            val quotedTable = db.dialect.quote(tableName)
            val cols = db.query("PRAGMA table_info($quotedTable)").toList().map { row ->
                InspectedColumn(
                    name = row.string("name"),
                    sqlType = row.stringOrNull("type") ?: "",
                    notNull = row.int("notnull") != 0,
                    defaultValue = row.stringOrNull("dflt_value"),
                    primaryKeyPosition = row.int("pk"),
                )
            }
            val indexes = db.query("PRAGMA index_list($quotedTable)").toList().map { idxRow ->
                val idxName = idxRow.string("name")
                val quotedIdx = db.dialect.quote(idxName)
                val idxCols = db.query("PRAGMA index_info($quotedIdx)").toList()
                    .sortedBy { it.int("seqno") }
                    .mapNotNull { it.stringOrNull("name") }
                InspectedIndex(
                    name = idxName,
                    unique = idxRow.int("unique") != 0,
                    origin = idxRow.stringOrNull("origin") ?: "",
                    partial = idxRow.int("partial") != 0,
                    columns = idxCols,
                )
            }
            val foreignKeys = db.query("PRAGMA foreign_key_list($quotedTable)").toList().map { fkRow ->
                InspectedForeignKey(
                    id = fkRow.int("id"),
                    table = fkRow.string("table"),
                    fromColumn = fkRow.string("from"),
                    toColumn = fkRow.stringOrNull("to"),
                    onUpdate = fkRow.stringOrNull("on_update") ?: "NO ACTION",
                    onDelete = fkRow.stringOrNull("on_delete") ?: "NO ACTION",
                )
            }
            result[tableName] = InspectedTable(
                name = tableName,
                columns = cols,
                indexes = indexes,
                foreignKeys = foreignKeys,
            )
        }
        return InspectedSchema(result)
    }
}
