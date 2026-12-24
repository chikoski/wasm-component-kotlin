import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// Build-time tooling shared by the Gradle plugin: decompose components (running the bundled
// wasm decomposer on Chicory), compile core modules to JVM bytecode, and generate Kotlin sources.
plugins {
    id("org.jetbrains.kotlin.jvm")
    `maven-publish`
}

dependencies {
    api(project(":generator"))
    implementation(project(":runtime-canonical"))
    implementation(project(":runtime-aot"))
    implementation(libs.kotlinpoet)
    implementation(libs.chicory.wasm)
    implementation(libs.chicory.wasi)
    implementation(libs.chicory.compiler)
    implementation(libs.chicory.build.time.compiler)
    implementation(libs.asm)
    implementation(libs.asm.tree)
    implementation(libs.asm.analysis)
    implementation(libs.asm.util)
    constraints {
        val asmVersion = libs.versions.asm.get()
        for (module in listOf(libs.asm, libs.asm.tree, libs.asm.analysis, libs.asm.util)) {
            implementation(module) {
                version { strictly(asmVersion) }
                because("ASM 9.11+ hardcodes ComputeLimits in ClassWriter, which fails in Chicory 1.7.5 on large modules")
            }
        }
    }

    testImplementation(project(":runtime-wasi"))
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

// The decomposer ships as WebAssembly (built by decomposer/build-wasm.sh) alongside its
// third-party license notices for redistribution inside the tooling JAR.
tasks.processResources {
    from(rootProject.file("decomposer/dist/wasm2kt-decompose.wasm")) {
        into("wasm2kt/tooling")
    }
    from(rootProject.file("decomposer/dist/THIRD_PARTY_LICENSES.txt")) {
        into("wasm2kt/tooling")
    }
}

tasks.test {
    useJUnitPlatform()
    systemProperty("wasm2kt.fixtures", rootProject.file("fixtures").absolutePath)
    systemProperty("wasm2kt.examples", rootProject.file("examples").absolutePath)
    systemProperty("wasm2kt.rootDir", rootProject.projectDir.absolutePath)
}
