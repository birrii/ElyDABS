package elydabs.runtime

import elydabs.query.InvalidQueryException

internal object ReadOnlySqlGuard {

    private val WRITE_OR_MAINTENANCE_KEYWORDS = setOf(
        "INSERT", "UPDATE", "DELETE", "REPLACE", "CREATE", "DROP", "ALTER",
        "VACUUM", "REINDEX", "ATTACH", "DETACH", "ANALYZE",
    )

    private val TRANSACTION_CONTROL_KEYWORDS = setOf(
        "BEGIN", "COMMIT", "END", "ROLLBACK", "SAVEPOINT", "RELEASE",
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
        var inWithCte = false
        val n = sql.length

        while (i < n) {
            i = SqlScanner.skipWhitespaceAndComments(sql, i)
            if (i >= n) return
            val ch = sql[i]
            when {
                ch == '\'' -> i = SqlScanner.skipQuotedSpan(sql, i)
                ch == '"' || ch == '`' -> {
                    val parsed = SqlScanner.readQuotedIdentifier(sql, i)
                    if (parsed != null && parsed.first == "LOAD_EXTENSION" && SqlScanner.isOpenParenNext(sql, parsed.second)) {
                        throw InvalidQueryException("Extension loading ('load_extension') is not allowed in db.query()")
                    }
                    i = parsed?.second ?: SqlScanner.skipQuotedSpan(sql, i)
                }
                ch == '[' -> {
                    val parsed = SqlScanner.readBracketedIdentifier(sql, i)
                    if (parsed != null && parsed.first == "LOAD_EXTENSION" && SqlScanner.isOpenParenNext(sql, parsed.second)) {
                        throw InvalidQueryException("Extension loading ('load_extension') is not allowed in db.query()")
                    }
                    i = parsed?.second ?: SqlScanner.skipBracketedSpan(sql, i)
                }
                ch == '(' -> {
                    parenDepth++
                    i++
                }
                ch == ')' -> {
                    if (parenDepth > 0) parenDepth--
                    i++
                }
                ch == ';' && parenDepth == 0 -> {
                    val tail = SqlScanner.skipWhitespaceAndComments(sql, i + 1)
                    if (tail < n) {
                        throw InvalidQueryException("Multiple statements are not allowed in db.query()")
                    }
                    return
                }
                ch.isLetter() || ch == '_' -> {
                    val start = i
                    while (i < n && (sql[i].isLetterOrDigit() || sql[i] == '_')) i++
                    val word = sql.substring(start, i).uppercase()

                    if (word == "LOAD_EXTENSION" && (firstWord == null || SqlScanner.isOpenParenNext(sql, i))) {
                        throw InvalidQueryException("Extension loading ('load_extension') is not allowed in db.query()")
                    }

                    if (firstWord == null) {
                        if (word == "EXPLAIN") {
                            i = SqlScanner.skipExplainQueryPlan(sql, i)
                            continue
                        }
                        firstWord = word
                        if (word in WRITE_OR_MAINTENANCE_KEYWORDS) {
                            throw InvalidQueryException("Write SQL ('$word') is not allowed in db.query(); use db.execute()")
                        }
                        if (word in TRANSACTION_CONTROL_KEYWORDS) {
                            throw InvalidQueryException("Transaction control ('$word') is not allowed in db.query(); use db.transaction() or db.readTransaction()")
                        }
                        if (word == "PRAGMA") {
                            validateReadOnlyPragma(sql, i)
                            return
                        }
                        if (word == "WITH") {
                            inWithCte = true
                        }
                    } else if (inWithCte && parenDepth == 0) {
                        if (word == "SELECT" || word == "VALUES") {
                            inWithCte = false
                        } else if (word in WRITE_OR_MAINTENANCE_KEYWORDS) {
                            if (word == "REPLACE" && SqlScanner.isOpenParenNext(sql, i)) continue
                            throw InvalidQueryException("Write SQL ('$word') is not allowed in db.query(); use db.execute()")
                        } else if (word in TRANSACTION_CONTROL_KEYWORDS && word != "END") {
                            throw InvalidQueryException("Transaction control ('$word') is not allowed in db.query(); use db.transaction() or db.readTransaction()")
                        } else if (word == "PRAGMA") {
                            throw InvalidQueryException("PRAGMA after WITH is not allowed in db.query()")
                        }
                    }
                }
                else -> i++
            }
        }
    }

    private fun validateReadOnlyPragma(sql: String, startIndex: Int) {
        val n = sql.length
        var i = SqlScanner.skipWhitespaceAndComments(sql, startIndex)
        val (firstName, afterFirst) = SqlScanner.readPragmaIdentifier(sql, i)
            ?: throw InvalidQueryException("Malformed or mutating PRAGMA is not allowed in db.query(); use db.execute()")
        i = SqlScanner.skipWhitespaceAndComments(sql, afterFirst)
        val pragmaName = if (i < n && sql[i] == '.') {
            i = SqlScanner.skipWhitespaceAndComments(sql, i + 1)
            val (secondName, afterSecond) = SqlScanner.readPragmaIdentifier(sql, i)
                ?: throw InvalidQueryException("Malformed or mutating PRAGMA is not allowed in db.query(); use db.execute()")
            i = SqlScanner.skipWhitespaceAndComments(sql, afterSecond)
            secondName
        } else {
            firstName
        }

        if (i >= n) {
            if (pragmaName in NON_READONLY_NOARG_PRAGMAS) {
                throw InvalidQueryException("Mutating PRAGMA ('$pragmaName') is not allowed in db.query()")
            }
            return
        }

        if (sql[i] == ';') {
            val tail = SqlScanner.skipWhitespaceAndComments(sql, i + 1)
            if (tail < n) {
                throw InvalidQueryException("Multiple statements are not allowed with PRAGMA in db.query()")
            }
            if (pragmaName in NON_READONLY_NOARG_PRAGMAS) {
                throw InvalidQueryException("Mutating PRAGMA ('$pragmaName') is not allowed in db.query()")
            }
            return
        }

        if (sql[i] == '(') {
            if (pragmaName !in READONLY_ARG_PRAGMAS) {
                throw InvalidQueryException("Mutating or parameterized PRAGMA ('$pragmaName') is not allowed in db.query()")
            }
            val afterParens = SqlScanner.skipBalancedParens(sql, i)
                ?: throw InvalidQueryException("Malformed PRAGMA ('$pragmaName') is not allowed in db.query()")
            var tail = SqlScanner.skipWhitespaceAndComments(sql, afterParens)
            if (tail < n && sql[tail] == ';') {
                tail = SqlScanner.skipWhitespaceAndComments(sql, tail + 1)
            }
            if (tail < n) {
                throw InvalidQueryException("Mutating or malformed PRAGMA ('$pragmaName') is not allowed in db.query()")
            }
            return
        }

        throw InvalidQueryException("Mutating PRAGMA ('$pragmaName') is not allowed in db.query()")
    }
}

internal object SqlScanner {

    fun isOpenParenNext(sql: String, index: Int): Boolean {
        val next = skipWhitespaceAndComments(sql, index)
        return next < sql.length && sql[next] == '('
    }

    fun skipExplainQueryPlan(sql: String, afterExplainIndex: Int): Int {
        var idx = skipWhitespaceAndComments(sql, afterExplainIndex)
        val next = readUnquotedWord(sql, idx)
        if (next != null && next.first == "QUERY") {
            val afterQuery = skipWhitespaceAndComments(sql, next.second)
            val plan = readUnquotedWord(sql, afterQuery)
            if (plan != null && plan.first == "PLAN") {
                idx = skipWhitespaceAndComments(sql, plan.second)
            }
        }
        return idx
    }

    fun skipWhitespaceAndComments(sql: String, start: Int): Int {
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

    fun skipQuotedSpan(sql: String, start: Int): Int {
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

    fun skipBracketedSpan(sql: String, start: Int): Int {
        val n = sql.length
        var i = start + 1
        while (i < n && sql[i] != ']') i++
        return if (i < n) i + 1 else n
    }

    fun skipBalancedParens(sql: String, openParenIndex: Int): Int? {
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

    fun readUnquotedWord(sql: String, start: Int): Pair<String, Int>? {
        if (start >= sql.length || !(sql[start].isLetter() || sql[start] == '_')) return null
        var i = start
        while (i < sql.length && (sql[i].isLetterOrDigit() || sql[i] == '_')) i++
        return sql.substring(start, i).uppercase() to i
    }

    fun readQuotedIdentifier(sql: String, start: Int): Pair<String, Int>? {
        val n = sql.length
        if (start >= n) return null
        val quote = sql[start]
        if (quote != '"' && quote != '`' && quote != '\'') return null
        var i = start + 1
        val sb = StringBuilder()
        while (i < n) {
            val c = sql[i]
            if (c == quote) {
                i++
                if (i < n && sql[i] == quote) {
                    sb.append(quote)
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

    fun readBracketedIdentifier(sql: String, start: Int): Pair<String, Int>? {
        val n = sql.length
        if (start >= n || sql[start] != '[') return null
        var i = start + 1
        while (i < n && sql[i] != ']') i++
        if (i >= n) return null
        val name = sql.substring(start + 1, i).uppercase()
        return if (name.isEmpty()) null else name to (i + 1)
    }

    fun readPragmaIdentifier(sql: String, start: Int): Pair<String, Int>? {
        if (start >= sql.length) return null
        return when (sql[start]) {
            '\'', '"', '`' -> readQuotedIdentifier(sql, start)
            '[' -> readBracketedIdentifier(sql, start)
            else -> readUnquotedWord(sql, start)
        }
    }
}
