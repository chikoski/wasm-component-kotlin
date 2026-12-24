import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// End-to-end tests: generate bindings with the CLI, compile them, and run them on the AOT runtime
// alongside the recorded Wasmtime oracle comparison and Component Model / Core Wasm conformance suites.
plugins {
    id("org.jetbrains.kotlin.jvm")
}

dependencies {
    testImplementation(project(":cli"))
    testImplementation(project(":generator"))
    testImplementation(project(":runtime-aot"))
    testImplementation(project(":runtime-wasi"))
    testImplementation(project(":test-support"))
    testImplementation(project(":tooling"))
    testImplementation(libs.clikt)
    testImplementation(libs.kotlinx.coroutines.core)
    testImplementation(kotlin("test"))
    testImplementation(kotlin("compiler-embeddable"))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
        freeCompilerArgs.addAll("-Xjdk-release=21", "-Xcontext-parameters")
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

// The component fixtures live in the top-level fixtures/ directory (shared with tooling, the
// Gradle plugin tests and the decomposer); expose them as /fixtures/... test resources.
sourceSets.test {
    resources {
        setSrcDirs(listOf(rootDir))
        include("fixtures/**")
    }
}

tasks.test {
    useJUnitPlatform()
    // Tests refer to examples/ and oracle/ data relative to the repository root.
    workingDir = rootDir
}

// Alias kept for CI and contributor scripts: runs the full AOT integration suite including the recorded oracle.
tasks.register<Test>("prTest") {
    description = "Runs the AOT integration tests, recorded Wasmtime oracle comparison, and conformance suites."
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform()
    workingDir = rootDir
}
