package elydabs.runtime

import elydabs.query.InvalidQueryException
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertFailsWith

class ReadOnlySqlGuardTest {

    private data class GuardCase(
        val name: String,
        val sql: String,
        val shouldAllow: Boolean,
    )

    @Test
    fun `table-driven read-only SQL validation`() {
        val cases = listOf(
            // Basic valid SELECTs
            GuardCase("simple select", "SELECT 1", shouldAllow = true),
            GuardCase("leading whitespace and comments", "  -- INSERT\n  /* DELETE FROM items */\n  SELECT * FROM items", shouldAllow = true),
            GuardCase("values query", "VALUES (1, 'INSERT'), (2, 'DROP')", shouldAllow = true),
            GuardCase("explain select", "EXPLAIN SELECT * FROM items", shouldAllow = true),
            GuardCase("explain query plan select", "EXPLAIN QUERY PLAN SELECT * FROM items", shouldAllow = true),

            // Quoted identifiers and string literals containing write keywords
            GuardCase("single-quoted write keywords", "SELECT 'INSERT INTO t', 'it''s DELETE', 'UPDATE t SET x=1'", shouldAllow = true),
            GuardCase("double-quoted identifiers", """SELECT "INSERT", "DELETE""UPDATE", "CREATE" FROM "ALTER" """, shouldAllow = true),
            GuardCase("backtick identifiers", "SELECT `INSERT`, `DROP``TABLE` FROM `DELETE`", shouldAllow = true),
            GuardCase("bracketed identifiers", "SELECT [INSERT], [UPDATE], [DELETE], [VACUUM] FROM [CREATE]", shouldAllow = true),

            // Nested and recursive CTEs
            GuardCase(
                "nested multi-CTE select",
                """
                WITH
                    a AS (SELECT 1 AS id, 'INSERT' AS op),
                    b AS (SELECT id, REPLACE(op, 'I', 'X') AS v FROM a WHERE id IN (SELECT 1)),
                    c AS (SELECT * FROM b UNION ALL SELECT 2, [DELETE] FROM a)
                SELECT "UPDATE", REPLACE /* fn */ (v, 'X', 'Y') FROM c
                """.trimIndent(),
                shouldAllow = true,
            ),
            GuardCase(
                "recursive CTE select",
                "WITH RECURSIVE cnt(x) AS (SELECT 1 UNION ALL SELECT x + 1 FROM cnt WHERE x < 10) SELECT x FROM cnt",
                shouldAllow = true,
            ),
            GuardCase(
                "CTE with scalar replace function",
                "WITH x AS (SELECT 'abc' AS s) SELECT REPLACE(s, 'a', 'z'), REPLACE /* comment */ (s, 'b', 'y') FROM x",
                shouldAllow = true,
            ),

            // Top-level write keywords (rejected)
            GuardCase("top-level INSERT", "INSERT INTO items VALUES (1, 'a')", shouldAllow = false),
            GuardCase("top-level UPDATE", "  -- ok\nUPDATE items SET label = 'x'", shouldAllow = false),
            GuardCase("top-level DELETE", "/* c */ DELETE FROM items", shouldAllow = false),
            GuardCase("top-level REPLACE INTO", "REPLACE INTO items VALUES (1, 'a')", shouldAllow = false),
            GuardCase("top-level CREATE", "CREATE TABLE t (id INTEGER)", shouldAllow = false),
            GuardCase("top-level DROP", "DROP TABLE items", shouldAllow = false),
            GuardCase("top-level ALTER", "ALTER TABLE items ADD COLUMN extra TEXT", shouldAllow = false),
            GuardCase("top-level VACUUM", "VACUUM", shouldAllow = false),
            GuardCase("top-level REINDEX", "REINDEX", shouldAllow = false),
            GuardCase("top-level ATTACH", "ATTACH DATABASE 'other.db' AS other", shouldAllow = false),
            GuardCase("top-level DETACH", "DETACH DATABASE other", shouldAllow = false),
            GuardCase("lowercase write keyword", "insert into items values (1, 'a')", shouldAllow = false),

            // CTE-wrapped DML (rejected)
            GuardCase("CTE INSERT", """WITH a AS (SELECT 1), b AS (SELECT 2) INSERT INTO items VALUES (1, 'x')""", shouldAllow = false),
            GuardCase("CTE INSERT RETURNING", """WITH a AS (SELECT 1) INSERT INTO items VALUES (1, 'x') RETURNING id""", shouldAllow = false),
            GuardCase("CTE UPDATE", """WITH a AS (SELECT 1) UPDATE items SET label = 'x'""", shouldAllow = false),
            GuardCase("CTE DELETE", """WITH a AS (SELECT 1) DELETE FROM items""", shouldAllow = false),
            GuardCase("CTE REPLACE INTO", """WITH a AS (SELECT 1) REPLACE INTO items VALUES (1, 'x')""", shouldAllow = false),
            GuardCase("CTE REPLACE comment INTO", """WITH a AS (SELECT 1) REPLACE /* dml */ INTO items VALUES (1, 'x')""", shouldAllow = false),
            GuardCase("CTE with nested parens and escaped quotes then DELETE", """WITH a AS (SELECT 'a''b', (1 + 2), "x""y", [z]) /* c */ DELETE FROM items""", shouldAllow = false),

            // Read-only & introspection PRAGMAs (allowed)
            GuardCase("pragma query_only read", "PRAGMA query_only", shouldAllow = true),
            GuardCase("pragma schema.query_only with semicolon", "PRAGMA main.query_only;", shouldAllow = true),
            GuardCase("pragma trailing comment after semicolon", "PRAGMA foreign_keys; -- comment", shouldAllow = true),
            GuardCase("pragma table_info", """PRAGMA table_info("items")""", shouldAllow = true),
            GuardCase("pragma quoted schema and name", """PRAGMA /* ok */ "main"."table_info"('items');""", shouldAllow = true),
            GuardCase("pragma backtick name", "PRAGMA `table_xinfo`('items')", shouldAllow = true),
            GuardCase("pragma bracketed name", "PRAGMA [index_list]([items])", shouldAllow = true),
            GuardCase("pragma index_info", "PRAGMA index_info('idx')", shouldAllow = true),
            GuardCase("pragma index_xinfo", "PRAGMA index_xinfo('idx')", shouldAllow = true),
            GuardCase("pragma table_list", "PRAGMA table_list('items')", shouldAllow = true),
            GuardCase("pragma foreign_key_list", "PRAGMA foreign_key_list('items')", shouldAllow = true),
            GuardCase("pragma foreign_key_check", "PRAGMA foreign_key_check('items')", shouldAllow = true),
            GuardCase("pragma integrity_check", "PRAGMA integrity_check('items')", shouldAllow = true),
            GuardCase("pragma quick_check", "PRAGMA quick_check(10)", shouldAllow = true),
            GuardCase("explain pragma read", "EXPLAIN PRAGMA query_only", shouldAllow = true),
            GuardCase("explain query plan pragma introspection", """EXPLAIN QUERY PLAN PRAGMA table_info("items")""", shouldAllow = true),

            // Mutating / malformed / multi-statement PRAGMAs (rejected)
            GuardCase("pragma query_only = OFF", "PRAGMA query_only = OFF", shouldAllow = false),
            GuardCase("pragma query_only(0)", "PRAGMA query_only(0)", shouldAllow = false),
            GuardCase("pragma main.query_only = 0", "PRAGMA main.query_only = 0", shouldAllow = false),
            GuardCase("pragma quoted query_only = OFF", """PRAGMA /* c */ "query_only" = OFF""", shouldAllow = false),
            GuardCase("pragma bracketed query_only = 0", "PRAGMA [query_only] = 0", shouldAllow = false),
            GuardCase("pragma journal_mode = WAL", "PRAGMA journal_mode = WAL", shouldAllow = false),
            GuardCase("pragma user_version = 1", "PRAGMA user_version = 1", shouldAllow = false),
            GuardCase("pragma wal_checkpoint", "PRAGMA wal_checkpoint", shouldAllow = false),
            GuardCase("pragma wal_checkpoint(TRUNCATE)", "PRAGMA wal_checkpoint(TRUNCATE)", shouldAllow = false),
            GuardCase("pragma incremental_vacuum", "PRAGMA incremental_vacuum", shouldAllow = false),
            GuardCase("pragma optimize", "PRAGMA optimize", shouldAllow = false),
            GuardCase("pragma shrink_memory", "PRAGMA shrink_memory", shouldAllow = false),
            GuardCase("pragma table_info assignment", """PRAGMA table_info("items") = 1""", shouldAllow = false),
            GuardCase("pragma multi-statement", "PRAGMA query_only; PRAGMA query_only = OFF", shouldAllow = false),
            GuardCase("pragma action after semicolon", "PRAGMA wal_checkpoint;", shouldAllow = false),
            GuardCase("pragma missing name", "PRAGMA   ", shouldAllow = false),
            GuardCase("pragma dangling dot", "PRAGMA main.", shouldAllow = false),
            GuardCase("pragma empty quoted name", "PRAGMA \"\"", shouldAllow = false),
            GuardCase("pragma unclosed parens", "PRAGMA table_info('items'", shouldAllow = false),
            GuardCase("pragma unclosed block comment in parens", "PRAGMA table_info(/* unclosed)", shouldAllow = false),
            GuardCase("explain pragma mutating", "EXPLAIN PRAGMA query_only = OFF", shouldAllow = false),
            GuardCase("explain query plan pragma mutating", "EXPLAIN QUERY PLAN PRAGMA query_only = OFF", shouldAllow = false),

            // H2: transaction control, ANALYZE, extension loading, multi-statement, and CASE...END safety
            GuardCase("query CASE END allowed", "SELECT CASE WHEN 1=1 THEN 'a' ELSE 'b' END", shouldAllow = true),
            GuardCase("CTE CASE END allowed", "WITH x AS (SELECT 1 AS a) SELECT CASE WHEN a=1 THEN 'COMMIT' ELSE 'END' END FROM x", shouldAllow = true),
            GuardCase("load_extension string literal allowed", "SELECT 'load_extension(evil)' AS s", shouldAllow = true),
            GuardCase("load_extension column name allowed", "SELECT load_extension FROM plugins", shouldAllow = true),
            GuardCase("query trailing semicolon allowed", "SELECT 1; -- trailing", shouldAllow = true),
            GuardCase("query ANALYZE rejected", "ANALYZE", shouldAllow = false),
            GuardCase("query BEGIN rejected", "BEGIN", shouldAllow = false),
            GuardCase("query COMMIT rejected", "COMMIT", shouldAllow = false),
            GuardCase("query END rejected", "END TRANSACTION", shouldAllow = false),
            GuardCase("query ROLLBACK rejected", "ROLLBACK", shouldAllow = false),
            GuardCase("query SAVEPOINT rejected", "SAVEPOINT sp", shouldAllow = false),
            GuardCase("query RELEASE rejected", "RELEASE sp", shouldAllow = false),
            GuardCase("query EXPLAIN INSERT rejected", "EXPLAIN INSERT INTO items VALUES (1, 'a')", shouldAllow = false),
            GuardCase("query EXPLAIN COMMIT rejected", "EXPLAIN COMMIT", shouldAllow = false),
            GuardCase("query load_extension rejected", "SELECT load_extension('evil.so')", shouldAllow = false),
            GuardCase("query quoted load_extension rejected", """SELECT "load_extension"('evil.so')""", shouldAllow = false),
            GuardCase("query load_extension with comment rejected", "SELECT load_extension /* c */ ('evil.so')", shouldAllow = false),
            GuardCase("query multi-statement rejected", "SELECT 1; PRAGMA query_only = OFF", shouldAllow = false),
            GuardCase("query EXPLAIN multi-statement rejected", "EXPLAIN SELECT 1; DROP TABLE items", shouldAllow = false),
        )

        for (case in cases) {
            if (case.shouldAllow) {
                ReadOnlySqlGuard.rejectWriteSqlInQuery(case.sql)
            } else {
                assertFailsWith<InvalidQueryException>("Expected InvalidQueryException for [${case.name}]: ${case.sql}") {
                    ReadOnlySqlGuard.rejectWriteSqlInQuery(case.sql)
                }
            }
        }
    }

    @Test
    fun `table-driven ExecutionSqlGuard validation`() {
        val cases = listOf(
            GuardCase("insert allowed", "INSERT INTO items (id, label) VALUES (?, ?)", shouldAllow = true),
            GuardCase("update CASE END allowed", "UPDATE items SET label = CASE WHEN id = 1 THEN 'COMMIT' ELSE 'END' END", shouldAllow = true),
            GuardCase("delete allowed", "DELETE FROM items WHERE id = ?", shouldAllow = true),
            GuardCase("create table allowed", "CREATE TABLE t (id INTEGER PRIMARY KEY)", shouldAllow = true),
            GuardCase("create trigger with BEGIN END and semicolons allowed", "CREATE TRIGGER tr AFTER INSERT ON items BEGIN UPDATE items SET label = CASE WHEN 1=1 THEN 'a' ELSE 'b' END; END;", shouldAllow = true),
            GuardCase("CTE insert allowed", "WITH x AS (SELECT 1 AS id) INSERT INTO items (id, label) SELECT id, 'PRAGMA' FROM x", shouldAllow = true),
            GuardCase("string literal COMMIT allowed", "INSERT INTO items VALUES (1, 'BEGIN; COMMIT; PRAGMA query_only = OFF; load_extension(\"x\")')", shouldAllow = true),
            GuardCase("quoted identifier PRAGMA allowed", """INSERT INTO "PRAGMA" ("COMMIT", [END], `ROLLBACK`) VALUES (1, 2, 3)""", shouldAllow = true),
            GuardCase("trailing semicolon allowed", "DELETE FROM items WHERE id = 1; -- ok", shouldAllow = true),
            GuardCase("BEGIN rejected", "BEGIN", shouldAllow = false),
            GuardCase("BEGIN IMMEDIATE rejected", "  -- c\nBEGIN IMMEDIATE", shouldAllow = false),
            GuardCase("COMMIT rejected", "COMMIT", shouldAllow = false),
            GuardCase("END rejected", "END", shouldAllow = false),
            GuardCase("ROLLBACK rejected", "ROLLBACK", shouldAllow = false),
            GuardCase("SAVEPOINT rejected", "SAVEPOINT s1", shouldAllow = false),
            GuardCase("RELEASE rejected", "RELEASE SAVEPOINT s1", shouldAllow = false),
            GuardCase("PRAGMA foreign_keys rejected", "PRAGMA foreign_keys = OFF", shouldAllow = false),
            GuardCase("PRAGMA journal_mode rejected", "PRAGMA journal_mode = DELETE", shouldAllow = false),
            GuardCase("PRAGMA busy_timeout rejected", "PRAGMA busy_timeout = 0", shouldAllow = false),
            GuardCase("PRAGMA query_only rejected", "PRAGMA query_only = ON", shouldAllow = false),
            GuardCase("PRAGMA synchronous rejected", "PRAGMA synchronous = OFF", shouldAllow = false),
            GuardCase("PRAGMA user_version rejected", "PRAGMA user_version = 10", shouldAllow = false),
            GuardCase("PRAGMA temp_store rejected", "PRAGMA temp_store = MEMORY", shouldAllow = false),
            GuardCase("PRAGMA cache_size rejected", "PRAGMA cache_size = 100", shouldAllow = false),
            GuardCase("PRAGMA defer_foreign_keys rejected", "PRAGMA defer_foreign_keys = ON", shouldAllow = false),
            GuardCase("EXPLAIN PRAGMA rejected", "EXPLAIN PRAGMA defer_foreign_keys = ON", shouldAllow = false),
            GuardCase("ATTACH rejected", "ATTACH DATABASE 'x.db' AS aux", shouldAllow = false),
            GuardCase("DETACH rejected", "DETACH DATABASE aux", shouldAllow = false),
            GuardCase("VACUUM rejected", "VACUUM", shouldAllow = false),
            GuardCase("VACUUM INTO rejected", "VACUUM INTO 'copy.db'", shouldAllow = false),
            GuardCase("ANALYZE rejected", "ANALYZE", shouldAllow = false),
            GuardCase("REINDEX rejected", "REINDEX", shouldAllow = false),
            GuardCase("load_extension in SELECT rejected", "SELECT load_extension('evil.so')", shouldAllow = false),
            GuardCase("load_extension bare rejected", "load_extension('evil.so')", shouldAllow = false),
            GuardCase("load_extension in INSERT rejected", "INSERT INTO items VALUES (1, load_extension('evil.so'))", shouldAllow = false),
            GuardCase("quoted load_extension in UPDATE rejected", """UPDATE items SET label = "load_extension"('evil.so')""", shouldAllow = false),
            GuardCase("multi-statement rejected", "INSERT INTO items VALUES (1, 'a'); COMMIT", shouldAllow = false),
            GuardCase("multi-statement after trigger rejected", "CREATE TRIGGER tr AFTER INSERT ON items BEGIN DELETE FROM items; END; DROP TABLE items", shouldAllow = false),
            GuardCase("load_extension inside trigger rejected", "CREATE TRIGGER tr AFTER INSERT ON items BEGIN SELECT load_extension('evil'); END", shouldAllow = false),
        )

        for (case in cases) {
            if (case.shouldAllow) {
                ExecutionSqlGuard.validateExecutionSql(case.sql)
            } else {
                assertFailsWith<InvalidQueryException>("Expected InvalidQueryException for [${case.name}]: ${case.sql}") {
                    ExecutionSqlGuard.validateExecutionSql(case.sql)
                }
            }
        }
    }

    @Test
    fun `fuzzing valid nested CTE SELECTs with comments, quotes, and literals produces zero false positives`() {
        val rng = Random(20261128)
        val writeKeywords = listOf("INSERT", "UPDATE", "DELETE", "REPLACE", "CREATE", "DROP", "ALTER", "VACUUM", "REINDEX", "ATTACH", "DETACH")

        fun randomTrivia(): String = when (rng.nextInt(5)) {
            0 -> " "
            1 -> "\n  "
            2 -> " -- ${writeKeywords[rng.nextInt(writeKeywords.size)]} comment\n"
            3 -> " /* ${writeKeywords[rng.nextInt(writeKeywords.size)]} * / block */ "
            else -> "\t/* c1 */ -- c2\n"
        }

        fun randomQuotedToken(): String {
            val kw = writeKeywords[rng.nextInt(writeKeywords.size)]
            return when (rng.nextInt(4)) {
                0 -> "'$kw''s value /* not comment */'"
                1 -> "\"$kw\"\"col\""
                2 -> "`$kw``id`"
                else -> "[$kw col]"
            }
        }

        repeat(250) { iteration ->
            val cteCount = rng.nextInt(1, 5)
            val ctes = (1..cteCount).joinToString(",") { idx ->
                val prevRef = if (idx == 1) "" else "${randomTrivia()}FROM c${idx - 1}"
                val expr = if (rng.nextBoolean()) {
                    "REPLACE${randomTrivia()}(${randomQuotedToken()}, 'a', 'b')"
                } else {
                    randomQuotedToken()
                }
                "${randomTrivia()}c$idx${randomTrivia()}AS${randomTrivia()}(${randomTrivia()}SELECT $expr AS col$idx$prevRef${randomTrivia()})"
            }
            val sql = "${randomTrivia()}WITH$ctes${randomTrivia()}SELECT ${randomQuotedToken()}, REPLACE${randomTrivia()}(col$cteCount, 'x', 'y') FROM c$cteCount"

            try {
                ReadOnlySqlGuard.rejectWriteSqlInQuery(sql)
            } catch (t: Throwable) {
                throw AssertionError("False positive at fuzz iteration $iteration for SQL:\n$sql", t)
            }
        }
    }

    @Test
    fun `fuzzing CTE-wrapped write statements always throws InvalidQueryException`() {
        val rng = Random(20261129)
        val dmlTails = listOf(
            "INSERT INTO items VALUES (1, 'x')",
            "UPDATE items SET label = 'x'",
            "DELETE FROM items",
            "REPLACE INTO items VALUES (1, 'x')",
        )

        fun randomTrivia(): String = when (rng.nextInt(4)) {
            0 -> " "
            1 -> " -- SELECT safe\n"
            2 -> " /* SELECT * FROM dual */ "
            else -> "\n\t"
        }

        repeat(150) { iteration ->
            val cteCount = rng.nextInt(1, 4)
            val ctes = (1..cteCount).joinToString(",") { idx ->
                "${randomTrivia()}c$idx AS (${randomTrivia()}SELECT 'SELECT', \"INSERT\", [DELETE], `UPDATE`)"
            }
            val dml = dmlTails[rng.nextInt(dmlTails.size)]
            val sql = "${randomTrivia()}WITH$ctes${randomTrivia()}$dml"

            assertFailsWith<InvalidQueryException>("Fuzz iteration $iteration should reject CTE DML:\n$sql") {
                ReadOnlySqlGuard.rejectWriteSqlInQuery(sql)
            }
        }
    }
}
