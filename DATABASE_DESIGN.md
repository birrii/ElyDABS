# ElyDABS — Kotlin-native Database Toolkit

> Technical Design Document · v0.2 · Proposed architecture

## 1. Tầm nhìn và định vị

Một wrapper mỏng quanh JDBC/SQLite cho các dự án Kotlin của tác giả: Bukkit/Paper plugin, Kord bot, Ktor backend. Database là một object rõ ràng (database, table, row, transaction) với API nhất quán, thay cho JDBC boilerplate, dispatcher và connection management ở từng consumer.

Thư viện **không** tập trung vào việc xây statement. Typed DSL chỉ phủ các thao tác CRUD phổ biến; truy vấn phức tạp dùng raw SQL có parameter và map về `Row` (xem 6.5). Raw SQL là công dân hạng nhất, không phải lối thoát bất đắc dĩ.

Không phải full ORM. Không cạnh tranh Exposed/SQLDelight, không hỗ trợ Java consumer, không tối đa hóa số người dùng.

Mô hình phát triển là agent-driven: tài liệu này là nguồn sự thật, API giữ nhỏ, quy ước rõ, test là tiêu chí chấp nhận (xem mục 20).

**Vì sao tự làm thay vì dùng thư viện có sẵn:**

1. Transaction/cancellation semantics coroutine-first, tường minh.
2. Chiến lược SQLite (WAL, 1 writer, N reader) là mặc định có sẵn thay vì tự cấu hình ở mỗi project.
3. Bề mặt API nhỏ để agent giữ nhất quán qua nhiều project.

Nếu spike ở Phase 0 cho thấy một thư viện có sẵn cộng wrapper mỏng đáp ứng tốt hơn, dừng ở đó là kết quả hợp lệ.

## 2. Design principles

- Kotlin-only: ưu tiên idiomatic Kotlin, không thiết kế API vì Java interoperability.
- Coroutine-first: mọi I/O có thể suspend; structured concurrency, cancellation và lifecycle là phần cốt lõi.
- Thin by default: chỉ có abstraction khi một use case thực tế cần; không dựng hệ thống query tổng quát.
- Object-first: database, table, column và query là đối tượng có hành vi rõ ràng.
- Type-safe: generic type, nullability và typed expression thay cho string SQL ở value API.
- Explicit I/O: khai báo schema, xây query và compile không thực hiện I/O.
- Immutable query model: query có thể tái sử dụng và chia sẻ an toàn.
- Composition over inheritance: interface nhỏ, extension và composition; Table subclass chỉ là DSL tiện dụng.
- No hidden magic: không entity proxy, lazy loading ngầm, tự chạy migration phá hủy dữ liệu, hay tự đổi tên cột.
- SQL không bị che giấu: luôn xem được SQL sinh ra; raw SQL có parameter luôn khả dụng.
- Framework-agnostic core: không import Bukkit, Kord hay Ktor; adapter nằm ngoài core.
- Minimal dependencies: Kotlin stdlib, kotlinx.coroutines, JDBC và SQLite driver. Không pool bên thứ ba cho SQLite.
- Personal-first: chỉ thêm khi có use case thực tế; không cần hỗ trợ mọi dialect hoặc mọi phiên bản Kotlin.

## 3. Phạm vi và non-goals

**MVP:** SQLite (WAL), schema declaration, createIfAbsent/drop/truncate, typed CRUD gồm `insertOrIgnore`, `upsert` và batch insert, raw SQL có parameter, predicate AST nhỏ, transaction, coroutine runtime với writer/reader lane, lifecycle, integration tests.

**Sau MVP, theo thứ tự ưu tiên:** versioned migration tối giản (mục 13), index/foreign key trong DSL (trong lúc chờ: viết raw DDL trong migration), pagination, join, aggregation, streaming, drift check chỉ-đọc, MariaDB/PostgreSQL.

**Không thuộc phạm vi:** full ORM, entity tracking, lazy relationship, distributed transaction, reactive cache, automatic destructive migration, schema diff tự động, Kotlin Multiplatform, query optimizer, abstraction đa dialect trước khi có dialect thứ hai. JVM là target; Java 21 là baseline đề xuất.

## 4. Kiến trúc tổng thể

```text
Consumer (Bukkit plugin / Kord bot / Ktor backend)
          |
Kotlin DSL + bound object API        raw SQL API
          |                               |
Schema model + minimal predicate AST      |
          |                               |
SqliteDialect -> CompiledStatement <------+
          |
Execution: writer lane (1 connection + Mutex)
           reader lane (N connections + Semaphore)
          |
JDBC adapter (sqlite-jdbc) + connection init hook
```

Schema model không biết JDBC. Compiler không thực thi query. Runtime không tự quyết định semantics SQL. JDBC adapter chịu trách nhiệm bind/decode và quản lý tài nguyên. Consumer không phải gọi `withContext(IO)` cho từng query.

## 5. Object model

| Object | Trách nhiệm |
|---|---|
| Database | Lifecycle, execution lanes, dialect, transaction, bound tables |
| Table | Schema definition, identity, columns, constraints |
| BoundTable<T : Table> | Table gắn với một database cụ thể; CRUD và DDL |
| Column<T> | Tên, owner table, type, nullability, metadata |
| SqlType<T> | Mapping giữa Kotlin value và SQL/JDBC |
| Expression<T> | Typed AST node |
| Predicate | SQL boolean expression, bao gồm three-valued logic |
| Query<R> | Immutable query plan và result mapping |
| Row | Snapshot typed access vào dữ liệu đã materialize |
| Transaction | Lane + connection scope, commit/rollback, execution |
| Dialect | Interface nhỏ: compile SQL, quote identifier, capabilities. Chỉ có `SqliteDialect` |
| Migration | Bước nâng version schema, có thứ tự (mục 13) |

Phân biệt Table definition với BoundTable để cùng một schema dùng được trên nhiều database mà không giữ global mutable connection. Schema definition được freeze; bound handle không sở hữu connection lâu dài.

## 6. API concept

Tất cả snippet dưới đây là thiết kế mục tiêu, chưa phải API đã biên dịch hoặc benchmark.

### 6.1 Database lifecycle

```kotlin
val db = database {
    sqlite("data.db") {
        wal = true            // mặc định true; false -> toàn bộ operation qua 1 connection
        readers = 3
        busyTimeout = 5.seconds
    }
    execution {
        writeAcquireTimeout = 10.seconds
        queryTimeout = 10.seconds
    }
}
db.open()
try {
    // database operations
} finally {
    db.close()
}
```

`database {}` chỉ tạo configuration/object. `open()` thực hiện I/O. State machine: NEW -> OPENING -> OPEN -> CLOSING -> CLOSED; failure được biểu diễn rõ. Close idempotent, ngừng nhận operation mới, chờ hoặc hủy operation đang chạy theo policy rồi đóng mọi connection. Không tự mở lại database đã đóng.

### 6.2 Schema DSL và property delegation

```kotlin
object Players : Table("players") {
    val id by uuid().primaryKey()
    val name by varchar(16)
    val balance by long().default(0L)
    val lastSeen by instant("last_seen").nullable()
}

object Homes : Table("homes") {
    val owner by uuid()
    val name by varchar(32)
    val world by varchar(64)
    val x by double(); val y by double(); val z by double()
    override val primaryKey: PrimaryKey = compositeKey(owner, name)
}

val players = db.table(Players)
players.createIfAbsent()
```

- `provideDelegate` lấy `KProperty.name` khi không có tên explicit; không cần runtime reflection scanning.
- Tên SQL suy ra là **tên property nguyên văn**, không tự chuyển camelCase sang snake_case. Production schema khai báo tên explicit để đổi tên property không gây ngoài ý muốn.
- `override val primaryKey: PrimaryKey = compositeKey(...)` nên khai báo kiểu `PrimaryKey` tường minh: trong Kotlin 2.4.21, anonymous `object : Table(...)` bỏ qua kiểu trả về sẽ gặp `TYPECHECKER_HAS_RUN_INTO_RECURSIVE_PROBLEM` khi tham chiếu property delegate `by` trong cùng body (xem `docs/adr/0002-phase0-dsl-findings.md`).
- Freeze xảy ra ở lần `db.table(...)` đầu tiên, không phải trong constructor, vì property của subclass được khởi tạo sau constructor của `Table`. Lúc freeze validate duplicate column, empty identifier, conflicting primary key và invalid constraints.
- Mỗi `Column` biết table sở hữu nó; xem 7 về validate ownership.
- `createIfAbsent` phục vụ bootstrap và test. Production dùng migration (mục 13). `createIfAbsent` không đồng nghĩa schema đã đúng.

### 6.3 CRUD

```kotlin
players.insert {
    this[Players.id] = playerId
    this[Players.name] = "Steve"
    this[Players.balance] = 1000L
}
val query = players.select {
    where { Players.balance gt 1000L }
    orderBy(Players.balance.desc())
    limit(10)
}
val rows = query.toList()
val first = query.firstOrNull()
players.update {
    set(Players.balance, Players.balance + 500L)
    where { Players.id eq playerId }
}
players.delete {
    where { Players.id eq playerId }
}
```

**Insert-or-update, thường gặp ở Homes, cooldown, settings:**

```kotlin
players.insertOrIgnore {
    this[Players.id] = playerId
    this[Players.name] = "Steve"
}
players.upsert(conflictOn = Players.id) {
    this[Players.id] = playerId
    this[Players.name] = "Steve"
    onConflictUpdate { set(Players.name, "Steve") }
}
players.insertAll(newPlayers) { p ->             // batch, một transaction
    this[Players.id] = p.id
    this[Players.name] = p.name
}
```

Update/delete không có predicate bị từ chối mặc định; thao tác toàn bảng dùng API explicit `updateAll`, `deleteAll`. `drop()` và `truncate()` luôn explicit; SQLite không có TRUNCATE nên dialect báo lỗi hoặc cung cấp API khác có semantics rõ ràng (`DELETE` không điều kiện). Insert phân biệt omitted column (database default) và explicit null. Update trả affected rows. Generated keys và `RETURNING` là capability của dialect, kiểm tra theo phiên bản SQLite thực tế lúc `open()`; upsert cần SQLite hỗ trợ `ON CONFLICT DO UPDATE`.

### 6.4 Mapping

```kotlin
data class Account(val id: UUID, val balance: Long)
val accounts = players.select().map {
    Account(it[Players.id], it[Players.balance])
}.toList()
```

Row là snapshot, không giữ ResultSet sau khi connection release. Access column không được select phải báo `MissingColumn`; SQL NULL khác với missing column. Projection và alias cần identity riêng khi có join (sau MVP). Mapping mặc định chạy trong execution pipeline; mapper phải pure, không gọi Bukkit/Kord/Ktor API.

### 6.5 Raw SQL

```kotlin
val top = db.query(
    "SELECT name, balance FROM players WHERE balance > ? ORDER BY balance DESC LIMIT ?",
    1000L, 10
).map { Account2(it.string("name"), it.long("balance")) }.toList()

val changed = db.execute(
    "UPDATE players SET balance = balance + ? WHERE id = ?",
    500L, playerId
)
```

- Value luôn đi qua `?` và bind bằng `PreparedStatement`. Kiểu hỗ trợ: các kiểu trong bảng type ở mục 9; kiểu khác bị từ chối rõ ràng.
- Không nối raw user input vào SQL. Identifier không thể bind; nếu cần identifier động, dùng API quote của dialect.
- `db.query` đi qua reader lane, `db.execute` đi qua writer lane. Trong transaction, mọi thứ đi qua writer connection của transaction đó.
- `Row` từ raw SQL truy cập theo tên cột (`string`, `long`, `uuid`, `instant`...), có null-safe variant. Raw SQL không được typed-check.
- Dùng raw SQL khi query cần join, aggregation, CTE hoặc hàm đặc thù SQLite, trước khi DSL hỗ trợ.

## 7. Kotlin language design

### Generics và nullability

```kotlin
interface SqlType<T> // codec contract
class Column<T>(val name: String, val owner: Table, val type: SqlType<T>) : Expression<T>
interface Expression<T>
fun <T> AssignmentScope.set(column: Column<T>, value: T)
```

`Column<Long>` không nhận String hoặc null. `nullable()` chuyển builder thành nullable typed builder và codec phù hợp. Không dùng `Any?` trong public assignment API. Type erasure chỉ xuất hiện ở internal heterogeneous binding list, được encapsulate bằng typed binding object.

### Column ownership

`this[Players.id] = x` chỉ kiểm tra được kiểu giá trị ở compile-time, không kiểm tra được column có thuộc table đang thao tác hay không. MVP **validate ở lúc build query** (trước khi có I/O): column trong assignment, predicate, orderBy phải thuộc table của `BoundTable` (hoặc table được join sau này), sai thì ném lỗi rõ. Không dùng phantom type `Column<T, Tbl>` để chặn lúc compile vì làm API ồn hơn nhiều; xem ADR. Mỗi DSL entry có test cho trường hợp column sai table.

### DSL, extensions và operators

Dùng lambda with receiver cho schema/query builder; `@DslMarker` ngăn truy cập nhầm receiver. Extension infix `eq`, `gt`, `gte`, `lt`, `lte`, `like`, `inList`, `and`, `or`; overload `plus`/`minus` cho numeric expression có kiểu tương thích. Kotlin `==` không thể tạo SQL predicate vì trả Boolean; không cố overload semantics đó. `isNull()`/`isNotNull()` rõ ràng thay cho `eq null`. SQL NULL có three-valued logic, không đồng nhất Kotlin Boolean.

### Các tính năng khác

Value class cho `AccountId` hoặc typed identifiers khi có codec; sealed interface cho AST nội bộ; reified generics cho convenience API, không phụ thuộc vào chúng để suy ra mọi SQL type; context parameters có thể dùng cho transaction scope nếu compiler baseline ổn định. MVP ưu tiên explicit receiver và CoroutineContext, tránh phụ thuộc experimental feature không cần thiết.

## 8. Query model và compiler

AST được giữ nhỏ vì typed DSL chỉ phủ CRUD phổ biến:

```text
And
├── GreaterThan
│   ├── Column(players.balance)
│   └── Parameter(1000L)
└── Equal
    ├── Column(players.name)
    └── Parameter("Steve")
```

```sql
WHERE ("players"."balance" > ?) AND ("players"."name" = ?)
```

Bindings: `[1000L, "Steve"]` theo thứ tự placeholder.

**Node MVP & Phase 6:** ColumnRef (`Column<T>`), Parameter, Comparison (cả column-to-value lẫn column-to-column cho `ON`), Logical, NullCheck, InList, Like, Arithmetic (cho `set`), `Aggregate` (`count`/`sum`/`min`/`max`/`avg`), `AliasedProjection` (`alias`), `JoinClause` (`INNER`/`LEFT` giới hạn đúng 2 bảng, mở rộng ownership validation cho 2 bảng). **Statement:** Select (kèm `join`, `groupBy`, `orderBy`, `limit`, `offset`), Insert (kèm ignore/upsert/batch), Update, Delete, và DDL create/drop. Nhu cầu phức tạp hơn (multi-table join, subquery, window function, CTE) đi qua raw SQL, không mở rộng AST thêm.

Parenthesize expression để bảo toàn precedence. Query builder mutable chỉ tồn tại trong DSL scope; build trả immutable snapshot.

```kotlin
data class CompiledStatement(
    val sql: String,
    val bindings: List<Binding<*>>
)
```

Identifier không bind được qua JDBC placeholder: validate và quote theo dialect, không nối raw user input vào SQL. Value luôn bind bằng PreparedStatement. Không log secret hoặc raw player data mặc định.

Terminal operations: `toList`, `firstOrNull`, `singleOrNull`, `count`, `exists`, `compile`; `asFlow` nằm ở mục 12. `compile` pure, dùng để debug và test. `count` và `exists` có semantics riêng; MVP giới hạn query shape thay vì rewrite sai. `firstOrNull` giới hạn tối đa một row; `singleOrNull` phát hiện nhiều row theo contract đã chọn.

## 9. Dialect và type system

```kotlin
interface Dialect {
    val capabilities: DialectCapabilities
    fun compile(statement: Statement): CompiledStatement
    fun quote(identifier: Identifier): String
}
```

Hiện chỉ có `SqliteDialect`; interface tồn tại để giữ ranh giới, không phải để thiết kế cho dialect chưa có. Dialect chịu trách nhiệm quoting, SQL syntax, DDL, generated keys, upsert, pagination, type affinity và capability checks (phiên bản SQLite hỗ trợ `RETURNING`, upsert). Không giả định SQLite, MariaDB và PostgreSQL có cùng semantics.

| Kotlin | SQLite representation đề xuất |
|---|---|
| Int / Long | INTEGER |
| Boolean | INTEGER 0/1 |
| String | TEXT |
| UUID | TEXT canonical (mặc định, dễ debug); `uuidBinary()` BLOB 16 byte là codec tùy chọn |
| Instant | INTEGER epoch milliseconds |
| Double | REAL |
| ByteArray | BLOB |
| BigDecimal | Codec explicit; không mặc định REAL cho tiền |

SQLite không enforce VARCHAR length như một số engine khác; ElyDABS sinh `CHECK (length(col) <= maxLength)` khi khai báo `varchar(maxLength)`. Instant precision (millisecond) được document rõ. Economy dùng Long theo đơn vị nhỏ nhất; kiểm tra overflow. Codec custom công khai thông qua `SqlType<T>` (`sqlTypeName`, `toRaw`, `fromRaw`, `nullable`), factory `mappedSqlType(base, encode, decode)` và `Table.custom(type, name)` (hỗ trợ value class như `AccountId`, `.nullable()`, `.primaryKey()`, `.default(...)`; `SqliteDialect` chỉ cho phép `INTEGER`/`REAL`/`TEXT`/`BLOB`/`NUMERIC`). Test round-trip cho từng type, boundary và NULL.

## 10. Coroutine runtime và chiến lược connection SQLite

JDBC là blocking. `suspend` không biến JDBC thành non-blocking. SQLite chỉ có **một writer tại một thời điểm**, nên tăng parallelism cho write không giúp gì, còn đọc song song được nhờ WAL. Thiết kế dựa trên hai lane:

```text
Writer lane : 1 connection, Mutex (FIFO), dispatcher limitedParallelism(1)
Reader lane : N connections, Semaphore(N), dispatcher limitedParallelism(N)
```

**Quy tắc định tuyến:**

| Operation | Lane |
|---|---|
| Insert/update/delete/DDL đơn lẻ (autocommit) | Writer |
| `db.transaction { }` (kể cả phần đọc trong đó) | Writer connection của transaction đó |
| Select/`db.query` đứng riêng | Reader |
| `db.readTransaction { }` (nhiều đọc cần snapshot nhất quán) | Reader, giữ một connection xuyên suốt |

**Cấu hình connection (mỗi connection, qua init hook):**

- `PRAGMA foreign_keys=ON`: SQLite mặc định tắt và áp dụng riêng từng connection.
- `busy_timeout`: áp dụng riêng từng connection, bảo vệ khi có process khác (công cụ ngoài, instance khác) cùng ghi file.
- `journal_mode=WAL`; `synchronous` là option cần đo, không đặt bừa.
- Write transaction mở bằng `BEGIN IMMEDIATE` để tránh lỗi lock upgrade khi đọc trước ghi (`transaction_mode=IMMEDIATE` đã xác minh thực nghiệm với `sqlite-jdbc 3.54.1.0`, xem `docs/adr/0007-begin-immediate-sqlite-jdbc.md`).

`wal = false` (ví dụ file nằm trên network filesystem): bỏ reader lane, mọi operation đi qua writer connection duy nhất. Mọi thao tác đọc trên connection có quyền ghi (`wal = false` hoặc `db.query`/`select` bên trong `db.transaction`) bật `PRAGMA query_only = ON` trước khi chạy và khôi phục `PRAGMA query_only = OFF` trong `finally` với `NonCancellable` bằng statement mới sau `StatementCancelSlot.detach()`. Tuy nhiên thực nghiệm cho thấy `PRAGMA query_only = ON` trong SQLite **vẫn cho phép** `BEGIN`, `SAVEPOINT`/`RELEASE`, `COMMIT`/`END`/`ROLLBACK`, `PRAGMA query_only = OFF`, `PRAGMA foreign_keys = OFF`, `PRAGMA journal_mode = DELETE`, `PRAGMA busy_timeout`, `ATTACH`/`DETACH`. Vì vậy `ReadOnlySqlGuard` (`db.query`) và `ExecutionSqlGuard` (`db.execute`) kiểm tra token tại biên API để từ chối cả SQL ghi bọc CTE, mọi lệnh điều khiển transaction thủ công, `PRAGMA` đột biến/không hợp lệ, `ATTACH`/`DETACH`, `VACUUM`/`ANALYZE`/`REINDEX`, `load_extension(...)`, và multi-statement `;` (trừ thân `CREATE TRIGGER ... BEGIN ...; ... END` trong `db.execute` và các `PRAGMA` đọc/introspection được cho phép ở `db.query`) — xem `docs/adr/0010-single-connection-query-only-enforcement.md` và `docs/adr/0015-raw-sql-execution-and-query-guards.md`.

**Hệ quả:**

- Chờ writer lock là suspend (Mutex của coroutines là FIFO và cancel-safe), không giữ thread. Nhiều coroutine cùng ghi chỉ xếp hàng.
- `Dispatchers.IO.limitedParallelism(n)` vẫn chỉ là giới hạn thread. Số connection thực tế do lane quyết định.
- Không dùng GlobalScope, không `runBlocking` trong public API. Dispatcher có thể inject (test, Folia).
- Không dùng HikariCP cho SQLite. HikariCP chỉ xét khi có dialect server-based.
- Hỗ trợ một process; nhiều process ghi cùng file là best-effort qua `busy_timeout`.
- **Không làm I/O ngoài DB (gọi HTTP, disk, chờ lâu) bên trong `db.transaction` / `db.readTransaction` / `db.migrate`:** Transaction giữ connection và writer/reader lock; `ExecutionConfig.transactionTimeout` mặc định `30.seconds` (có thể tắt bằng `Duration.ZERO`) sẽ tự động hủy block và rollback nếu vượt ngưỡng.

**Execution pipeline:**

1. Kiểm tra database lifecycle và transaction context.
2. Compile query nếu cần; kiểm tra cancellation.
3. Chọn lane; acquire writer Mutex hoặc reader permit (có acquisition timeout), trừ khi đang ở trong transaction.
4. Tạo PreparedStatement, bind typed parameters, cấu hình timeout nếu driver hỗ trợ.
5. Execute và materialize result.
6. Đóng ResultSet, Statement, release lane trong finally; nếu cleanup thất bại (`rollback`, `autoCommit = true`, `PRAGMA query_only = OFF`, `PRAGMA foreign_keys = ON`) thì **không** trả connection bẩn về lane mà đóng và mở lại connection mới (hoặc fail-closed sang `CLOSED` nếu mở lại thất bại, `docs/adr/0014-cleanup-error-handling-and-connection-healing.md`).
7. Propagate cancellation/error về caller.

Structured concurrency: operation thuộc coroutine của caller; library-owned scope chỉ dùng cho lifecycle/background task có owner rõ ràng. Cancellation kích hoạt `Statement.cancel` ngay lập tức qua `withImmediateCancelHook` (`Dispatchers.Unconfined` + `UNDISPATCHED`), không chờ JDBC return mới phát tín hiệu. Không trả connection về lane khi driver còn đang chạy. Cleanup/rollback cần bounded non-cancellable cleanup; không bọc toàn bộ query bằng NonCancellable. Không nuốt `CancellationException`.

Timeout ở coroutine không đảm bảo query database đã dừng ngay lập tức. Phân biệt 4 loại timeout: `writeAcquireTimeout`/`readAcquireTimeout` (`LockTimeoutException`), `queryTimeout` (`QueryFailureException`), `transactionTimeout` (`TransactionTimeoutException`, mặc định `30s`, `Duration.ZERO` để tắt), và `closeTimeout`. Đo elapsed time bằng monotonic clock. WAL không phải giải pháp cho mọi lock: reader dài hạn vẫn có thể cản checkpoint; cần test.

## 11. Transaction semantics

```kotlin
db.transaction {
    players.update {
        set(Players.balance, Players.balance - amount)
        where { (Players.id eq sender) and (Players.balance gte amount) }
    }.requireAffectedRows(1)
    players.update {
        set(Players.balance, Players.balance + amount)
        where { Players.id eq receiver }
    }.requireAffectedRows(1)
}
```

Validate amount > 0, sender != receiver, overflow (`Players.balance lte (Long.MAX_VALUE - amount)`) và account existence ở domain layer. Ledger insert phải nằm trong cùng transaction. Không read balance rồi write absolute value ngoài transaction. Atomic conditional update kèm `Int.requireAffectedRows(n)` (ném `AffectedRowsMismatchException`, gây rollback trong transaction) tránh lost update trong use case debit. **Không làm I/O ngoài DB bên trong block transaction**: toàn bộ transaction bị giới hạn bởi `ExecutionConfig.transactionTimeout` (mặc định `30.seconds`; hết hạn sẽ poison transaction, hủy block, rollback và ném `TransactionTimeoutException`).

`db.transaction { }` giữ đúng một writer connection cấu hình `transaction_mode=IMMEDIATE` (`BEGIN IMMEDIATE`, xem `docs/adr/0007-begin-immediate-sqlite-jdbc.md`), `autoCommit=false`, commit khi block thành công, rollback (bounded `NonCancellable`) khi exception/cancellation trước commit, rồi restore `autoCommit=true` trước khi release writer lane.
- **Interrupt trong write transaction (`docs/adr/0013-transaction-interrupt-poisoning.md`):** Thực nghiệm trên `sqlite-jdbc 3.54.1.0` cho thấy interrupt một câu `INSERT`/`UPDATE`/`DELETE` (`SQLITE_INTERRUPT` = 9) khiến SQLite tự rollback cả transaction nhưng `conn.autoCommit` vẫn giữ `false` (các câu ghi sau sẽ âm thầm chạy ở chế độ autocommit!). Do đó bất kỳ cancel hay timeout nào trong transaction đều **poison** `ActiveTransaction`: mọi thao tác tiếp theo (kể cả khi user `catch` lỗi hoặc chạy trong `NonCancellable`) và `commit()` đều bị từ chối bằng `TransactionFailureException`, kết thúc bằng rollback / thay thế connection bẩn nếu cleanup lỗi (`ADR-0014`).
- **Cancel quanh `commit()` và lỗi cleanup sau commit (`docs/adr/0014-cleanup-error-handling-and-connection-healing.md`):** Nếu cancellation xảy ra ngay trước `commit()`, transaction rollback và caller nhận `CancellationException`. Nếu cancellation xảy ra **trong lúc** `Connection.commit()` đang thực thi trên SQLite, `commit()` có thể đã ghi dữ liệu xuống đĩa, cleanup bỏ qua `rollback()` và khôi phục `autoCommit = true`; **caller nhận `CancellationException` (không bị nuốt) nhưng dữ liệu có thể đã commit**. Nếu `Connection.commit()` ném `SQLException` (ví dụ deferred FK), thư viện ném `CommitOutcomeUncertainException` (nhánh `TransactionFailureException`), rollback phần còn mở và thay connection bẩn nếu cleanup lỗi. Ngược lại, nếu `Connection.commit()` **đã thành công** (`committed == true`) trong `db.transaction` hoặc một bước `db.migrate`, rồi bước cleanup hậu-commit (`autoCommit = true` hoặc `PRAGMA foreign_keys = ON`) mới lỗi: với `primaryFailure == null`, thư viện **không** ném lỗi ra caller (tránh báo nhầm là rollback khi dữ liệu đã xuống đĩa), mà âm thầm thay connection bẩn (hoặc đánh dấu `CLOSED` nếu mở lại thất bại mà không che mất kết quả đã commit), ghi warning log/event, và trả kết quả commit; với `primaryFailure is CancellationException` (cancel quanh `commit()`), vẫn thay connection bẩn, gắn suppressed/warning và propagate `CancellationException`. Dùng transaction ID/idempotency key ở domain khi cần reconciliation.

`db.readTransaction { }` giữ một reader connection (`PRAGMA query_only = ON` cố định trên WAL reader theo `docs/adr/0008-readonly-readers-and-query-enforcement.md`, hoặc bật/tắt theo từng thao tác đọc khi `wal = false` theo `docs/adr/0010-single-connection-query-only-enforcement.md`), ghim WAL read snapshot ngay khi mở (`SELECT 1 FROM sqlite_master LIMIT 1`), và từ chối mọi thao tác ghi bằng `TransactionFailureException`.

Transaction context dùng `CoroutineContext` ngầm theo identity của `Database` (xem `docs/adr/0009-coroutine-context-transactions.md`), không dùng `ThreadLocal`. `ActiveTransaction` dùng state machine nguyên tử (`IDLE`/`IN_USE`/`CLOSING`/`CLOSED`): concurrent queries từ child coroutine trên cùng transaction bị từ chối ngay bằng `TransactionFailureException`, bất kỳ operation đang chạy nào cũng được drain trước khi `commit`/`rollback`/trả connection, và giữ lại `TransactionContext` sau khi `db.transaction`/`readTransaction` kết thúc (kể cả gọi `db.transaction`/`readTransaction` mới với context cũ) sẽ ném `TransactionFailureException("Transaction is no longer active")` mà không chạm vào connection đã trả. Nested transaction đang hoạt động trên cùng database bị từ chối ngay bằng `TransactionFailureException` (không deadlock chờ Mutex); savepoint là feature sau. Transaction lồng trên một `Database` khác được cho phép nhưng **không atomic xuyên database** (nếu DB ngoài rollback sau khi DB trong đã commit, DB trong vẫn giữ commit). Về isolation: SQLite WAL chỉ cung cấp snapshot isolation cho reader và serialized writer (`BEGIN IMMEDIATE`); ElyDABS không hứa mức serializable hay isolation nào ngoài những gì SQLite thực tế cung cấp.

Ghi quan trọng không nên phụ thuộc vào cancellation của request hay event handler; chạy ở scope có owner rõ (scope của application/plugin) thay vì bọc `NonCancellable` toàn bộ.

## 12. Streaming và pagination

- **Offset pagination:** `SelectBuilder` hỗ trợ `limit(n)` và `offset(n)` (`LIMIT -1 OFFSET n` khi chỉ có `offset`), `Query<R>` cung cấp combinator immutable `limit(n)` / `offset(n)` và `suspend fun page(page: Int, pageSize: Int): Page<R>` (đọc `pageSize + 1` dòng trong 1 truy vấn để tính `hasNext` mà không chạy thêm `COUNT(*)`).
- **Keyset pagination (khuyến nghị cho bảng lớn):** Sắp xếp theo cặp `(sort_col, tie_breaker_pk)` với công thức:
  ```sql
  -- Trang kế tiếp theo thứ tự (score DESC, id ASC):
  WHERE (score < :lastScore) OR (score = :lastScore AND id > :lastId)
  ORDER BY score DESC, id ASC
  LIMIT :pageSize
  ```
  Công thức này dùng được cả qua typed DSL (`(Scores.score lt lastScore) or ((Scores.score eq lastScore) and (Scores.id gt lastId))`) lẫn raw SQL (`db.query`), tránh cost `O(offset)` và không bỏ sót/trùng dòng khi có khóa trùng.

**Streaming (`asFlow` — đã cài đặt ở Phase 6):**

```kotlin
players.select {
    where { Players.balance gt 1000L }
}.asFlow().collect { row ->
    println(row[Players.name])
}
```

Cold Flow (hỗ trợ cả `Query<R>` và `RawQuery<R>`): mỗi collection chạy query mới. Giữ một reader connection trong suốt lúc collect (và bật/tắt `PRAGMA query_only` khi `wal = false`), release `ResultSet`/`PreparedStatement`/permit trong `NonCancellable` khi hoàn tất, kết thúc sớm (`take`), lỗi, cancellation hoặc `db.close()` (lỗi cleanup thay thế connection bẩn theo `ADR-0014`). Để tránh overhead chuyển dispatcher từng dòng (20.66x khi collector chạy trên thread riêng), `streamRows` materialize theo batch tối đa `256` dòng (`AS_FLOW_BATCH_SIZE = 256`) mỗi lần nhảy dispatcher rồi `emit` từng dòng theo backpressure 1-1 không unbounded buffer; slow collector vẫn chiếm một reader permit trong lúc chờ consumer. Cấm gọi bên trong `db.transaction` / `db.readTransaction` (ném `TransactionFailureException`). **Cấm gọi lại các thao tác trên cùng `Database` bên trong `asFlow().collect { ... }`**: do connection/reader permit đang bị giữ, gọi lại sẽ deadlock tới `LockTimeoutException`; ElyDABS theo dõi `Job` tree (`activeFlowJobs`, `docs/adr/0016-flow-collection-reentrancy-guard.md`) và ném ngay `InvalidQueryException` (lưu ý không đặt `.flowOn()`/`.buffer()` tách cây `Job` nếu muốn giữ kiểm tra này). Driver có thể buffer nội bộ; không hứa streaming vật lý.

## 13. Schema và migration

Cách tiếp cận tối giản, thay cho schema diff tự động của v0.1:

```kotlin
val migrations = migrations {
    version(1) { execute("CREATE TABLE players (...)") }
    version(2) { execute("ALTER TABLE players ADD COLUMN last_seen INTEGER") }
}
db.migrate(migrations)
```

- Version lưu bằng `PRAGMA user_version`. Migration là danh sách có thứ tự, liên tục bắt đầu từ `1`, forward-only, viết tay (SQL hoặc khối Kotlin qua `MigrationScope`).
- `db.migrate(migrations, timeout = config.execution.migrationTimeout)` giữ writer lane xuyên suốt các bước pending để writer đồng thời xếp hàng gọn sau migration; mỗi bước chạy trong một write transaction (`BEGIN IMMEDIATE`), cập nhật `PRAGMA user_version = <n>` trong cùng transaction; lỗi thì rollback (kể cả `user_version`) và dừng. Timeout của `migrate` (`ExecutionConfig.migrationTimeout`, mặc định `5.minutes`, `Duration.ZERO` để tắt, có thể ghi đè theo từng lần gọi qua tham số `timeout`) được áp dụng **cho từng bước migration (per version)** thay vì dùng chung cho cả chuỗi catchup hoặc bị cắt bởi `ExecutionConfig.transactionTimeout` (`30.seconds`).
- `migrate` chỉ chạy khi gọi tường minh, không tự chạy trong `open()` hay khi tạo `Table`, và bị từ chối bằng `TransactionFailureException` nếu gọi bên trong transaction. Version trong database cao hơn code biết là lỗi (`MigrationException`), không tự hạ.
- Không destructive tự động; migration phá dữ liệu (drop column/table) phải do tác giả viết ra và có backup trước khi chạy.
- SQLite `ALTER TABLE` bị hạn chế và `PRAGMA foreign_keys = OFF` là no-op bên trong transaction: để rebuild table (tạo bảng mới, copy, drop, rename, tạo lại index) trên bảng có FK tham chiếu tới, khai báo `version(n, disableForeignKeys = true) { ... }`. `db.migrate` sẽ tắt `PRAGMA foreign_keys = OFF` trước `autoCommit = false`, chạy `PRAGMA foreign_key_check` bên trong transaction trước khi cập nhật `user_version` và `COMMIT` (rollback + `MigrationException` nếu có vi phạm), rồi bật lại `PRAGMA foreign_keys = ON` sau `autoCommit = true` trong `NonCancellable` (xem `docs/adr/0012-sqlite-migrations-and-foreign-key-rebuild.md`).
- Single-process là giả định. Checksum, migration lock và plan preview chỉ xét lại khi có nhu cầu thực tế (nhiều instance chia sẻ một database).
- **Drift check chỉ đọc (Phase 6):** `db.schema.inspect()` đọc metadata qua `sqlite_master` và PRAGMA chỉ đọc (`table_info`, `index_list`, `index_info`, `foreign_key_list`) trên reader lane; `db.schema.check(tables)` trả `SchemaCheckReport` liệt kê `MissingTable`, `MissingColumn`, `ExtraColumn`, `TypeMismatch`, `NullabilityMismatch`, `PrimaryKeyMismatch`. Tuyệt đối không tự sửa schema.

## 14. Error model và observability

Exception hierarchy đề xuất: `DatabaseException`, `DatabaseClosed`, `ConnectionFailure`, `QueryFailure`, `ConstraintViolation`, `SchemaMismatch`, `UnsupportedCapability`, `TransactionFailure`, `MissingColumn`, `LockTimeout` (acquisition timeout), `InvalidQuery` (ví dụ column sai table, update không predicate). Preserve cause/SQLState/vendor code; không expose password hoặc bound sensitive value. `CancellationException` không wrap thành `DatabaseException`. Affected rows = 0 là kết quả bình thường trừ khi consumer yêu cầu invariant.

Logging hook & metrics (đã cài đặt, zero-dependency): `observability { slowQueryThreshold = 1.seconds; listener = DatabaseEventListener { ... }; warnLogger = ... }` phát `DatabaseEvent(kind, lane, duration, fingerprint, affectedRows, outcome, errorClass, slow, cleanupWarning)` qua `TimeSource.Monotonic` (không chứa bound parameter value, đồng thời redact literal `'...'` trong `fingerprint`, cảnh báo JUL khi slow query hoặc post-commit cleanup fail, exception từ listener không làm hỏng DB operation và không nuốt `CancellationException`). `db.metrics()` trả `DatabaseMetrics(activeOperations, writerQueueLength, rollbackCount, slowQueryCount)`. Không thêm telemetry external mặc định.

## 15. Tích hợp consumer

Core không import Bukkit, Kord hay Ktor. Consumer sở hữu database lifecycle và coroutine scope. Adapter hoặc ví dụ tích hợp nằm trong `examples/`, không nằm trong core. `Database` là object thường, truyền được qua DI (như Koin) mà không cần thư viện phụ thuộc DI.

### 15.1 Bukkit/Paper/Folia

Mở database trong startup workflow phù hợp, không nhận command cần DB trước readiness. Khi disable: ngừng nhận operation, cancel/drain plugin scope, đóng database theo lifecycle đã định. Không block tick thread chờ I/O dài.

Sau khi query hoàn tất, mọi thao tác world/entity/player phải quay về scheduler phù hợp Paper/Folia. Không giả định continuation tự trở về region thread. Adapter scheduler thuộc plugin ecosystem, không thuộc database core. Snapshot UUID/name/location trên thread hợp lệ trước khi gửi DB operation. Không giữ Player reference trong long-running query.

Use cases: Homes (UUID + name + world + coordinates), TPA (in-memory request state; DB chỉ khi cần persistence), Back (location history), RTP (cooldown persistence tùy nhu cầu), Economy (accounts + immutable ledger). Không ép mọi gameplay state vào database.

### 15.2 Kord

Event handler của Kord là coroutine nên gọi thẳng suspend API. Discord yêu cầu phản hồi interaction trong thời gian ngắn (khoảng 3 giây); thao tác DB có thể chậm thì defer phản hồi trước rồi mới query. Dùng scope của bot làm owner; đóng database khi bot shutdown. Use cases: cấu hình theo guild, level/XP người dùng, lịch nhắc.

### 15.3 Ktor

Mở database ở application startup, đóng khi application stop (hook vào lifecycle event của Ktor). Handler chạy trong coroutine của request nên bị cancel theo request; ghi quan trọng cần chạy ở scope của application như đã nói ở mục 11. Reader lane phục vụ các GET song song; ghi xếp hàng qua writer lane.

## 16. Repository, dependencies và phân phối

```text
kotlin-database/
  src/main/kotlin/.../
    schema/     # Table, Column, SqlType, constraints
    query/      # Expression, Predicate, Statement, compiler contracts
    runtime/    # lanes, lifecycle, transactions
    jdbc/       # JDBC adapter, connection init
    sqlite/     # SqliteDialect, SQLite config
  src/test/ ...
  integration-tests/
  examples/     # bukkit, kord, ktor
  docs/
  settings.gradle.kts
```

Bắt đầu single Gradle module với package boundaries; tách module chỉ khi code đủ lớn. Không cần publish Maven Central; dùng composite build hoặc `mavenLocal`, pin version để reproducible. Dependency direction: schema/query <- runtime <- jdbc; sqlite phụ thuộc schema/query. Kotlin stdlib + kotlinx.coroutines là nền tảng, SQLite JDBC driver ở runtime. Không pin version trong design document khi chưa kiểm tra môi trường build.

**Đã xác minh khi tích hợp Bukkit/Paper (`docs/adr/0011-paper-packaging-shadow-and-sqlite-driver.md`):**

- Thư viện không nằm trên Maven Central nên không nạp được qua cơ chế `libraries` của plugin loader; đóng gói bằng `com.gradleup.shadow:9.6.1`, shade `ElyDABS` + relocate `kotlin` và `kotlinx.coroutines` kèm `mergeServiceFiles()` (không đặt `DuplicatesStrategy.EXCLUDE` chặn `ServiceFileTransformer`).
- Không relocate package `org.sqlite` vì native library gắn với tên class (JNI). Tài liệu chính thức PaperMC xác nhận Paper bundle sẵn `org.xerial:sqlite-jdbc` trên parent classloader, nên `shadowJar` exclude `org.xerial:sqlite-jdbc` và `onEnable()` gọi `Class.forName("org.sqlite.JDBC")` trước `db.open()` (vẫn giữ `sqlite-jdbc` trong `testImplementation` cho domain unit test). Baseline Java 21 dùng `io.papermc.paper:paper-api:1.21.11-R0.1-SNAPSHOT` (Paper `26.1+` yêu cầu Java 25). **Chưa smoke test trên server Paper thật.**

## 17. Testing strategy

- Unit: AST, SQL rendering, placeholder ordering, identifier quoting, DSL validation, column ownership validation, immutable query reuse.
- Compile-time: negative tests cho wrong type, null assignment, invalid expression; Kotlin compile-testing nếu phù hợp toolchain.
- Integration: SQLite temporary file, CRUD, defaults, constraints, codec round-trip, upsert/insertOrIgnore/batch insert, raw SQL, migration (`user_version`).
- Connection config: `foreign_keys` thực sự enforce trên mọi connection (writer và từng reader); init hook chạy cho mọi connection.
- Lanes: đọc song song khi đang ghi (WAL); reader thấy dữ liệu đã commit sau khi write trả về; writer queue FIFO; cancel khi đang chờ writer lock không rò permit; `LockTimeout` đúng; `SQLITE_BUSY` từ connection ngoài được xử lý theo `busy_timeout`; `wal = false` chạy đúng qua một connection.
- Transaction: commit, rollback, cancellation, failed second operation, nested rejection, concurrent access rejection, connection state restoration, `BEGIN IMMEDIATE`.
- Concurrency: concurrent debit không âm balance; tổng tiền bảo toàn; ledger consistent; test overflow.
- Resource: statement/result set đóng khi lỗi, cancellation, close during query, không rò connection hoặc permit.
- Security/correctness: values chứa quote, identifier edge case, SQL injection regression (cả DSL lẫn raw SQL), accidental full-table mutation.
- Performance: đo p50/p95/p99, throughput, allocation và wait time; so sánh raw JDBC baseline cùng dataset. Không claim nhanh hơn thư viện khác khi chưa benchmark.

Test SQLite file-based thay vì chỉ `:memory:` vì mỗi connection in-memory có thể là database riêng, mà thiết kế này dùng nhiều connection. Dùng real driver cho transaction/cancellation/lane test; mock không đủ để chứng minh driver semantics.

## 18. Roadmap và acceptance criteria

| Phase | Deliverable | Điều kiện hoàn thành |
|---|---|---|
| 0 | Spike ~300 dòng + ADR | Table/Column/insert/select ra SQL; viết thử Homes bằng nó; xác nhận DSL và type inference ổn, hoặc quyết định dừng |
| 1 | Schema + typed AST | Compile-time type tests, deterministic SQL, ownership validation |
| 2 | SQLite runtime | Writer/reader lane, init hook, CRUD, upsert, raw SQL, lifecycle, cleanup |
| 3 | Transactions | Rollback, concurrency, cancellation, lane integration tests |
| 4 | Adoption | Homes + economy (Bukkit), một Kord bot, một Ktor service chạy ổn |
| 5 | Migration | `user_version` migration, rebuild-table có test |
| 6 | Advanced | Join, aggregation, pagination, Flow, custom codecs, drift check |
| 7 | Extra dialect | Chỉ thêm khi project thực sự cần |

MVP release gate: không SQL injection qua value API và raw SQL parameter; không blocking JDBC trên caller tick thread; `foreign_keys` bật trên mọi connection; transaction rollback được test; lane concurrency được test; no leaked resources; schema và query immutable sau build; CRUD + upsert chạy trên SQLite thật; API đủ dùng cho ít nhất một plugin. Không cần hoàn thiện toàn bộ roadmap trước khi sử dụng.

## 19. ADR đề xuất

| Decision | Rationale | Tradeoff |
|---|---|---|
| Wrapper mỏng, không full query builder | Phù hợp mục tiêu dùng cá nhân; agent giữ API nhất quán dễ hơn | Truy vấn phức tạp phải viết raw SQL |
| Raw SQL là API chính thức | Lối ra rõ ràng khi DSL chưa đủ | Không typed-check |
| JDBC trước | Driver ecosystem trưởng thành | Blocking I/O, cancellation hạn chế |
| SQLite trước, WAL, 1 writer + N reader | Khớp mô hình single-writer; đọc song song | Cấu hình connection phức tạp hơn một connection |
| Không dùng HikariCP cho SQLite | Pool chung không hợp với single-writer | Tự viết lane nhỏ |
| BoundTable tách Table | Không global connection | Thêm một object layer |
| Validate column ownership lúc build query | API gọn, không thêm generic noise | Lỗi lúc runtime (trước I/O) thay vì compile-time |
| Immutable AST | Reuse, test, concurrency | Allocation và compiler complexity |
| Explicit I/O | Dễ dự đoán performance | Terminal operation dài hơn |
| No ORM | Giảm magic và scope | Mapping thủ công |
| CoroutineContext transaction | Không phụ thuộc thread | Cần guard child concurrency |
| `user_version` migration thay schema diff | Đủ cho dùng cá nhân, rủi ro thấp | Viết migration thủ công |
| Core không phụ thuộc framework | Dùng chung cho Bukkit/Kord/Ktor | Adapter nằm ở consumer hoặc examples |

Các quyết định này là đề xuất, chưa phải yêu cầu đã được tác giả xác nhận. Cần revisit khi prototype cung cấp bằng chứng thực tế.

## 20. Hướng dẫn cho coding agent

Đọc tài liệu này như design intent, không coi snippet là API đã tồn tại. Trước khi code, kiểm tra Kotlin/Gradle/JDK versions, existing repository và tests.

- Implement vertical slice nhỏ: schema -> AST -> compiler -> JDBC -> integration test. Mỗi task là một slice kèm test.
- Không tạo hàng chục abstraction rỗng, không tự thêm ORM, không mở rộng AST ngoài danh sách MVP ở mục 8; nhu cầu đó đi qua raw SQL.
- Giữ public API idiomatic Kotlin; không dùng `runBlocking`/`GlobalScope`; không swallow cancellation; không nối value vào SQL; không auto-run destructive DDL.
- Core không import Bukkit/Kord/Ktor; thư viện đó chỉ xuất hiện trong `examples/`.
- Mỗi thay đổi transaction, lane hoặc lifecycle phải có test failure path.
- Không mock driver để chứng minh transaction/cancellation/lane.
- Gặp quyết định chưa chốt: ghi vào Open questions hoặc ADR, không tự quyết định ngầm. Nếu cần đổi API concept vì type inference hoặc DSL receiver conflict, ghi ADR ngắn và cập nhật examples.
- Các điểm đánh dấu "cần xác minh" (sqlite-jdbc transaction mode, shading, phiên bản SQLite) phải kiểm chứng bằng thực nghiệm, không suy đoán.
- Không tự claim Folia compatibility nếu chưa test integration.

## 21. Open questions

**Đã chốt ở v0.2 (đề xuất, xem ADR):** tên project là **ElyDABS** (root package `elydabs`, ADR-0001); Kotlin `2.4.21` + Java `21` baseline với explicit receiver và `CoroutineContext` thay cho experimental context parameters; SQLite connection strategy (WAL, 1 writer, N reader); `BEGIN IMMEDIATE` qua `transaction_mode=IMMEDIATE` (ADR-0007); reader `PRAGMA query_only=ON` (ADR-0008) và per-read `PRAGMA query_only=ON`/`OFF` cho writable connection (ADR-0010); `CoroutineContext` ngầm cho transaction (ADR-0009); raw SQL có trong MVP; nested và stale transaction context bị từ chối bằng `TransactionFailureException`; tên cột suy ra = tên property nguyên văn; mapper pure chạy trong execution pipeline; migration = `user_version` kèm `disableForeignKeys` + `PRAGMA foreign_key_check` cho rebuild-table (ADR-0012); tiêu thụ qua `mavenLocal` / `includeBuild` và đóng gói Paper Shadow (`com.gradleup.shadow:9.6.1`, relocate `kotlin`/`kotlinx.coroutines`, exclude `sqlite-jdbc` dùng driver bundled của Paper, ADR-0011); cả 3 consumer Ktor `3.6.2`, Bukkit/Paper `1.21.11`, Kord `0.18.1` đã biên dịch & kiểm chứng tầng dữ liệu trên Java 21; custom `SqlType<T>` + `mappedSqlType` công khai; pagination (`limit`/`offset`/`page`/keyset); aggregation (`count`/`sum`/`min`/`max`/`avg` + `groupBy`); 2-table `INNER`/`LEFT` join; cold `asFlow()` (cấm trong tx); read-only `db.schema.inspect()` / `check(tables)`.

**Còn mở:** số reader mặc định (`readers = 3`) và `synchronous` pragma (cần đo); smoke test thực tế plugin trên server Paper thật và kết nối Discord thật cho Kord; thời điểm tách module. Chốt bằng prototype và nhu cầu thực tế, không bằng feature checklist.

## 22. Definition of success

Tác giả có thể viết plugin, bot hoặc service Kotlin mới mà không phải lặp JDBC boilerplate, không tự quản lý dispatcher/connection cho từng query, và vẫn hiểu rõ SQL được sinh ra, transaction boundaries và chi phí I/O. Thư viện phải dễ sửa bởi chính tác giả (hoặc agent làm theo tài liệu này), đủ tin cậy cho dữ liệu server, và có API khiến việc viết Kotlin trở nên tự nhiên. Thành công không đo bằng GitHub stars mà bằng mức độ hữu ích trong các project thực tế.
