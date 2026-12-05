plugins {
    kotlin("jvm") version "2.4.21"
    kotlin("plugin.serialization") version "2.4.21"
    kotlin("plugin.allopen") version "2.4.21"
    application
}

group = "com.example"
version = "1.0-SNAPSHOT"

val restateVersion = "2.11.0"
val http4kVersion = "6.61.0.0"

repositories {
    mavenCentral()
}

dependencies {
    implementation(platform("org.http4k:http4k-bom:$http4kVersion"))
    implementation("org.http4k:http4k-core")
    implementation("org.http4k:http4k-server-jetty")
    implementation("org.http4k:http4k-format-jackson")

    implementation("com.fasterxml.jackson.module:jackson-module-kotlin:2.23.0")

    implementation("dev.restate:sdk-api-kotlin:$restateVersion")
    implementation("dev.restate:sdk-kotlin-http:$restateVersion")
    implementation("dev.restate:sdk-serde-kotlinx:$restateVersion")
    implementation("dev.restate:client-kotlin:$restateVersion")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")

    implementation("org.slf4j:slf4j-simple:2.0.17")

    testImplementation(kotlin("test"))
    testImplementation("dev.restate:sdk-testing:$restateVersion")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
}

allOpen {
    annotation("dev.restate.sdk.annotation.Service")
    annotation("dev.restate.sdk.annotation.VirtualObject")
    annotation("dev.restate.sdk.annotation.Workflow")
}

kotlin {
    jvmToolchain(25)
}

application {
    mainClass = "com.example.fees.ApplicationKt"
    applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED")
}

tasks.test {
    useJUnitPlatform()
}
