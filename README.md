# ElyDABS

[![CI](https://github.com/birrii/ElyDABS/actions/workflows/ci.yml/badge.svg)](https://github.com/birrii/ElyDABS/actions/workflows/ci.yml)

ElyDABS is a Kotlin-native, coroutine-first SQLite database toolkit for the JVM. It provides a typed schema and query DSL, explicit parameterized raw SQL, single-writer / multi-reader execution lanes, implicit `CoroutineContext` transactions, `PRAGMA user_version` migrations, read-only schema drift inspection, and zero-dependency observability. It is not an ORM: rows are materialized into immutable snapshots and mapped explicitly.

**Status and scope:** `0.1.0-SNAPSHOT` (experimental, pre-1.0). SQLite only, JVM only, Kotlin only.

**Requirements:**
- Java 21
- Kotlin `2.4.21` (compiled with `jvmToolchain(21)`)
- `kotlinx-coroutines-core` `1.11.0`
- `org.xerial:sqlite-jdbc` `3.54.1.0` (SQLite >= 3.35 required for `UPSERT` and `RETURNING`)

## Table of Contents

1. [Installation](#installation)
2. [Quick Start](#quick-start)
3. [Database Lifecycle and Configuration](#database-lifecycle-and-configuration)
4. [Schema Definition](#schema-definition)
5. [Querying and Writing](#querying-and-writing)
6. [Raw SQL](#raw-sql)
7. [Transactions](#transactions)
8. [Migrations](#migrations)
9. [Schema Drift Check](#schema-drift-check)
10. [Error Handling and Cancellation](#error-handling-and-cancellation)
11. [Observability](#observability)
12. [Framework Integration](#framework-integration)
13. [Limitations and Known Issues](#limitations-and-known-issues)
14. [Development](#development)
15. [License](#license)

---

## Installation

ElyDABS is not published to a remote Maven repository. Consume it via `mavenLocal()` or Gradle composite builds (`includeBuild`).

Published Maven coordinates (from [build.gradle.kts](build.gradle.kts)):

- **Group:** `elydabs`
- **Artifact:** `ElyDABS`
- **Version:** `0.1.0-SNAPSHOT`

### Option A: Local Maven (`mavenLocal`)

Publish locally from the repository root:

```bash
./gradlew publishToMavenLocal
```

Then declare the dependency in your Gradle Kotlin DSL build:

```kotlin
repositories {
    mavenLocal()
    mavenCentral()
}

dependencies {
    implementation("elydabs:ElyDABS:0.1.0-SNAPSHOT")
    runtimeOnly("org.xerial:sqlite-jdbc:3.54.1.0")
}
```

### Option B: Composite Build (`includeBuild`)

In `settings.gradle.kts`:

```kotlin
includeBuild("../ElyDABS")
```

Then depend on `elydabs:ElyDABS:0.1.0-SNAPSHOT` as above. All three projects under `examples/` use this setup.

### Runtime Driver and Paper/Bukkit Shading

`org.xerial:sqlite-jdbc` is a runtime dependency (`runtimeOnly` in ElyDABS). On standard JVM applications (Ktor, Kord, CLI), include `sqlite-jdbc` on the runtime classpath.

On Paper (`1.21.11+`), Paper bundles `sqlite-jdbc` on the server classpath. Shade ElyDABS, relocate `kotlin` and `kotlinx.coroutines`, exclude `org.xerial:sqlite-jdbc` from the shadow JAR, and load `org.sqlite.JDBC` explicitly in `onEnable()`. See [ADR-0011](docs/adr/0011-paper-packaging-shadow-and-sqlite-driver.md) and [examples/bukkit/build.gradle.kts](examples/bukkit/build.gradle.kts).

---

## Quick Start

```kotlin
import elydabs.query.eq
import elydabs.runtime.database
import elydabs.runtime.migrations
import elydabs.schema.Table
import java.nio.file.Path

object Players : Table("players") {
    val id by long().primaryKey()
    val name by text()
    val coins by long().default(0L)
}

suspend fun quickStartExample(dbPath: Path) {
    val db = database {
        sqlite(dbPath) {
            wal = true
            readers = 3
        }
    }

    db.open()
    try {
        val schemaMigrations = migrations {
            version(1) {
                execute(
                    """
                    CREATE TABLE players (
                        id INTEGER PRIMARY KEY,
                        name TEXT NOT NULL,
                        coins INTEGER NOT NULL DEFAULT 0
                    )
                    """.trimIndent(),
                )
            }
        }
        db.migrate(schemaMigrations)

        val players = db.table(Players)
        players.insert {
            this[Players.id] = 1L
            this[Players.name] = "Ada"
            this[Players.coins] = 100L
        }

        val adaCoins = players.select {
            columns(Players.name, Players.coins)
            where { Players.id eq 1L }
        }.singleOrNull()?.get(Players.coins)

        db.transaction {
            players.update {
                this[Players.coins] = (adaCoins ?: 0L) + 50L
                where { Players.id eq 1L }
            }
        }
    } finally {
        db.close()
    }
}
```

---

## Database Lifecycle and Configuration

Configure a `Database` with the `database { ... }` DSL. No connections are opened until `db.open()` is called.

```kotlin
import elydabs.runtime.DatabaseEventListener
import elydabs.runtime.database
import kotlinx.coroutines.Dispatchers
import java.nio.file.Path
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

fun createConfiguredDatabase(dbPath: Path, listener: DatabaseEventListener) = database {
    sqlite(dbPath) {
        wal = true
        readers = 3
        busyTimeout = 5.seconds
    }
    execution {
        writeAcquireTimeout = 10.seconds
        readAcquireTimeout = 10.seconds
        queryTimeout = 10.seconds
        transactionTimeout = 30.seconds
        migrationTimeout = 5.minutes
        closeTimeout = 5.seconds
        dispatcher = Dispatchers.IO
    }
    observability {
        slowQueryThreshold = 1.seconds
        this.listener = listener
    }
}
```

### Configuration Reference

Defaults match [DatabaseConfig.kt](src/main/kotlin/elydabs/runtime/DatabaseConfig.kt):

| Block | Option | Default | Constraint / Meaning |
|---|---|---|---|
| `sqlite` | `path` | *(required)* | `Path` or `String` path to the SQLite file. |
| `sqlite` | `wal` | `true` | Enables WAL journal mode (`PRAGMA journal_mode = WAL`) and opens dedicated reader connections. When `false`, all reads share the single writer connection with per-read `PRAGMA query_only = ON`/`OFF` ([ADR-0010](docs/adr/0010-single-connection-query-only-enforcement.md)). |
| `sqlite` | `readers` | `3` | Number of read-only connections when `wal = true` (`>= 1`). Ignored when `wal = false`. |
| `sqlite` | `busyTimeout` | `5.seconds` | SQLite `busy_timeout` (`>= 0`). |
| `execution` | `writeAcquireTimeout` | `10.seconds` | Max wait to acquire the writer lane mutex (`> 0`). |
| `execution` | `readAcquireTimeout` | `10.seconds` | Max wait to acquire a reader permit (`> 0`). |
| `execution` | `queryTimeout` | `10.seconds` | Per-statement execution timeout (`>= 0`; `Duration.ZERO` disables). |
| `execution` | `transactionTimeout` | `30.seconds` | Timeout for `db.transaction` and `db.readTransaction` blocks (`>= 0`; `Duration.ZERO` disables). |
| `execution` | `migrationTimeout` | `5.minutes` | Per-version-step timeout for `db.migrate` (`>= 0`; `Duration.ZERO` disables). |
| `execution` | `closeTimeout` | `5.seconds` | Max wait for in-flight operations to drain during `db.close()` before cancelling active statements (`>= 0`). |
| `execution` | `dispatcher` | `Dispatchers.IO` | Base dispatcher from which writer (`limitedParallelism(1)`) and reader (`limitedParallelism(readers)`) lanes are derived. |
| `observability` | `slowQueryThreshold` | `1.seconds` | Threshold above which an operation is flagged `slow = true` and logged (`>= 0`; `Duration.ZERO` disables). |
| `observability` | `listener` | `null` | Optional `DatabaseEventListener` invoked on operation completion. |
| `observability` | `warnLogger` | `Logger.getLogger(Database::class.java.name)` | `java.util.logging.Logger?` for slow-query, listener-failure, and post-commit cleanup warnings (`null` disables JUL logging). |

### State Machine and `close()` Policy

`Database.state` transitions through `DatabaseState`: `NEW -> OPENING -> OPEN -> CLOSING -> CLOSED` ([ADR-0005](docs/adr/0005-lifecycle-and-close-policy.md)).

- `open()` is valid only from `NEW`. Calling operations before `open()` or after `close()` throws `DatabaseClosedException`.
- `close()` is idempotent and suspending. It rejects new operations immediately, waits up to `closeTimeout` for in-flight operations to finish, then cancels active statements via `Statement.cancel()` ([ADR-0006](docs/adr/0006-statement-cancel-sqlite-jdbc.md)) and closes all JDBC connections in `NonCancellable`.

### Threading Model

- **Writer lane:** Single writer JDBC connection guarded by a coroutine `Mutex` and `dispatcher.limitedParallelism(1)`. All writes, write transactions, and migrations serialize on this lane.
- **Reader lane:** When `wal = true`, `readers` dedicated connections initialized with `PRAGMA query_only = ON` ([ADR-0008](docs/adr/0008-readonly-readers-and-query-enforcement.md)), guarded by a `Semaphore(readers)` and `dispatcher.limitedParallelism(readers)`. When `wal = false`, reads run on the writer lane with `PRAGMA query_only = ON` / `OFF` bracketing each read.

---

## Schema Definition

Define tables by subclassing `Table("table_name")`. Column names default to the exact Kotlin property name unless an explicit `name` argument is passed (no automatic camelCase-to-snake_case conversion).

```kotlin
import elydabs.schema.PrimaryKey
import elydabs.schema.StringSqlType
import elydabs.schema.Table
import elydabs.schema.mappedSqlType
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

enum class Role { MEMBER, ADMIN }

val RoleSqlType = mappedSqlType(
    base = StringSqlType(),
    encode = Role::name,
    decode = Role::valueOf,
)

object Memberships : Table("memberships") {
    val guildId by long("guild_id")
    val playerId by uuid("player_id")
    val role by custom(RoleSqlType).default(Role.MEMBER)
    val nickname by varchar(64).nullable()
    val balance by bigDecimal(scale = 2).default(BigDecimal("0.00"))
    val joinedAt by instant("joined_at")

    // Explicit PrimaryKey return type is required by Kotlin property override rules
    override val primaryKey: PrimaryKey = compositeKey(guildId, playerId)
}
```

### Column Type Mapping

| Builder Method | Kotlin Type | SQLite Type | Notes |
|---|---|---|---|
| `int(name?)` | `Int` | `INTEGER` | 32-bit signed integer. |
| `long(name?)` | `Long` | `INTEGER` | 64-bit signed integer. |
| `double(name?)` | `Double` | `REAL` | IEEE 754 double. |
| `boolean(name?)` | `Boolean` | `INTEGER` | Encoded as `1` (`true`) / `0` (`false`). |
| `varchar(length, name?)` | `String` | `TEXT` | `length` must be `> 0`; stored as SQLite `TEXT`. |
| `text(name?)` | `String` | `TEXT` | Unbounded text. |
| `uuid(name?)` | `UUID` | `TEXT` | Standard string representation (`UUID.toString()`). |
| `uuidBinary(name?)` | `UUID` | `BLOB` | 16-byte big-endian binary representation. |
| `instant(name?)` | `Instant` | `INTEGER` | Epoch milliseconds (`toEpochMilli()` / `ofEpochMilli()`). Sub-millisecond precision is truncated. |
| `blob(name?)` | `ByteArray` | `BLOB` | Raw byte array. |
| `bigDecimal(scale = 2, name?)` | `BigDecimal` | `INTEGER` | Fixed-scale 64-bit integer (`movePointRight(scale).longValueExact()`) for exact comparison and `ORDER BY` ([ADR-0004](docs/adr/0004-bigdecimal-fixed-scale-integer.md)). |
| `custom(type, name?)` | `T : Any` | `type.sqlTypeName` | Accepts any non-nullable `SqlType<T>` (including `mappedSqlType(...)`); chain `.nullable()` on the column builder. |

### Constraints and Modifiers

- `.nullable()`: Makes a column nullable (`Column<T?>`).
- `.default(value)`: Sets a column default value for `createIfAbsent()` DDL.
- `.primaryKey()`: Marks a single-column primary key. Cannot be combined with `override val primaryKey`.
- `override val primaryKey: PrimaryKey = compositeKey(colA, colB)`: Declares a composite primary key. The explicit `: PrimaryKey` type annotation is required because `Table.primaryKey` is declared as `open val primaryKey: PrimaryKey? = null`.
- Identifiers are validated on `table.freeze()` (invoked automatically by `db.table(table)`) and double-quoted by the dialect.

---

## Querying and Writing

Bind a `Table` to a `Database` with `val tbl = db.table(MyTable)`.

### Writes and `RETURNING`

- `insert { ... }`: Returns affected row count (`Int`).
- `insertOrIgnore { ... }`: Inserts or ignores conflicts (`INSERT OR IGNORE`).
- `insertAndGetKey { ... }`: Returns generated `Long?` key.
- `upsert(vararg conflictOn) { ...; onConflictUpdate { ... } }`: SQLite `INSERT ... ON CONFLICT(...) DO UPDATE SET ...`.
- `insertAll(items) { item -> ... }`: Batch insert across an `Iterable`.
- `update { ...; where { ... } }` / `delete { where { ... } }`: Require a `where` predicate; omitting it throws `InvalidQueryException`.
- `updateAll { ... }` / `deleteAll()`: Explicit full-table update/delete.
- `insertReturning`, `upsertReturning`, `updateReturning`, `deleteReturning`: Return `List<Row>` for columns declared via `returning(col1, col2)`. Calling `returning(...)` inside a non-returning write method throws `InvalidQueryException`.
- `createIfAbsent()`, `drop(ifExists = true)`, `truncate()`: Explicit DDL/table helpers.

```kotlin
import elydabs.query.desc
import elydabs.query.eq
import elydabs.query.gte
import elydabs.query.minus
import elydabs.query.plus
import elydabs.runtime.Database
import elydabs.schema.Table

object Items : Table("items") {
    val id by long().primaryKey()
    val category by text()
    val price by long()
}

suspend fun writeAndQueryExample(db: Database) {
    val items = db.table(Items)
    items.createIfAbsent()

    val inserted = items.insertReturning {
        this[Items.id] = 1L
        this[Items.category] = "tools"
        this[Items.price] = 250L
        returning(Items.id, Items.price)
    }.single()
    check(inserted[Items.price] == 250L)

    items.upsert(Items.id) {
        this[Items.id] = 1L
        this[Items.category] = "tools"
        this[Items.price] = 300L
        onConflictUpdate {
            this[Items.price] = Items.price + 50L
        }
    }

    val updated = items.updateReturning {
        this[Items.price] = Items.price - 25L
        where { Items.id eq 1L }
        returning(Items.price)
    }.single()
    check(updated[Items.price] == 275L)

    val deleted = items.deleteReturning {
        where { Items.price gte 200L }
        returning(Items.id)
    }
    check(deleted.size == 1)
}
```

### Selecting, Predicates, Joins, and Aggregations

**Predicates and operators** (in `elydabs.query`):
- Comparison: `eq`, `neq`, `gt`, `gte`, `lt`, `lte` (column-to-value and column-to-column)
- Pattern / set / null: `like`, `inList`, `isNull()`, `isNotNull()`
- Logical: `and`, `or`
- Arithmetic (on `Int`, `Long`, `Double` expressions): `+`, `-`
- Ordering: `.asc()`, `.desc()`
- Aggregations & aliasing: `countAll()`, `count(col)`, `sum(col)`, `min(col)`, `max(col)`, `avg(col)`, `projection alias "name"`

**Joins:** Single two-table `innerJoin(OtherTable) { ... }` or `leftJoin(OtherTable) { ... }` inside `select { ... }`. Multi-table joins and self-joins are rejected with `InvalidQueryException` (use raw SQL instead). For columns from an unmatched `LEFT JOIN`, read values with `row.getOrNull(OtherTable.col)` because `row[nonNullableCol]` throws `InvalidQueryException` on SQL `NULL`.

**Terminal operations on `Query<R>`:** `toList()`, `firstOrNull()`, `singleOrNull()`, `count()`, `exists()`, `page(page, pageSize)`, `asFlow()`, plus pure `map { ... }`, `limit(n)`, `offset(n)`, and `compile()`.

```kotlin
import elydabs.query.alias
import elydabs.query.asc
import elydabs.query.countAll
import elydabs.query.desc
import elydabs.query.eq
import elydabs.query.gt
import elydabs.query.sum
import elydabs.runtime.Database
import elydabs.schema.Table

object Orders : Table("orders") {
    val id by long().primaryKey()
    val customerId by long("customer_id")
    val total by long()
}

object Customers : Table("customers") {
    val id by long().primaryKey()
    val name by text()
}

suspend fun joinAggregateAndPaginationExample(db: Database) {
    val customers = db.table(Customers)
    val orders = db.table(Orders)
    customers.createIfAbsent()
    orders.createIfAbsent()

    customers.insert {
        this[Customers.id] = 1L
        this[Customers.name] = "Grace"
    }
    orders.insertAll(listOf(10L to 100L, 11L to 200L, 12L to 300L)) { (id, total) ->
        this[Orders.id] = id
        this[Orders.customerId] = 1L
        this[Orders.total] = total
    }

    val orderCount = countAll() alias "order_count"
    val totalSpent = sum(Orders.total) alias "total_spent"

    val summary = customers.select {
        leftJoin(Orders) { Customers.id eq Orders.customerId }
        columns(Customers.name, orderCount, totalSpent)
        groupBy(Customers.id, Customers.name)
        orderBy(Customers.id.asc())
    }.singleOrNull()!!
    check(summary[orderCount] == 3L)
    check(summary[totalSpent] == 600L)

    // Offset pagination via page(page, pageSize)
    val page1 = orders.select {
        orderBy(Orders.id.asc())
    }.page(page = 1, pageSize = 2)
    check(page1.items.size == 2 && page1.hasNext)

    // Keyset pagination using last seen id
    val lastId = page1.items.last()[Orders.id]
    val nextSlice = orders.select {
        where { Orders.id gt lastId }
        orderBy(Orders.id.asc())
        limit(2)
    }.toList()
    check(nextSlice.size == 1 && nextSlice.single()[Orders.id] == 12L)
}
```

### Streaming with `asFlow()`

`Query<R>.asFlow()` and `RawQuery<R>.asFlow()` return a cold `Flow<R>`:

- Rows are fetched on the reader lane in batches of up to `256` rows (`AS_FLOW_BATCH_SIZE = 256`) and emitted 1-by-1 with downstream backpressure (`DATABASE_DESIGN.md` §12).
- **Prohibited inside transactions:** Collecting `asFlow()` inside `db.transaction` or `db.readTransaction` throws `TransactionFailureException`.
- **Prohibited re-entrant database calls inside `collect`:** Calling another operation on the same `Database` inside `asFlow().collect { ... }` would deadlock on reader/writer permits; ElyDABS tracks the active collector `Job` tree and throws `InvalidQueryException` immediately ([ADR-0016](docs/adr/0016-flow-collection-reentrancy-guard.md)). Do not detach the collector `Job` tree with `.flowOn(...)` or `.buffer(...)` if you rely on this guard.

```kotlin
import elydabs.query.asc
import elydabs.runtime.Database
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList

suspend fun streamingExample(db: Database): List<Long> {
    val orders = db.table(Orders)
    return orders.select {
        orderBy(Orders.id.asc())
    }.map { it[Orders.id] }
        .asFlow()
        .take(2)
        .toList()
}
```

---

## Raw SQL

Use `db.query(sql, vararg params)` for read-only queries and `db.execute(sql, vararg params)` for DDL, multi-table joins, CTEs, or SQLite-specific statements not covered by the DSL. All parameter values are bound via `?` placeholders; never interpolate user values into SQL strings.

**Supported raw parameter types** (`bindRawParameter` in [RawSql.kt](src/main/kotlin/elydabs/query/RawSql.kt)):
`Int`, `Long`, `Boolean`, `String`, `UUID`, `Instant`, `Double`, `ByteArray`, `null`. Any other type throws `UnsupportedParameterTypeException`.

```kotlin
import elydabs.runtime.Database

suspend fun rawSqlExample(db: Database): Long {
    db.execute(
        "INSERT INTO orders (id, customer_id, total) VALUES (?, ?, ?)",
        99L,
        1L,
        450L,
    )
    return db.query(
        "SELECT SUM(total) AS grand_total FROM orders WHERE customer_id = ?",
        1L,
    ).singleOrNull()!!.long("grand_total")
}
```

### Rejected Raw SQL Statements

Both `db.query` and `db.execute` enforce lexical SQL guards ([ADR-0010](docs/adr/0010-single-connection-query-only-enforcement.md), [ADR-0015](docs/adr/0015-raw-sql-execution-and-query-guards.md)). Rejected statements throw `InvalidQueryException` before touching SQLite:

| Statement Category | `db.query` | `db.execute` | Reason |
|---|---|---|---|
| Data writes (`INSERT`, `UPDATE`, `DELETE`, `REPLACE INTO`, `CREATE`, `ALTER`, `DROP`, `WITH ... INSERT/UPDATE/DELETE`) | Rejected | Allowed | `db.query` is strictly read-only and may run on `PRAGMA query_only = ON` readers. |
| Transaction control (`BEGIN`, `COMMIT`, `END`, `ROLLBACK`, `SAVEPOINT`, `RELEASE`) | Rejected | Rejected | Transactions are managed exclusively by `db.transaction` / `db.readTransaction`. |
| Connection/DB-mutating `PRAGMA` (`PRAGMA foreign_keys = OFF`, `PRAGMA query_only = OFF`, `PRAGMA journal_mode = ...`, `PRAGMA user_version = ...`, `PRAGMA wal_checkpoint`, `PRAGMA optimize`, etc.) | Rejected | Rejected | Mutating connection state breaks lane invariants; configure via `DatabaseConfig` or `db.migrate`. |
| Read-only `PRAGMA` (`PRAGMA table_info(...)`, `PRAGMA user_version`, `PRAGMA query_only`, etc.) | Allowed | Rejected | Use `db.query` for read-only inspection. |
| Maintenance & attachment (`ATTACH`, `DETACH`, `VACUUM`, `VACUUM INTO`, `ANALYZE`, `REINDEX`) | Rejected | Rejected | Prevents cross-database attachment and unexpected lock/file-level side effects. |
| Extension loading (`load_extension(...)`) | Rejected | Rejected | Blocks arbitrary native library loading. |
| Multi-statement strings (`stmt1; stmt2`) | Rejected | Rejected (except inside `CREATE TRIGGER ... BEGIN ...; END`) | Prevents smuggling trailing statements past guards. |

---

## Transactions

ElyDABS propagates the active transaction implicitly via `CoroutineContext` ([ADR-0009](docs/adr/0009-coroutine-context-transactions.md)).

- **`db.transaction { ... }`:** Acquires the writer lane and starts a `BEGIN IMMEDIATE` transaction ([ADR-0007](docs/adr/0007-begin-immediate-sqlite-jdbc.md)). Commits on normal return; rolls back on exception or cancellation.
- **`db.readTransaction { ... }`:** Acquires a reader connection (or writer lane if `wal = false`), establishes a WAL read snapshot immediately, rejects writes (`TransactionFailureException`), and ends cleanly with rollback.
- **No nesting or concurrent child coroutines:** Nested `transaction` / `readTransaction` on the same `Database` and concurrent child coroutines accessing the same active transaction throw `TransactionFailureException` ([ADR-0009](docs/adr/0009-coroutine-context-transactions.md)).
- **Interrupt poisoning:** Interrupting or timing out a write statement causes SQLite to implicitly roll back the active transaction while JDBC still reports `autoCommit == false`. ElyDABS immediately poisons the `ActiveTransaction` so any subsequent statement or `commit()` fails with `TransactionFailureException`, even if the caller caught the first exception ([ADR-0013](docs/adr/0013-transaction-interrupt-poisoning.md)).
- **Transaction timeout:** Governed by `execution.transactionTimeout` (`30.seconds` default). Expiration cancels the block, poisons the transaction, rolls back, and throws `TransactionTimeoutException`.
- **Cancel around commit:** If the coroutine is cancelled while `commit()` is executing, the caller receives `CancellationException`, but SQLite may already have committed the data (`DATABASE_DESIGN.md` §11).
- **Post-commit cleanup healing:** If `commit()` succeeds and subsequent cleanup (`autoCommit = true` or `PRAGMA foreign_keys = ON`) fails, the committed result is returned without throwing, the dirty connection is silently replaced, and a warning event is recorded ([ADR-0014](docs/adr/0014-cleanup-error-handling-and-connection-healing.md)).
- **Do not perform external I/O inside transaction blocks:** Network calls, Discord/HTTP requests, or long `delay` inside `db.transaction` hold the single SQLite writer lane for the entire duration and can trigger `TransactionTimeoutException` or `LockTimeoutException` for other writers.

### Money Transfer Example

```kotlin
import elydabs.query.and
import elydabs.query.eq
import elydabs.query.gte
import elydabs.query.minus
import elydabs.query.plus
import elydabs.query.requireAffectedRows
import elydabs.runtime.Database
import elydabs.schema.Table

object Accounts : Table("accounts") {
    val id by long().primaryKey()
    val balance by long()
}

suspend fun transferFunds(db: Database, fromId: Long, toId: Long, amount: Long) {
    require(amount > 0) { "Transfer amount must be positive" }
    val accounts = db.table(Accounts)
    db.transaction {
        accounts.update {
            this[Accounts.balance] = Accounts.balance - amount
            where { (Accounts.id eq fromId) and (Accounts.balance gte amount) }
        }.requireAffectedRows(1)

        accounts.update {
            this[Accounts.balance] = Accounts.balance + amount
            where { Accounts.id eq toId }
        }.requireAffectedRows(1)
    }
}
```

---

## Migrations

Schema evolution uses SQLite's `PRAGMA user_version` with explicit, contiguous, forward-only steps starting at version `1` ([ADR-0012](docs/adr/0012-sqlite-migrations-and-foreign-key-rebuild.md)).

- `db.migrate(migrations, timeout = config.execution.migrationTimeout)` is never called automatically during `open()`.
- Calling `migrate` inside an active transaction throws `TransactionFailureException`.
- If the database `user_version` is higher than `migrations.latestVersion`, `migrate` throws `MigrationException` (downgrades are not supported).
- Each pending version executes in its own `BEGIN IMMEDIATE` transaction that sets `PRAGMA user_version = <n>` before committing. `migrationTimeout` (`5.minutes` default; `Duration.ZERO` disables) applies **per migration step**, independent of `transactionTimeout`.
- For SQLite table rebuilds on tables referenced by foreign keys, pass `disableForeignKeys = true`. ElyDABS sets `PRAGMA foreign_keys = OFF` before opening the step transaction, runs `PRAGMA foreign_key_check` before committing (rolling back with `MigrationException` on any violation), and restores `PRAGMA foreign_keys = ON` in `NonCancellable`.

```kotlin
import elydabs.runtime.Database
import elydabs.runtime.MigrationReport
import elydabs.runtime.migrations
import kotlin.time.Duration.Companion.minutes

suspend fun runMigrationsExample(db: Database): MigrationReport {
    val plan = migrations {
        version(1) {
            execute("CREATE TABLE guilds (id INTEGER PRIMARY KEY, name TEXT NOT NULL)")
            execute(
                """
                CREATE TABLE guild_notes (
                    id INTEGER PRIMARY KEY,
                    guild_id INTEGER NOT NULL REFERENCES guilds(id),
                    body TEXT NOT NULL
                )
                """.trimIndent(),
            )
        }
        version(2, disableForeignKeys = true) {
            execute("CREATE TABLE guilds_new (id INTEGER PRIMARY KEY, name TEXT NOT NULL, tier TEXT NOT NULL DEFAULT 'free')")
            execute("INSERT INTO guilds_new (id, name) SELECT id, name FROM guilds")
            execute("DROP TABLE guilds")
            execute("ALTER TABLE guilds_new RENAME TO guilds")
        }
    }
    return db.migrate(plan, timeout = 10.minutes)
}
```

---

## Schema Drift Check

`db.schema.inspect()` reads SQLite metadata (`sqlite_master`, `PRAGMA table_info`, `index_list`, `index_info`, `foreign_key_list`) strictly read-only. `db.schema.check(tables)` compares declared `Table` definitions against the live database without modifying anything.

Detected `SchemaDrift` types:
- `SchemaDrift.MissingTable`
- `SchemaDrift.MissingColumn`
- `SchemaDrift.ExtraColumn`
- `SchemaDrift.TypeMismatch`
- `SchemaDrift.NullabilityMismatch`
- `SchemaDrift.PrimaryKeyMismatch`

```kotlin
import elydabs.runtime.Database
import elydabs.runtime.SchemaCheckReport

suspend fun verifySchemaExample(db: Database): SchemaCheckReport {
    val report = db.schema.check(Players)
    if (!report.isClean) {
        // Inspect report.drifts (read-only; ElyDABS never alters tables automatically)
    }
    return report
}
```

---

## Error Handling and Cancellation

All runtime exceptions extend `DatabaseException` ([Exceptions.kt](src/main/kotlin/elydabs/query/Exceptions.kt)) and preserve `cause`, `sqlState`, and `vendorCode` when originating from JDBC.

| Exception | When Thrown | Retryable? |
|---|---|---|
| `DatabaseClosedException` | Operation called before `open()` or during/after `close()`. | No (reopen/new lifecycle required). |
| `ConnectionFailureException` | Connection open, PRAGMA init, or dirty-connection replacement fails. | Only after underlying I/O issue resolves. |
| `LockTimeoutException` | Waiting for writer mutex (`writeAcquireTimeout`), reader permit (`readAcquireTimeout`), or SQLite `SQLITE_BUSY`. | Yes (bounded backoff). |
| `TransactionTimeoutException` | `transaction`, `readTransaction`, or `migrate` step exceeds configured timeout. | Only if operation is idempotent and block is shortened. |
| `CommitOutcomeUncertainException` | JDBC `commit()` threw `SQLException`; transaction may or may not have committed. | Verify state before retrying. |
| `TransactionFailureException` | Nested/stale/poisoned transaction, write in `readTransaction`, `asFlow()` inside tx, rollback/begin error. | Depends on cause; fix misuse for nesting/stale/read-only. |
| `ConstraintViolationException` | SQLite `UNIQUE`, `PRIMARY KEY`, `FOREIGN KEY`, `NOT NULL`, or `CHECK` constraint violation. | No (business/data error). |
| `QueryFailureException` | General SQL execution error or per-statement `queryTimeout` interruption. | Transient timeout: possibly; syntax/schema error: no. |
| `AffectedRowsMismatchException` | `Int.requireAffectedRows(expected)` sees a different affected row count. | Domain-dependent (e.g., optimistic check failed). |
| `InvalidQueryException` | Wrong column owner, unfiltered `update`/`delete`, forbidden raw SQL, re-entrant `asFlow()` DB call, `NULL` in non-nullable `Row` projection. | No (programming/query error). |
| `MissingColumnException` | Accessing a column/projection not selected in `Row` or `RawRow`. | No. |
| `UnsupportedParameterTypeException` | Unsupported type passed to raw SQL `params`. | No. |
| `UnsupportedCapabilityException` | Operation not supported by the active dialect. | No. |
| `MigrationException` | Invalid/non-contiguous versions, downgrade attempt, or `PRAGMA foreign_key_check` failure. | No. |
| `SchemaMismatchException` | Reserved for explicit schema mismatch failures. | No. |
| `SchemaException` | Invalid table/column/PK definition in `Table` or `SqlType` (`elydabs.schema`). | No. |

**Cancellation rule:** `CancellationException` is never wrapped into `DatabaseException` and is never swallowed.

**Uncertain commits:** When `CommitOutcomeUncertainException` is thrown (or `CancellationException` occurs during `commit()`), query the persisted business state (for example, by checking an idempotency key or ledger row) before re-submitting a non-idempotent write.

---

## Observability

Configure `observability { ... }` inside `database { ... }` to receive structured `DatabaseEvent` records measured with `kotlin.time.TimeSource.Monotonic` and query point-in-time `db.metrics()` ([Observability.kt](src/main/kotlin/elydabs/runtime/Observability.kt)).

- **Events (`DatabaseEvent`):** `kind` (`OperationKind`), `lane` (`WRITER` / `READER`), `duration`, `fingerprint`, `affectedRows`, `outcome` (`SUCCESS`, `FAILURE`, `CANCELLED`), `errorClass`, `slow`, `cleanupWarning`.
- **Metrics (`DatabaseMetrics` via `db.metrics()`):** `activeOperations`, `writerQueueLength`, `rollbackCount`, `slowQueryCount`.
- **No sensitive values:** Bound parameter values are never included in `DatabaseEvent` or warnings. `fingerprintSql` normalizes whitespace and redacts single-quoted SQL literals to `'?'`. `errorClass` records only the exception simple class name.
- **Listener isolation:** Non-cancellation exceptions thrown by a listener are caught and logged to `warnLogger` without failing the database operation.

```kotlin
import elydabs.runtime.DatabaseEvent
import elydabs.runtime.database
import java.nio.file.Path
import kotlin.time.Duration.Companion.milliseconds

suspend fun observabilityExample(dbPath: Path): List<DatabaseEvent> {
    val events = mutableListOf<DatabaseEvent>()
    val db = database {
        sqlite(dbPath)
        observability {
            slowQueryThreshold = 200.milliseconds
            listener = { event -> events += event }
        }
    }
    db.open()
    try {
        db.query("SELECT 1 AS ok").singleOrNull()
        val snapshot = db.metrics()
        check(snapshot.activeOperations == 0)
    } finally {
        db.close()
    }
    return events
}
```

---

## Framework Integration

ElyDABS core has zero framework dependencies. Reference integrations live under `examples/`.

### Ktor

Open `Database` during application startup, subscribe `ApplicationStopping` to drain/close, and enable `HttpRequestLifecycle` so cancelled HTTP requests cancel in-flight reads while critical writes run on an application-owned scope. See [examples/ktor/src/main/kotlin/elydabs/example/ktor/Application.kt](examples/ktor/src/main/kotlin/elydabs/example/ktor/Application.kt).

```kotlin
// Excerpt from examples/ktor/src/main/kotlin/elydabs/example/ktor/Application.kt
monitor.subscribe(ApplicationStarted) {
    service.markReady()
}
monitor.subscribe(ApplicationStopping) {
    service.initiateShutdown()
}
db.open()
service.initSchema()
```

### Paper / Bukkit

Load `org.sqlite.JDBC` in `onEnable()`, keep database calls off the main server tick thread on a plugin `CoroutineScope`, dispatch world/player mutations back to the server main thread via the scheduler, and drain `db.close()` in `onDisable()`. Shade and relocate `kotlin`/`kotlinx.coroutines` while excluding `org.xerial:sqlite-jdbc` ([ADR-0011](docs/adr/0011-paper-packaging-shadow-and-sqlite-driver.md)). See [examples/bukkit/src/main/kotlin/elydabs/example/bukkit/plugin/ElyDabsExamplePlugin.kt](examples/bukkit/src/main/kotlin/elydabs/example/bukkit/plugin/ElyDabsExamplePlugin.kt).

```kotlin
// Excerpt from examples/bukkit/src/main/kotlin/elydabs/example/bukkit/plugin/ElyDabsExamplePlugin.kt
override fun onEnable() {
    Class.forName("org.sqlite.JDBC")
    Files.createDirectories(dataFolder.toPath())

    val db = database {
        sqlite(dataFolder.toPath().resolve("elydabs-example.db")) {
            wal = true
            readers = 3
            busyTimeout = 5.seconds
        }
    }
    service = HomeEconomyService(db)
}
```

### Kord

Discord requires acknowledging slash-command interactions within ~3 seconds. Defer the interaction response before executing database queries, then send the follow-up response. See [examples/kord/src/main/kotlin/elydabs/example/kord/KordBotApp.kt](examples/kord/src/main/kotlin/elydabs/example/kord/KordBotApp.kt).

```kotlin
// Excerpt from examples/kord/src/main/kotlin/elydabs/example/kord/KordBotApp.kt
suspend fun handleRank(guildId: Long, userId: Long, responder: DeferredInteractionResponder) {
    // Always defer BEFORE touching the database to stay within Discord's 3-second ack window
    responder.defer()
    val record = service.getUserXp(guildId, userId)
    if (record == null) {
        responder.respond("No XP recorded yet.")
    } else {
        responder.respond("Level ${record.level} (${record.xp} XP)")
    }
}
```

---

## Limitations and Known Issues

- **Single-process assumption:** ElyDABS is designed for a single JVM process owning one SQLite database file. Multi-process write coordination, migration locks, and migration checksums are not implemented.
- **SQLite version requirements:** `UPSERT` requires SQLite >= 3.24; `RETURNING` requires SQLite >= 3.35 (satisfied by `sqlite-jdbc 3.54.1.0`).
- **No nested transactions or savepoints:** Nested `db.transaction` / `db.readTransaction` calls throw `TransactionFailureException`; `SAVEPOINT` / `RELEASE` are rejected in raw SQL.
- **No Folia compatibility claim:** The Bukkit/Paper example targets Paper's standard scheduler; Folia regionized scheduling is not tested or claimed.
- **Unverified live runtime environments:**
  - `examples/bukkit` passes domain unit tests and `verifyShadowJar` structural verification, but has **not** been smoke-tested on a live Paper server.
  - `examples/kord` passes domain/command handler unit tests, but has **not** been connected to a live Discord Gateway.
- **`asFlow()` re-entrancy guard caveat:** The `Job`-tree check ([ADR-0016](docs/adr/0016-flow-collection-reentrancy-guard.md)) catches direct re-entrant DB calls inside `collect { ... }`, but operators that detach the coroutine `Job` hierarchy (such as `.flowOn(...)` or `.buffer(...)`) bypass it and can still hit `LockTimeoutException`.
- **JDBC cancellation limits:** Cancellation interrupts running SQLite statements via `Statement.cancel()`, which may take a short time to interrupt long-running native loops and leaves commit outcome uncertain if triggered during `commit()` ([ADR-0006](docs/adr/0006-statement-cancel-sqlite-jdbc.md)).

---

## Development

### Verification Commands

```bash
# Root build + unit & integration tests (excludes @Tag("benchmark") and @Tag("stress"))
./gradlew clean check --console=plain

# Examples (each uses includeBuild("../.."))
./gradlew -p examples/ktor clean check --console=plain
./gradlew -p examples/bukkit clean check --console=plain
./gradlew -p examples/kord clean check --console=plain

# Concurrency stress harness (default 50 rounds, 4 parallel workers + background WAL load)
./gradlew stressTest --console=plain
./gradlew stressTest -PstressRounds=10 --console=plain

# Microbenchmarks (@Tag("benchmark"))
./gradlew benchmarkTest --console=plain
```

### Repository Layout

- `src/main/kotlin/elydabs/schema/` — `Table`, `Column`, `SqlType`, `mappedSqlType`
- `src/main/kotlin/elydabs/query/` — Immutable AST, DSL builders, `Row`/`RawRow`, raw SQL binding, exception hierarchy
- `src/main/kotlin/elydabs/sqlite/` — `SqliteDialect` SQL compilation
- `src/main/kotlin/elydabs/jdbc/` — `JdbcAdapter` and statement cancellation slots
- `src/main/kotlin/elydabs/runtime/` — `Database`, `ExecutionLanes`, `TransactionRunner`, `MigrationRunner`, `StreamingRunner`, `Observability`, `SchemaInspector`, `ReadOnlySqlGuard`, `ExecutionSqlGuard`
- `examples/` — Standalone Gradle consumers (`ktor`, `bukkit`, `kord`)
- `docs/` — Design intent ([docs/DATABASE_DESIGN.md](docs/DATABASE_DESIGN.md)), ADR index ([docs/adr/README.md](docs/adr/README.md)), implementation and hardening reports ([docs/REPORT.md](docs/REPORT.md), [docs/HARDENING.md](docs/HARDENING.md), [docs/POLISH.md](docs/POLISH.md))

---

## License

No license file is present yet.
