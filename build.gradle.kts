import org.gradle.api.attributes.java.TargetJvmVersion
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
    // The servers' drivers, so that moving to one is the connection alone. The graph engines' come with drivine4j.
    runtimeOnly("org.postgresql:postgresql:42.7.8")
    runtimeOnly("com.oracle.database.jdbc:ojdbc11:23.9.0.25.07")
    // Quiet the "no SLF4J providers" notice — drivine4j logs through SLF4J; this is a no-op binding.
    runtimeOnly("org.slf4j:slf4j-nop:2.0.16")
    testImplementation(kotlin("test-junit5"))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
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

tasks.withType<Test> {
    useJUnitPlatform()
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}

application {
    mainClass.set("dev.drivine.secondbrain.MainKt")
}

// --- Optional: real on-device embeddings via fornax4j -------------------------------------------
// Opt-in only. The default `run`/`build` never pulls fornax4j's natives or model; `./gradlew
// runFornax` compiles this source set and runs with a real Qwen3-Embedding model on your machine.
val fornaxNatives = when {
    !System.getProperty("os.name").startsWith("Mac") -> "linux-x86_64-vulkan"
    else -> "macos-aarch64-metal" // fornax4j 0.3 has no natives for Intel Macs; `run` needs none
}

sourceSets {
    create("fornax") {
        compileClasspath += sourceSets["main"].output
        runtimeClasspath += sourceSets["main"].output
    }
}

configurations["fornaxImplementation"].extendsFrom(configurations["implementation"])
configurations["fornaxRuntimeOnly"].extendsFrom(configurations["runtimeOnly"])

// fornax4j's jars are built for JVM 22; the lexical default stays on JVM 21 (LTS). Mark only the
// fornax classpaths as JVM-22 consumers so resolution accepts them — runFornax needs JDK 22+.
listOf("fornaxCompileClasspath", "fornaxRuntimeClasspath").forEach { name ->
    configurations[name].attributes {
        attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, 22)
    }
}

dependencies {
    "fornaxImplementation"(platform("org.fornax4j:fornax-bom:0.3.1"))
    "fornaxImplementation"("org.fornax4j:fornax-llama")
    "fornaxRuntimeOnly"("org.fornax4j:fornax-natives-$fornaxNatives")
}

tasks.register<JavaExec>("runFornax") {
    group = "application"
    description = "Run with real on-device embeddings via fornax4j (needs a ~600MB model, pulled once (README, Get the models), and a Vulkan/Metal GPU, or pass -Dfornax.allowCpu=true)."
    mainClass.set("dev.drivine.secondbrain.MainFornaxKt")
    classpath = sourceSets["fornax"].runtimeClasspath
    // fornax4j calls native code via the FFM API; grant it to silence the JDK warning.
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    // forward -Dfornax.* (e.g. -Dfornax.allowCpu=true) through to the run
    for ((k, v) in System.getProperties()) {
        if (k.toString().startsWith("fornax.")) systemProperty(k.toString(), v.toString())
    }
}

// --- Optional: the second brain as an app -------------------------------------------------------
// `./gradlew app` builds the same brain with fornax4j embeddings, loads a local model (Qwen3 4B
// Instruct, ~2.5 GB, pulled once) to write answers, and serves a page on http://127.0.0.1:5193.
// The page is built from web/ (npm) into src/app/resources/web, which is committed, so running the
// app needs only a JDK. Same needs as runFornax: JDK 22+ and a GPU, or -Dfornax.allowCpu=true.
sourceSets {
    create("app") {
        compileClasspath += sourceSets["main"].output + sourceSets["fornax"].output
        runtimeClasspath += sourceSets["main"].output + sourceSets["fornax"].output
    }
}

configurations["appImplementation"].extendsFrom(configurations["fornaxImplementation"])
configurations["appRuntimeOnly"].extendsFrom(configurations["fornaxRuntimeOnly"])
listOf("appCompileClasspath", "appRuntimeClasspath").forEach { name ->
    configurations[name].attributes {
        attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, 22)
    }
}

dependencies {
    // Already on the classpath through drivine4j; named here because the app uses it directly.
    "appImplementation"("com.fasterxml.jackson.module:jackson-module-kotlin:2.19.2")
}

tasks.register<JavaExec>("app") {
    group = "application"
    description = "Run the second brain as an app on http://127.0.0.1:5193 (local embeddings and a local answer model via fornax4j)."
    mainClass.set("dev.drivine.secondbrain.app.AppKt")
    classpath = sourceSets["app"].runtimeClasspath
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    for ((k, v) in System.getProperties()) {
        val key = k.toString()
        if (key.startsWith("fornax.") || key.startsWith("app.")) systemProperty(key, v.toString())
    }
}

// The app's tests (`./gradlew appTest`): the server, the sources and the prompt, with no model. Apart from `test`, so
// that `build` stays on JDK 21 without fornax4j, and without its natives, which they don't need.
sourceSets {
    create("appTest") {
        val classes = sourceSets["main"].output + sourceSets["fornax"].output + sourceSets["app"].output
        compileClasspath += classes
        runtimeClasspath += classes
    }
}

configurations["appTestImplementation"].extendsFrom(configurations["appImplementation"], configurations["testImplementation"])
configurations["appTestRuntimeOnly"].extendsFrom(configurations["testRuntimeOnly"])
listOf("appTestCompileClasspath", "appTestRuntimeClasspath").forEach { name ->
    configurations[name].attributes {
        attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, 22)
    }
}
// The app's internal declarations are what its tests drive.
kotlin.target.compilations.getByName("appTest").associateWith(kotlin.target.compilations.getByName("app"))

// associateWith brings the app's runtime dependencies along, natives included.
configurations["appTestRuntimeClasspath"].exclude(group = "org.fornax4j", module = "fornax-natives-$fornaxNatives")

tasks.register<Test>("appTest") {
    group = "verification"
    description = "Test the app's server, sources and prompt (no model, GPU or network)."
    testClassesDirs = sourceSets["appTest"].output.classesDirs
    classpath = sourceSets["appTest"].runtimeClasspath
}
