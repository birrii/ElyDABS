# Báo cáo Hoàn thiện & Kiểm chứng ElyDABS (Bước 0 + Phase 4 đến Phase 6)

> **Trạng thái hiện tại:** **HOÀN TẤT TOÀN BỘ KẾ HOẠCH (P0, P1 và P2)** — Bước 0 (Dọn nợ Phase 3), Phase 4 (Adoption: `mavenLocal`, Ktor, Bukkit/Paper, `adoption-notes.md`, Kord bot P2), Phase 5 (Migration tối giản `user_version` + rebuild-table), và Phase 6 (Custom `SqlType`, Pagination + Keyset, Aggregation, 2-table Join, Cold Flow `asFlow()`, Drift check chỉ đọc). Phase 7 (dialect mới) nằm ngoài phạm vi.

---

## 1. Tóm tắt điều hành

| Hạng mục / Phase | Mức ưu tiên | Trạng thái | Lý do / Ghi chú ngắn |
|---|---|---|---|
| Phase 0–3 (Baseline `40c9168`) | Baseline | `DONE` | Đã hoàn tất trước đợt này trên `origin/main`. |
| Bước 0 — Issue A (`wal = false` + CTE write & mutating `PRAGMA` trong `db.query`, `ADR-0010`) | P0 | `DONE` | Tái hiện lỗi CTE write, sửa bằng `PRAGMA query_only = ON`/`OFF` + token scanner + `validateReadOnlyPragma`, xác minh `BEGIN IMMEDIATE`, ghi `ADR-0010` và sửa 2 phát hiện biên từ Challenger (`REPLACE(...)` vs `REPLACE INTO`, mutating `PRAGMA`). |
| Bước 0 — Issue B (Stale `TransactionContext` & TOCTOU guard) | P0 | `DONE` | Tách lỗi inactive vs nested, chuyển `ActiveTransaction` sang state machine 4 trạng thái (`IDLE`/`IN_USE`/`CLOSING`/`CLOSED`) + `deactivateAndAwait()`, kiểm chứng bằng test `transaction` & `readTransaction`. |
| Phase 4.1 — `mavenLocal` publication & composite build (`includeBuild`) | P0 | `DONE` | Cấu hình `maven-publish` (`elydabs:ElyDABS:0.1.0-SNAPSHOT`), verify `publishToMavenLocal`, tách 3 example thành Gradle build độc lập dùng `includeBuild("../..")`. |
| Phase 4.2 — Example Ktor (`examples/ktor/`) | P0 | `DONE` | Ktor `3.6.2`, hook `ApplicationStarted`/`ApplicationStopping`, GET trên reader lane, ghi trong transaction, chứng minh critical write trên `appScope` sống sót khi request bị cancel (6/6 tests, 3/3 reruns xanh). |
| Phase 4.3 — Example Bukkit/Paper (`examples/bukkit/` + `ADR-0011`) | P0 | `DONE` | `/sethome`, `/home`, `/delhome`, `/balance`, `/pay`; tách domain unit test trên SQLite file tạm (5/5 tests, 200 concurrent transfers, shutdown drain, 3/3 reruns xanh); Shadow `9.6.1` + `verifyShadowJar` (`4,208,463` bytes); `ADR-0011` xác nhận Paper bundle `sqlite-jdbc`. **Chưa smoke test trên server Paper thật.** |
| Phase 4.4 — `docs/adoption-notes.md` | P0 | `DONE` | Tổng hợp 7 ghi nhận thực tế (`AN-1`–`AN-7`), xếp ưu tiên; không phát hiện bug trong core cần vá ngay ở Phase 4. |
| Phase 5 — Migration tối giản (`user_version`, `db.migrate`, rebuild-table, `ADR-0012`) | P0 | `DONE` | `migrations { version(n, disableForeignKeys) }` + `db.migrate(migrations)`, kiểm chứng thực nghiệm `PRAGMA foreign_keys` no-op trong tx và rebuild-table thật có `PRAGMA foreign_key_check` (`ADR-0012`, 9/9 tests, 3/3 reruns xanh), đã chuyển Ktor & Bukkit (và Kord) sang `db.migrate`. |
| Phase 6.1 — Custom codec công khai (`SqlType<T>`, `mappedSqlType`) | P1 | `DONE` | Thêm `SqlType.sqlTypeName`, `Table.custom(...)`, `mappedSqlType(...)`, `RawRow.get/getOrNull`; test round-trip value class `AccountId` gồm `NULL`, `Long.MIN_VALUE`/`MAX_VALUE`, default và predicate. |
| Phase 6.2 — Pagination (`offset`, `Query.page`, keyset) | P1 | `DONE` | Thêm `offset(n)`, `Query.limit/offset/page(page, pageSize)` trả `Page<R>`, golden SQL (`LIMIT -1 OFFSET n`), tài liệu hóa & test keyset pagination trên cả typed DSL lẫn raw SQL với khóa trùng. |
| Phase 6.3 — Aggregation (`count`/`sum`/`min`/`max`/`avg` + `groupBy`) | P1 | `DONE` | Thêm `Projection<T>`, `Aggregate<T>`, `AliasedProjection<T>` (`alias`), `groupBy`; golden SQL + integration test gồm bảng rỗng (`NULL`) và ownership validation. |
| Phase 6.4 — Two-table Join (`INNER`/`LEFT`) | P1 | `DONE` | `innerJoin`/`leftJoin` đúng 2 bảng, column-to-column `eq`/`neq`, mở rộng ownership validation cho bảng được join, `Row` chứa cột từ cả hai bảng với identity riêng & `Row.getOrNull` cho unmatched `LEFT JOIN`; golden SQL + integration test. |
| Phase 6.5 — Cold Flow (`asFlow()`) | P1 | `DONE` | Cold `Flow` trên `Query` & `RawQuery`, giữ reader connection xuyên suốt lúc collect, emit snapshot immutable, backpressure 1-1 không unbounded buffer, cấm trong tx (`TransactionFailureException`); 6/6 tests (take, cancel, slow collector giữ permit, `close()` khi đang collect, `wal=false`), 3/3 reruns xanh. |
| Phase 6.6 — Drift check chỉ đọc (`db.schema.inspect()` / `check(tables)`) | P1 | `DONE` | Đọc `sqlite_master` + PRAGMA (`table_info`, `index_list`, `index_info`, `foreign_key_list`) hoàn toàn chỉ đọc; báo đủ thiếu bảng/cột, thừa cột, lệch kiểu, lệch nullable, lệch PK; không bao giờ tự sửa schema. |
| Phase 4 (P2) — Example Kord bot (`examples/kord/`) | P2 | `DONE` | Kord `0.18.1` (guild config + user XP + `db.migrate` + `Query.page` + `db.schema.check`), không kết nối Discord thật; 3/3 tests gồm 50 concurrent XP awards và chứng minh pattern `defer` phản hồi trước khi chạm DB (§15.2), 3/3 reruns xanh. |
| Cập nhật `DATABASE_DESIGN.md` & `docs/REPORT.md` | P0 | `DONE` | Cập nhật `DATABASE_DESIGN.md` sau từng phase bằng commit riêng; hoàn thiện đủ 12 mục trong `docs/REPORT.md`. |

- **Trạng thái branch `main`:** **XANH** (`root`: 95/95 tests, `examples/ktor`: 6/6, `examples/bukkit`: 5/5 + `verifyShadowJar`, `examples/kord`: 3/3 = **109/109 tests**, 0 failures, 0 skipped).
- **Số commit đã push từ `40c9168` đến HEAD:** **33 commits** (đã push đầy đủ ở cuối Phase 4, Phase 5, Phase 6 và sau khi hoàn tất P2 + báo cáo cuối).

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
| `b10b74e` | `Update docs/REPORT.md for Step 0 Challenger fixes` | Bước 0 (M0 — Challenger fixes) |
| `aaa2cdf` | `Configure maven-publish for mavenLocal publication` | Phase 4 (P0) |
| `2bb241d` | `Add Ktor example with lifecycle and app-scoped writes` | Phase 4 (P0) |
| `0058186` | `Add ADR-0011 for Paper Shadow packaging and sqlite-jdbc` | Phase 4 (P0) |
| `6d81505` | `Update docs/REPORT.md with Phase 4 checkpoint before pause` | Phase 4 (Checkpoint) |
| `244c631` | `Add Bukkit/Paper Homes + Economy example with Shadow verification` | Phase 4 (P0) |
| `0bb1824` | `Add Phase 4 adoption notes` | Phase 4 (P0) |
| `687ab9d` | `Update DATABASE_DESIGN.md for Phase 4 Paper/Shadow findings` | Phase 4 (P0) |
| `2f6c164` | `Update docs/REPORT.md for Phase 4 completion` | Phase 4 (P0) |
| `a6dc559` | `Add user_version migrations with table-rebuild foreign_key_check` | Phase 5 (P0) |
| `2502c66` | `Add ADR-0012 for migrations and table-rebuild foreign keys` | Phase 5 (P0) |
| `803d2b9` | `Migrate Ktor and Bukkit examples from createIfAbsent to db.migrate` | Phase 5 (P0) |
| `25fb2b8` | `Update DATABASE_DESIGN.md section 13 for verified migrations` | Phase 5 (P0) |
| `0eb1842` | `Update docs/REPORT.md for Phase 5 completion` | Phase 5 (P0) |
| `6fab67d` | `Add public custom SqlType codec API and mappedSqlType helper` | Phase 6.1 (P1) |
| `50c1a42` | `Add offset, Query.page helper, and keyset pagination tests` | Phase 6.2 (P1) |
| `f3a82b7` | `Add aggregation projections (count/sum/min/max/avg), alias, and groupBy` | Phase 6.3 (P1) |
| `58fd58b` | `Add two-table INNER/LEFT join with extended ownership validation` | Phase 6.4 (P1) |
| `b90b7fb` | `Add cold Flow asFlow() with reader-lane backpressure and lifecycle cleanup` | Phase 6.5 (P1) |
| `8f7cbed` | `Add read-only db.schema.inspect() and db.schema.check() drift check` | Phase 6.6 (P1) |
| `c67467a` | `Update DATABASE_DESIGN.md for Phase 6 features` | Phase 6 (P1) |
| `644ec79` | `Add Kord bot example with guild config, XP, and defer pattern` | Phase 4 (P2) |
| `3bdb3b0` | `Add Kord adoption note to docs/adoption-notes.md` | Phase 4 (P2) |
| `2dcef6d` | `Update DATABASE_DESIGN.md section 21 with verified Kord consumer` | Phase 4 (P2) |
| *(HEAD)* | `Finalize docs/REPORT.md for Phase 4-6 completion` | Final |

---

## 3. Kiểm chứng

### 3.1 Root (`.\gradlew.bat clean check --console=plain`)
- **Kết quả cuối:** `BUILD SUCCESSFUL in 29s` — **95 tests**, **20 test classes**, **0 failures**, **0 errors**, **0 skipped**.

| Test Class (Root) | Tests | Failures | Errors | Skipped | Time (s) |
|---|---:|---:|---:|---:|---:|
| `elydabs.jdbc.SqliteDriverExperimentsTest` | 3 | 0 | 0 | 0 | 0.440 |
| `elydabs.query.AggregationTest` | 2 | 0 | 0 | 0 | 0.213 |
| `elydabs.query.CompileTimeNegativeTest` | 6 | 0 | 0 | 0 | 5.987 |
| `elydabs.query.JoinTest` | 2 | 0 | 0 | 0 | 0.055 |
| `elydabs.query.OwnershipValidationTest` | 3 | 0 | 0 | 0 | 0.007 |
| `elydabs.query.PaginationTest` | 3 | 0 | 0 | 0 | 0.077 |
| `elydabs.query.QueryAstAndBuilderTest` | 7 | 0 | 0 | 0 | 0.008 |
| `elydabs.query.RawSqlContractTest` | 3 | 0 | 0 | 0 | 0.042 |
| `elydabs.runtime.DatabaseLanesAndLifecycleTest` | 16 | 0 | 0 | 0 | 14.562 |
| `elydabs.runtime.EconomyTransactionTest` | 2 | 0 | 0 | 0 | 0.445 |
| `elydabs.runtime.FlowTest` | 6 | 0 | 0 | 0 | 0.153 |
| `elydabs.runtime.MigrationTest` | 9 | 0 | 0 | 0 | 0.211 |
| `elydabs.runtime.SchemaInspectorTest` | 2 | 0 | 0 | 0 | 0.059 |
| `elydabs.runtime.SqliteRuntimeIntegrationTest` | 2 | 0 | 0 | 0 | 0.064 |
| `elydabs.runtime.TransactionTest` | 7 | 0 | 0 | 0 | 0.525 |
| `elydabs.schema.CustomSqlTypeTest` | 2 | 0 | 0 | 0 | 0.033 |
| `elydabs.schema.SchemaTest` | 8 | 0 | 0 | 0 | 0.009 |
| `elydabs.sqlite.MvpStatementsAndCapabilitiesTest` | 5 | 0 | 0 | 0 | 0.004 |
| `elydabs.sqlite.SqliteDialectTest` | 5 | 0 | 0 | 0 | 0.004 |
| `elydabs.sqlite.SqlTypeAndDdlIntegrationTest` | 2 | 0 | 0 | 0 | 0.034 |
| **Tổng Root** | **95** | **0** | **0** | **0** | **22.932** |

### 3.2 Các Example builds độc lập (`clean check` + `verifyShadowJar`)

| Build | Test Class | Tests | Failures | Time test (s) | Tổng thời lượng `clean check` |
|---|---|---:|---:|---:|---|
| `examples/ktor` | `elydabs.example.ktor.KtorUserServiceTest` | 6 | 0 | 1.902 | `7s` |
| `examples/bukkit` | `elydabs.example.bukkit.HomeEconomyServiceTest` | 5 | 0 | 1.225 | `11s` (+ `verifyShadowJar` PASS) |
| `examples/kord` | `elydabs.example.kord.KordBotDataTest` | 3 | 0 | 0.804 | `4s` |
| **Tổng Examples** | **3 test classes** | **14** | **0** | **3.931** | — |

### 3.3 Kết quả chạy lặp 3 lần liên tiếp cho concurrency tests mới
- **Phase 4 (`examples/ktor` — `KtorUserServiceTest`):** 3/3 PASS (`7s`, `7s`, `6s`).
- **Phase 4 (`examples/bukkit` — `HomeEconomyServiceTest` gồm 200 concurrent transfers + shutdown drain):** 3/3 PASS (`7s`, `6s`, `5s`).
- **Phase 5 (`MigrationTest` gồm concurrent writer chờ `migrate()`):** 3/3 PASS (`8s`, `6s`, `6s`).
- **Phase 6 (`FlowTest` gồm slow collector + cancel + `close()` đang collect):** 3/3 PASS (`8s`, `7s`, `7s`).
- **Phase 4 P2 (`examples/kord` — `KordBotDataTest` gồm 50 concurrent XP awards + defer latch):** 3/3 PASS (`4s`, `6s`, `6s`).

### 3.4 Lệnh để tái hiện
```powershell
.\gradlew.bat clean check
.\gradlew.bat publishToMavenLocal
Push-Location examples\ktor; .\gradlew.bat clean check; Pop-Location
Push-Location examples\bukkit; .\gradlew.bat clean check; Pop-Location
Push-Location examples\kord; .\gradlew.bat clean check; Pop-Location
```

---

## 4. Chi tiết theo phase

### 4.1 Bước 0 (P0) — Dọn nợ Phase 3 (`DONE`)
- **Việc đã làm:**
  - Bật `PRAGMA query_only = ON` quanh mọi thao tác đọc trên connection có quyền ghi (`wal = false` và reads trong `db.transaction`), khôi phục `PRAGMA query_only = OFF` bằng statement mới trong `NonCancellable` sau `StatementCancelSlot.detach()`.
  - Nâng cấp `Database.rejectWriteSqlInQuery` phân tách token cấp cao (bỏ qua comment, string/quoted identifier và CTE body `(...)`) để chặn `WITH ... INSERT/UPDATE/DELETE/REPLACE INTO` mà vẫn cho phép `WITH ... SELECT REPLACE(...)`; thêm `validateReadOnlyPragma` và chặn `EXPLAIN [QUERY PLAN] PRAGMA` ghi/đột biến.
  - Chuyển `ActiveTransaction` sang state machine 4 trạng thái (`IDLE`, `IN_USE`, `CLOSING`, `CLOSED`) + `deactivateAndAwait()`, tách rõ thông báo `"Transaction is no longer active"` vs `"Nested transactions..."`.
- **File chính:** `ExecutionLanes.kt`, `TransactionContext.kt`, `Database.kt`, `SqliteDriverExperimentsTest.kt`, `DatabaseLanesAndLifecycleTest.kt`, `TransactionTest.kt`.
- **Quyết định thiết kế & phương án đã loại:** Chọn 2 lớp (`PRAGMA query_only` + token scanner + allowlist PRAGMA introspection); loại phương án cấm toàn bộ `WITH` (phá CTE đọc hợp lệ) và loại phương án regex đơn giản (dễ false positive/negative).
- **ADR mới:** `ADR-0010` — *Single-Connection and Writable-Transaction `PRAGMA query_only` Enforcement* (cưỡng chế `PRAGMA query_only = ON`/`OFF` cho đọc trên connection ghi, chặn CTE write & mutating PRAGMA tại `db.query`).

### 4.2 Phase 4 (P0 + P2) — Adoption (`DONE`)
- **Việc đã làm:**
  - **Publishing (`aaa2cdf`):** Thêm `maven-publish` (`elydabs:ElyDABS:0.1.0-SNAPSHOT`), 3 example độc lập dùng `includeBuild("../..")`.
  - **Example Ktor (`2bb241d`):** `examples/ktor/` (Ktor `3.6.2`), mở DB ở startup, đóng tại `ApplicationStopping`, GET dùng reader lane, ghi dùng transaction, critical write (`recordLogin`/`updateDisplayName`) chạy trên `appScope` nên sống sót khi client disconnect hủy request coroutine.
  - **Example Bukkit/Paper (`0058186`, `244c631`):** `examples/bukkit/` (Paper `1.21.11-R0.1-SNAPSHOT`, Shadow `9.6.1`), `/sethome /home /delhome /balance /pay`, plugin sở hữu lifecycle + `CoroutineScope`, snapshot UUID/name/location trước DB I/O, quay về main thread bằng `Bukkit.getScheduler().runTask`, `/pay` dùng đúng pattern transfer ở mục 11, tách domain (`HomeEconomyService`) để unit test bằng SQLite file tạm; `verifyShadowJar` xác nhận relocate `kotlin`/`kotlinx.coroutines`, không relocate `org.sqlite` và exclude `org.xerial:sqlite-jdbc`. **Chưa smoke test trên server Paper thật.**
  - **Example Kord bot P2 (`644ec79`):** `examples/kord/` (Kord `0.18.1`), `GuildConfigs` + `UserXp`, không kết nối Discord thật, dùng `db.migrate` + `Query.page` + `db.schema.check`, chứng minh pattern `deferPublicResponse()` trước khi chạm DB (§15.2).
  - **Adoption notes (`0bb1824`, `3bdb3b0`):** `docs/adoption-notes.md` ghi 7 điểm vướng (`AN-1`–`AN-7`).
- **ADR mới:** `ADR-0011` — *Paper Packaging, Shadow Relocation, and `sqlite-jdbc` Driver Strategy* (Paper `1.21.11` bundle `sqlite-jdbc` trên parent classloader → shade `ElyDABS` + relocate `kotlin`/`kotlinx.coroutines` bằng Shadow `9.6.1` với `mergeServiceFiles()`, exclude `org.xerial:sqlite-jdbc` trong `shadowJar` và gọi `Class.forName("org.sqlite.JDBC")` ở `onEnable()`).

### 4.3 Phase 5 (P0) — Migration tối giản (`DONE`)
- **Việc đã làm:** Implement `migrations { version(n, disableForeignKeys = false) { ... } }`, `Database.migrate(migrations): MigrationReport`, `MigrationException`, giữ writer lane xuyên suốt lượt migrate, từng version trong 1 write transaction (`BEGIN IMMEDIATE`) + `PRAGMA user_version = n`, rollback bước bị lỗi, các bước trước giữ nguyên, kiểm chứng `PRAGMA foreign_keys = OFF` no-op trong tx và rebuild-table thật kèm `PRAGMA foreign_key_check` trước `COMMIT`. Đã chuyển Ktor & Bukkit (và Kord) sang dùng `db.migrate`.
- **Chữ ký public API mới:**
  ```kotlin
  class MigrationException(
      message: String,
      cause: Throwable? = null,
      sqlState: String? = null,
      vendorCode: Int? = null,
  ) : DatabaseException

  @ElyDabsDsl
  class MigrationScope internal constructor(val db: Database) {
      suspend fun execute(sql: String, vararg params: Any?): Int
      fun query(sql: String, vararg params: Any?): RawQuery<RawRow>
      fun <T : Table> table(table: T): BoundTable<T>
  }

  class Migration internal constructor(
      val version: Int,
      val disableForeignKeys: Boolean = false,
      internal val block: suspend MigrationScope.() -> Unit,
  )

  data class MigrationReport(
      val previousVersion: Int,
      val currentVersion: Int,
      val appliedVersions: List<Int>,
  )

  class Migrations internal constructor(val steps: List<Migration>) {
      val latestVersion: Int
  }

  @ElyDabsDsl
  class MigrationsBuilder internal constructor() {
      fun version(
          version: Int,
          disableForeignKeys: Boolean = false,
          block: suspend MigrationScope.() -> Unit,
      )
  }

  fun migrations(block: MigrationsBuilder.() -> Unit): Migrations
  suspend fun Database.migrate(migrations: Migrations): MigrationReport
  ```
- **Quyết định thiết kế & phương án đã loại:** Chọn opt-in `disableForeignKeys = true` trên từng `version(...)` để chỉ tắt `PRAGMA foreign_keys` ngoài transaction khi cần rebuild table và bắt buộc chạy `PRAGMA foreign_key_check` trước `COMMIT`. Loại phương án tự động tắt FK cho mọi migration (giảm an toàn cho migration thường) hoặc để consumer tự chạy `PRAGMA foreign_keys = OFF` trong block (đã chứng minh là no-op bên trong transaction).
- **ADR mới:** `ADR-0012` — *SQLite `user_version` Migrations and Table-Rebuild `PRAGMA foreign_keys` Protocol* (tắt `PRAGMA foreign_keys` ngoài transaction khi `disableForeignKeys = true`, ép `PRAGMA foreign_key_check` trước `COMMIT`, khôi phục `PRAGMA foreign_keys = ON` trong `NonCancellable`).

### 4.4 Phase 6 (P1) — Tính năng nâng cao (`DONE`)
- **File chính:** `SqlType.kt`, `Table.kt`, `Ast.kt`, `Row.kt`, `Statement.kt`, `SqliteDialect.kt`, `JdbcAdapter.kt`, `ExecutionLanes.kt`, `Database.kt`, `SchemaInspector.kt`, `Exceptions.kt`, cùng 6 test classes mới (`CustomSqlTypeTest`, `PaginationTest`, `AggregationTest`, `JoinTest`, `FlowTest`, `SchemaInspectorTest`).
- **Chữ ký public API mới (đầy đủ):**
  ```kotlin
  // 6.1 Custom SqlType codec (elydabs.schema & elydabs.query)
  interface SqlType<T> {
      val nullable: Boolean get() = false
      val sqlTypeName: String
      fun toRaw(value: T): Any?
      fun fromRaw(raw: Any?): T
  }
  class MappedSqlType<T : Any, R : Any>(
      val base: SqlType<R>,
      private val encode: (T) -> R,
      private val decode: (R) -> T,
  ) : SqlType<T>
  fun <T : Any, R : Any> mappedSqlType(
      base: SqlType<R>,
      encode: (T) -> R,
      decode: (R) -> T,
  ): SqlType<T>
  // Table:
  protected fun <T : Any> Table.custom(type: SqlType<T>, name: String? = null): ColumnBuilder<T>
  // RawRow:
  fun <T> RawRow.get(name: String, type: SqlType<T>): T
  fun <T : Any> RawRow.getOrNull(name: String, type: SqlType<T>): T?

  // 6.2 Pagination (elydabs.query & elydabs.runtime)
  data class Page<R>(val items: List<R>, val page: Int, val pageSize: Int, val hasNext: Boolean)
  fun SelectBuilder.offset(n: Int)
  fun <R> Query<R>.limit(n: Int): Query<R>
  fun <R> Query<R>.offset(n: Int): Query<R>
  suspend fun <R> Query<R>.page(page: Int, pageSize: Int): Page<R>

  // 6.3 Aggregation & Alias (elydabs.query)
  interface Expression<out T>
  interface Projection<T> : Expression<T> { val type: SqlType<T> }
  enum class AggregateFunction(val sql: String) { COUNT, SUM, MIN, MAX, AVG }
  data class Aggregate<T>(val function: AggregateFunction, val column: Column<*>?, override val type: SqlType<T>) : Projection<T>
  data class AliasedProjection<T>(val target: Projection<T>, val alias: String) : Projection<T>
  data class OrderBy(val expression: Projection<*>, val ascending: Boolean)
  fun Projection<*>.asc(): OrderBy
  fun Projection<*>.desc(): OrderBy
  infix fun <T> Projection<T>.alias(name: String): AliasedProjection<T>
  fun countAll(): Aggregate<Long>
  fun count(column: Column<*>): Aggregate<Long>
  fun sum(column: Column<Long>): Aggregate<Long?>
  fun sum(column: Column<Int>): Aggregate<Long?>
  fun sum(column: Column<Double>): Aggregate<Double?>
  fun <T : Comparable<T>> min(column: Column<T>): Aggregate<T?>
  fun <T : Comparable<T>> min(column: Column<T?>): Aggregate<T?>
  fun <T : Comparable<T>> max(column: Column<T>): Aggregate<T?>
  fun <T : Comparable<T>> max(column: Column<T?>): Aggregate<T?>
  fun <T : Number> avg(column: Column<T>): Aggregate<Double?>
  fun <T : Number> avg(column: Column<T?>): Aggregate<Double?>
  fun SelectBuilder.columns(vararg cols: Projection<*>)
  fun SelectBuilder.groupBy(vararg cols: Column<*>)
  operator fun <T> Row.get(projection: Projection<T>): T
  fun <T : Any> Row.getOrNull(projection: Projection<T>): T?

  // 6.4 Two-table Join (elydabs.query)
  enum class JoinType(val sql: String) { INNER, LEFT }
  data class JoinClause(val type: JoinType, val table: Table, val on: Predicate)
  infix fun <T : Any> Column<T>.eq(other: Column<T>): Predicate
  infix fun <T : Any> Column<T>.neq(other: Column<T>): Predicate
  infix fun <T : Any> Column<T>.eq(other: Column<T?>): Predicate
  infix fun <T : Any> Column<T?>.eq(other: Column<T>): Predicate
  infix fun <T : Any> Column<T?>.eq(other: Column<T?>): Predicate
  fun SelectBuilder.innerJoin(other: Table, on: () -> Predicate)
  fun SelectBuilder.leftJoin(other: Table, on: () -> Predicate)

  // 6.5 Cold Flow (elydabs.runtime)
  fun <R> Query<R>.asFlow(): Flow<R>
  fun <R> RawQuery<R>.asFlow(): Flow<R>

  // 6.6 Read-only Drift Check (elydabs.runtime & elydabs.query)
  class SchemaMismatchException(message: String, cause: Throwable? = null) : DatabaseException
  data class InspectedColumn(val name: String, val sqlType: String, val notNull: Boolean, val defaultValue: String?, val primaryKeyPosition: Int)
  data class InspectedIndex(val name: String, val unique: Boolean, val origin: String, val partial: Boolean, val columns: List<String>)
  data class InspectedForeignKey(val id: Int, val table: String, val fromColumn: String, val toColumn: String?, val onUpdate: String, val onDelete: String)
  data class InspectedTable(val name: String, val columns: List<InspectedColumn>, val indexes: List<InspectedIndex>, val foreignKeys: List<InspectedForeignKey>) { val primaryKeyColumns: List<String> }
  data class InspectedSchema(val tables: Map<String, InspectedTable>)
  sealed interface SchemaDrift {
      val tableName: String
      data class MissingTable(override val tableName: String) : SchemaDrift
      data class MissingColumn(override val tableName: String, val columnName: String) : SchemaDrift
      data class ExtraColumn(override val tableName: String, val columnName: String) : SchemaDrift
      data class TypeMismatch(override val tableName: String, val columnName: String, val expected: String, val actual: String) : SchemaDrift
      data class NullabilityMismatch(override val tableName: String, val columnName: String, val expectedNullable: Boolean, val actualNullable: Boolean) : SchemaDrift
      data class PrimaryKeyMismatch(override val tableName: String, val expected: List<String>, val actual: List<String>) : SchemaDrift
  }
  data class SchemaCheckReport(val drifts: List<SchemaDrift>, val inspected: InspectedSchema) { val isClean: Boolean }
  class SchemaInspector internal constructor(private val db: Database) {
      suspend fun inspect(): InspectedSchema
      suspend fun check(tables: Collection<Table>): SchemaCheckReport
      suspend fun check(vararg tables: Table): SchemaCheckReport
  }
  val Database.schema: SchemaInspector
  ```
- **Golden SQL samples cho từng loại statement mới:**
  ```sql
  -- 6.1 Custom SqlType (AccountId + mappedSqlType TagCode với maxLength)
  CREATE TABLE IF NOT EXISTS "custom_accounts" ("id" INTEGER NOT NULL, "parent_id" INTEGER, "tag" TEXT NOT NULL DEFAULT 'default' CHECK (length("tag") <= 12), PRIMARY KEY ("id"))

  -- 6.2 Pagination (limit + offset và offset-only)
  SELECT "scores"."id", "scores"."score" FROM "scores" ORDER BY "scores"."score" DESC, "scores"."id" ASC LIMIT 10 OFFSET 20
  SELECT "scores"."id" FROM "scores" LIMIT -1 OFFSET 5

  -- 6.3 Aggregation + Alias + GROUP BY
  SELECT "sales"."category", COUNT(*) AS "total_cnt", COUNT("sales"."note") AS "note_cnt", SUM("sales"."amount") AS "sum_amt", MIN("sales"."amount"), MAX("sales"."amount"), AVG("sales"."amount") AS "avg_amt" FROM "sales" WHERE ("sales"."amount" > ?) GROUP BY "sales"."category" ORDER BY "sum_amt" DESC, "sales"."category" ASC

  -- 6.4 Two-table INNER JOIN và LEFT JOIN
  SELECT "join_users"."id" AS "user_id", "join_users"."name", "join_orders"."id" AS "order_id", "join_orders"."amount" FROM "join_users" INNER JOIN "join_orders" ON ("join_users"."id" = "join_orders"."user_id") WHERE ("join_orders"."amount" >= ?) ORDER BY "join_orders"."amount" DESC, "order_id" ASC
  SELECT "join_users"."id", "join_users"."name", "join_orders"."id", "join_orders"."user_id", "join_orders"."amount", "join_orders"."memo" FROM "join_users" LEFT JOIN "join_orders" ON ("join_users"."id" = "join_orders"."user_id") ORDER BY "join_users"."id" ASC
  ```
- **Quyết định thiết kế & phương án đã loại:**
  - *Projection unification:* Hợp nhất `Column<T>`, `Aggregate<T>`, `AliasedProjection<T>` dưới `Projection<T>` và decode `Row` theo vị trí cột `idx + 1` thay vì tên cột chuỗi. Loại phương án lookup theo `ResultSet` column name (vỡ khi 2 bảng join cùng có cột `id`).
  - *Unmatched `LEFT JOIN` nullability:* `JdbcAdapter.materializeRow` giữ `null` thay vì crash lúc materialize; `Row.getOrNull(col)` trả `null` an toàn còn `Row[nonNullCol]` báo `InvalidQueryException` rõ ràng.
  - *`asFlow()` backpressure:* Dùng `flow { ... }` + `withContext(disp)` cho từng bước `rs.next()`, `emit()` ngay trên context của collector (đảm bảo `SafeCollector` invariant và 1-1 backpressure không buffer). Loại `channelFlow` (tạo buffer ẩn 64 phần tử và phá vỡ backpressure chặt).
  - *`Query.page()`:* Đọc `pageSize + 1` dòng để tính `hasNext` trong 1 query duy nhất thay vì chạy thêm `COUNT(*)`.

---

## 5. Sai lệch so với `DATABASE_DESIGN.md`

- **Đã đồng bộ liên tục:** `DATABASE_DESIGN.md` đã được cập nhật sau mỗi phase tại các commit `ce06a6f`, `089b159`, `687ab9d`, `25fb2b8`, `c67467a`, `2dcef6d` (mục 8, 9, 10, 11, 12, 13, 16, 21).
- **Sai lệch đặt tên Exception (từ Phase 1–3, giữ ổn định cho tương thích ngược):** Mục 14 liệt kê tên khái niệm không có hậu tố (`DatabaseClosed`, `TransactionFailure`, `SchemaMismatch`...), còn code dùng hậu tố `*Exception` (`DatabaseClosedException`, `TransactionFailureException`, `MigrationException`, `SchemaMismatchException`, ...).
- **Lưu ý mục 6.2 / 12:** Trước Phase 6, `SelectStatement` chỉ có `limit` chứ chưa có `offset` (prompt ghi "`limit/offset` đã có"); đã bổ sung đầy đủ `offset(n)` và `LIMIT -1 OFFSET n` trong Phase 6.2.

---

## 6. Bảng bằng chứng

| Tuyên bố kỹ thuật | Cách kiểm chứng thực tế | Kết quả quan sát | Mức tin cậy |
|---|---|---|---|
| `PRAGMA query_only = ON`/`OFF` hoạt động bên trong `BEGIN IMMEDIATE`, chặn `WITH ... INSERT` (`SQLITE_READONLY` = 8) và khôi phục quyền ghi trước `COMMIT` | `SqliteDriverExperimentsTest` + `DatabaseLanesAndLifecycleTest` trên `sqlite-jdbc 3.54.1.0` file tạm | `WITH ... INSERT RETURNING` lỗi code `8`; sau `PRAGMA query_only = OFF`, `INSERT` & `COMMIT` thành công; `WITH ... SELECT REPLACE(...)` pass, mutating `PRAGMA` bị chặn | **Cao** |
| Stale `TransactionContext` sau khi `transaction`/`readTransaction` kết thúc ném `TransactionFailureException` mà không chạm connection đã trả | `TransactionTest` (`outerScope.launch` + `CompletableDeferred` + `CountDownLatch`) | Mọi lệnh với stale context ném `TransactionFailureException("Transaction is no longer active")`; `activeOperations == 0`, `availableReaderPermits == 2` | **Cao** |
| Ktor `3.6.2` chạy với ElyDABS (`includeBuild`): GET dùng reader lane, critical write trên `appScope` sống sót khi client disconnect hủy request coroutine | `examples/ktor`: `KtorUserServiceTest` (6/6 tests, 3/3 reruns) | `clean check` 7s, 6/6 PASS | **Cao** |
| Paper `1.21.11` bundle `sqlite-jdbc`; Shadow `9.6.1` relocate `kotlin`/`kotlinx.coroutines` và loại `org/sqlite/` khỏi JAR | Tài liệu PaperMC chính thức (`ADR-0011`) + task `verifyShadowJar` + `HomeEconomyServiceTest` (200 concurrent transfers, 3/3 reruns) | JAR `4,208,463` bytes (`2,188` entries) pass `verifyShadowJar`; 5/5 tests PASS | **Trung bình–Cao** (đã verify cấu trúc JAR & domain; chưa chạy server Paper thật) |
| `PRAGMA foreign_keys = OFF` là no-op bên trong transaction; rebuild table đúng cần tắt ngoài tx + `PRAGMA foreign_key_check` trước `COMMIT` | `MigrationTest` (9/9 tests, 3/3 reruns trên SQLite `3.54.1` file tạm) | Chứng minh trong tx `foreign_keys` vẫn = `1`; với `disableForeignKeys = true`, rebuild giữ đủ data/index/FK, và rebuild tạo orphan bị `foreign_key_check` rollback nguyên vẹn | **Cao** |
| Custom `SqlType<T>` round-trip value class `AccountId` qua `NULL`, `Long.MIN_VALUE`/`MAX_VALUE`, default, predicate | `CustomSqlTypeTest` (2/2 tests trên SQLite file tạm) | Pass cả DDL, CRUD, `NULL`, boundary và chặn SQL type name không hợp lệ | **Cao** |
| Keyset pagination không bỏ sót/trùng dòng khi có khóa trùng; `Query.page` tính `hasNext` chính xác | `PaginationTest` (3/3 tests trên SQLite file tạm) | Cả typed DSL và raw SQL duyệt đủ 7 dòng với 3 khóa trùng đúng thứ tự | **Cao** |
| Aggregation (`count`/`sum`/`min`/`max`/`avg` + `groupBy`) & 2-table `INNER`/`LEFT` Join giữ đúng ownership validation, identity projection và `LEFT JOIN` NULL | `AggregationTest` (2/2) + `JoinTest` (2/2) | Golden SQL khớp 100%, integration test pass trên SQLite thật | **Cao** |
| Cold `asFlow()` giữ reader permit suốt lúc collect, 1-1 backpressure, giải phóng permit khi `take`/cancel/error/`close()`, cấm trong transaction | `FlowTest` (6/6 tests, 3/3 reruns trên `wal=true` & `wal=false`) | Permit giảm từ 2 xuống 1 khi slow collector dừng và trả về 2 ngay sau cancel/take/error; `db.close()` drain sạch | **Cao** |
| `db.schema.inspect()` / `check(tables)` chỉ đọc và phát hiện đủ 6 loại drift | `SchemaInspectorTest` (2/2 tests trên `wal=true` & `wal=false`) | Đọc đúng `table_info`/`index_list`/`foreign_key_list`; phát hiện đủ 6 loại drift; DDL & dữ liệu không đổi | **Cao** |
| Kord `0.18.1` bot pattern `defer` phản hồi trước thao tác DB chậm + 50 concurrent XP awards | `examples/kord`: `KordBotDataTest` (3/3 tests, 3/3 reruns) | Thứ tự sự kiện xác định `["defer", "db_start", "respond"]`; tổng XP bảo toàn `500L` | **Cao** |

### Các điểm CHƯA kiểm chứng
1. **Chưa smoke test trên server Paper thật** (cố ý ngoài phạm vi theo yêu cầu): live classloading giữa Paper's bundled `sqlite-jdbc` và relocated `kotlinx.coroutines` chưa chạy trên JVM Paper thật.
2. **Chưa kết nối Discord Gateway thật** cho `examples/kord` (cố ý ngoài phạm vi theo yêu cầu).
3. **Chưa benchmark** số `readers` mặc định (`3`), `PRAGMA synchronous`, p50/p95/p99 so với raw JDBC baseline.
4. **Chưa kiểm chứng Folia** (tuyệt đối không claim tương thích Folia).

---

## 7. Lỗi thật đã bắt được, điểm flaky, điểm không chắc, rủi ro còn lại

- **Lỗi thật đã bắt được và sửa trong đợt này:**
  1. **Bypass `db.query` bằng CTE write (`wal = false`):** `rejectWriteSqlInQuery` cũ chỉ xem keyword đầu `WITH`, bỏ lọt `WITH ... INSERT` trên single connection. Đã sửa (`b04c2af`).
  2. **TOCTOU & thông báo sai ở `TransactionContext`:** Đã sửa bằng state machine 4 trạng thái + `deactivateAndAwait()` (`f9bcb45`).
  3. **[Challenger M0] False positive hàm `REPLACE(...)` trong CTE & bypass bằng mutating `PRAGMA` (`PRAGMA query_only = OFF` trên WAL reader):** Đã sửa bằng `isFunctionCallNext` và `validateReadOnlyPragma` (`8abf8a5`).
  4. **Cảnh báo Kotlin 2.4 (`KT-11914`) ở `data class Migration internal constructor`:** Đổi sang `class Migration` (`a6dc559`) — 0 compiler warnings.
  5. **Tên interface Kord `0.18.1`:** `ActionInteractionBehavior` thay cho `ChatInputCommandInteractionBehavior` (bắt ngay lúc compile `examples/kord`, sửa sạch trước khi commit `644ec79`).
- **Điểm flaky:** **0/109** test flaky; toàn bộ 5 đợt chạy lặp 3x liên tiếp cho concurrency tests (Ktor, Bukkit, Migration, Flow, Kord) đều pass 3/3. Toàn bộ test đồng thời dùng `CompletableDeferred` / `CountDownLatch` / `org.sqlite.Function`, không dùng `sleep`.
- **Điểm không chắc & rủi ro còn lại:**
  - `asFlow()` chạy `rs.next()` mà không đặt `queryTimeout` cho từng bước (vì slow collector có thể nghỉ hợp lệ giữa các dòng); nếu một câu SQL tốn CPU kéo dài ngay trong `ps.executeQuery()`, chỉ bị ngắt khi caller hủy coroutine hoặc `db.close()` hết `closeTimeout`.
  - `SchemaInspector.check()` so sánh tên kiểu cột theo uppercase chính xác (`TEXT` vs `VARCHAR(64)` sẽ báo `TypeMismatch`), phù hợp với schema tạo từ ElyDABS nhưng có thể chặt nếu DB cũ dùng synonym SQLite như `INT` hoặc `VARCHAR(...)`.
  - `ActiveTransaction.deactivateAndAwait()` chờ coroutine bị rò ra ngoài unwind trước khi commit/rollback (bị chặn trên bởi `queryTimeout`).

---

## 8. Adoption notes tổng hợp

Chi tiết nằm tại [docs/adoption-notes.md](file:///c:/Users/birrisme/works/ElyDABS/docs/adoption-notes.md). Tóm tắt theo ưu tiên:
1. **[P1 — Ktor + Bukkit + Kord] `AN-1` Thiếu `BoundTable.updateReturning` / `deleteReturning`:** AST & `SqliteDialect` đã có `RETURNING`, nhưng `BoundTable` chưa lộ API khiến cả 3 example phải thêm 1 câu `SELECT` sau `update`/`upsert`. *Chưa sửa core* (backlog ưu tiên #1).
2. **[P1 — Ktor + Bukkit] `AN-2` Boilerplate shutdown gate + drain `CoroutineScope` (~40 dòng):** *Cố ý giữ ở consumer* theo mục 15.
3. **[P1 — Ktor + Bukkit] `AN-4` `createIfAbsent()` thiếu `INDEX`/`FOREIGN KEY`:** **Đã giải quyết triệt để ở Phase 5** bằng `db.migrate`.
4. **[P1 — Bukkit] `AN-6` Shadow `9.6.1` + Paper `1.21.11` (Java 21) + exclude `sqlite-jdbc` chỉ trong `shadowJar`:** **Đã chốt tại `ADR-0011`** và tự động kiểm tra qua `verifyShadowJar`.
5. **[P2 — Ktor + Bukkit + Kord] `AN-3` `InstantSqlType` cắt độ chính xác millisecond:** Consumer cần `truncatedTo(ChronoUnit.MILLIS)` khi so sánh in-memory.
6. **[P2 — Ktor + Bukkit] `AN-5` Cờ readiness riêng sau `open()` + `migrate()`.**
7. **[P2 — Kord] `AN-7` Event handler coroutine-native của Kord tích hợp mượt với `suspend` API, `Query.page()`, `db.schema.check()`.**

---

## 9. Ảnh chụp public API surface hiện tại

### `elydabs.schema`
- `class SchemaException(message: String) : RuntimeException`
- `data class PrimaryKey(val columns: List<Column<*>>)`
- `interface SqlType<T>` (`nullable`, `sqlTypeName`, `toRaw(value: T): Any?`, `fromRaw(raw: Any?): T`)
- Built-ins: `IntSqlType`, `LongSqlType`, `DoubleSqlType`, `BooleanSqlType`, `StringSqlType(maxLength)`, `UuidSqlType`, `InstantSqlType`, `BlobSqlType`, `UuidBinarySqlType`, `BigDecimalSqlType(scale)`, `NullSqlType`, `NullableSqlType<T>(inner)`
- Custom codec: `class MappedSqlType<T : Any, R : Any>(base, encode, decode) : SqlType<T>`, `fun mappedSqlType(base, encode, decode): SqlType<T>`
- `class Column<T>(name, owner, type, defaultValue, hasDefault) : Projection<T>`
- `class ColumnBuilder<T>` (`default(value)`, `provideDelegate`)
- `abstract class Table(tableName)` (`columns`, `primaryKey`, `effectivePrimaryKey`, `freeze()`, `int`, `long`, `double`, `boolean`, `varchar`, `text`, `uuid`, `uuidBinary`, `instant`, `blob`, `bigDecimal`, `custom`, `nullable()`, `primaryKey()`, `compositeKey`)

### `elydabs.query`
- `@DslMarker annotation class ElyDabsDsl`
- `interface Expression<out T>`, `interface Projection<T> : Expression<T>`, `sealed interface Predicate : Expression<Boolean>`
- AST: `Parameter<T>`, `ComparisonOp`, `Comparison<T>`, `LogicalOp`, `Logical`, `NullCheck`, `InList<T>`, `Like`, `ArithmeticOp`, `Arithmetic<T>`, `AggregateFunction`, `Aggregate<T>`, `AliasedProjection<T>`, `OrderBy(expression, ascending)`, `JoinType`, `JoinClause`
- Operators & helpers: `eq`/`neq`/`gt`/`gte`/`lt`/`lte` (value, nullable, và column-to-column `eq`/`neq`), `like`, `inList`, `isNull`, `isNotNull`, `and`, `or`, `plus`, `minus`, `asc`, `desc`, `alias`, `countAll`, `count`, `sum`, `min`, `max`, `avg`
- Statements: `DialectCapabilities`, `Assignment<T>`, `Statement` (`CreateTableStatement`, `DropTableStatement`, `TruncateTableStatement`, `InsertStatement`, `UpsertStatement`, `BatchInsertStatement`, `SelectStatement`, `UpdateStatement`, `DeleteStatement`), `Binding<T>`, `CompiledStatement`, `interface Dialect`
- Builders: `InsertBuilder`, `ConflictUpdateBuilder`, `UpsertBuilder`, `SelectBuilder` (`columns`, `innerJoin`, `leftJoin`, `where`, `groupBy`, `orderBy`, `limit`, `offset`), `UpdateBuilder`, `DeleteBuilder`, `buildInsert`, `buildInsertOrIgnore`, `buildUpsert`, `buildInsertAll`, `buildSelect`, `buildUpdate`, `buildUpdateAll`, `buildDelete`, `buildDeleteAll`
- Rows & raw SQL: `class Row` (`get(Projection<T>)`, `getOrNull(Projection<T>)`), `class RawRow` (`int`/`long`/`double`/`boolean`/`string`/`uuid`/`instant`/`blob`/`bigDecimal` + `*OrNull` + `get(name, type)` / `getOrNull(name, type)`), `bindRawParameter`, `compileRawSql`
- Exceptions: `DatabaseException`, `DatabaseClosedException`, `ConnectionFailureException`, `QueryFailureException`, `ConstraintViolationException`, `LockTimeoutException`, `TransactionFailureException`, `CommitOutcomeUncertainException`, `AffectedRowsMismatchException`, `Int.requireAffectedRows`, `UnsupportedCapabilityException`, `MissingColumnException`, `InvalidQueryException`, `UnsupportedParameterTypeException`, `MigrationException`, `SchemaMismatchException`

### `elydabs.sqlite`
- `data class SqliteVersion(major, minor, patch)` (`UPSERT_MIN`, `RETURNING_MIN`, `parse`)
- `open class SqliteDialect(sqliteVersion) : Dialect` (`forVersion`)

### `elydabs.runtime`
- `enum class DatabaseState`, `SqliteConfig`, `ExecutionConfig`, `DatabaseConfig`, DSL builders, `fun database(block): Database`
- `data class Page<R>(items, page, pageSize, hasNext)`
- `class Query<R>` (`compile`, `map`, `limit`, `offset`, `page`, `toList`, `firstOrNull`, `singleOrNull`, `count`, `exists`, `asFlow`)
- `class RawQuery<R>` (`compile`, `map`, `toList`, `firstOrNull`, `singleOrNull`, `asFlow`)
- `class BoundTable<T : Table>` (`table`, `createIfAbsent`, `drop`, `truncate`, `insert`, `insertReturning`, `insertAndGetKey`, `insertOrIgnore`, `upsert`, `upsertReturning`, `insertAll`, `select`, `update`, `updateAll`, `delete`, `deleteAll`)
- Migrations: `MigrationScope`, `Migration`, `MigrationReport`, `Migrations`, `MigrationsBuilder`, `fun migrations(block): Migrations`
- Drift check: `InspectedColumn`, `InspectedIndex`, `InspectedForeignKey`, `InspectedTable`, `InspectedSchema`, `SchemaDrift` (6 subtypes), `SchemaCheckReport`, `SchemaInspector` (`inspect`, `check`)
- `class Database` (`config`, `state`, `dialect`, `schema`, `open`, `close`, `transaction`, `readTransaction`, `migrate`, `table`, `query`, `execute`)

---

## 10. Mã nguồn trích nguyên văn

### 10.1 `Database.transaction` (`src/main/kotlin/elydabs/runtime/Database.kt:344-406`)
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

### 10.2 `ExecutionLanes.runOnLane` (`src/main/kotlin/elydabs/runtime/ExecutionLanes.kt:118-169`)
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

### 10.3 Đường cancel/timeout trong `JdbcAdapter` (`src/main/kotlin/elydabs/jdbc/JdbcAdapter.kt:32-62, 269-294`)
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

### 10.4 `TransactionContext` (`src/main/kotlin/elydabs/runtime/TransactionContext.kt:48-105`)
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

### 10.5 `Database.migrate` — vòng chạy bước migration & `disableForeignKeys` (`src/main/kotlin/elydabs/runtime/Database.kt:495-568`)
```kotlin
                for (step in pending) {
                    currentCoroutineContext().ensureActive()
                    if (step.disableForeignKeys) {
                        activeLanes.runOnWriterLane(conn) { c, _ ->
                            c.createStatement().use { it.execute("PRAGMA foreign_keys = OFF") }
                        }
                    }
                    try {
                        activeLanes.runOnWriterLane(conn) { c, _ ->
                            try {
                                c.autoCommit = false
                            } catch (e: SQLException) {
                                throw TransactionFailureException(
                                    "Failed to start migration transaction for v${step.version}: ${e.message}",
                                    e,
                                    e.sqlState,
                                    e.errorCode,
                                )
                            }
                        }
                        val tx = ActiveTransaction(conn, isReadOnly = false, lanes = activeLanes)
                        val nextCtx = existingCtx?.with(this, tx) ?: TransactionContext(mapOf(this to tx))
                        var committed = false
                        try {
                            withContext(nextCtx) { step.block(scope) }
                            currentCoroutineContext().ensureActive()
                            tx.deactivateAndAwait()
                            activeLanes.runOnWriterLane(conn) { c, _ ->
                                if (step.disableForeignKeys) {
                                    val violations = checkForeignKeys(c)
                                    if (violations.isNotEmpty()) {
                                        throw MigrationException(
                                            "PRAGMA foreign_key_check failed after migration v${step.version}: ${violations.joinToString("; ")}",
                                        )
                                    }
                                }
                                c.createStatement().use { it.execute("PRAGMA user_version = ${step.version}") }
                                try {
                                    c.commit()
                                    committed = true
                                } catch (e: SQLException) {
                                    throw CommitOutcomeUncertainException(
                                        "Commit failed for migration v${step.version}; outcome may be uncertain: ${e.message}",
                                        e,
                                        e.sqlState,
                                        e.errorCode,
                                    )
                                }
                            }
                            currentVersion = step.version
                            applied += step.version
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
                    } finally {
                        if (step.disableForeignKeys) {
                            withContext(NonCancellable) {
                                activeLanes.runOnWriterLane(conn) { c, _ ->
                                    runCatching {
                                        c.createStatement().use { it.execute("PRAGMA foreign_keys = ON") }
                                    }
                                }
                            }
                        }
                    }
                }
```

### 10.6 `asFlow` (`Database.streamRows`, `src/main/kotlin/elydabs/runtime/Database.kt:913-979`)
```kotlin
    ): Flow<R> = flow {
        currentCoroutineContext().ensureActive()
        val existingTx = currentCoroutineContext()[TransactionContext]?.get(this@Database)
        if (existingTx != null) {
            if (!existingTx.isActive) {
                throw TransactionFailureException("Transaction is no longer active")
            }
            throw TransactionFailureException("asFlow() is not supported inside a transaction or readTransaction")
        }
        val activeLanes = requireOpenLanes()
        inFlight.incrementAndGet()
        try {
            if (_state.get() != DatabaseState.OPEN) {
                throw DatabaseClosedException("Database is ${_state.get()}")
            }
            val compiled = compile()
            activeLanes.withReaderConnection { conn ->
                val disp = activeLanes.readerExecutionDispatcher
                val enforceReadOnly = !activeLanes.hasDedicatedReaders
                val slot = StatementCancelSlot()
                activeLanes.registerActiveSlot(slot)
                val cancelHandle = currentCoroutineContext().job.invokeOnCompletion { cause ->
                    if (cause is CancellationException) {
                        slot.cancel()
                    }
                }
                var queryOnlyEnabled = false
                var ps: java.sql.PreparedStatement? = null
                var rs: java.sql.ResultSet? = null
                try {
                    val opened = withContext(disp) {
                        if (enforceReadOnly) {
                            conn.createStatement().use { it.execute("PRAGMA query_only = ON") }
                            queryOnlyEnabled = true
                        }
                        JdbcAdapter.openStreamingQuery(conn, compiled, slot)
                    }
                    ps = opened.first
                    rs = opened.second
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val snapshot = withContext(disp) {
                            JdbcAdapter.fetchNextStreamingRow(rs, slot, materialize)
                        } ?: break
                        emit(mapper(snapshot))
                    }
                } finally {
                    cancelHandle.dispose()
                    activeLanes.unregisterActiveSlot(slot)
                    withContext(NonCancellable + disp) {
                        slot.detach()
                        runCatching { rs?.close() }
                        runCatching { ps?.close() }
                        if (queryOnlyEnabled) {
                            runCatching {
                                conn.createStatement().use { it.execute("PRAGMA query_only = OFF") }
                            }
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

---

## 11. Số liệu

### 11.1 LOC main / test theo package (Core & Examples)

| Package / Module | Main files | Main LOC | Test files | Test LOC |
|---|---:|---:|---:|---:|
| `elydabs.jdbc` | 1 | 331 | 1 | 163 |
| `elydabs.query` | 5 | 774 | 7 | 1,014 |
| `elydabs.runtime` | 6 | 1,719 | 8 | 2,540 |
| `elydabs.schema` | 2 | 261 | 2 | 266 |
| `elydabs.sqlite` | 1 | 293 | 3 | 519 |
| **Tổng Core** | **15** | **3,378** | **21** | **4,502** |
| `examples/ktor` | 3 | 456 | 1 | 405 |
| `examples/bukkit` | 4 | 877 | 1 | 287 |
| `examples/kord` | 3 | 342 | 1 | 170 |
| **Tổng Examples** | **10** | **1,675** | **3** | **862** |

- **Tổng số test:** **109 tests** (95 root + 14 examples) qua **23 test classes**, **0 failures**, **0 errors**, **0 skipped**.
- **Kích thước JAR plugin Bukkit (`examples/bukkit/build/libs/elydabs-bukkit-example-0.1.0-SNAPSHOT-all.jar`):** **4,208,463 bytes (~4.01 MiB)**, **2,188 entries** (đã relocate `kotlin` & `kotlinx.coroutines`, đã loại `org.xerial:sqlite-jdbc`, đã qua `verifyShadowJar`).

### 11.2 Dependency & phiên bản đã pin kèm nguồn tra cứu
- **Root (`gradle/libs.versions.toml`, giữ nguyên baseline):**
  - Gradle Wrapper `9.7.0`, Java toolchain `21`, Kotlin `2.4.21`
  - `org.jetbrains.kotlinx:kotlinx-coroutines-core` & `-test`: `1.11.0`
  - `org.xerial:sqlite-jdbc`: `3.54.1.0` (`runtimeOnly` main, `testImplementation` test)
  - `org.junit:junit-bom`: `5.14.4`, `dev.zacsweers.kctfork:core`: `0.14.0`
- **Mới thêm trong `examples/*` (đều là stable, không alpha/beta/RC):**
  - `io.ktor:ktor-server-core`, `ktor-server-cio`, `ktor-server-test-host`: `3.6.2` (Maven Central / Ktor official releases)
  - `org.slf4j:slf4j-simple`: `2.0.20` (Maven Central)
  - `io.papermc.paper:paper-api`: `1.21.11-R0.1-SNAPSHOT` (`compileOnly`, nguồn: `https://docs.papermc.io/paper/dev/project-setup/`, `https://repo.papermc.io/repository/maven-public/` — dòng stable cuối dùng Java 21; Paper `26.1+` cần Java 25)
  - `com.gradleup.shadow`: `9.6.1` (nguồn: `https://gradleup.com/shadow/`, `https://github.com/GradleUp/shadow/releases`)
  - `dev.kord:kord-core`: `0.18.1` (nguồn: `https://github.com/kordlib/kord/releases`, Maven Central)

---

## 12. Chưa làm, backlog đề xuất xếp hạng, trạng thái mục 21 và 10 vị trí cần đọc kỹ

### 12.1 Chưa làm (ngoài phạm vi hoặc hậu kỳ) & backlog xếp hạng
1. **[P1 — Ergonomics]** Thêm `BoundTable.updateReturning` & `deleteReturning`, và chặn `returning(...)` khi gọi `insert()`/`update()`/`delete()` trả `Int` (`AN-1`).
2. **[P1 — Runtime verification]** Smoke test thực tế `examples/bukkit` Shadow JAR trên một server Paper `1.21.11` thật để xác minh runtime classloading của `sqlite-jdbc` bundled cùng relocated `kotlinx.coroutines`.
3. **[P2 — Observability (§14)]** Thêm logging/metrics hook tối giản (query fingerprint, elapsed monotonic duration, lane, slow query warning, rollback count).
4. **[P2 — Benchmark]** Đo benchmark `PRAGMA synchronous = NORMAL` vs `FULL` và số `readers` tối ưu (2/3/4) so với raw JDBC baseline.
5. **[P2 — Schema DDL]** Hỗ trợ khai báo `index` / `foreignKey` trực tiếp trong `Table` DSL (hiện viết gọn trong `db.migrate`).
6. **[P3 — Phase 7]** Dialect thứ hai (MariaDB/PostgreSQL + HikariCP) chỉ khi có consumer thực sự cần.

### 12.2 Trạng thái từng câu hỏi ở mục 21 (`DATABASE_DESIGN.md`)
- **Đã chốt (16 mục):**
  1. Tên project `ElyDABS` (`elydabs`, ADR-0001).
  2. Kotlin `2.4.21` + Java `21` baseline với explicit receiver + `CoroutineContext` (thay experimental context parameters).
  3. SQLite WAL 1 writer + N reader; không dùng HikariCP cho SQLite.
  4. `BEGIN IMMEDIATE` qua `transaction_mode=IMMEDIATE` (ADR-0007).
  5. Reader `PRAGMA query_only=ON` (ADR-0008) & per-read `PRAGMA query_only=ON`/`OFF` trên writable connection (ADR-0010).
  6. Transaction truyền ngầm qua `CoroutineContext` (ADR-0009), từ chối nested & stale context.
  7. Raw SQL có trong MVP và là API chính thức.
  8. Tên cột suy ra = tên property nguyên văn.
  9. Mapper pure chạy sau materialize; `Row` không giữ `ResultSet`.
  10. Migration dùng `PRAGMA user_version`, opt-in `disableForeignKeys = true` + `PRAGMA foreign_key_check` cho rebuild table (ADR-0012).
  11. Phân phối bằng `mavenLocal` / `includeBuild`.
  12. Shading & driver Bukkit/Paper (Shadow `9.6.1`, relocate `kotlin`/`kotlinx.coroutines`, exclude `sqlite-jdbc`, ADR-0011).
  13. Kiểm chứng Java 21 trên cả 3 consumer (Ktor `3.6.2`, Paper `1.21.11`, Kord `0.18.1`).
  14. Custom `SqlType<T>` + `mappedSqlType` công khai.
  15. Pagination (`limit`/`offset`/`page`/keyset), Aggregation, 2-table Join.
  16. Cold `asFlow()` (cấm trong tx) và read-only `db.schema.inspect()`/`check(tables)`.
- **Còn mở (3 mục):**
  1. Số reader mặc định (`readers = 3`) và `PRAGMA synchronous` (cần benchmark thực tế).
  2. Smoke test runtime thực tế trên server Paper thật và kết nối Discord Gateway thật.
  3. Thời điểm tách single Gradle module thành nhiều module.

### 12.3 10 vị trí trong code nên đọc kỹ nhất
1. `src/main/kotlin/elydabs/runtime/Database.kt:459-576` (`migrate`) — Quản lý writer lane xuyên suốt, `PRAGMA foreign_keys = OFF`/`ON` ngoài transaction và `PRAGMA foreign_key_check` trước `COMMIT`.
2. `src/main/kotlin/elydabs/runtime/Database.kt:909-979` (`streamRows` / `asFlow`) — Đảm bảo `SafeCollector`, 1-1 backpressure, `StatementCancelSlot`, và giải phóng `ResultSet`/`PreparedStatement`/`query_only`/permit trong `NonCancellable`.
3. `src/main/kotlin/elydabs/runtime/Database.kt:344-457` (`transaction` & `readTransaction`) — State machine vòng đời transaction, `deactivateAndAwait()`, và `CommitOutcomeUncertainException`.
4. `src/main/kotlin/elydabs/runtime/TransactionContext.kt:11-105` (`ActiveTransaction`) — 4-state atomic guard (`IDLE`/`IN_USE`/`CLOSING`/`CLOSED`) chống race giữa escaped child coroutine và commit/rollback.
5. `src/main/kotlin/elydabs/runtime/ExecutionLanes.kt:118-169` (`runOnLane`) — Timeout watcher, cancellation hook, và bật/tắt `PRAGMA query_only` trên writable connection.
6. `src/main/kotlin/elydabs/runtime/Database.kt:612-849` (`rejectWriteSqlInQuery` & `validateReadOnlyPragma`) — Token scanner chặn CTE write và mutating `PRAGMA` mà vẫn giữ `WITH ... SELECT REPLACE(...)` và introspection `PRAGMA`.
7. `src/main/kotlin/elydabs/jdbc/JdbcAdapter.kt:32-62, 224-294` (`StatementCancelSlot`, `openStreamingQuery`, `withPreparedStatement`) — Cơ chế interrupt `Statement.cancel()` không race và không dùng `ps.setQueryTimeout`.
8. `src/main/kotlin/elydabs/query/Statement.kt:90-290` (`SelectBuilder`, `validateProjection`, `validateExpressionIn`) — Mở rộng ownership validation cho 2-table join, aggregation và `groupBy` trước khi có I/O.
9. `src/main/kotlin/elydabs/runtime/SchemaInspector.kt:95-213` (`inspect` & `check`) — Đường đọc PRAGMA chỉ đọc và logic so sánh drift không bao giờ đột biến schema.
10. `examples/bukkit/build.gradle.kts:32-121` (`shadowJar` & `verifyShadowJar`) — Cấu hình relocation `kotlin`/`kotlinx.coroutines`, loại trừ `org.xerial:sqlite-jdbc` đúng `ADR-0011` và kiểm tra cấu trúc JAR tự động.
