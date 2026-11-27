package elydabs.query

import com.tschuchort.compiletesting.KotlinCompilation
import com.tschuchort.compiletesting.SourceFile
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCompilerApi::class)
class CompileTimeNegativeTest {

    private fun compileSnippet(body: String) =
        KotlinCompilation().apply {
            sources = listOf(
                SourceFile.kotlin(
                    "Snippet.kt",
                    """
                    package sample

                    import elydabs.query.*
                    import elydabs.schema.Table
                    import java.time.Instant
                    import java.util.UUID

                    object Players : Table("players") {
                        val id by uuid().primaryKey()
                        val name by varchar(16)
                        val balance by long().default(0L)
                        val lastSeen by instant("last_seen").nullable()
                    }

                    fun testCase() {
                        $body
                    }
                    """.trimIndent(),
                ),
            )
            inheritClassPath = true
            messageOutputStream = java.io.ByteArrayOutputStream()
        }.compile()

    @Test
    fun `positive control compiles valid DSL snippet`() {
        val result = compileSnippet(
            """
            buildInsert(Players) {
                this[Players.id] = UUID.randomUUID()
                this[Players.name] = "Steve"
                this[Players.balance] = 100L
                this[Players.lastSeen] = null
            }
            buildUpdate(Players) {
                set(Players.balance, Players.balance + 10L)
                where { (Players.balance gt 0L) and Players.lastSeen.isNull() }
            }
            """.trimIndent(),
        )
        assertEquals(KotlinCompilation.ExitCode.OK, result.exitCode, result.messages)
    }

    @Test
    fun `rejects assigning String to Column of Long`() {
        val result = compileSnippet(
            """
            buildInsert(Players) {
                this[Players.balance] = "not-a-long"
            }
            """.trimIndent(),
        )
        assertEquals(KotlinCompilation.ExitCode.COMPILATION_ERROR, result.exitCode)
        assertTrue(result.messages.contains("Argument type mismatch") || result.messages.contains("Type mismatch"), result.messages)
    }

    @Test
    fun `rejects assigning null to non-null column`() {
        val result = compileSnippet(
            """
            buildInsert(Players) {
                this[Players.name] = null
            }
            """.trimIndent(),
        )
        assertEquals(KotlinCompilation.ExitCode.COMPILATION_ERROR, result.exitCode)
        assertTrue(result.messages.contains("Null cannot be a value") || result.messages.contains("Argument type mismatch"), result.messages)
    }

    @Test
    fun `rejects eq null on both non-null and nullable columns`() {
        val nonNull = compileSnippet("""buildSelect(Players) { where { Players.name eq null } }""")
        assertEquals(KotlinCompilation.ExitCode.COMPILATION_ERROR, nonNull.exitCode, nonNull.messages)

        val nullable = compileSnippet("""buildSelect(Players) { where { Players.lastSeen eq null } }""")
        assertEquals(KotlinCompilation.ExitCode.COMPILATION_ERROR, nullable.exitCode, nullable.messages)
    }

    @Test
    fun `rejects set with wrong value type or mismatched expression type`() {
        val wrongValue = compileSnippet(
            """
            buildUpdate(Players) {
                set(Players.balance, "oops")
                where { Players.name eq "Steve" }
            }
            """.trimIndent(),
        )
        assertEquals(KotlinCompilation.ExitCode.COMPILATION_ERROR, wrongValue.exitCode, wrongValue.messages)

        val wrongExpr = compileSnippet(
            """
            buildUpdate(Players) {
                set(Players.name, Players.balance + 1L)
                where { Players.name eq "Steve" }
            }
            """.trimIndent(),
        )
        assertEquals(KotlinCompilation.ExitCode.COMPILATION_ERROR, wrongExpr.exitCode, wrongExpr.messages)
    }

    @Test
    fun `rejects comparisons between incompatible types`() {
        val gtMismatch = compileSnippet("""buildSelect(Players) { where { Players.balance gt "100" } }""")
        assertEquals(KotlinCompilation.ExitCode.COMPILATION_ERROR, gtMismatch.exitCode, gtMismatch.messages)

        val eqMismatch = compileSnippet("""buildSelect(Players) { where { Players.name eq 42L } }""")
        assertEquals(KotlinCompilation.ExitCode.COMPILATION_ERROR, eqMismatch.exitCode, eqMismatch.messages)
    }
}
