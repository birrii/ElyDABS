# Báo cáo Tiến độ & Kiểm chứng ElyDABS

> **Trạng thái hiện tại:** Đã hoàn tất toàn bộ **P0** gồm **Bước 0 (M0)**, **Phase 4 (P0)** và **Phase 5 (P0 — Migration tối giản)**, tất cả xanh và đã push lên `origin/main`. Đang triển khai **Phase 6 (P1)**.

---

## 1. Tóm tắt điều hành

| Hạng mục / Phase | Mức ưu tiên | Trạng thái | Lý do / Ghi chú ngắn |
|---|---|---|---|
| Phase 0–3 (Baseline `40c9168`) | Baseline | `DONE` | Đã hoàn tất trước đợt này và đang nằm trên `origin/main`. |
| Bước 0 — Issue A (`wal = false` + CTE write & mutating `PRAGMA` trong `db.query`, `ADR-0010`) | P0 | `DONE` | Đã tái hiện, sửa bằng `PRAGMA query_only = ON`/`OFF` + token scanner + `validateReadOnlyPragma`, xác minh `BEGIN IMMEDIATE`, ghi `ADR-0010` và qua vòng Challenger. |
| Bước 0 — Issue B (Stale `TransactionContext` & TOCTOU guard) | P0 | `DONE` | Đã tách thông báo inactive vs nested, chuyển `ActiveTransaction` sang state machine 4 trạng thái + `deactivateAndAwait()`, thêm test `transaction` & `readTransaction`. |
| Bước 0 — Cập nhật `DATABASE_DESIGN.md` & khởi tạo `docs/REPORT.md` | P0 | `DONE` | Đã đồng bộ mục 10, 11, 21 và khởi tạo đầy đủ 12 mục báo cáo. |
| Phase 4 (M1-A) — `mavenLocal` publication | P0 | `DONE` | Đã cấu hình `maven-publish` (`elydabs:ElyDABS:0.1.0-SNAPSHOT`), verify `publishToMavenLocal test` xanh (`aaa2cdf`). |
| Phase 4 (M1-B) — Example Ktor (`examples/ktor/`) | P0 | `DONE` | Composite build độc lập (`includeBuild`), Ktor `3.6.2`, lifecycle hooks, GET reader lane, write tx, chứng minh app-scoped write sống sót khi request bị cancel (`2bb241d`, 6/6 tests xanh, 3/3 reruns xanh). |
| Phase 4 (M1-C) — Example Bukkit/Paper (`examples/bukkit/` + `ADR-0011`) | P0 | `DONE` | Đã chốt `ADR-0011` (`0058186`), implement Homes + Economy tách domain, Shadow JAR qua `verifyShadowJar` + 5/5 unit/concurrency tests (200 concurrent transfers, shutdown drain), 3/3 reruns xanh (`244c631`). **Chưa smoke test trên server Paper thật.** |
| Phase 4 (M1-D) — `docs/adoption-notes.md` & cập nhật `DATABASE_DESIGN.md` | P0 | `DONE` | Đã ghi 6 adoption notes ưu tiên (`0bb1824`) và cập nhật `DATABASE_DESIGN.md` mục 16, 21 (`687ab9d`). |
| Phase 5 — Migration (`user_version`, `db.migrate`, rebuild-table, `ADR-0012`) | P0 | `DONE` | `migrations { version(n, disableForeignKeys) }` + `db.migrate(migrations)`, kiểm chứng thực nghiệm `PRAGMA foreign_keys` no-op trong tx & rebuild-table với `PRAGMA foreign_key_check` (`a6dc559`, `2502c66`, 9/9 tests, 3/3 reruns), đã chuyển Ktor & Bukkit sang dùng `db.migrate` (`803d2b9`). |
| Phase 6 — Custom `SqlType`, Pagination, Aggregation, 2-table Join, `asFlow`, Drift check | P1 | `PENDING` | Chuẩn bị thực hiện. |
| Phase 4 (P2) — Kord bot example | P2 | `PENDING` | Chưa thực hiện. |

- **Trạng thái branch `main`:** Xanh (`root`: 78/78, `examples/ktor`: 6/6, `examples/bukkit`: 5/5 + `verifyShadowJar`).
- **Số commit mới từ `40c9168`:** 22 commits trên `main` (đã push toàn bộ lên `origin/main`).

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
| `aaa2cdf` | `Configure maven-publish for mavenLocal publication` | Phase 4 (M1-A) |
| `2bb241d` | `Add Ktor example with lifecycle and app-scoped writes` | Phase 4 (M1-B) |
| `0058186` | `Add ADR-0011 for Paper Shadow packaging and sqlite-jdbc` | Phase 4 (M1-C) |
| `6d81505` | `Update docs/REPORT.md with Phase 4 checkpoint before pause` | Phase 4 (Checkpoint) |
| `244c631` | `Add Bukkit/Paper Homes + Economy example with Shadow verification` | Phase 4 (M1-C) |
| `0bb1824` | `Add Phase 4 adoption notes` | Phase 4 (M1-D) |
| `687ab9d` | `Update DATABASE_DESIGN.md for Phase 4 Paper/Shadow findings` | Phase 4 (M1-D) |
| `2f6c164` | `Update docs/REPORT.md for Phase 4 completion` | Phase 4 |
| `a6dc559` | `Add user_version migrations with table-rebuild foreign_key_check` | Phase 5 |
| `2502c66` | `Add ADR-0012 for migrations and table-rebuild foreign keys` | Phase 5 |
| `803d2b9` | `Migrate Ktor and Bukkit examples from createIfAbsent to db.migrate` | Phase 5 |
| `25fb2b8` | `Update DATABASE_DESIGN.md section 13 for verified migrations` | Phase 5 |
| *(HEAD)* | `Update docs/REPORT.md for Phase 5 completion` | Phase 5 |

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

### Kết quả kiểm chứng Phase 4 (đã chạy đầy đủ)
- **Root `clean check` cuối Phase 4:** `.\gradlew.bat clean check --console=plain` -> **BUILD SUCCESSFUL in 41s** (**69 tests**, 13 classes, 0 failures).
- **M1-A (`mavenLocal`):** `.\gradlew.bat publishToMavenLocal test` -> **BUILD SUCCESSFUL** (`elydabs:ElyDABS:0.1.0-SNAPSHOT`).
- **M1-B (`examples/ktor/`):** `.\gradlew.bat clean check` -> **BUILD SUCCESSFUL in 7s** (6/6 tests, 1.668s); chạy lặp 3 lần liên tiếp (`clean check` + 2x `test --rerun-tasks`): **3/3 PASS** (7s, 7s, 6s).
- **M1-C (`examples/bukkit/`):** `.\gradlew.bat clean check` -> **BUILD SUCCESSFUL in 29s** (5/5 tests, 1.184s) + `verifyShadowJar` PASS (`elydabs-bukkit-example-0.1.0-SNAPSHOT-all.jar`: `4,098,338` bytes, `2,140` entries); chạy lặp 3 lần liên tiếp (`test --rerun-tasks`): **3/3 PASS** (7s, 6s, 5s).

| Test Class (`examples/*`) | Tests | Failures | Errors | Skipped | Time (s) |
|---|---:|---:|---:|---:|---:|
| `elydabs.example.ktor.KtorUserServiceTest` | 6 | 0 | 0 | 0 | 1.668 |
| `elydabs.example.bukkit.HomeEconomyServiceTest` | 5 | 0 | 0 | 0 | 1.184 |

- **Lệnh tái hiện:**
  ```powershell
  .\gradlew.bat clean check
  .\gradlew.bat publishToMavenLocal
  cd examples\ktor; .\gradlew.bat clean check
  cd ..\bukkit; .\gradlew.bat clean check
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

### Phase 4 — Adoption (`PARTIAL` — tạm dừng sau M1-B và `ADR-0011`)
- **M1-A (`mavenLocal` — `DONE`, `aaa2cdf`):**
  - Thêm plugin `maven-publish` vào `build.gradle.kts`, pin `group = "elydabs"`, `version = "0.1.0-SNAPSHOT"`, khai báo `MavenPublication("mavenJava") { from(components["java"]) }`.
- **M1-B (Example Ktor — `DONE`, `2bb241d`):**
  - Tạo Gradle build độc lập trong `examples/ktor/` dùng `includeBuild("../..")` với Ktor `3.6.2` (`ktor-server-core`, `ktor-server-cio`, `ktor-server-test-host`) và `slf4j-simple:2.0.20`.
  - File chính: `examples/ktor/settings.gradle.kts`, `examples/ktor/build.gradle.kts`, `examples/ktor/gradle/libs.versions.toml`, `examples/ktor/src/main/kotlin/elydabs/example/ktor/Schema.kt`, `UserService.kt`, `Application.kt`, và `examples/ktor/src/test/kotlin/elydabs/example/ktor/KtorUserServiceTest.kt`.
  - Pattern đã kiểm chứng qua 6 test trên SQLite file tạm thật:
    1. Lifecycle mở `Database` ở startup và đóng deterministic tại `ApplicationStopping`.
    2. Route GET đọc trên reader lane (không bị chặn sau writer transaction đang giữ lock).
    3. Route ghi chạy trong write transaction; failure paths trả 400/404/409.
    4. Critical write chạy trên `appScope` (application-scoped `CoroutineScope`): khi client ngắt kết nối làm cancel request coroutine của Ktor, thao tác ghi vẫn hoàn tất và persist; `ApplicationStopping` drain `appScope` trước khi gọi `db.close()`.
- **M1-C (Example Bukkit/Paper — `DONE`, `0058186`, `244c631`):**
  - **ADR mới (`0058186`):** `ADR-0011` (*Paper Packaging, Shadow Relocation, and `sqlite-jdbc` Driver Strategy*) — Paper `1.21.11-R0.1-SNAPSHOT` (bản stable cuối targeting Java 21) bundle sẵn `org.xerial:sqlite-jdbc` trên parent classloader, do đó dùng `com.gradleup.shadow:9.6.1` để shade `ElyDABS` + relocate `kotlin` & `kotlinx.coroutines` kèm `mergeServiceFiles()`, **không** relocate `org.sqlite`, exclude `org.xerial:sqlite-jdbc` trong `shadowJar`, gọi `Class.forName("org.sqlite.JDBC")` ở `onEnable()`, và giữ `sqlite-jdbc:3.54.1.0` ở `testImplementation`. **Chưa smoke test trên server Paper thật.**
  - **File chính:** `examples/bukkit/build.gradle.kts` (gồm task `verifyShadowJar` gắn vào `check`), `settings.gradle.kts`, `gradle/libs.versions.toml`, `Schema.kt`, `HomeEconomyService.kt`, `ElyDabsExamplePlugin.kt`, `PluginCommands.kt`, `plugin.yml`, `HomeEconomyServiceTest.kt`.
  - **Kiểm chứng:** 5/5 tests xanh (insert/upsert/delete home, validation, balance/pay happy+failure paths, 200 concurrent transfers bảo toàn tổng tiền & ledger, shutdown drain) + `verifyShadowJar` pass (`4,098,338` bytes, `2,140` entries, không còn unrelocated `kotlin/`/`kotlinx/coroutines/` và không có `org/sqlite/`).
- **M1-D (`docs/adoption-notes.md` & `DATABASE_DESIGN.md` — `DONE`, `0bb1824`, `687ab9d`):**
  - Ghi nhận 6 adoption notes (`AN-1` đến `AN-6`) trong `docs/adoption-notes.md`. Không phát hiện bug trong core nên chưa sửa core ở Phase 4; `AN-4` (index & FK) sẽ được xử lý ngay ở Phase 5 bằng migrations.

### Phase 5 — Migration tối giản (`DONE`)
- **Việc đã làm (`a6dc559`, `2502c66`, `803d2b9`, `25fb2b8`):**
  - Thêm `MigrationException`, `MigrationScope`, `Migration`, `MigrationReport`, `Migrations`, `MigrationsBuilder`, `migrations {}`, và `suspend fun Database.migrate(migrations: Migrations): MigrationReport`.
  - Lưu version bằng `PRAGMA user_version`, forward-only, liên tục từ `1`, không trùng, không tự chạy trong `open()`, cấm gọi bên trong transaction (`TransactionFailureException`), DB version > code version ném `MigrationException` (không hạ).
  - Giữ writer lane xuyên suốt toàn bộ lượt `migrate()` để writer chờ sẵn xếp hàng tuần tự; từng bước chạy trong write transaction riêng (`BEGIN IMMEDIATE`) và rollback hoàn toàn (kể cả `user_version`) khi lỗi.
  - Hỗ trợ `version(n, disableForeignKeys = true)` theo thủ tục 12 bước chính thức của SQLite `ALTER TABLE`: tắt `PRAGMA foreign_keys = OFF` ngoài transaction, chạy `PRAGMA foreign_key_check` trước `PRAGMA user_version` và `COMMIT` (ném `MigrationException` và rollback nếu phát hiện orphan), rồi khôi phục `PRAGMA foreign_keys = ON` sau `autoCommit = true` trong `NonCancellable`.
  - Đã chuyển cả `examples/ktor` và `examples/bukkit` sang `db.migrate(SCHEMA_MIGRATIONS)` kèm `INDEX` và `FOREIGN KEY` tường minh.
- **Public API mới:**
  ```kotlin
  class MigrationException(message: String, cause: Throwable? = null, sqlState: String? = null, vendorCode: Int? = null) : DatabaseException
  @ElyDabsDsl class MigrationScope internal constructor(val db: Database) {
      suspend fun execute(sql: String, vararg params: Any?): Int
      fun query(sql: String, vararg params: Any?): RawQuery<RawRow>
      fun <T : Table> table(table: T): BoundTable<T>
  }
  class Migration internal constructor(val version: Int, val disableForeignKeys: Boolean = false, ...)
  data class MigrationReport(val previousVersion: Int, val currentVersion: Int, val appliedVersions: List<Int>)
  class Migrations internal constructor(val steps: List<Migration>) { val latestVersion: Int }
  @ElyDabsDsl class MigrationsBuilder internal constructor() {
      fun version(version: Int, disableForeignKeys: Boolean = false, block: suspend MigrationScope.() -> Unit)
  }
  fun migrations(block: MigrationsBuilder.() -> Unit): Migrations
  suspend fun Database.migrate(migrations: Migrations): MigrationReport
  ```
- **ADR mới:**
  - `ADR-0012`: *SQLite `user_version` Migrations and Table-Rebuild `PRAGMA foreign_keys` Protocol* — Chốt việc tắt `PRAGMA foreign_keys` ngoài transaction khi `disableForeignKeys = true`, kiểm `PRAGMA foreign_key_check` trước `COMMIT`, và giữ writer lane xuyên suốt `db.migrate()`.
- **Kiểm chứng:** Root `clean check` 43s (78/78 tests, 14 classes); `MigrationTest` 9/9 tests (0.644s) chạy lặp 3/3 PASS (8s, 6s, 6s); `examples/ktor` `clean check` 7s (6/6 PASS); `examples/bukkit` `clean check` 9s (5/5 PASS + `verifyShadowJar` `4,127,562` bytes).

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

| Paper bundle `org.xerial:sqlite-jdbc` trên parent classloader và Shadow `9.6.1` hỗ trợ Gradle `9.7.0` / Java `21` | Tra cứu tài liệu chính thức PaperMC (`docs.papermc.io/paper/dev/databases/`, `project-setup/`) và GradleUp Shadow (`gradleup.com/shadow/`, releases), ghi nhận trong `ADR-0011` (`0058186`) | Tài liệu Paper xác nhận không cần shade/relocate `sqlite-jdbc`, gọi `Class.forName("org.sqlite.JDBC")`; Paper `1.21.11-R0.1-SNAPSHOT` là bản cuối dùng Java 21 (`26.1+` cần Java 25) | **Trung bình–Cao** (tài liệu chính thức; chưa smoke test trên server Paper thật) |
| Ktor `3.6.2` chạy với ElyDABS (`includeBuild`): GET dùng reader lane không bị writer block, critical write trên `appScope` sống sót khi client disconnect hủy request coroutine, và `ApplicationStopping` drain trước `db.close()` | `examples/ktor`: `KtorUserServiceTest` (6/6 tests trên temp-file SQLite qua Ktor test host + CIO server) | `clean check` pass 6/6 trong 17.8s (1.668s test execution) | **Cao** (test tích hợp thật trên SQLite file tạm) |

### Các điểm chưa kiểm chứng (sẽ kiểm chứng ở các phase sau)
- **Chưa smoke test trên server Paper thật** (cố ý ngoài phạm vi; classloading thực tế của `sqlite-jdbc` bundled cùng relocated `kotlinx.coroutines` trên Paper chưa chạy runtime).
- `examples/bukkit/` `clean check` và `verifyShadowJar` (WIP untracked trên đĩa, sẽ kiểm chứng đầu phiên sau).
- `PRAGMA foreign_keys = OFF` trong/ngoài transaction khi rebuild table và `PRAGMA foreign_key_check` trên SQLite 3.54.1 (Phase 5).
- Benchmark `synchronous` pragma và số `readers` tối ưu (vẫn mở ở mục 21).
- Chạy lặp 3x concurrency tests ở cuối Phase 4, 5, 6.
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

Chi tiết đầy đủ nằm tại `docs/adoption-notes.md`. Tóm tắt ưu tiên:
1. **[P1 — Ktor + Bukkit] `AN-1` Thiếu `BoundTable.updateReturning` / `deleteReturning`:** AST và `SqliteDialect` đã hỗ trợ `RETURNING` cho `UPDATE`/`DELETE`, nhưng `BoundTable` chỉ có `insertReturning`/`upsertReturning` khiến cả 2 example phải chạy thêm 1 `SELECT` trong transaction. Chưa sửa ở Phase 4 (giữ backlog).
2. **[P1 — Ktor + Bukkit] `AN-2` Boilerplate shutdown gate + drain scope trước `db.close()` (~40 dòng lặp):** Không đưa vào core vì chính sách scope/shutdown thuộc consumer (mục 15).
3. **[P1 — Ktor + Bukkit] `AN-4` `createIfAbsent()` thiếu `INDEX`/`FOREIGN KEY`:** Giải quyết trực tiếp bằng Phase 5 (`db.migrate`).
4. **[P1 — Bukkit] `AN-6` Shadow `9.6.1` + Paper `1.21.11-R0.1-SNAPSHOT` (Java 21) + exclude `sqlite-jdbc` chỉ trong `shadowJar`:** Đã chốt tại `ADR-0011` và tự động kiểm tra bằng `verifyShadowJar`.
5. **[P2 — Ktor + Bukkit] `AN-3` `InstantSqlType` cắt độ chính xác về millisecond:** Cần `truncatedTo(ChronoUnit.MILLIS)` khi so sánh in-memory.
6. **[P2 — Bukkit/Ktor] `AN-5` Service phải giữ cờ readiness riêng sau `db.open()` + `initSchema()`.**

*Sửa core ở Phase 4:* Không có bug trong core cần vá ngay; giữ core sạch để tập trung Phase 5–6.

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

- **Tổng số test đã kiểm chứng:** 69 tests ở root (13 classes) + 6 tests ở `examples/ktor` (1 class) + 5 tests ở `examples/bukkit` (1 class) = **80 tests** (0 failures, 0 skipped).
- **Dependency & version đang pin:**
  - **Root (`gradle/libs.versions.toml`):**
    - Gradle Wrapper: `9.7.0` (`gradle/wrapper/gradle-wrapper.properties`)
    - Java toolchain: `21` (`build.gradle.kts`)
    - `org.jetbrains.kotlin.jvm`: `2.4.21`
    - `org.jetbrains.kotlinx:kotlinx-coroutines-core`: `1.11.0` (`implementation`)
    - `org.jetbrains.kotlinx:kotlinx-coroutines-test`: `1.11.0` (`testImplementation`)
    - `org.xerial:sqlite-jdbc`: `3.54.1.0` (`runtimeOnly` main, `testImplementation` test)
    - `org.junit:junit-bom`: `5.14.4` (`testImplementation`)
    - `dev.zacsweers.kctfork:core`: `0.14.0` (`testImplementation`)
  - **`examples/ktor` (`examples/ktor/gradle/libs.versions.toml`):**
    - `io.ktor:ktor-server-core`, `ktor-server-cio`, `ktor-server-test-host`: `3.6.2` (Maven Central / Ktor official releases)
    - `org.slf4j:slf4j-simple`: `2.0.20` (Maven Central)
  - **`examples/bukkit` (`examples/bukkit/gradle/libs.versions.toml`):**
    - `io.papermc.paper:paper-api`: `1.21.11-R0.1-SNAPSHOT` (`compileOnly`, nguồn: `https://docs.papermc.io/paper/dev/project-setup/`, `https://repo.papermc.io/repository/maven-public/`)
    - `com.gradleup.shadow`: `9.6.1` (nguồn: `https://gradleup.com/shadow/`, `https://github.com/GradleUp/shadow/releases`)
- **Kích thước JAR plugin Bukkit (`examples/bukkit/build/libs/elydabs-bukkit-example-0.1.0-SNAPSHOT-all.jar`):** **4,098,338 bytes (~3.91 MiB)**, **2,140 entries** (đã relocate `kotlin` & `kotlinx.coroutines`, đã loại `org.xerial:sqlite-jdbc`, đã qua `verifyShadowJar`).

---

## 12. Chưa làm, backlog đề xuất, trạng thái mục 21 và 10 vị trí cần đọc kỹ

### Chưa làm & thứ tự tiếp tục vào phiên sau
1. **[P0 — Hoàn tất Phase 4]** Kiểm chứng & commit `examples/bukkit/` (đã có bản nháp trên đĩa: chạy `clean check` + `shadowJar` + `verifyShadowJar`, đo kích thước JAR), viết `docs/adoption-notes.md`, đồng bộ `DATABASE_DESIGN.md` và chạy lặp 3x concurrency test mới + push.
2. **[P0 — Phase 5]** Implement `migrations { version(n) { ... } }` và `db.migrate(migrations)` dùng `PRAGMA user_version`, test rebuild-table thật kèm kiểm chứng `PRAGMA foreign_keys` / `PRAGMA foreign_key_check` + ADR, và chuyển `examples/ktor` + `examples/bukkit` sang dùng `migrate`.
3. **[P1 — Phase 6]** Implement tuần tự 6 tính năng nâng cao: custom `SqlType<T>`, pagination (`offset`/page + keyset test), aggregation (`count`/`sum`/`min`/`max`/`avg` + `groupBy`), 2-table join (`INNER`/`LEFT` + ownership validation), `asFlow()` (cold, backpressure, cấm trong tx), và `db.schema.inspect()`/`check(tables)`.
4. **[P2 — Phase 4 phần còn lại]** Viết `examples/kord/` (guild config + user XP + defer pattern).

### Trạng thái mục 21 (`DATABASE_DESIGN.md`)
- **Đã chốt:** Tên project `ElyDABS` (`elydabs`, ADR-0001); Kotlin `2.4.21` + Java `21` với explicit receiver + `CoroutineContext`; WAL 1 writer + N reader; `BEGIN IMMEDIATE` qua `transaction_mode=IMMEDIATE` (ADR-0007); reader `PRAGMA query_only=ON` (ADR-0008) & per-read `PRAGMA query_only=ON`/`OFF` trên writable connection (ADR-0010); `CoroutineContext` ngầm cho transaction (ADR-0009); raw SQL trong MVP; từ chối nested & stale `TransactionContext`; tên cột = tên property nguyên văn; mapper pure chạy sau materialize; migration = `user_version`; streaming ngoài MVP; chiến lược Shadow relocation & `sqlite-jdbc` trên Paper (ADR-0011).
- **Còn mở:** Số reader mặc định (`3`) và `synchronous` pragma (chưa đo); verify `shadowJar` của `examples/bukkit` (WIP); supported type precision / custom `SqlType` (Phase 6); thời điểm tách module.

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
