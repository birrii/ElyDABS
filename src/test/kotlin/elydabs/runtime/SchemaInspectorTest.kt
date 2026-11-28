package elydabs.runtime

import elydabs.schema.PrimaryKey
import elydabs.schema.Table
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private object DriftParents : Table("drift_parents") {
    val id by long().primaryKey()
    val code by text()
}

private object DriftChildren : Table("drift_children") {
    val parentId by long("parent_id")
    val slot by int()
    val label by text().nullable()

    override val primaryKey: PrimaryKey = compositeKey(parentId, slot)
}

private object MissingDeclaredTable : Table("does_not_exist") {
    val id by long().primaryKey()
}

class SchemaInspectorTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `inspect reads table_info index_list and foreign_key_list and check passes on matching schema`() = runTest {
        val db = database { sqlite(tempDir.resolve("inspect-clean.db")) }
        db.open()
        try {
            db.migrate(
                migrations {
                    version(1) {
                        execute(
                            """
                            CREATE TABLE drift_parents (
                                id INTEGER NOT NULL,
                                code TEXT NOT NULL,
                                PRIMARY KEY (id)
                            )
                            """.trimIndent(),
                        )
                        execute("CREATE UNIQUE INDEX idx_drift_parents_code ON drift_parents(code)")
                        execute(
                            """
                            CREATE TABLE drift_children (
                                parent_id INTEGER NOT NULL,
                                slot INTEGER NOT NULL,
                                label TEXT,
                                PRIMARY KEY (parent_id, slot),
                                FOREIGN KEY (parent_id) REFERENCES drift_parents(id) ON DELETE CASCADE
                            )
                            """.trimIndent(),
                        )
                    }
                },
            )

            val inspected = db.schema.inspect()
            assertEquals(setOf("drift_parents", "drift_children"), inspected.tables.keys)

            val parents = inspected.tables.getValue("drift_parents")
            assertEquals(listOf("id"), parents.primaryKeyColumns)
            val codeIdx = parents.indexes.find { it.name == "idx_drift_parents_code" }
            assertNotNull(codeIdx)
            assertTrue(codeIdx.unique)
            assertEquals(listOf("code"), codeIdx.columns)

            val children = inspected.tables.getValue("drift_children")
            assertEquals(listOf("parent_id", "slot"), children.primaryKeyColumns)
            assertEquals(1, children.foreignKeys.size)
            val fk = children.foreignKeys.single()
            assertEquals("drift_parents", fk.table)
            assertEquals("parent_id", fk.fromColumn)
            assertEquals("id", fk.toColumn)
            assertEquals("CASCADE", fk.onDelete)

            val report = db.schema.check(DriftParents, DriftChildren)
            assertTrue(report.isClean, "Expected no drifts, got: ${report.drifts}")
        } finally {
            db.close()
        }
    }

    @Test
    fun `check reports missing table missing column extra column type nullable and PK drift without mutating DB`() = runTest {
        val db = database {
            sqlite(tempDir.resolve("inspect-drift.db")) {
                wal = false
                readers = 1
            }
        }
        db.open()
        try {
            // Deliberately create drifted table:
            // - code has INTEGER instead of TEXT (TypeMismatch)
            // - code is nullable instead of NOT NULL (NullabilityMismatch)
            // - primary key is (code) instead of (id) (PrimaryKeyMismatch)
            // - extra_col exists in DB but not declared (ExtraColumn)
            // - drift_children misses `label` column (MissingColumn)
            // - does_not_exist is missing entirely (MissingTable)
            db.execute(
                """
                CREATE TABLE drift_parents (
                    id INTEGER NOT NULL,
                    code INTEGER,
                    extra_col TEXT,
                    PRIMARY KEY (code)
                )
                """.trimIndent(),
            )
            db.execute(
                """
                CREATE TABLE drift_children (
                    parent_id INTEGER NOT NULL,
                    slot INTEGER NOT NULL,
                    PRIMARY KEY (parent_id, slot)
                )
                """.trimIndent(),
            )
            db.execute("INSERT INTO drift_parents (id, code, extra_col) VALUES (?, ?, ?)", 1L, 42L, "keep-me")
            val ddlBefore = db.query("SELECT sql FROM sqlite_master WHERE type = 'table' ORDER BY name ASC").toList().map { it.string("sql") }

            val report = db.schema.check(DriftParents, DriftChildren, MissingDeclaredTable)
            assertFalse(report.isClean)

            assertTrue(SchemaDrift.MissingTable("does_not_exist") in report.drifts)
            assertTrue(SchemaDrift.TypeMismatch("drift_parents", "code", expected = "TEXT", actual = "INTEGER") in report.drifts)
            assertTrue(SchemaDrift.NullabilityMismatch("drift_parents", "code", expectedNullable = false, actualNullable = true) in report.drifts)
            assertTrue(SchemaDrift.ExtraColumn("drift_parents", "extra_col") in report.drifts)
            assertTrue(SchemaDrift.PrimaryKeyMismatch("drift_parents", expected = listOf("id"), actual = listOf("code")) in report.drifts)
            assertTrue(SchemaDrift.MissingColumn("drift_children", "label") in report.drifts)

            // Verify strictly read-only: DDL and data are completely untouched
            val ddlAfter = db.query("SELECT sql FROM sqlite_master WHERE type = 'table' ORDER BY name ASC").toList().map { it.string("sql") }
            assertEquals(ddlBefore, ddlAfter)
            val savedExtra = db.query("SELECT extra_col FROM drift_parents WHERE id = ?", 1L).singleOrNull()?.string("extra_col")
            assertEquals("keep-me", savedExtra)
        } finally {
            db.close()
        }
    }
}
