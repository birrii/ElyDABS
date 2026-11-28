import java.util.zip.ZipFile

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.shadow)
}

group = "elydabs.example"
version = "0.1.0-SNAPSHOT"

dependencies {
    compileOnly(libs.paper.api)
    implementation("elydabs:ElyDABS:0.1.0-SNAPSHOT")
    implementation(libs.kotlinx.coroutines.core)

    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(kotlin("test-junit5"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.sqlite.jdbc)
    testRuntimeOnly(libs.junit.platform.launcher)
}

kotlin {
    jvmToolchain(21)
}

tasks.test {
    useJUnitPlatform()
}

tasks.shadowJar {
    archiveClassifier.set("all")
    relocate("kotlin", "elydabs.example.bukkit.shaded.kotlin")
    relocate("kotlinx.coroutines", "elydabs.example.bukkit.shaded.kotlinx.coroutines")
    mergeServiceFiles()
    filesMatching("META-INF/services/**") {
        duplicatesStrategy = DuplicatesStrategy.INCLUDE
    }
    filesMatching("META-INF/*.kotlin_module") {
        duplicatesStrategy = DuplicatesStrategy.INCLUDE
    }
    dependencies {
        exclude(dependency("org.xerial:sqlite-jdbc"))
    }
}

val verifyShadowJar = tasks.register("verifyShadowJar") {
    dependsOn(tasks.shadowJar)
    val jarFileProvider = tasks.shadowJar.flatMap { it.archiveFile }
    doLast {
        val jarFile = jarFileProvider.get().asFile
        require(jarFile.exists() && jarFile.length() > 0L) {
            "Shadow JAR missing or empty: ${jarFile.absolutePath}"
        }

        val entries = mutableListOf<String>()
        val serviceContents = mutableMapOf<String, String>()
        ZipFile(jarFile).use { zip ->
            val enumEntries = zip.entries()
            while (enumEntries.hasMoreElements()) {
                val entry = enumEntries.nextElement()
                if (!entry.isDirectory) {
                    entries += entry.name
                    if (entry.name.startsWith("META-INF/services/")) {
                        serviceContents[entry.name] = zip.getInputStream(entry).bufferedReader().use { it.readText() }
                    }
                }
            }
        }

        require(entries.any { it.startsWith("elydabs/example/bukkit/shaded/kotlin/") }) {
            "Missing relocated kotlin/ classes in Shadow JAR"
        }
        require(entries.any { it.startsWith("elydabs/example/bukkit/shaded/kotlinx/coroutines/") }) {
            "Missing relocated kotlinx/coroutines/ classes in Shadow JAR"
        }

        val unrelocatedClassEntries = entries.filter {
            (it.startsWith("kotlin/") || it.startsWith("kotlinx/coroutines/")) && it.endsWith(".class")
        }
        require(unrelocatedClassEntries.isEmpty()) {
            "Found unrelocated kotlin/kotlinx.coroutines class entries: ${unrelocatedClassEntries.take(10)}"
        }

        val sqliteEntries = entries.filter { it.contains("org/sqlite/") }
        require(sqliteEntries.isEmpty()) {
            "Found org/sqlite/ entries (must be excluded per ADR-0011): ${sqliteEntries.take(10)}"
        }

        // Verify no unrelocated kotlin/kotlinx.coroutines service files or entries remain.
        // Note: kotlinx-coroutines-core-jvm:1.11.0 itself ships no META-INF/services entries;
        // if any consumer/transitive dependency adds coroutine service files, mergeServiceFiles()
        // must rewrite both filename and provider class names to the shaded prefix.
        serviceContents.forEach { (name, body) ->
            require(!name.startsWith("META-INF/services/kotlin.") && !name.startsWith("META-INF/services/kotlinx.coroutines.")) {
                "Found unrelocated META-INF/services file: $name"
            }
            val lines = body.lineSequence().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.toList()
            require(lines.none { it.startsWith("kotlin.") || it.startsWith("kotlinx.coroutines.") }) {
                "Service file $name contains unrelocated entries: $lines"
            }
        }

        require(entries.any { it.startsWith("elydabs/runtime/") && it.endsWith(".class") }) {
            "Missing elydabs core classes in Shadow JAR"
        }
        require(entries.any { it.startsWith("elydabs/example/bukkit/") && it.endsWith(".class") }) {
            "Missing elydabs example bukkit classes in Shadow JAR"
        }
        require("plugin.yml" in entries) {
            "Missing plugin.yml in Shadow JAR"
        }

        println("Verified Shadow JAR: ${jarFile.absolutePath} (${jarFile.length()} bytes, ${entries.size} entries)")
    }
}

tasks.check {
    dependsOn(verifyShadowJar)
}
