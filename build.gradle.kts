import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm") version "2.2.20"
    application
}

repositories {
    mavenCentral()
}

dependencies {
    implementation("org.drivine:drivine4j:0.9.0")
    // The SQLite backend. drivine4j requires >= 3.53.2.0 for compiled Cypher.
    implementation("org.xerial:sqlite-jdbc:3.53.2.0")
    // Quiet the "no SLF4J providers" notice — drivine4j logs through SLF4J; this is a no-op binding.
    runtimeOnly("org.slf4j:slf4j-nop:2.0.16")
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_21
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

application {
    mainClass.set("dev.drivine.secondbrain.MainKt")
}
