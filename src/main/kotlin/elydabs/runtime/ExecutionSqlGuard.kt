package elydabs.runtime

import elydabs.query.InvalidQueryException

internal object ExecutionSqlGuard {

    private val TRANSACTION_CONTROL_KEYWORDS = setOf(
        "BEGIN", "COMMIT", "END", "ROLLBACK", "SAVEPOINT", "RELEASE",
    )

    private val FORBIDDEN_DB_MAINTENANCE_KEYWORDS = setOf(
        "ATTACH", "DETACH", "VACUUM", "ANALYZE", "REINDEX",
    )

    fun validateExecutionSql(sql: String) {
        var i = 0
        var parenDepth = 0
        var firstWord: String? = null
        var checkingTriggerHeader = false
        var inCreateTrigger = false
        var triggerBlockDepth = 0
        var caseDepth = 0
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
                        throw InvalidQueryException("Extension loading ('load_extension') is not allowed in db.execute()")
                    }
                    i = parsed?.second ?: SqlScanner.skipQuotedSpan(sql, i)
                }
                ch == '[' -> {
                    val parsed = SqlScanner.readBracketedIdentifier(sql, i)
                    if (parsed != null && parsed.first == "LOAD_EXTENSION" && SqlScanner.isOpenParenNext(sql, parsed.second)) {
                        throw InvalidQueryException("Extension loading ('load_extension') is not allowed in db.execute()")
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
                    if (triggerBlockDepth == 0) {
                        val tail = SqlScanner.skipWhitespaceAndComments(sql, i + 1)
                        if (tail < n) {
                            throw InvalidQueryException("Multiple statements are not allowed in db.execute()")
                        }
                        return
                    }
                    i++
                }
                ch.isLetter() || ch == '_' -> {
                    val start = i
                    while (i < n && (sql[i].isLetterOrDigit() || sql[i] == '_')) i++
                    val word = sql.substring(start, i).uppercase()

                    if (word == "LOAD_EXTENSION" && (firstWord == null || SqlScanner.isOpenParenNext(sql, i))) {
                        throw InvalidQueryException("Extension loading ('load_extension') is not allowed in db.execute()")
                    }

                    if (firstWord == null) {
                        if (word == "EXPLAIN") {
                            i = SqlScanner.skipExplainQueryPlan(sql, i)
                            continue
                        }
                        firstWord = word
                        when (word) {
                            "PRAGMA" -> throw InvalidQueryException(
                                "PRAGMA is not allowed in db.execute(); configure via DatabaseConfig or db.migrate(), and read PRAGMAs via db.query()",
                            )
                            in TRANSACTION_CONTROL_KEYWORDS -> throw InvalidQueryException(
                                "Transaction control ('$word') is not allowed in db.execute(); use db.transaction() or db.readTransaction()",
                            )
                            in FORBIDDEN_DB_MAINTENANCE_KEYWORDS -> throw InvalidQueryException(
                                "Database maintenance/attach SQL ('$word') is not allowed in db.execute()",
                            )
                            "CREATE" -> checkingTriggerHeader = true
                            "WITH" -> inWithCte = true
                        }
                        continue
                    }

                    if (checkingTriggerHeader && parenDepth == 0) {
                        when (word) {
                            "TEMP", "TEMPORARY" -> {}
                            "TRIGGER" -> {
                                inCreateTrigger = true
                                checkingTriggerHeader = false
                            }
                            else -> checkingTriggerHeader = false
                        }
                    }

                    if (inCreateTrigger && parenDepth == 0) {
                        when (word) {
                            "CASE" -> caseDepth++
                            "END" -> {
                                if (caseDepth > 0) {
                                    caseDepth--
                                } else if (triggerBlockDepth > 0) {
                                    triggerBlockDepth--
                                    if (triggerBlockDepth == 0) {
                                        inCreateTrigger = false
                                    }
                                }
                            }
                            "BEGIN" -> triggerBlockDepth++
                            "PRAGMA" -> throw InvalidQueryException(
                                "PRAGMA is not allowed in db.execute()",
                            )
                            in FORBIDDEN_DB_MAINTENANCE_KEYWORDS -> throw InvalidQueryException(
                                "Database maintenance/attach SQL ('$word') is not allowed in db.execute()",
                            )
                        }
                        continue
                    }

                    if (inWithCte && parenDepth == 0) {
                        when (word) {
                            "INSERT", "UPDATE", "DELETE", "REPLACE", "SELECT", "VALUES" -> {
                                if (word == "REPLACE" && SqlScanner.isOpenParenNext(sql, i)) {
                                    // scalar REPLACE(...) inside CTE/expression, keep scanning
                                } else {
                                    inWithCte = false
                                }
                            }
                            "PRAGMA" -> throw InvalidQueryException("PRAGMA is not allowed in db.execute()")
                            in TRANSACTION_CONTROL_KEYWORDS -> if (word != "END") {
                                throw InvalidQueryException(
                                    "Transaction control ('$word') is not allowed in db.execute(); use db.transaction() or db.readTransaction()",
                                )
                            }
                            in FORBIDDEN_DB_MAINTENANCE_KEYWORDS -> throw InvalidQueryException(
                                "Database maintenance/attach SQL ('$word') is not allowed in db.execute()",
                            )
                        }
                    } else if (parenDepth == 0) {
                        if (word in FORBIDDEN_DB_MAINTENANCE_KEYWORDS) {
                            throw InvalidQueryException("Database maintenance/attach SQL ('$word') is not allowed in db.execute()")
                        }
                    }
                }
                else -> i++
            }
        }
    }
}
