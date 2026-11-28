plugins {
    alias(libs.plugins.kotlin.jvm)
}

group = "elydabs.example"
version = "0.1.0-SNAPSHOT"

dependencies {
    implementation("elydabs:ElyDABS:0.1.0-SNAPSHOT")
    implementation(libs.kord.core)
    implementation(libs.kotlinx.coroutines.core)
    runtimeOnly(libs.slf4j.simple)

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
