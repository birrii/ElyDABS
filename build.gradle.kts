plugins {
    alias(libs.plugins.kotlin.jvm)
    `maven-publish`
}

group = "elydabs"
version = "0.1.0-SNAPSHOT"

repositories {
    mavenCentral()
}

dependencies {
    implementation(libs.kotlinx.coroutines.core)
    runtimeOnly(libs.sqlite.jdbc)

    testImplementation(kotlin("test-junit5"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.kctfork.core)
    testImplementation(libs.sqlite.jdbc)
    testImplementation(libs.junit.platform.launcher)
}

kotlin {
    jvmToolchain(21)
}

java {
    withSourcesJar()
}

tasks.test {
    useJUnitPlatform {
        excludeTags("benchmark", "stress")
    }
}

tasks.register<Test>("benchmarkTest") {
    group = "verification"
    description = "Runs @Tag(\"benchmark\") microbenchmarks."
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform {
        includeTags("benchmark")
    }
    testLogging {
        showStandardStreams = true
    }
    shouldRunAfter(tasks.test)
}

tasks.register<Test>("stressTest") {
    group = "verification"
    description = "Runs @Tag(\"stress\") concurrency stress tests."
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform {
        includeTags("stress")
    }
    systemProperty(
        "elydabs.stress.rounds",
        (findProperty("stressRounds") ?: System.getProperty("elydabs.stress.rounds") ?: "50").toString(),
    )
    testLogging {
        showStandardStreams = true
    }
    shouldRunAfter(tasks.test)
}

publishing {
    publications {
        create<MavenPublication>("mavenJava") {
            from(components["java"])
        }
    }
}
