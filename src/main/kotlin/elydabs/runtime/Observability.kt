package elydabs.runtime

import kotlin.time.Duration

enum class OperationKind {
    QUERY,
    WRITE,
    TRANSACTION,
    READ_TRANSACTION,
    MIGRATION,
    STREAM,
    SCHEMA_INSPECT,
}

enum class ExecutionLane { WRITER, READER }

enum class OperationOutcome { SUCCESS, FAILURE, CANCELLED }

/**
 * Structured execution event emitted after every database operation completes, fails, or cancels.
 * [fingerprint] never contains bound parameter values.
 */
data class DatabaseEvent(
    val kind: OperationKind,
    val lane: ExecutionLane,
    val duration: Duration,
    val fingerprint: String,
    val affectedRows: Int? = null,
    val outcome: OperationOutcome,
    val errorClass: String? = null,
    val slow: Boolean = false,
    val cleanupWarning: String? = null,
)

fun interface DatabaseEventListener {
    fun onEvent(event: DatabaseEvent)
}

data class DatabaseMetrics(
    val activeOperations: Int,
    val writerQueueLength: Int,
    val rollbackCount: Long,
    val slowQueryCount: Long,
)

internal class OperationMeta(
    var lane: ExecutionLane,
    var fingerprint: String,
    var affectedRows: Int? = null,
    var cleanupWarning: String? = null,
)

/**
 * Produces a parameter-free SQL fingerprint by normalizing whitespace and redacting single-quoted string literals.
 */
internal fun fingerprintSql(sql: String): String {
    val sb = StringBuilder(sql.length)
    var i = 0
    var pendingSpace = false
    while (i < sql.length) {
        val ch = sql[i]
        when {
            ch.isWhitespace() -> {
                if (sb.isNotEmpty()) pendingSpace = true
                i++
            }
            ch == '\'' -> {
                if (pendingSpace) {
                    sb.append(' ')
                    pendingSpace = false
                }
                sb.append("'?'")
                i++
                while (i < sql.length) {
                    if (sql[i] == '\'') {
                        if (i + 1 < sql.length && sql[i + 1] == '\'') {
                            i += 2
                        } else {
                            i++
                            break
                        }
                    } else {
                        i++
                    }
                }
            }
            else -> {
                if (pendingSpace) {
                    sb.append(' ')
                    pendingSpace = false
                }
                sb.append(ch)
                i++
            }
        }
    }
    return sb.toString()
}
