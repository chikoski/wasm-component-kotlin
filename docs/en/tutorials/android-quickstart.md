# Android Quickstart

> [日本語](../../tutorials/android-quickstart.md)

> [!NOTE]
> Under [ADR-0027](../../adr/0027-aot-only-recorded-oracle-and-self-hosted-decomposer.md) Phase 3, `rust-bridge`, `:runtime-wasmtime`, `:runtime-chicory`, `Wasm2KtBackend.CHICORY`, and `wasm2kt bridge` have been removed. `AOT` is now the only supported backend.

This guide walks through using the `io.github.wasm2kt` Gradle plugin to compile a `.wasm` component into JVM bytecode at build time and call it from an Android app.
Because execution uses the pure-JVM default `AOT` backend, no JNI or native libraries are required. For components that use unsupported Core Wasm features, you can switch to the `Chicory` runtime with `Wasm2KtBackend.CHICORY`.

Working samples are available in [`samples/android`](../../../samples/android/README.md) and [`samples/android-wasi-fs`](../../../samples/android-wasi-fs/README.md). A camera app using `png-glitch-component.wasm` is published in the separate repository [chikoski/pixelfray](https://github.com/chikoski/pixelfray).

## Prerequisites

* **JDK 21+ for the Gradle daemon**: Build-time tools (`tooling` and `gradle-plugin`) are compiled for JDK 21. Setting `toolchainVersion=21` in `gradle/gradle-daemon-jvm.properties` ensures JDK 21 is used regardless of your shell's `JAVA_HOME`.
* **Android `minSdk 26`+**, with app `compileOptions` / `jvmTarget` set to **Java 17+**.
* Verified with Kotlin 2.5.0. Placing `id("org.jetbrains.kotlin.jvm") version "2.5.0" apply false` in the root project's `plugins` block aligns the version with AGP 9's built-in Kotlin.
* No Rust toolchain or `wasm-tools` is required (the component decomposer is bundled inside the plugin as WebAssembly).

## 1. Include the Repository (Unpublished Artifacts)

Artifacts are not yet published to Maven Central or the Gradle Plugin Portal. Clone this repository and reference it from `settings.gradle.kts` as a composite build (`includeBuild`).

```kotlin
// settings.gradle.kts
pluginManagement {
    includeBuild("/path/to/wasm-component-kotlin")
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.PREFER_SETTINGS)
    repositories {
        google()
        mavenCentral()
    }
}

// Substitute dependencies such as io.github.wasm2kt:runtime-aot with subprojects from this repo
includeBuild("/path/to/wasm-component-kotlin")
include(":app")
```

## 2. Configure `build.gradle.kts`

Apply the `io.github.wasm2kt` plugin to your app module and specify the `.wasm` file and target package name in the `wasm2kt` block.

```kotlin
// app/build.gradle.kts
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("io.github.wasm2kt")
}

android {
    namespace = "com.example.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.example.app"
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

wasm2kt {
    components {
        register("counter") {
            source.set(file("src/main/wasm/counter.wasm"))
            packageName.set("com.example.app.counter")
        }
    }
}
```

The plugin automatically does the following:

* Adds `io.github.wasm2kt:runtime-aot` to `implementation`.
* Decomposes the `.wasm` component, compiles its core modules to JVM bytecode, and adds the generated jar as a dependency.
* Generates Kotlin bindings and the `CounterComponent` session entry point, registering them in each Android variant's source set.

## 3. Call from Kotlin

`withSession` and `openSession` are generated at the top level of the configured package. Inside `withSession(CounterComponent) { ... }`, you can call exported functions and resources.

```kotlin
package com.example.app

import com.example.app.counter.CounterComponent
import com.example.app.counter.exports.example.counter.counter_api.Counter
import com.example.app.counter.withSession

fun runCounter(): Int =
    withSession(CounterComponent) {
        Counter(10).use { a ->
            a.increment()
            val b = Counter(31)
            Counter.merge(a, b).use { merged ->
                merged.getValue() // 42
            }
        }
    }
```

> The first `openSession` / `withSession` call loads compiled classes and static data segments. Initialization time scales with component size, so on Android it is recommended to perform the first call off the main thread, for example on `Dispatchers.Default` ([Performance and Size](../explanation/performance.md#5-initial-instantiation)).

## Next Steps

* Implementing host functions (`imports(...)`): [Host Imports and Sharing Interfaces](../guides/host-imports.md)
* Mapping between WIT and Kotlin types: [WIT Type Mapping and DSL](../reference/type-mapping.md)
* All plugin configuration options: [Gradle Plugin Reference](../reference/gradle-plugin.md)
