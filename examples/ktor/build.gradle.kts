plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

group = "elydabs.example"
version = "0.1.0-SNAPSHOT"

application {
    mainClass.set("elydabs.example.ktor.ApplicationKt")
}

dependencies {
    implementation("elydabs:ElyDABS:0.1.0-SNAPSHOT")
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.cio)
    runtimeOnly(libs.slf4j.simple)

    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(kotlin("test-junit5"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

kotlin {
    jvmToolchain(21)
}

tasks.test {
    useJUnitPlatform()
}
