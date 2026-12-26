import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// Isolated Android API 33+ runtime helpers for Core Wasm Relaxed SIMD `Math.fma` instructions
// (ADR-0028). Kept at JVM 17 and checked against classifier-free Android API 33 signatures.
plugins {
    id("org.jetbrains.kotlin.jvm")
    alias(libs.plugins.animalsniffer)
    `maven-publish`
}

dependencies {
    compileOnly(project(":runtime-canonical"))
    testImplementation(project(":runtime-canonical"))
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
    signature("${libs.android.api33.signature.get()}@signature")
}

animalsniffer {
    sourceSets = listOf(project.sourceSets.main.get())
}
