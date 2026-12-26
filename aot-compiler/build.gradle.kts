import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// Core WebAssembly -> JVM bytecode AOT compiler (IR conversion, method splitting, bytecode emission,
// and build-plan model). Deliberately independent of `:ast`, `:generator`, and `Decomposer` so
// `:tooling` can compile the self-hosted `decomposer` at build time without circular dependencies.
plugins {
    id("org.jetbrains.kotlin.jvm")
    `maven-publish`
}

dependencies {
    implementation(project(":runtime-canonical"))
    implementation(project(":runtime-aot"))
    implementation(project(":runtime-aot-relaxed-simd"))
    implementation(libs.kotlinx.serialization.json)
    // Only the binary parser is retained here (replacement tracked in Issue #328).
    implementation(libs.chicory.wasm)
    implementation(libs.asm)
    implementation(libs.asm.tree)
    implementation(libs.asm.analysis)
    implementation(libs.asm.util)

    testImplementation(kotlin("test"))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
        freeCompilerArgs.add("-Xjdk-release=21")
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

tasks.test {
    useJUnitPlatform()
}
