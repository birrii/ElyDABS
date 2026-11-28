package elydabs.runtime

import elydabs.query.ElyDabsDsl
import elydabs.query.MigrationException
import elydabs.query.RawRow
import elydabs.schema.Table

@ElyDabsDsl
class MigrationScope internal constructor(
    val db: Database,
) {
    suspend fun execute(sql: String, vararg params: Any?): Int = db.execute(sql, *params)

    fun query(sql: String, vararg params: Any?): RawQuery<RawRow> = db.query(sql, *params)

    fun <T : Table> table(table: T): BoundTable<T> = db.table(table)
}

class Migration internal constructor(
    val version: Int,
    val disableForeignKeys: Boolean = false,
    internal val block: suspend MigrationScope.() -> Unit,
)

data class MigrationReport(
    val previousVersion: Int,
    val currentVersion: Int,
    val appliedVersions: List<Int>,
)

class Migrations internal constructor(
    val steps: List<Migration>,
) {
    val latestVersion: Int get() = steps.lastOrNull()?.version ?: 0
}

@ElyDabsDsl
class MigrationsBuilder internal constructor() {
    private val steps = mutableListOf<Migration>()

    fun version(
        version: Int,
        disableForeignKeys: Boolean = false,
        block: suspend MigrationScope.() -> Unit,
    ) {
        if (version <= 0) {
            throw MigrationException("Migration version must be >= 1, got $version")
        }
        steps += Migration(version = version, disableForeignKeys = disableForeignKeys, block = block)
    }

    internal fun build(): Migrations {
        val seen = HashSet<Int>(steps.size)
        for (step in steps) {
            if (!seen.add(step.version)) {
                throw MigrationException("Duplicate migration version: ${step.version}")
            }
        }
        val sorted = steps.sortedBy { it.version }
        sorted.forEachIndexed { idx, step ->
            val expected = idx + 1
            if (step.version != expected) {
                throw MigrationException(
                    "Migration versions must be contiguous starting at 1; expected $expected, got ${step.version}",
                )
            }
        }
        return Migrations(sorted)
    }
}

fun migrations(block: MigrationsBuilder.() -> Unit): Migrations =
    MigrationsBuilder().apply(block).build()
