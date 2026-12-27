plugins {
    kotlin("jvm") version "2.4.21"
    kotlin("plugin.serialization") version "2.4.21"
    id("io.ktor.plugin") version "3.6.0"
    id("org.jlleitschuh.gradle.ktlint") version "15.0.1"
    id("dev.detekt") version "2.0.0-alpha.6"
}

group = "ilios"
version = "1.0"

kotlin { jvmToolchain(25) }

repositories { mavenCentral() }

val ktor = "3.6.2"
val exposed = "1.5.1"

dependencies {
    implementation("io.ktor:ktor-server-core:$ktor")
    implementation("io.ktor:ktor-server-cio:$ktor")
    implementation("io.ktor:ktor-server-content-negotiation:$ktor")
    implementation("io.ktor:ktor-server-status-pages:$ktor")
    implementation("io.ktor:ktor-serialization-kotlinx-json:$ktor")
    implementation("io.ktor:ktor-client-cio:$ktor")
    implementation("io.ktor:ktor-client-content-negotiation:$ktor")
    implementation("io.insert-koin:koin-ktor:4.2.2")
    implementation("org.jetbrains.exposed:exposed-core:$exposed")
    implementation("org.jetbrains.exposed:exposed-jdbc:$exposed")
    implementation("org.jetbrains.exposed:exposed-migration-jdbc:$exposed")
    implementation("com.h2database:h2:2.5.252")
    implementation("org.eclipse.angus:angus-mail:2.0.5")
    implementation("io.github.oshai:kotlin-logging-jvm:8.0.6") // logs through SLF4J
    implementation("ch.qos.logback:logback-classic:1.6.10") // the engine under kotlin-logging, see logback.xml

    testImplementation("io.ktor:ktor-server-test-host:$ktor")
    testImplementation("io.ktor:ktor-client-mock:$ktor")
    testImplementation(kotlin("test"))
}

application {
    mainClass.set("ilios.MainKt")
    applicationDefaultJvmArgs = listOf("-Dkotlin-logging.logStartupMessage=false") // no unprefixed line in the journal
}

tasks.test { useJUnitPlatform() }

detekt {
    buildUponDefaultConfig = true
    allRules = true
    config.setFrom("config/detekt.yml")
}
