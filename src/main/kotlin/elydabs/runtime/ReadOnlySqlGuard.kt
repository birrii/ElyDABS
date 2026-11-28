package elydabs.runtime

import elydabs.query.InvalidQueryException

internal object ReadOnlySqlGuard {

    private val WRITE_KEYWORDS = setOf(
        "INSERT", "UPDATE", "DELETE", "REPLACE", "CREATE", "DROP", "ALTER", "VACUUM", "REINDEX", "ATTACH", "DETACH",
    )

    private val READONLY_ARG_PRAGMAS = setOf(
        "TABLE_INFO",
        "TABLE_XINFO",
        "TABLE_LIST",
        "INDEX_LIST",
        "INDEX_INFO",
        "INDEX_XINFO",
        "FOREIGN_KEY_LIST",
        "FOREIGN_KEY_CHECK",
        "INTEGRITY_CHECK",
        "QUICK_CHECK",
    )

    private val NON_READONLY_NOARG_PRAGMAS = setOf(
        "WAL_CHECKPOINT",
        "INCREMENTAL_VACUUM",
        "OPTIMIZE",
        "SHRINK_MEMORY",
    )

    fun rejectWriteSqlInQuery(sql: String) {
        var i = 0
        var parenDepth = 0
        var firstWord: String? = null
        val n = sql.length
        while (i < n) {
            i = skipWhitespaceAndComments(sql, i)
            if (i >= n) return
            val ch = sql[i]
            when {
                ch == '\'' || ch == '"' || ch == '`' -> i = skipQuotedSpan(sql, i)
                ch == '[' -> i = skipBracketedSpan(sql, i)
                ch == '(' -> {
                    parenDepth++
                    i++
                }
                ch == ')' -> {
                    if (parenDepth > 0) parenDepth--
                    i++
                }
                ch.isLetter() || ch == '_' -> {
                    val start = i
                    while (i < n && (sql[i].isLetterOrDigit() || sql[i] == '_')) i++
                    val word = sql.substring(start, i).uppercase()
                    if (firstWord == null) {
                        firstWord = word
                        if (word in WRITE_KEYWORDS) {
                            throw InvalidQueryException("Write SQL ('$word') is not allowed in db.query(); use db.execute()")
                        }
                        if (word == "PRAGMA") {
                            validateReadOnlyPragma(sql, i)
                            return
                        }
                        if (word == "EXPLAIN") {
                            var afterExplain = skipWhitespaceAndComments(sql, i)
                            val next = readUnquotedWord(sql, afterExplain)
                            if (next != null && next.first == "QUERY") {
                                val afterQuery = skipWhitespaceAndComments(sql, next.second)
                                val plan = readUnquotedWord(sql, afterQuery)
                                if (plan != null && plan.first == "PLAN") {
                                    afterExplain = skipWhitespaceAndComments(sql, plan.second)
                                }
                            }
                            val target = readUnquotedWord(sql, afterExplain)
                            if (target != null && target.first == "PRAGMA") {
                                validateReadOnlyPragma(sql, target.second)
                            }
                            return
                        }
                        if (word != "WITH") return
                    } else if (parenDepth == 0 && word in WRITE_KEYWORDS) {
                        if (word == "REPLACE" && isFunctionCallNext(sql, i)) continue
                        throw InvalidQueryException("Write SQL ('$word') is not allowed in db.query(); use db.execute()")
                    }
                }
                else -> i++
            }
        }
    }

    private fun validateReadOnlyPragma(sql: String, startIndex: Int) {
        val n = sql.length
        var i = skipWhitespaceAndComments(sql, startIndex)
        val (firstName, afterFirst) = readPragmaIdentifier(sql, i)
            ?: throw InvalidQueryException("Malformed or mutating PRAGMA is not allowed in db.query(); use db.execute()")
        i = skipWhitespaceAndComments(sql, afterFirst)
        val pragmaName = if (i < n && sql[i] == '.') {
            i = skipWhitespaceAndComments(sql, i + 1)
            val (secondName, afterSecond) = readPragmaIdentifier(sql, i)
                ?: throw InvalidQueryException("Malformed or mutating PRAGMA is not allowed in db.query(); use db.execute()")
            i = skipWhitespaceAndComments(sql, afterSecond)
            secondName
        } else {
            firstName
        }

        if (i >= n) {
            if (pragmaName in NON_READONLY_NOARG_PRAGMAS) {
                throw InvalidQueryException("Mutating PRAGMA ('$pragmaName') is not allowed in db.query(); use db.execute()")
            }
            return
        }

        if (sql[i] == ';') {
            val tail = skipWhitespaceAndComments(sql, i + 1)
            if (tail < n) {
                throw InvalidQueryException("Multiple statements are not allowed with PRAGMA in db.query()")
            }
            if (pragmaName in NON_READONLY_NOARG_PRAGMAS) {
                throw InvalidQueryException("Mutating PRAGMA ('$pragmaName') is not allowed in db.query(); use db.execute()")
            }
            return
        }

        if (sql[i] == '(') {
            if (pragmaName !in READONLY_ARG_PRAGMAS) {
                throw InvalidQueryException("Mutating or parameterized PRAGMA ('$pragmaName') is not allowed in db.query(); use db.execute()")
            }
            val afterParens = skipBalancedParens(sql, i)
                ?: throw InvalidQueryException("Malformed PRAGMA ('$pragmaName') is not allowed in db.query()")
            var tail = skipWhitespaceAndComments(sql, afterParens)
            if (tail < n && sql[tail] == ';') {
                tail = skipWhitespaceAndComments(sql, tail + 1)
            }
            if (tail < n) {
                throw InvalidQueryException("Mutating or malformed PRAGMA ('$pragmaName') is not allowed in db.query(); use db.execute()")
            }
            return
        }

        throw InvalidQueryException("Mutating PRAGMA ('$pragmaName') is not allowed in db.query(); use db.execute()")
    }

    private fun isFunctionCallNext(sql: String, index: Int): Boolean {
        val next = skipWhitespaceAndComments(sql, index)
        return next < sql.length && sql[next] == '('
    }

    private fun skipWhitespaceAndComments(sql: String, start: Int): Int {
        val n = sql.length
        var i = start
        while (i < n) {
            val ch = sql[i]
            when {
                ch.isWhitespace() -> i++
                ch == '-' && i + 1 < n && sql[i + 1] == '-' -> {
                    i += 2
                    while (i < n && sql[i] != '\n') i++
                }
                ch == '/' && i + 1 < n && sql[i + 1] == '*' -> {
                    i += 2
                    while (i + 1 < n && !(sql[i] == '*' && sql[i + 1] == '/')) i++
                    i = (i + 2).coerceAtMost(n)
                }
                else -> return i
            }
        }
        return i
    }

    private fun skipQuotedSpan(sql: String, start: Int): Int {
        val n = sql.length
        val quote = sql[start]
        var i = start + 1
        while (i < n) {
            if (sql[i] == quote) {
                i++
                if (i < n && sql[i] == quote) i++ else break
            } else {
                i++
            }
        }
        return i
    }

    private fun skipBracketedSpan(sql: String, start: Int): Int {
        val n = sql.length
        var i = start + 1
        while (i < n && sql[i] != ']') i++
        return if (i < n) i + 1 else n
    }

    private fun skipBalancedParens(sql: String, openParenIndex: Int): Int? {
        val n = sql.length
        var i = openParenIndex + 1
        var depth = 1
        while (i < n) {
            val ch = sql[i]
            when {
                ch.isWhitespace() -> i++
                ch == '-' && i + 1 < n && sql[i + 1] == '-' -> {
                    i += 2
                    while (i < n && sql[i] != '\n') i++
                }
                ch == '/' && i + 1 < n && sql[i + 1] == '*' -> {
                    i += 2
                    while (i + 1 < n && !(sql[i] == '*' && sql[i + 1] == '/')) i++
                    if (i + 1 >= n) return null
                    i += 2
                }
                ch == '\'' || ch == '"' || ch == '`' -> i = skipQuotedSpan(sql, i)
                ch == '[' -> i = skipBracketedSpan(sql, i)
                ch == '(' -> {
                    depth++
                    i++
                }
                ch == ')' -> {
                    depth--
                    i++
                    if (depth == 0) return i
                }
                else -> i++
            }
        }
        return null
    }

    private fun readUnquotedWord(sql: String, start: Int): Pair<String, Int>? {
        if (start >= sql.length || !(sql[start].isLetter() || sql[start] == '_')) return null
        var i = start
        while (i < sql.length && (sql[i].isLetterOrDigit() || sql[i] == '_')) i++
        return sql.substring(start, i).uppercase() to i
    }

    private fun readPragmaIdentifier(sql: String, start: Int): Pair<String, Int>? {
        val n = sql.length
        if (start >= n) return null
        val ch = sql[start]
        if (ch == '\'' || ch == '"' || ch == '`') {
            var i = start + 1
            val sb = StringBuilder()
            while (i < n) {
                val c = sql[i]
                if (c == ch) {
                    i++
                    if (i < n && sql[i] == ch) {
                        sb.append(ch)
                        i++
                    } else {
                        val name = sb.toString().uppercase()
                        return if (name.isEmpty()) null else name to i
                    }
                } else {
                    sb.append(c)
                    i++
                }
            }
            return null
        }
        if (ch == '[') {
            var i = start + 1
            while (i < n && sql[i] != ']') i++
            if (i >= n) return null
            val name = sql.substring(start + 1, i).uppercase()
            return if (name.isEmpty()) null else name to (i + 1)
        }
        return readUnquotedWord(sql, start)
    }
}
