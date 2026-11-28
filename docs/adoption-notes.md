# ElyDABS Adoption Notes (Phase 4)

Tài liệu ghi nhận mọi điểm vướng thực tế gặp phải khi tích hợp `ElyDABS` vào các consumer độc lập (`examples/ktor/` và `examples/bukkit/`), phân loại theo mức độ ưu tiên và ghi rõ quyết định có sửa core hay không theo quy tắc Phase 4 (*chỉ sửa core khi là bug hoặc xuất hiện ở ít nhất hai consumer và mang lại giá trị rõ rệt*).

---

## 1. Tổng hợp điểm vướng

### AN-1. Thiếu `BoundTable.updateReturning` / `deleteReturning` dù AST và Dialect đã hỗ trợ
- **Gặp ở:** Cả 2 consumer (`examples/ktor` — `UserService.updateDisplayName`, `UserService.recordLogin`; `examples/bukkit` — `HomeEconomyService.ensureAccount`, `HomeEconomyService.pay`).
- **Mức độ:** P1 (Ergonomics / dư thừa 1 round-trip `SELECT` trong transaction).
- **Mô tả:** `UpdateBuilder` và `DeleteBuilder` đều đã có `fun returning(vararg cols: Column<*>)`, và `SqliteDialect` đã biên dịch `RETURNING` cho cả `UPDATE` lẫn `DELETE`. Tuy nhiên `BoundTable` chỉ cung cấp `insertReturning` và `upsertReturning`, không có `updateReturning` / `deleteReturning`. Hệ quả: cả Ktor lẫn Bukkit đều phải chạy `update { ... }.requireAffectedRows(1)` rồi chạy thêm một câu `select { where { ... } }.singleOrNull()` ngay trong cùng transaction để trả bản ghi mới nhất. Đồng thời nếu caller lỡ gọi `returning(...)` bên trong `insert {}` / `update {}` / `delete {}`, `JdbcAdapter.executeUpdate` sẽ nhận statement có `RETURNING` và báo lỗi JDBC khó hiểu thay vì lỗi `InvalidQueryException` rõ ràng.
- **Quyết định hiện tại:** Ghi nhận backlog ưu tiên cao; chưa mở rộng public API trong Phase 4 để giữ diff tập trung vào adoption, sẽ cân nhắc bổ sung kèm guard `returning.isEmpty()` ở đợt polish API sau Phase 6.

### AN-2. Boilerplate đồng bộ tắt dịch vụ (sync lifecycle hook → drain `CoroutineScope` → `suspend db.close()`)
- **Gặp ở:** Cả 2 consumer (`examples/ktor` — `ApplicationStopping` trong `Application.kt` / `UserService.kt`; `examples/bukkit` — `JavaPlugin.onDisable()` trong `ElyDabsExamplePlugin.kt` / `HomeEconomyService.kt`).
- **Mức độ:** P1 (Boilerplate lặp ~40 dòng ở mỗi consumer).
- **Mô tả:** Cả Ktor `monitor.subscribe(ApplicationStopping)` và Bukkit `JavaPlugin.onDisable()` đều là callback đồng bộ (không `suspend`), trong khi `Database.close()` là `suspend` và các ghi quan trọng cần chạy trên scope riêng của app/plugin để không bị cancel theo request/command. Cả hai ví dụ đều phải tự dựng lại cùng một mẫu: `gateLock` + `acceptingOperations` + `serviceScope` + `shutdownScope` + `inFlight.joinAll()` + `db.close()` + `CompletableDeferred` (`closedSignal`).
- **Quyết định hiện tại:** **Không** thêm vào core. Theo `DATABASE_DESIGN.md` mục 15, consumer sở hữu coroutine scope và chiến lược shutdown (ví dụ Bukkit cần bounded `CompletableFuture.get(...)` trong `onDisable()`, còn Ktor cần non-blocking hook trong `ApplicationStopping`). Đưa vào core sẽ tạo abstraction giả và ép chính sách lifecycle.

### AN-3. `InstantSqlType` cắt độ chính xác về millisecond gây lệch khi so sánh in-memory
- **Gặp ở:** Cả 2 consumer (`UserService.kt`, `HomeEconomyService.kt`).
- **Mức độ:** P2 (Gotcha dễ vấp khi test/so sánh `data class`).
- **Mô tả:** `InstantSqlType` lưu `Instant` dưới dạng epoch milliseconds (`INTEGER`), đúng thiết kế mục 9. Khi tạo `val now = Instant.now()` (Java 21 có độ chính xác microsecond/nanosecond) rồi trả về `Record(..., updatedAt = now)` mà không đọc lại từ DB, giá trị trong RAM lệch vài microsecond so với bản ghi đọc lại từ SQLite. Cả hai ví dụ phải tự gọi `Instant.now().truncatedTo(ChronoUnit.MILLIS)` ở mọi điểm ghi.
- **Quyết định hiện tại:** Không sửa hành vi `InstantSqlType` (epoch millis là quyết định thiết kế rõ ràng); ghi chú nổi bật trong doc/cookbook cho consumer.

### AN-4. `createIfAbsent()` chưa tạo được `INDEX` và `FOREIGN KEY`
- **Gặp ở:** Cả 2 consumer (`examples/ktor`: `AuditEvents.username` không có FK sang `Users.username` và thiếu index `(username, created_at)`; `examples/bukkit`: `Homes.owner` / `Ledger.sender_uuid` chưa có FK sang `Accounts.uuid`).
- **Mức độ:** P1 (Được giải quyết trực tiếp ở **Phase 5 — Migrations**).
- **Mô tả:** Đúng theo mục 3 và 13 của `DATABASE_DESIGN.md`, `createIfAbsent()` chỉ phục vụ bootstrap/test cơ bản; index và foreign key cần DDL trong migration.
- **Quyết định hiện tại:** Sẽ chuyển toàn bộ example sang `db.migrate(...)` (kèm `INDEX` và `FOREIGN KEY` tường minh) ngay trong Phase 5.

### AN-5. Thiếu `select` đọc một cột hoặc `count` có điều kiện ngắn gọn hơn, và `Database.state` chỉ có enum không có `isOpen` helper
- **Gặp ở:** `examples/bukkit` (`ElyDabsExamplePlugin.kt`, `HomeEconomyService.kt`) và `examples/ktor` (`UserService.kt`).
- **Mức độ:** P2 (Nhỏ).
- **Mô tả:** Cả hai example đều phải tự giữ thêm cờ `_ready: AtomicBoolean` riêng vì `db.open()` xong chưa đồng nghĩa schema đã khởi tạo xong; đây là hành vi hợp lý ở tầng service. Tuy nhiên trong `examples/bukkit`, `pay()` phải viết lại một truy vấn `select { columns(Accounts.uuid); where { ... } }.exists()` sau khi bắt `AffectedRowsMismatchException` để phân biệt `SenderNotFound` vs `InsufficientFunds` và `ReceiverNotFound` vs `BalanceOverflow` — pattern này rõ ràng nhưng hơi dài dòng.
- **Quyết định hiện tại:** Không sửa core (giữ đúng tinh thần explicit & thin của ElyDABS).

### AN-6. Đóng gói Bukkit/Paper bằng Shadow (`com.gradleup.shadow` + Kotlin 2.4.21 + Gradle 9.7.0)
- **Gặp ở:** `examples/bukkit/`.
- **Mức độ:** P1 (Tích hợp đặc thù Paper).
- **Mô tả:**
  - `paper-api` dòng mới nhất (`26.1+`) yêu cầu Java 25, nên với baseline Java 21 phải pin `io.papermc.paper:paper-api:1.21.11-R0.1-SNAPSHOT`.
  - Paper bundle `org.xerial:sqlite-jdbc` trên parent classloader; việc `exclude(dependency("org.xerial:sqlite-jdbc"))` chỉ trong `shadowJar` (không phải toàn cục) giúp JAR gọn (~3.9 MiB thay vì ~18 MiB) mà `testImplementation` vẫn chạy được SQLite file tạm thật.
  - Phải cấu hình `duplicatesStrategy = DuplicatesStrategy.INCLUDE` cho `META-INF/services/**` khi dùng `mergeServiceFiles()` trong Shadow `9.6.1` trên Gradle 9.7.0 để không chặn `ServiceFileTransformer`.
- **Quyết định hiện tại:** Đã chốt thành `ADR-0011` và có task `verifyShadowJar` gắn vào `check`.

### AN-7. Kord (`examples/kord/`, Kord `0.18.1` — P2)
- **Gặp ở:** `examples/kord/` (`BotDataService.kt`, `KordBotApp.kt`).
- **Mức độ:** P2 (Ghi nhận trải nghiệm sau Phase 5–6).
- **Mô tả:** Event handler của Kord là coroutine-native (`kord.on<...>`) nên gọi trực tiếp `suspend` API của ElyDABS không cần wrapper scope phụ như Bukkit. Dùng `db.migrate(...)` + `Query.page(...)` + `db.schema.check(...)` rất gọn. Riêng `awardXp` vẫn vướng `AN-1` (phải chạy `upsert(...)` rồi chạy thêm 1 `select(...)` để đọc giá trị `xp` sau cộng dồn nhằm tính `level`, hoặc dùng `upsertReturning` vốn chỉ có 1 round-trip). Pattern `deferPublicResponse()` trước khi chạm DB đảm bảo không vượt giới hạn ack ~3 giây của Discord.
- **Quyết định hiện tại:** Không cần sửa core.

---

## 2. Đánh giá tổng quan tính tiện dụng (Ergonomics)

- **Điểm mạnh thực tế:**
  - Composite build (`includeBuild("../..")`) và `mavenLocal` hoạt động mượt, không kéo bất kỳ dependency framework nào vào core.
  - Implicit `CoroutineContext` cho `db.transaction` / `db.readTransaction` giúp viết `UserService` và `HomeEconomyService` rất tự nhiên, không phải truyền tham số `tx` xuyên qua từng hàm helper.
  - Conditional atomic update (`set(Accounts.balance, Accounts.balance - amount)` + `.requireAffectedRows(1)`) khớp chính xác với mô hình economy ở mục 11 và chạy 200 concurrent transfer không lệch một xu.
  - `upsert(Homes.owner, Homes.name) { ... onConflictUpdate { ... } }` rất gọn cho use case `/sethome`.
- **Kết luận sửa core ở Phase 4:** Không có bug trong core được phát hiện khi xây Ktor và Bukkit; các điểm vướng có tính hệ thống (`AN-4`) sẽ được giải quyết tự nhiên bằng Phase 5 (`db.migrate`), còn `AN-1` được ghi nhận làm backlog ưu tiên sau Phase 6.
