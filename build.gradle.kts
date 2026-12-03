plugins {
    kotlin("jvm") version "2.4.0"
    kotlin("plugin.serialization") version "2.4.0"
    id("com.gradleup.shadow") version "9.2.2"
    application
}

group = "org.jetbrains.bio.qfarm.mcp"
version = "0.1.0"

repositories {
    mavenCentral()
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        freeCompilerArgs.addAll("-opt-in=kotlin.uuid.ExperimentalUuidApi")
    }
}

dependencies {
    implementation("io.modelcontextprotocol:kotlin-sdk:0.15.0")

    implementation("io.ktor:ktor-server-core:3.5.1")
    implementation("io.ktor:ktor-server-netty:3.5.1")
    implementation("io.ktor:ktor-server-sse:3.5.1")
    implementation("io.ktor:ktor-server-content-negotiation:3.5.1")
    implementation("io.ktor:ktor-serialization-kotlinx-json:3.5.1")
    implementation("io.ktor:ktor-server-status-pages:3.5.1")
    implementation("io.ktor:ktor-server-call-logging:3.5.1")
    implementation("io.ktor:ktor-server-cors:3.5.1")
    implementation("io.ktor:ktor-server-forwarded-header:3.5.1")

    // Pinned to the versions the MCP SDK 0.15.0 resolves to, so the classpath has a single copy.
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")

    implementation("com.zaxxer:HikariCP:6.3.0")
    implementation("org.postgresql:postgresql:42.7.7")

    implementation("ch.qos.logback:logback-classic:1.5.18")

    testImplementation(kotlin("test"))
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
    testImplementation("io.ktor:ktor-server-test-host:3.5.1")
}

application {
    mainClass.set("org.jetbrains.bio.qfarm.mcp.MainKt")
}

// The SQL migration lives at the repository root (as the build spec lays it out) but has to travel
// inside the shadow jar, so the server can apply it with no files next to the jar.
tasks.processResources {
    from("db") { into("db") }
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        events("passed", "skipped", "failed")
        showStandardStreams = false
    }
}

tasks.shadowJar {
    archiveFileName.set("qfarm-mcp-all.jar")
    mergeServiceFiles()
}
