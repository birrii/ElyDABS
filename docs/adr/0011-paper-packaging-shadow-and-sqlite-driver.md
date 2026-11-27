# ADR-0011: Paper Packaging, Shadow Relocation, and `sqlite-jdbc` Driver Strategy

- **Status:** Accepted
- **Date:** 2026-11-27

## Context

`DATABASE_DESIGN.md` (§16 and §21) left two Bukkit/Paper integration questions open for empirical/documentation verification:
1. Whether Paper bundles `org.xerial:sqlite-jdbc` or plugins must shade the SQLite JDBC driver.
2. Exact Shadow plugin version, package relocation rules, and service-file handling compatible with ElyDABS's pinned toolchain (`Kotlin 2.4.21`, `Java 21`, `Gradle 9.7.0`, `kotlinx-coroutines-core:1.11.0`, `sqlite-jdbc:3.54.1.0` `runtimeOnly`).

Because `ElyDABS` is distributed locally via `includeBuild` or `mavenLocal` (not Maven Central), Paper's `plugin.yml` `libraries:` / `PluginLoader` `MavenLibraryResolver` cannot download `ElyDABS` at server startup. The plugin JAR must therefore shade `ElyDABS` along with its Kotlin and Coroutines runtime dependencies.

## Verified Evidence

- **Paper bundled SQLite driver (`https://docs.papermc.io/paper/dev/databases/`):** Official PaperMC documentation confirms that Paper bundles `org.xerial:sqlite-jdbc` on the server's parent classloader (`PluginClassLoader` delegates parent-first) and explicitly instructs: *"The JDBC Driver is bundled with Paper, so you do not need to shade/relocate it in your plugin"*, initializing it with `Class.forName("org.sqlite.JDBC")` before opening connections.
- **Paper API coordinate (`https://docs.papermc.io/paper/dev/project-setup/`, `https://repo.papermc.io/repository/maven-public/`):** `io.papermc.paper:paper-api:1.21.11-R0.1-SNAPSHOT` (`compileOnly`) is the latest stable release line targeting **Java 21** (Paper `26.1+` requires Java 25).
- **Shadow plugin (`https://gradleup.com/shadow/`, `https://github.com/GradleUp/shadow/releases`):** `com.gradleup.shadow` `9.6.1` is the latest stable release supporting Gradle `9.2+` (verified with `9.7.0`) and Java `17+` (verified with `21`). `mergeServiceFiles()` rewrites relocated service class names in `META-INF/services/*` (required for `kotlinx.coroutines` `FastServiceLoader` providers).

## Decision

1. **Shade `ElyDABS`, `kotlin`, and `kotlinx.coroutines` using `com.gradleup.shadow:9.6.1`:** Package `examples/bukkit` as a Shadow JAR (`paper-api` stays `compileOnly`).
2. **Relocate `kotlin` and `kotlinx.coroutines` with `mergeServiceFiles()`:**
   - `relocate("kotlin", "elydabs.example.bukkit.shaded.kotlin")`
   - `relocate("kotlinx.coroutines", "elydabs.example.bukkit.shaded.kotlinx.coroutines")`
   - `mergeServiceFiles()` (and do not set `duplicatesStrategy = DuplicatesStrategy.EXCLUDE`, which would block `ServiceFileTransformer`).
   This prevents binary/ABI collisions with other plugins or server-provided Kotlin runtimes.
3. **Never relocate `org.sqlite`; exclude `org.xerial:sqlite-jdbc` inside `shadowJar`:**
   - Renaming `org.sqlite` breaks JNI C symbol resolution (`Java_org_sqlite_core_NativeDB_*` -> `UnsatisfiedLinkError`).
   - Because Paper provides `org.xerial:sqlite-jdbc` on the parent classloader (parent-first delegation), shipping an unrelocated `sqlite-jdbc` inside the plugin JAR adds ~13–15 MB of multi-platform native binaries as dead weight and risks `UnsatisfiedLinkError` if a second classloader ever loads the native library.
   - Exclude `org.xerial:sqlite-jdbc` strictly inside `shadowJar` (`dependencies { exclude(dependency("org.xerial:sqlite-jdbc")) }`) and call `Class.forName("org.sqlite.JDBC")` in `JavaPlugin.onEnable()` before `db.open()`.
4. **Keep `org.xerial:sqlite-jdbc:3.54.1.0` on `testImplementation`:** Scoping the exclusion to `shadowJar` (rather than `configurations.all`) and declaring `testImplementation(libs.sqlite.jdbc)` ensures decoupled domain unit tests run against real temp-file SQLite without a server runtime.

## Consequences & Caveats

- Produces a compact plugin JAR with isolated `kotlin` and `kotlinx.coroutines` packages and zero duplicate native SQLite binaries.
- `verifyShadowJar` automates structural verification of the shaded JAR (relocated classes, rewritten `META-INF/services/`, absence of unrelocated `kotlin/`/`kotlinx/coroutines/` and `org/sqlite/`).
- **Caveat (runtime smoke test deferred):** Per project scope, no live Paper server was launched — **chưa smoke test trên server**; live classloading of Paper's bundled `sqlite-jdbc` alongside relocated `kotlinx.coroutines` and `ElyDABS` remains to be verified on a real Paper server.
