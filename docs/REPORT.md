# Báo cáo Tiến độ & Kiểm chứng ElyDABS

> **Trạng thái hiện tại:** Hoàn tất **Bước 0 (M0 — Dọn nợ Phase 3)**. Các Phase 4, Phase 5 và Phase 6 chưa thực hiện (`PENDING`) và sẽ được cập nhật nối tiếp sau mỗi phase.

---

## 1. Tóm tắt điều hành

| Hạng mục / Phase | Mức ưu tiên | Trạng thái | Lý do / Ghi chú ngắn |
|---|---|---|---|
| Phase 0–3 (Baseline `40c9168`) | Baseline | `DONE` | Đã hoàn tất trước đợt này và đang nằm trên `origin/main`. |
| Bước 0 — Issue A (`wal = false` + CTE write trong `db.query` & `ADR-0010`) | P0 | `DONE` | Đã tái hiện lỗ hổng CTE write, sửa bằng `PRAGMA query_only = ON`/`OFF` + token scan cấp cao, xác minh `BEGIN IMMEDIATE` và ghi `ADR-0010`. |
| Bước 0 — Issue B (Stale `TransactionContext` & TOCTOU guard) | P0 | `DONE` | Đã tách thông báo inactive vs nested, đóng cửa sổ TOCTOU trong `ActiveTransaction`, thêm test `transaction` và `readTransaction`. |
| Bước 0 — Cập nhật `DATABASE_DESIGN.md` & khởi tạo `docs/REPORT.md` | P0 | `DONE` | Đã cập nhật mục 10, 11, 21 và khởi tạo đầy đủ 12 mục báo cáo. |
| Phase 4 — `mavenLocal`, Ktor, Bukkit/Paper, `docs/adoption-notes.md` | P0 | `PENDING` | Chưa thực hiện. |
| Phase 5 — Migration (`user_version`, `db.migrate`, rebuild-table) | P0 | `PENDING` | Chưa thực hiện. |
| Phase 6 — Custom `SqlType`, Pagination, Aggregation, 2-table Join, `asFlow`, Drift check | P1 | `PENDING` | Chưa thực hiện. |
| Phase 4 (P2) — Kord bot example | P2 | `PENDING` | Chưa thực hiện. |

- **Trạng thái branch `main`:** Xanh (`.\gradlew.bat test` pass 69/69 tests).
- **Số commit đã tạo ở Bước 0:** 9 commits trên `main` kể từ `40c9168` (bao gồm commit cập nhật `docs/REPORT.md` này).
- **Số commit đã push trong đợt này:** `0` (chỉ push ở cuối Phase 4, Phase 5, Phase 6 và cuối cùng theo R2).

---

## 2. Bảng commit từ `40c9168` đến HEAD

| Hash | Message | Phase |
|---|---|---|
| `40c9168` | `Update DATABASE_DESIGN.md section 11 with verified transaction semantics` | Baseline (Phase 3) |
| `b04c2af` | `Enforce PRAGMA query_only for writable-connection reads` | Bước 0 (M0) |
| `f3ce3dd` | `Add ADR-0010 for single-connection query_only enforcement` | Bước 0 (M0) |
| `f9bcb45` | `Harden stale TransactionContext guard and add tests` | Bước 0 (M0) |
| `ce06a6f` | `Update DATABASE_DESIGN.md for Step 0 read-only and context guards` | Bước 0 (M0) |
| `73ea653` | `Initialize docs/REPORT.md after Step 0` | Bước 0 (M0) |
| `8abf8a5` | `Reject mutating PRAGMAs and allow REPLACE() in db.query` | Bước 0 (M0 — Challenger fixes) |
| `10c5be3` | `Update ADR-0010 for mutating PRAGMA and REPLACE() rules` | Bước 0 (M0 — Challenger fixes) |
| `089b159` | `Update DATABASE_DESIGN.md for PRAGMA and REPLACE() guards` | Bước 0 (M0 — Challenger fixes) |
| *(HEAD khi commit cập nhật này)* | `Update docs/REPORT.md for Step 0 Challenger fixes` | Bước 0 (M0 — Challenger fixes) |

---

## 3. Kiểm chứng

### Kết quả test mục tiêu trong Bước 0
- Tái hiện lỗi trước sửa (Issue A): `.\gradlew.bat test --tests "elydabs.runtime.DatabaseLanesAndLifecycleTest"` -> **FAILED** (13 tests, 1 failed: `QueryFailureException: Query does not return results` do `WITH ... INSERT` lọt qua `rejectWriteSqlInQuery`).
- Kiểm chứng sau sửa Issue A + thí nghiệm `BEGIN IMMEDIATE`: `.\gradlew.bat test --tests "elydabs.runtime.DatabaseLanesAndLifecycleTest" --tests "elydabs.jdbc.SqliteDriverExperimentsTest"` -> **BUILD SUCCESSFUL** (17/17 tests passed).
- Kiểm chứng sau sửa Issue B: `.\gradlew.bat test --tests "elydabs.runtime.TransactionTest" --tests "elydabs.runtime.DatabaseLanesAndLifecycleTest"` -> **BUILD SUCCESSFUL** (21/21 tests passed).
- Kiểm chứng `clean check` vòng 1 (`reviewer_m0`): `.\gradlew.bat clean check --console=plain` -> **BUILD SUCCESSFUL in 49s** (67/67 tests passed).
- Kiểm chứng sau sửa Challenger findings (M0 vòng 2): `.\gradlew.bat test --tests "elydabs.runtime.DatabaseLanesAndLifecycleTest"` -> **BUILD SUCCESSFUL in 32s** (16/16 tests passed).

### Kết quả toàn bộ suite ở cuối Bước 0 (`.\gradlew.bat test`)
- **Tổng kết:** `BUILD SUCCESSFUL in 31s` — **69 tests**, **13 test classes**, **0 failures**, **0 errors**, **0 skipped**.

| Test Class | Tests | Failures | Errors | Skipped | Time (s) |
|---|---:|---:|---:|---:|---:|
| `elydabs.jdbc.SqliteDriverExperimentsTest` | 3 | 0 | 0 | 0 | 0.536 |
| `elydabs.query.CompileTimeNegativeTest` | 6 | 0 | 0 | 0 | 5.502 |
| `elydabs.query.OwnershipValidationTest` | 3 | 0 | 0 | 0 | 0.033 |
| `elydabs.query.QueryAstAndBuilderTest` | 7 | 0 | 0 | 0 | 0.020 |
| `elydabs.query.RawSqlContractTest` | 3 | 0 | 0 | 0 | 0.238 |
| `elydabs.runtime.DatabaseLanesAndLifecycleTest` | 16 | 0 | 0 | 0 | 15.486 |
| `elydabs.runtime.EconomyTransactionTest` | 2 | 0 | 0 | 0 | 1.247 |
| `elydabs.runtime.SqliteRuntimeIntegrationTest` | 2 | 0 | 0 | 0 | 0.077 |
| `elydabs.runtime.TransactionTest` | 7 | 0 | 0 | 0 | 1.180 |
| `elydabs.schema.SchemaTest` | 8 | 0 | 0 | 0 | 0.013 |
| `elydabs.sqlite.MvpStatementsAndCapabilitiesTest` | 5 | 0 | 0 | 0 | 0.005 |
| `elydabs.sqlite.SqliteDialectTest` | 5 | 0 | 0 | 0 | 0.004 |
| `elydabs.sqlite.SqlTypeAndDdlIntegrationTest` | 2 | 0 | 0 | 0 | 0.045 |

- **Chưa chạy ở Bước 0:** `.\gradlew.bat clean check`, chạy lặp 3 lần liên tiếp concurrency test mới (theo R2 áp dụng ở cuối các Phase 4–6), và các example builds (`examples/*` chưa tồn tại).
- **Lệnh tái hiện:**
  ```powershell
  .\gradlew.bat test
  ```

---

## 4. Chi tiết theo phase

### Bước 0 (M0) — Dọn nợ Phase 3 (`DONE`)
- **Việc đã làm:**
  - **Issue A (`wal = false` + CTE write & mutating PRAGMA trong `db.query`):** Bật `PRAGMA query_only = ON` trước mọi thao tác đọc trên connection có quyền ghi (`wal = false` standalone reads, `wal = false` `readTransaction` reads, và reads bên trong `db.transaction`), khôi phục `PRAGMA query_only = OFF` bằng statement mới trong `withContext(NonCancellable + dispatcher)` sau `StatementCancelSlot.detach()`. Kết hợp nâng cấp `Database.rejectWriteSqlInQuery` phân tách token cấp cao (bỏ qua comment, string literal, quoted identifier và phần thân `(...)` của CTE) để từ chối `WITH ... INSERT/UPDATE/DELETE/REPLACE INTO/...` bằng `InvalidQueryException` ngay tại biên API mà vẫn cho phép `WITH ... SELECT ...` (kể cả hàm scalar `REPLACE(...)`), đồng thời chỉ cho phép `PRAGMA` đọc/introspection (`validateReadOnlyPragma`) và chặn mọi `PRAGMA` ghi/đột biến (kể cả `EXPLAIN PRAGMA ...`).
  - **Issue B (Stale `TransactionContext` & TOCTOU guard):** Phân biệt trạng thái inactive vs active trong `Database.transaction` / `readTransaction` (ném `TransactionFailureException("Transaction is no longer active")` khi context cũ đã đóng). Chuyển `ActiveTransaction` sang state machine nguyên tử (`IDLE`, `IN_USE`, `CLOSING`, `CLOSED`) kèm `CompletableDeferred` drain trong `deactivateAndAwait()` và kiểm tra lại `State.IN_USE` bên trong lane trước khi chạm `connection`.
- **File chính đã sửa:**
  - `src/main/kotlin/elydabs/runtime/ExecutionLanes.kt`
  - `src/main/kotlin/elydabs/runtime/TransactionContext.kt`
  - `src/main/kotlin/elydabs/runtime/Database.kt`
  - `src/test/kotlin/elydabs/jdbc/SqliteDriverExperimentsTest.kt`
  - `src/test/kotlin/elydabs/runtime/DatabaseLanesAndLifecycleTest.kt`
  - `src/test/kotlin/elydabs/runtime/TransactionTest.kt`
  - `DATABASE_DESIGN.md`
- **Public API mới:** Không thêm public API mới ở Bước 0 (chỉ siết hành vi runtime nội bộ).
- **Golden SQL samples mới:** Không phát sinh AST/statement dialect mới ở Bước 0.
- **Quyết định thiết kế & phương án đã loại:**
  - *Đã chọn:* Dùng hai lớp bảo vệ (`PRAGMA query_only = ON`/`OFF` cho writable-connection reads + token scanner cấp cao bỏ qua CTE body/quotes/comments).
  - *Đã loại:* Chặn từ khóa `WITH` hoàn toàn (sẽ làm hỏng CTE đọc hợp lệ `WITH x AS (SELECT 1 AS n) SELECT n FROM x`); hoặc chỉ dựa vào regex/keyword scan đơn giản (dễ lọt qua `PRAGMA` ghi hoặc trigger, và dễ báo nhầm khi chuỗi literal chứa chữ `INSERT`).
  - *Đã chọn cho Issue B:* State machine 4 trạng thái (`IDLE` -> `IN_USE` -> `CLOSING` -> `CLOSED`) kết hợp `deactivateAndAwait()`.
  - *Đã loại:* Chỉ giữ `AtomicBoolean active` + `AtomicBoolean inUse` rời rạc (vẫn tồn tại cửa sổ TOCTOU giữa `active.get()`, `markInactive()`, `commit()`/`rollback()` và việc trả connection về lane).
- **ADR mới:**
  - `ADR-0010`: *Single-Connection and Writable-Transaction `PRAGMA query_only` Enforcement* — Ghi nhận kết quả thực nghiệm `PRAGMA query_only = ON`/`OFF` trong `BEGIN IMMEDIATE` và quyết định cưỡng chế đọc chỉ-đọc trên connection ghi kèm khôi phục `NonCancellable`.

### Phase 4 — Adoption (`PENDING`)
- Chưa thực hiện.

### Phase 5 — Migration tối giản (`PENDING`)
- Chưa thực hiện.

### Phase 6 — Tính năng nâng cao (`PENDING`)
- Chưa thực hiện.

---

## 5. Sai lệch so với `DATABASE_DESIGN.md`

- **Nhất quán sau Bước 0:** Đã đồng bộ `DATABASE_DESIGN.md` tại commit `ce06a6f` (mục 10, 11, 21) để phản ánh cơ chế `PRAGMA query_only = ON`/`OFF` trên writable connection, state machine của `ActiveTransaction`, và các điểm đã chốt về Kotlin `2.4.21` / `CoroutineContext`.
- **Sai lệch đặt tên Exception từ các phase trước (giữ nguyên cho tương thích ngược):** Mục 14 của tài liệu liệt kê tên khái niệm không có hậu tố `Exception` (`DatabaseClosed`, `TransactionFailure`, `InvalidQuery`, ...), trong khi code thực tế trong `src/main/kotlin/elydabs/query/Exceptions.kt` dùng hậu tố `*Exception` (`DatabaseClosedException`, `TransactionFailureException`, `InvalidQueryException`, ...) và `SchemaException` nằm trong `elydabs.schema`. `SchemaMismatchException` chưa tồn tại (sẽ xử lý ở Phase 6 khi làm drift check).

---

## 6. Bảng bằng chứng

| Tuyên bố kỹ thuật | Cách kiểm chứng thực tế | Kết quả quan sát | Mức tin cậy |
|---|---|---|---|
| `PRAGMA query_only = ON` có hiệu lực bên trong `BEGIN IMMEDIATE` (`transaction_mode=IMMEDIATE`, `autoCommit=false`) và `PRAGMA query_only = OFF` khôi phục quyền ghi trước `COMMIT` | `SqliteDriverExperimentsTest`: `experiment - PRAGMA query_only ON and OFF work inside BEGIN IMMEDIATE transaction` với `sqlite-jdbc 3.54.1.0` trên file tạm | `WITH x AS (SELECT 1) INSERT ... RETURNING id` ném `SQLException` với vendor code `8` (`SQLITE_READONLY`); sau `PRAGMA query_only = OFF`, `INSERT` và `COMMIT` thành công | **Cao** (thực nghiệm trực tiếp trên driver thật) |
| `JDBC3PreparedStatement.executeQuery()` ném `SQLException("Query does not return results")` (code `0`) cho `WITH ... INSERT` không có `RETURNING` trước khi step | Chạy test tái hiện trong `DatabaseLanesAndLifecycleTest` (task-29 & task-42) | Ném `QueryFailureException` (code `0`) từ `JDBC3PreparedStatement.java:77` nếu chưa chặn ở `rejectWriteSqlInQuery`; với token scan ở `rejectWriteSqlInQuery`, ném `InvalidQueryException` nhất quán | **Cao** (quan sát stacktrace thực tế) |
| `wal = false` và reads trong `db.transaction` / `readTransaction` chặn CTE write, cho phép `WITH ... SELECT ...`, và khôi phục `query_only = OFF` sau rejection hoặc `Statement.cancel()` | `DatabaseLanesAndLifecycleTest` (2 tests mới trên temp-file SQLite, dùng `org.sqlite.Function` latch để cancel giữa chừng) | Mọi CTE write bị từ chối (`InvalidQueryException` tại `db.query`, `SQLITE_READONLY` code `8` tại raw connection); `WITH ... SELECT` và các `insert` sau cancel/rejection đều thành công | **Cao** (deterministic test trên file tạm) |
| Dùng lại `TransactionContext` sau khi `db.transaction` / `readTransaction` commit hoặc rollback ném `TransactionFailureException("Transaction is no longer active")` và không chạm connection đã trả | `TransactionTest`: `using retained TransactionContext after transaction or readTransaction exits...` với outer `launch` + `CompletableDeferred` + `CountDownLatch` in-flight drain | Toàn bộ `select`, `insert`, `query`, `execute`, `transaction`, `readTransaction` với stale context đều ném `TransactionFailureException`; connection trong lane vẫn sạch (`activeOperations == 0`, `availableReaderPermits == 2`) | **Cao** (deterministic concurrency test) |
| `Statement.cancel()` (`SQLITE_INTERRUPT` = 9) và `transaction_mode=IMMEDIATE` (`SQLITE_BUSY` = 5) | `SqliteDriverExperimentsTest` (Baseline Phase 2/3, chạy lại xanh ở Bước 0) | 3/3 experiment tests pass | **Cao** |
| `WITH ... SELECT REPLACE(...)` được phép trong `db.query`, còn `WITH ... REPLACE INTO` và mutating `PRAGMA` (`PRAGMA query_only = OFF`, `PRAGMA query_only(0)`, `PRAGMA journal_mode = WAL`, `PRAGMA wal_checkpoint(TRUNCATE)`, `EXPLAIN PRAGMA ...`) bị chặn trước `prepareStatement` trên cả `wal = false` và `wal = true` | `DatabaseLanesAndLifecycleTest` (2 tests mới cho `REPLACE(...)` vs `REPLACE INTO` và mutating/read-only `PRAGMA`) | Tất cả mutating `PRAGMA` và `WITH ... REPLACE INTO` ném `InvalidQueryException`; `PRAGMA query_only` giữ nguyên `1` trên WAL reader (`SQLITE_READONLY` code `8` cho raw write); `journal_mode` không đổi; `PRAGMA query_only`, `PRAGMA table_info("items")` và `WITH ... SELECT REPLACE(...)` thành công | **Cao** (deterministic test trên file tạm) |

### Các điểm chưa kiểm chứng (sẽ kiểm chứng ở các phase sau)
- Paper server có bundle `sqlite-jdbc` hay không và cấu hình Shadow relocation cho Bukkit/Paper (Phase 4).
- `PRAGMA foreign_keys = OFF` trong/ngoài transaction khi rebuild table và `PRAGMA foreign_key_check` trên SQLite 3.54.1 (Phase 5).
- Benchmark `synchronous` pragma và số `readers` tối ưu (vẫn mở ở mục 21).
- Chạy lặp 3x concurrency tests và `.\gradlew.bat clean check` cho root + examples (cuối các Phase 4–6).
- Tương thích Folia (không claim theo R1).

---

## 7. Lỗi thật đã bắt được, điểm flaky, điểm không chắc, rủi ro còn lại

- **Lỗi thật đã bắt được ở Bước 0:**
  1. **Bypass `db.query` bằng CTE (`WITH ... INSERT/UPDATE/DELETE`):** `rejectWriteSqlInQuery` cũ chỉ đọc keyword đầu (`WITH`) nên lọt qua biên API. Trên `wal = false`, `ExecutionLanes.withReaderConnection` dùng chung `writerConnection` không bật `PRAGMA query_only = ON`, nên `WITH ... RETURNING` có thể ghi dữ liệu thật; còn không có `RETURNING` thì `JDBC3PreparedStatement.executeQuery()` ném `QueryFailureException` (`code=0`) thay vì `InvalidQueryException`. Đã sửa bằng cả hai lớp (`ExecutionLanes` + token scanner ở `Database.rejectWriteSqlInQuery`).
  2. **Thông báo sai & cửa sổ TOCTOU trong `TransactionContext`:** Gọi `db.transaction`/`readTransaction` trên stale `TransactionContext` trước đây báo nhầm `"Nested transactions..."` thay vì `"Transaction is no longer active"`, và `ActiveTransaction` thiếu drain đồng bộ giữa `execute()` với `markInactive()`/`commit()`/`rollback()`. Đã sửa bằng state machine `IDLE/IN_USE/CLOSING/CLOSED` + `deactivateAndAwait()`.
  3. **[Challenger M0] False positive với hàm scalar `REPLACE(...)` trong CTE (`Database.kt:476, 571`):** `WRITE_KEYWORDS` chứa `"REPLACE"` nên `WITH x AS (SELECT 'abc' AS s) SELECT REPLACE(s, 'a', 'z') AS r FROM x` bị từ chối nhầm bằng `InvalidQueryException` vì `REPLACE` đứng ở `parenDepth == 0` trước dấu `(`. Đã sửa: cho phép `REPLACE` sau `WITH` khi token tiếp theo (sau khoảng trắng/comment) là `(`, trong khi vẫn từ chối `REPLACE INTO ...` và `WITH ... REPLACE INTO ...`.
  4. **[Challenger M0] Bypass read-only bằng mutating `PRAGMA` trong `db.query` (`Database.kt:475`, `ExecutionLanes.kt:73`):** `rejectWriteSqlInQuery` trước đây thoát sớm khi `firstWord == "PRAGMA"`, khiến `db.query("PRAGMA query_only = OFF")` (trên `wal = true`) đổi `query_only = 0` ngay trong `prepareStatement` và làm pooled WAL reader mất bảo vệ read-only, còn trên `wal = false` thì `db.query("PRAGMA journal_mode = WAL")` và `PRAGMA wal_checkpoint(TRUNCATE)` thực thi thành công dù `query_only = ON`. Đã sửa bằng `validateReadOnlyPragma`: chỉ cho phép `PRAGMA [schema.]<name>` không có `=`/argument (loại trừ action pragmas `wal_checkpoint`, `incremental_vacuum`, `optimize`, `shrink_memory`) hoặc `PRAGMA [schema.]<name>(...)` thuộc allowlist introspection (`table_info`, `table_xinfo`, `table_list`, `index_list`, `index_info`, `index_xinfo`, `foreign_key_list`, `foreign_key_check`, `integrity_check`, `quick_check`) không có `=`, đồng thời kiểm tra cả `EXPLAIN [QUERY PLAN] PRAGMA ...`.
- **Điểm flaky quan sát:** Không có test flaky trong 69 tests hiện tại (toàn bộ concurrency tests dùng latch/`CompletableDeferred`/`org.sqlite.Function`, không dùng `sleep`).
- **Điểm không chắc & rủi ro còn lại:**
  - Trong `ActiveTransaction.deactivateAndAwait()`, nếu một coroutine thoát ra ngoài phạm vi (`outerScope.launch`) đang kẹt trong một statement chưa timeout đúng lúc `db.transaction` thoát, `deactivateAndAwait()` sẽ chờ operation đó unwind (bị chặn trên bởi `queryTimeout` mặc định 30s hoặc `closeTimeout`) để bảo vệ tính toàn vẹn connection thay vì trả connection còn đang chạy về lane.

---

## 8. Adoption notes tổng hợp

- Chưa có dữ liệu thực tế do Phase 4 (`examples/ktor`, `examples/bukkit`, `examples/kord`) chưa triển khai. Sẽ tổng hợp vào `docs/adoption-notes.md` và mục này trong Phase 4.

---

## 9. Ảnh chụp public API surface hiện tại

### `elydabs.schema`
- `class SchemaException(message: String, cause: Throwable? = null) : RuntimeException`
- `data class PrimaryKey(val columns: List<Column<*>>)`
- `interface SqlType<T>` (`nullable`, `toRaw(value: T): Any?`, `fromRaw(raw: Any?): T`)
- `object IntSqlType : SqlType<Int>`, `object LongSqlType : SqlType<Long>`, `object DoubleSqlType : SqlType<Double>`, `object BooleanSqlType : SqlType<Boolean>`
- `class StringSqlType(val maxLength: Int? = null) : SqlType<String>`
- `object UuidSqlType : SqlType<UUID>`, `object InstantSqlType : SqlType<Instant>`, `object BlobSqlType : SqlType<ByteArray>`, `object UuidBinarySqlType : SqlType<UUID>`
- `class BigDecimalSqlType(val scale: Int = 2) : SqlType<BigDecimal>`
- `object NullSqlType : SqlType<Nothing?>`, `class NullableSqlType<T : Any>(val inner: SqlType<T>) : SqlType<T?>`
- `class Column<T>(val table: Table, val name: String, val type: SqlType<T>, val isNullable: Boolean = false, val isPrimaryKey: Boolean = false, val isAutoIncrement: Boolean = false, val isUnique: Boolean = false, val defaultValue: T? = null, val hasDefault: Boolean = false) : Expression<T>`
- `class ColumnBuilder<T>` (`operator fun provideDelegate(...)`)
- `abstract class Table(val tableName: String)` (`columns`, `primaryKeyConstraint`, `effectivePrimaryKey`, `freeze()`, `int()`, `long()`, `double()`, `boolean()`, `varchar(maxLength)`, `text()`, `uuid()`, `uuidBinary()`, `instant()`, `blob()`, `bigDecimal(scale)`, `Column<T>.nullable()`, `Column<T>.primaryKey(autoIncrement)`, `Column<T>.unique()`, `Column<T>.default(value)`, `compositeKey(vararg cols)`)

### `elydabs.query`
- `@DslMarker annotation class ElyDabsDsl`
- `interface Expression<T>`, `sealed interface Predicate : Expression<Boolean>`
- `data class Parameter<T>`, `enum class ComparisonOp`, `data class Comparison<T>`, `enum class LogicalOp`, `data class Logical`, `data class NullCheck`, `data class InList<T>`, `data class Like`, `enum class ArithmeticOp`, `data class Arithmetic<T>`, `data class OrderBy`
- Operators/Infix: `eq`, `neq`, `gt`, `gte`, `lt`, `lte` (kèm `@JvmName("*Nullable")` overloads), `like`, `inList`, `isNull`, `isNotNull`, `and`, `or`, `plus`, `minus`, `asc`, `desc`
- `data class DialectCapabilities(val supportsReturning: Boolean, val supportsUpsert: Boolean, val supportsGeneratedKeys: Boolean)`
- `data class Assignment<T>`, `sealed interface Statement` (`CreateTableStatement`, `DropTableStatement`, `TruncateTableStatement`, `InsertStatement`, `UpsertStatement`, `BatchInsertStatement`, `SelectStatement`, `UpdateStatement`, `DeleteStatement`)
- `data class Binding<T>`, `data class CompiledStatement(val sql: String, val bindings: List<Binding<*>> = emptyList())`
- `interface Dialect` (`capabilities`, `quote(identifier)`, `compile(statement)`)
- Builders & functions: `InsertBuilder`, `ConflictUpdateBuilder`, `UpsertBuilder`, `SelectBuilder`, `UpdateBuilder`, `DeleteBuilder`, `buildInsert`, `buildInsertOrIgnore`, `buildUpsert`, `buildInsertAll`, `buildSelect`, `buildUpdate`, `buildUpdateAll`, `buildDelete`, `buildDeleteAll`
- `class Row` (`operator fun <T> get(column: Column<T>): T`)
- `class RawRow` (`int`/`intOrNull`, `long`/`longOrNull`, `double`/`doubleOrNull`, `boolean`/`booleanOrNull`, `string`/`stringOrNull`, `uuid`/`uuidOrNull`, `instant`/`instantOrNull`, `blob`/`blobOrNull`, `bigDecimal`/`bigDecimalOrNull`)
- `fun bindRawParameter(value: Any?): Binding<*>`, `fun compileRawSql(sql: String, vararg params: Any?): CompiledStatement`
- Exceptions: `DatabaseException`, `DatabaseClosedException`, `ConnectionFailureException`, `QueryFailureException`, `ConstraintViolationException`, `LockTimeoutException`, `TransactionFailureException`, `CommitOutcomeUncertainException`, `AffectedRowsMismatchException`, `Int.requireAffectedRows(expected: Int): Int`, `UnsupportedCapabilityException`, `MissingColumnException`, `InvalidQueryException`, `UnsupportedParameterTypeException`

### `elydabs.sqlite`
- `data class SqliteVersion(val major: Int, val minor: Int, val patch: Int) : Comparable<SqliteVersion>` (`UPSERT_MIN`, `RETURNING_MIN`, `parse(raw)`)
- `open class SqliteDialect(val sqliteVersion: SqliteVersion = ...) : Dialect` (`companion object : SqliteDialect()` với `forVersion(version)`)

### `elydabs.runtime`
- `enum class DatabaseState { NEW, OPENING, OPEN, CLOSING, CLOSED }`
- `data class SqliteConfig`, `data class ExecutionConfig`, `data class DatabaseConfig` + `@ElyDabsDsl` builders (`SqliteConfigBuilder`, `ExecutionConfigBuilder`, `DatabaseConfigBuilder`)
- `fun database(block: DatabaseConfigBuilder.() -> Unit): Database`
- `class Query<R>` (`compile()`, `map()`, `suspend toList()`, `suspend firstOrNull()`, `suspend singleOrNull()`, `suspend count()`, `suspend exists()`)
- `class RawQuery<R>` (`compile()`, `map()`, `suspend toList()`, `suspend firstOrNull()`, `suspend singleOrNull()`)
- `class BoundTable<T : Table>` (`table`, `createIfAbsent()`, `drop()`, `truncate()`, `insert()`, `insertReturning()`, `insertAndGetKey()`, `insertOrIgnore()`, `upsert()`, `upsertReturning()`, `insertAll()`, `select()`, `update()`, `updateAll()`, `delete()`, `deleteAll()`)
- `class Database` (`config`, `state`, `dialect`, `suspend open()`, `suspend close()`, `suspend transaction()`, `suspend readTransaction()`, `fun table()`, `fun query()`, `suspend fun execute()`)

---

## 10. Mã nguồn trích nguyên văn

### `Database.transaction` (`src/main/kotlin/elydabs/runtime/Database.kt:298-360`)
```kotlin
    suspend fun <R> transaction(block: suspend () -> R): R {
        currentCoroutineContext().ensureActive()
        val existingCtx = currentCoroutineContext()[TransactionContext]
        val existingTx = existingCtx?.get(this)
        if (existingTx != null) {
            if (!existingTx.isActive) {
                throw TransactionFailureException("Transaction is no longer active")
            }
            throw TransactionFailureException("Nested transactions on the same database are not supported")
        }
        val activeLanes = requireOpenLanes()
        inFlight.incrementAndGet()
        try {
            if (_state.get() != DatabaseState.OPEN) {
                throw DatabaseClosedException("Database is ${_state.get()}")
            }
            return activeLanes.withWriterConnection { conn ->
                activeLanes.runOnWriterLane(conn) { c, _ ->
                    try {
                        c.autoCommit = false
                    } catch (e: SQLException) {
                        throw TransactionFailureException("Failed to start write transaction: ${e.message}", e, e.sqlState, e.errorCode)
                    }
                }
                val tx = ActiveTransaction(conn, isReadOnly = false, lanes = activeLanes)
                val nextCtx = existingCtx?.with(this, tx) ?: TransactionContext(mapOf(this to tx))
                var committed = false
                try {
                    val result = withContext(nextCtx) { block() }
                    currentCoroutineContext().ensureActive()
                    tx.deactivateAndAwait()
                    activeLanes.runOnWriterLane(conn) { c, _ ->
                        try {
                            c.commit()
                            committed = true
                        } catch (e: SQLException) {
                            throw CommitOutcomeUncertainException(
                                "Commit failed; transaction outcome may be uncertain: ${e.message}",
                                e,
                                e.sqlState,
                                e.errorCode,
                            )
                        }
                    }
                    result
                } finally {
                    withContext(NonCancellable) {
                        tx.deactivateAndAwait()
                        activeLanes.runOnWriterLane(conn) { c, _ ->
                            if (!committed) {
                                runCatching { c.rollback() }
                            }
                            runCatching { c.autoCommit = true }
                        }
                    }
                }
            }
        } finally {
            if (inFlight.decrementAndGet() == 0 && _state.get() == DatabaseState.CLOSING) {
                drained.get()?.complete(Unit)
            }
        }
    }
```

### `ExecutionLanes.runOnLane` (`src/main/kotlin/elydabs/runtime/ExecutionLanes.kt:109-160`)
```kotlin
    private suspend fun <R> runOnLane(
        dispatcher: CoroutineDispatcher,
        connection: Connection,
        enforceReadOnly: Boolean = false,
        block: (Connection, StatementCancelSlot) -> R,
    ): R {
        val slot = StatementCancelSlot()
        activeSlots.add(slot)
        val cancelHandle = currentCoroutineContext().job.invokeOnCompletion { cause ->
            if (cause is CancellationException) {
                slot.cancel()
            }
        }
        var queryOnlyEnabled = false
        return try {
            coroutineScope {
                val timeoutJob = if (queryTimeout.isPositive()) {
                    launch(Dispatchers.Default) {
                        delay(queryTimeout)
                        slot.timeout()
                    }
                } else {
                    null
                }
                try {
                    withContext(dispatcher) {
                        if (enforceReadOnly) {
                            connection.createStatement().use { st ->
                                st.execute("PRAGMA query_only = ON")
                            }
                            queryOnlyEnabled = true
                        }
                        block(connection, slot)
                    }
                } finally {
                    timeoutJob?.cancel()
                }
            }
        } finally {
            cancelHandle.dispose()
            activeSlots.remove(slot)
            if (queryOnlyEnabled) {
                withContext(NonCancellable + dispatcher) {
                    runCatching {
                        connection.createStatement().use { st ->
                            st.execute("PRAGMA query_only = OFF")
                        }
                    }
                }
            }
        }
    }
```

### Đường cancel/timeout trong `JdbcAdapter` (`src/main/kotlin/elydabs/jdbc/JdbcAdapter.kt:32-62, 210-235`)
```kotlin
internal class StatementCancelSlot {
    private val cancelled = AtomicBoolean(false)
    private val timedOut = AtomicBoolean(false)
    private val stmt = AtomicReference<Statement?>(null)

    val isCancelled: Boolean get() = cancelled.get()
    val isTimedOut: Boolean get() = timedOut.get()

    fun attach(statement: Statement): Boolean {
        stmt.set(statement)
        if (cancelled.get() || timedOut.get()) {
            runCatching { statement.cancel() }
            return false
        }
        return true
    }

    fun detach() {
        stmt.set(null)
    }

    fun cancel() {
        cancelled.set(true)
        runCatching { stmt.get()?.cancel() }
    }

    fun timeout() {
        timedOut.set(true)
        runCatching { stmt.get()?.cancel() }
    }
}
```
```kotlin
    private inline fun <R> withPreparedStatement(
        connection: Connection,
        compiled: CompiledStatement,
        queryTimeout: Duration,
        cancelSlot: StatementCancelSlot?,
        block: (PreparedStatement) -> R,
    ): R {
        if (cancelSlot?.isCancelled == true) throw kotlinx.coroutines.CancellationException("Query cancelled before execution")
        try {
            connection.prepareStatement(compiled.sql).use { ps ->
                configureAndBind(ps, compiled.bindings)
                if (cancelSlot != null && !cancelSlot.attach(ps)) {
                    throw kotlinx.coroutines.CancellationException("Query cancelled before execution")
                }
                try {
                    return block(ps)
                } finally {
                    cancelSlot?.detach()
                }
            }
        } catch (e: SQLException) {
            if (cancelSlot?.isTimedOut == true) throw QueryFailureException("Query timed out after $queryTimeout", e, e.sqlState, e.errorCode)
            if (cancelSlot?.isCancelled == true) throw kotlinx.coroutines.CancellationException("Query cancelled", e)
            throw mapSqlException(e, "query")
        }
    }
```

### `TransactionContext` (`src/main/kotlin/elydabs/runtime/TransactionContext.kt:48-105`)
```kotlin
    suspend fun <R> execute(
        isWrite: Boolean,
        block: (Connection, StatementCancelSlot) -> R,
    ): R {
        if (!isActive) {
            throw TransactionFailureException("Transaction is no longer active")
        }
        if (isWrite && isReadOnly) {
            throw TransactionFailureException("Write operation is not allowed inside readTransaction")
        }
        if (!state.compareAndSet(State.IDLE, State.IN_USE)) {
            if (!isActive) {
                throw TransactionFailureException("Transaction is no longer active")
            }
            throw TransactionFailureException("Concurrent operations on the same transaction connection are not allowed")
        }
        try {
            val guardedBlock: (Connection, StatementCancelSlot) -> R = { conn, slot ->
                if (state.get() != State.IN_USE) {
                    throw TransactionFailureException("Transaction is no longer active")
                }
                block(conn, slot)
            }
            return if (isReadOnly) {
                lanes.runOnReaderLane(connection, enforceReadOnly = !lanes.hasDedicatedReaders, block = guardedBlock)
            } else {
                lanes.runOnWriterLane(connection, enforceReadOnly = !isWrite, block = guardedBlock)
            }
        } finally {
            while (true) {
                when (state.get()) {
                    State.IN_USE -> {
                        if (state.compareAndSet(State.IN_USE, State.IDLE)) break
                    }
                    State.CLOSING -> {
                        if (state.compareAndSet(State.CLOSING, State.CLOSED)) {
                            drained.complete(Unit)
                            break
                        }
                    }
                    else -> break
                }
            }
        }
    }
}

internal class TransactionContext(
    private val transactions: Map<Database, ActiveTransaction>,
) : AbstractCoroutineContextElement(Key) {

    operator fun get(db: Database): ActiveTransaction? = transactions[db]

    fun with(db: Database, tx: ActiveTransaction): TransactionContext =
        TransactionContext(transactions + (db to tx))

    companion object Key : CoroutineContext.Key<TransactionContext>
}
```

### `migrate` và `asFlow`
- `migrate`: **Chưa implement** (`PENDING` — Phase 5).
- `asFlow`: **Chưa implement** (`PENDING` — Phase 6).

---

## 11. Số liệu

### LOC main / test theo package (cuối Bước 0)

| Package | Main files | Main LOC | Test files | Test LOC |
|---|---:|---:|---:|---:|
| `elydabs.jdbc` | 1 | 272 | 1 | 163 |
| `elydabs.query` | 5 | 583 | 4 | 495 |
| `elydabs.runtime` | 4 | 1,136 | 5 | 1,695 |
| `elydabs.schema` | 2 | 224 | 1 | 129 |
| `elydabs.sqlite` | 1 | 259 | 3 | 519 |
| **Tổng** | **13** | **2,474** | **14** | **3,001** |

- **Tổng số test:** 69 tests qua 13 test classes (0 failures, 0 skipped).
- **Dependency & version đang pin (`gradle/libs.versions.toml`):**
  - Gradle Wrapper: `9.7.0` (`gradle/wrapper/gradle-wrapper.properties`)
  - Java toolchain: `21` (`build.gradle.kts`)
  - `org.jetbrains.kotlin.jvm`: `2.4.21`
  - `org.jetbrains.kotlinx:kotlinx-coroutines-core`: `1.11.0` (`implementation`)
  - `org.jetbrains.kotlinx:kotlinx-coroutines-test`: `1.11.0` (`testImplementation`)
  - `org.xerial:sqlite-jdbc`: `3.54.1.0` (`runtimeOnly` main, `testImplementation` test)
  - `org.junit:junit-bom`: `5.14.4` (`testImplementation`)
  - `dev.zacsweers.kctfork:core`: `0.14.0` (`testImplementation`)
- **Kích thước JAR plugin Bukkit:** Chưa có (`PENDING` — Phase 4).

---

## 12. Chưa làm, backlog đề xuất, trạng thái mục 21 và 10 vị trí cần đọc kỹ

### Chưa làm & backlog đề xuất xếp hạng
1. **[P0 — Phase 4]** Cấu hình `maven-publish` (`publishToMavenLocal`), viết `examples/ktor/` (lifecycle + reader lane + write ở application scope bền khi request cancel) và `examples/bukkit/` (Homes + Economy + Shadow JAR relocation + ADR `sqlite-jdbc` trên Paper) + `docs/adoption-notes.md`.
2. **[P0 — Phase 5]** Implement `migrations { version(n) { ... } }` và `db.migrate(migrations)` dùng `PRAGMA user_version`, test rebuild-table thật kèm kiểm chứng `PRAGMA foreign_keys` / `PRAGMA foreign_key_check` + ADR, và chuyển các example sang dùng `migrate`.
3. **[P1 — Phase 6]** Implement tuần tự 6 tính năng nâng cao: custom `SqlType<T>`, pagination (`offset`/page + keyset test), aggregation (`count`/`sum`/`min`/`max`/`avg` + `groupBy`), 2-table join (`INNER`/`LEFT` + ownership validation), `asFlow()` (cold, backpressure, cấm trong tx), và `db.schema.inspect()`/`check(tables)`.
4. **[P2 — Phase 4 phần còn lại]** Viết `examples/kord/` (guild config + user XP + defer pattern).

### Trạng thái mục 21 (`DATABASE_DESIGN.md`)
- **Đã chốt:** Tên project `ElyDABS` (`elydabs`, ADR-0001); Kotlin `2.4.21` + Java `21` với explicit receiver + `CoroutineContext` (thay experimental context parameters); WAL 1 writer + N reader; `BEGIN IMMEDIATE` qua `transaction_mode=IMMEDIATE` (ADR-0007); reader `PRAGMA query_only=ON` (ADR-0008) & per-read `PRAGMA query_only=ON`/`OFF` trên writable connection (ADR-0010); `CoroutineContext` ngầm cho transaction (ADR-0009); raw SQL trong MVP; từ chối nested & stale `TransactionContext`; tên cột = tên property nguyên văn; mapper pure chạy sau materialize; migration = `user_version`; streaming ngoài MVP.
- **Còn mở:** Số reader mặc định (`3`) và `synchronous` pragma (chưa đo); shading/relocation chi tiết cho Bukkit (Phase 4); supported type precision / custom `SqlType` (Phase 6); kiểm chứng Java 21 baseline trên các example consumer (Phase 4); thời điểm tách module.

### 10 vị trí trong code cần đọc kỹ nhất
1. `src/main/kotlin/elydabs/runtime/ExecutionLanes.kt` (`runOnLane`, lines 109–160) — Nơi gắn `StatementCancelSlot`, timeout watcher, và bật/tắt `PRAGMA query_only` trong `NonCancellable`.
2. `src/main/kotlin/elydabs/runtime/TransactionContext.kt` (`ActiveTransaction`, lines 11–93) — State machine `IDLE/IN_USE/CLOSING/CLOSED` chặn race giữa escaped coroutine và commit/rollback/release.
3. `src/main/kotlin/elydabs/runtime/Database.kt` (`transaction` & `readTransaction`, lines 298–410) — Vòng đời transaction, `deactivateAndAwait()`, `CommitOutcomeUncertainException`, và kiểm tra stale context.
4. `src/main/kotlin/elydabs/runtime/Database.kt` (`rejectWriteSqlInQuery` & `validateReadOnlyPragma`, lines 423–660) — Token scanner cấp cao chặn CTE write SQL và mutating `PRAGMA` trong `db.query` mà vẫn giữ `WITH ... SELECT` (kể cả `REPLACE(...)`) và read-only/introspection `PRAGMA`.
5. `src/main/kotlin/elydabs/runtime/Database.kt` (`close` & `runTracked`, lines 254–296, 480–545) — Drain `inFlight` theo `closeTimeout`, `cancelAllActiveStatements()`, và định tuyến transaction vs standalone.
6. `src/main/kotlin/elydabs/jdbc/JdbcAdapter.kt` (`StatementCancelSlot` & `withPreparedStatement`, lines 32–62, 210–235) — Cơ chế interrupt `Statement.cancel()` không race và không dùng `setQueryTimeout`.
7. `src/main/kotlin/elydabs/jdbc/JdbcAdapter.kt` (`openSqliteConnection` & `mapSqlException`, lines 66–111, 256–271) — Thiết lập `foreign_keys`, `busy_timeout`, `WAL`, `query_only`, `transaction_mode=IMMEDIATE` và ánh xạ mã lỗi SQLite.
8. `src/main/kotlin/elydabs/query/Statement.kt` (`validateExpression`, `requireOwned`, builders) — Đảm bảo an toàn ownership cột trước I/O và chặn `update`/`delete` thiếu predicate.
9. `src/main/kotlin/elydabs/sqlite/SqliteDialect.kt` (`compile`, `sqliteTypeName`, `quote`) — Sinh SQL parameterized, quoting identifier, kiểm tra capability theo `SqliteVersion`.
10. `src/main/kotlin/elydabs/schema/SqlType.kt` & `Table.kt` — Hợp đồng type-safe `SqlType<T>`, `BigDecimalSqlType` fixed-scale `Long`, và `freeze()` trên `Table`.
