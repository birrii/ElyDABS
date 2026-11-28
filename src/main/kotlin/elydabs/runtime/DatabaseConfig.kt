package elydabs.runtime

import elydabs.query.ElyDabsDsl
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import java.nio.file.Path
import java.util.logging.Logger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

enum class DatabaseState { NEW, OPENING, OPEN, CLOSING, CLOSED }

data class SqliteConfig(
    val path: Path,
    val wal: Boolean = true,
    val readers: Int = 3,
    val busyTimeout: Duration = 5.seconds,
) {
    init {
        require(readers >= 1) { "readers must be >= 1, got $readers" }
        require(!busyTimeout.isNegative()) { "busyTimeout must be non-negative: $busyTimeout" }
    }
}

data class ExecutionConfig(
    val writeAcquireTimeout: Duration = 10.seconds,
    val readAcquireTimeout: Duration = 10.seconds,
    val queryTimeout: Duration = 10.seconds,
    val transactionTimeout: Duration = 30.seconds,
    val migrationTimeout: Duration = 5.minutes,
    val closeTimeout: Duration = 5.seconds,
    val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    init {
        require(writeAcquireTimeout.isPositive()) { "writeAcquireTimeout must be positive: $writeAcquireTimeout" }
        require(readAcquireTimeout.isPositive()) { "readAcquireTimeout must be positive: $readAcquireTimeout" }
        require(!queryTimeout.isNegative()) { "queryTimeout must be non-negative: $queryTimeout" }
        require(!transactionTimeout.isNegative()) { "transactionTimeout must be non-negative: $transactionTimeout" }
        require(!migrationTimeout.isNegative()) { "migrationTimeout must be non-negative: $migrationTimeout" }
        require(!closeTimeout.isNegative()) { "closeTimeout must be non-negative: $closeTimeout" }
    }
}

data class ObservabilityConfig(
    val slowQueryThreshold: Duration = 1.seconds,
    val listener: DatabaseEventListener? = null,
    val warnLogger: Logger? = Logger.getLogger(Database::class.java.name),
    internal val timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
) {
    init {
        require(!slowQueryThreshold.isNegative()) {
            "slowQueryThreshold must be non-negative: $slowQueryThreshold"
        }
    }
}

data class DatabaseConfig(
    val sqlite: SqliteConfig,
    val execution: ExecutionConfig = ExecutionConfig(),
    val observability: ObservabilityConfig = ObservabilityConfig(),
)

@ElyDabsDsl
class SqliteConfigBuilder internal constructor(private val path: Path) {
    var wal: Boolean = true
    var readers: Int = 3
    var busyTimeout: Duration = 5.seconds

    internal fun build(): SqliteConfig = SqliteConfig(path, wal, readers, busyTimeout)
}

@ElyDabsDsl
class ExecutionConfigBuilder internal constructor() {
    var writeAcquireTimeout: Duration = 10.seconds
    var readAcquireTimeout: Duration = 10.seconds
    var queryTimeout: Duration = 10.seconds
    var transactionTimeout: Duration = 30.seconds
    var migrationTimeout: Duration = 5.minutes
    var closeTimeout: Duration = 5.seconds
    var dispatcher: CoroutineDispatcher = Dispatchers.IO

    internal fun build(): ExecutionConfig =
        ExecutionConfig(
            writeAcquireTimeout = writeAcquireTimeout,
            readAcquireTimeout = readAcquireTimeout,
            queryTimeout = queryTimeout,
            transactionTimeout = transactionTimeout,
            migrationTimeout = migrationTimeout,
            closeTimeout = closeTimeout,
            dispatcher = dispatcher,
        )
}

@ElyDabsDsl
class ObservabilityConfigBuilder internal constructor() {
    var slowQueryThreshold: Duration = 1.seconds
    var listener: DatabaseEventListener? = null
    var warnLogger: Logger? = Logger.getLogger(Database::class.java.name)
    internal var timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic

    internal fun build(): ObservabilityConfig = ObservabilityConfig(
        slowQueryThreshold = slowQueryThreshold,
        listener = listener,
        warnLogger = warnLogger,
        timeSource = timeSource,
    )
}

@ElyDabsDsl
class DatabaseConfigBuilder internal constructor() {
    private var sqliteConfig: SqliteConfig? = null
    private var executionConfig: ExecutionConfig = ExecutionConfig()
    private var observabilityConfig: ObservabilityConfig = ObservabilityConfig()

    fun sqlite(path: String, block: SqliteConfigBuilder.() -> Unit = {}) {
        sqlite(Path.of(path), block)
    }

    fun sqlite(path: Path, block: SqliteConfigBuilder.() -> Unit = {}) {
        sqliteConfig = SqliteConfigBuilder(path).apply(block).build()
    }

    fun execution(block: ExecutionConfigBuilder.() -> Unit) {
        executionConfig = ExecutionConfigBuilder().apply(block).build()
    }

    fun observability(block: ObservabilityConfigBuilder.() -> Unit) {
        observabilityConfig = ObservabilityConfigBuilder().apply(block).build()
    }

    internal fun build(): DatabaseConfig {
        val sqlite = sqliteConfig ?: throw IllegalStateException("sqlite(...) configuration is required")
        return DatabaseConfig(sqlite, executionConfig, observabilityConfig)
    }
}
