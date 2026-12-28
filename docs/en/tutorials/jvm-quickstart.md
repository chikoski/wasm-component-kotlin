# Kotlin/JVM Quickstart

> [日本語](../../tutorials/jvm-quickstart.md)

> [!NOTE]
> Under [ADR-0027](../../adr/0027-aot-only-recorded-oracle-and-self-hosted-decomposer.md) Phase 3, `rust-bridge`, `:runtime-wasmtime`, `:runtime-chicory`, `Wasm2KtBackend.CHICORY`, and `wasm2kt bridge` have been removed. `AOT` is now the only supported backend.

This guide walks through using the `io.github.wasm2kt` Gradle plugin to compile and run a `.wasm` component at build time in a Kotlin/JVM project.
Because it runs on the default pure-JVM `AOT` backend, no native libraries, `--enable-native-access`, Rust toolchain, or `wasm-tools` are needed. If a component uses unsupported Core Wasm features, you can switch to the `CHICORY` backend by setting `backend.set(Wasm2KtBackend.CHICORY)`.

## Prerequisites

* **JDK 21+ for the Gradle daemon** (build-time tools target JDK 21; the resulting app runs on JVM 17+).
* Verified with Kotlin 2.5.0.

## 1. Include the Repository (Unpublished Artifacts)

Because artifacts are not yet published, include this repository with `includeBuild` in `settings.gradle.kts`.

```kotlin
// settings.gradle.kts
pluginManagement {
    includeBuild("/path/to/wasm-component-kotlin")
    repositories {
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
}

includeBuild("/path/to/wasm-component-kotlin")
```

## 2. Configure `build.gradle.kts`

```kotlin
// build.gradle.kts
plugins {
    kotlin("jvm") version "2.5.0"
    id("io.github.wasm2kt")
}

wasm2kt {
    components {
        register("calculator") {
            source.set(file("src/main/wasm/arithmetic.wasm"))
            packageName.set("com.example.arithmetic")
        }
    }
}
```

With this configuration, the following tasks run during the build:

1. `wasm2ktDecomposeCalculator`: Decomposes `arithmetic.wasm` into core modules, `plan.json`, and `wit.json`.
2. `wasm2ktCompileCalculator`: Compiles core modules to JVM bytecode and packages them into `wasm2kt-calculator.jar`.
3. `wasm2ktGenerateCalculator`: Generates Kotlin bindings and `CalculatorComponent`, adding them to the `main` source set.

## 3. Call the Component

```kotlin
package com.example.app

import com.example.arithmetic.CalculatorComponent
import com.example.arithmetic.add
import com.example.arithmetic.sub
import com.example.arithmetic.withSession

fun main() {
    withSession(CalculatorComponent) {
        println("20 + 7 = ${add(20, 7)}")
        println("50 - 8 = ${sub(50, 8)}")
    }
}
```

When using multiple components in the same file, `withSession` names collide. Put each component in its own package and alias imports with `import ... as`, or qualify them with the package name.

## Next Steps

* Runnable sample code: [Example 05: Gradle Plugin and Default AOT Backend](../../../examples/05-aot-gradle-plugin/README.md)
* Compare with native Wasmtime: [Choosing a Backend](../guides/choosing-a-backend.md)
* Plugin options and caching behavior: [Gradle Plugin Reference](../reference/gradle-plugin.md)
* Implementing host imports: [Host Imports and Sharing Interfaces](../guides/host-imports.md)
