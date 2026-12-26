import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// Chicory-free pure-JVM / Android runtime foundation for compiled Core Wasm modules.
// Kept at JVM 17 and checked against Android API 26.
plugins {
    id("org.jetbrains.kotlin.jvm")
    alias(libs.plugins.animalsniffer)
    `maven-publish`
}

dependencies {
    api(project(":runtime-api"))
    api(project(":runtime-canonical"))
    // Transitive runtime-only dependency on Android API 33+ Relaxed SIMD helpers (ADR-0028):
    // excluded from :runtime-aot's compileClasspath so base code cannot accidentally call into it.
    runtimeOnly(project(":runtime-aot-relaxed-simd"))
    testImplementation(kotlin("test"))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        freeCompilerArgs.add("-Xjdk-release=17")
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

dependencies {
    signature("${libs.android.api.signature.get()}@signature")
}

animalsniffer {
    sourceSets = listOf(project.sourceSets.main.get())
}
