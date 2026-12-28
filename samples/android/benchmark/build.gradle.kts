// Performance measurements on ART (#19, docs/performance.md): Jetpack Microbenchmark for per-call
// costs and a cold-start probe, over the same components as the JVM benchmarks (benchmarks/).
// Run on a device or emulator with .github/workflows/bench.yml, or by hand:
//   ./gradlew -p samples/android :benchmark:assembleReleaseAndroidTest
// then install and `am instrument` it (see bench.yml).
import wasm2kt.gradle.Wasm2KtBackend

plugins {
    id("com.android.library")
    id("io.github.wasm2kt")
}

android {
    namespace = "com.example.wasm2kt.bench"
    compileSdk = 35

    defaultConfig {
        minSdk = 26
        testInstrumentationRunner = "androidx.benchmark.junit4.AndroidBenchmarkRunner"
        // An emulator is fine for relative numbers; the report says where they come from.
        testInstrumentationRunnerArguments["androidx.benchmark.suppressErrors"] = "EMULATOR,LOW-BATTERY,UNLOCKED"
    }

    // Benchmarks must not run debuggable code: test the release build type (not minified).
    testBuildType = "release"
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

val benchComponents = listOf("arithmetic", "types", "heavy")

wasm2kt {
    components {
        for (name in benchComponents) {
            register("$name-aot") {
                source.set(rootProject.file("../../fixtures/$name.wasm"))
                packageName.set("com.example.wasm2kt.bench.${name}_aot")
                backend.set(Wasm2KtBackend.AOT)
            }
        }
        register("overhead-wat") {
            source.set(rootProject.file("../../fixtures/overhead-wat.wasm"))
            packageName.set("com.example.wasm2kt.bench.overhead_wat")
            backend.set(Wasm2KtBackend.AOT)
        }
        register("overhead-rust") {
            source.set(rootProject.file("../../fixtures/overhead-rust.wasm"))
            packageName.set("com.example.wasm2kt.bench.overhead_rust")
            backend.set(Wasm2KtBackend.AOT)
        }
        register("overhead-rust-stack64k") {
            source.set(rootProject.file("../../fixtures/overhead-rust-stack64k.wasm"))
            packageName.set("com.example.wasm2kt.bench.overhead_rust_stack64k")
            backend.set(Wasm2KtBackend.AOT)
        }
        register("overhead-rust-stack64k-wasmopt") {
            source.set(rootProject.file("../../fixtures/overhead-rust-stack64k-wasmopt.wasm"))
            packageName.set("com.example.wasm2kt.bench.overhead_rust_stack64k_wasmopt")
            backend.set(Wasm2KtBackend.AOT)
        }
        register("overhead-rust-stack64k-wasmopt-oz") {
            source.set(rootProject.file("../../fixtures/overhead-rust-stack64k-wasmopt-oz.wasm"))
            packageName.set("com.example.wasm2kt.bench.overhead_rust_stack64k_wasmopt_oz")
            backend.set(Wasm2KtBackend.AOT)
        }
        register("overhead-rust-stack64k-wasmopt-o3") {
            source.set(rootProject.file("../../fixtures/overhead-rust-stack64k-wasmopt-o3.wasm"))
            packageName.set("com.example.wasm2kt.bench.overhead_rust_stack64k_wasmopt_o3")
            backend.set(Wasm2KtBackend.AOT)
        }
        register("overhead-rust-talc") {
            source.set(rootProject.file("../../fixtures/overhead-rust-talc.wasm"))
            packageName.set("com.example.wasm2kt.bench.overhead_rust_talc")
            backend.set(Wasm2KtBackend.AOT)
        }
        register("overhead-rust-talc-wasmopt") {
            source.set(rootProject.file("../../fixtures/overhead-rust-talc-wasmopt.wasm"))
            packageName.set("com.example.wasm2kt.bench.overhead_rust_talc_wasmopt")
            backend.set(Wasm2KtBackend.AOT)
        }
        register("overhead-rust-talc-wasmopt-o3") {
            source.set(rootProject.file("../../fixtures/overhead-rust-talc-wasmopt-o3.wasm"))
            packageName.set("com.example.wasm2kt.bench.overhead_rust_talc_wasmopt_o3")
            backend.set(Wasm2KtBackend.AOT)
        }
        register("overhead-rust-lolalloc") {
            source.set(rootProject.file("../../fixtures/overhead-rust-lolalloc.wasm"))
            packageName.set("com.example.wasm2kt.bench.overhead_rust_lolalloc")
            backend.set(Wasm2KtBackend.AOT)
        }
        register("overhead-rust-lolalloc-wasmopt") {
            source.set(rootProject.file("../../fixtures/overhead-rust-lolalloc-wasmopt.wasm"))
            packageName.set("com.example.wasm2kt.bench.overhead_rust_lolalloc_wasmopt")
            backend.set(Wasm2KtBackend.AOT)
        }
        register("overhead-rust-lolalloc-wasmopt-oz") {
            source.set(rootProject.file("../../fixtures/overhead-rust-lolalloc-wasmopt-oz.wasm"))
            packageName.set("com.example.wasm2kt.bench.overhead_rust_lolalloc_wasmopt_oz")
            backend.set(Wasm2KtBackend.AOT)
        }
        register("overhead-rust-bump") {
            source.set(rootProject.file("../../fixtures/overhead-rust-bump.wasm"))
            packageName.set("com.example.wasm2kt.bench.overhead_rust_bump")
            backend.set(Wasm2KtBackend.AOT)
        }
        register("overhead-rust-bump-wasmopt") {
            source.set(rootProject.file("../../fixtures/overhead-rust-bump-wasmopt.wasm"))
            packageName.set("com.example.wasm2kt.bench.overhead_rust_bump_wasmopt")
            backend.set(Wasm2KtBackend.AOT)
        }
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.benchmark:benchmark-junit4:1.3.4")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
}
