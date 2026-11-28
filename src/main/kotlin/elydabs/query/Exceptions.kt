package elydabs.query

open class DatabaseException(
    message: String,
    cause: Throwable? = null,
    val sqlState: String? = null,
    val vendorCode: Int? = null,
) : RuntimeException(message, cause)

class DatabaseClosedException(message: String) : DatabaseException(message)

class ConnectionFailureException(
    message: String,
    cause: Throwable? = null,
    sqlState: String? = null,
    vendorCode: Int? = null,
) : DatabaseException(message, cause, sqlState, vendorCode)

open class QueryFailureException(
    message: String,
    cause: Throwable? = null,
    sqlState: String? = null,
    vendorCode: Int? = null,
) : DatabaseException(message, cause, sqlState, vendorCode)

class ConstraintViolationException(
    message: String,
    cause: Throwable? = null,
    sqlState: String? = null,
    vendorCode: Int? = null,
) : QueryFailureException(message, cause, sqlState, vendorCode)

class LockTimeoutException(
    message: String,
    cause: Throwable? = null,
    sqlState: String? = null,
    vendorCode: Int? = null,
) : DatabaseException(message, cause, sqlState, vendorCode)

open class TransactionFailureException(
    message: String,
    cause: Throwable? = null,
    sqlState: String? = null,
    vendorCode: Int? = null,
) : DatabaseException(message, cause, sqlState, vendorCode)

class TransactionTimeoutException(
    message: String,
    cause: Throwable? = null,
    sqlState: String? = null,
    vendorCode: Int? = null,
) : TransactionFailureException(message, cause, sqlState, vendorCode)

class CommitOutcomeUncertainException(
    message: String,
    cause: Throwable? = null,
    sqlState: String? = null,
    vendorCode: Int? = null,
) : TransactionFailureException(message, cause, sqlState, vendorCode)

class AffectedRowsMismatchException(
    val expected: Int,
    val actual: Int,
) : DatabaseException("Expected $expected affected row(s), but got $actual")

fun Int.requireAffectedRows(expected: Int): Int {
    if (this != expected) throw AffectedRowsMismatchException(expected, this)
    return this
}

class UnsupportedCapabilityException(message: String) : DatabaseException(message)
class MissingColumnException(message: String) : DatabaseException(message)
class InvalidQueryException(message: String) : DatabaseException(message)
class UnsupportedParameterTypeException(message: String) : DatabaseException(message)

class MigrationException(
    message: String,
    cause: Throwable? = null,
    sqlState: String? = null,
    vendorCode: Int? = null,
) : DatabaseException(message, cause, sqlState, vendorCode)

class SchemaMismatchException(
    message: String,
    cause: Throwable? = null,
) : DatabaseException(message, cause)
