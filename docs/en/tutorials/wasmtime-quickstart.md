# Wasmtime Quickstart

> [日本語](../../tutorials/wasmtime-quickstart.md)

> [!NOTE]
> Under [ADR-0027](../../adr/0027-aot-only-recorded-oracle-and-self-hosted-decomposer.md) Phase 3, `rust-bridge`, `:runtime-wasmtime`, `:runtime-chicory`, `Wasm2KtBackend.CHICORY`, and `wasm2kt bridge` have been removed. `AOT` is now the only supported backend.

This guide explains how to generate Kotlin bindings from a `.wit` or `.wasm` file using the `wasm2kt` CLI and execute them natively via the Rust Wasmtime bridge (Java 21 FFM API or JNI).

If you want to run on pure JVM or Android, see the [Android Quickstart](android-quickstart.md) or [Kotlin/JVM Quickstart](jvm-quickstart.md).

## 1. Prerequisites

* **JDK 21+**: Required for the Foreign Function & Memory (FFM) API (`java.lang.foreign`).
* Verified with Kotlin 2.5.0. Generated code uses context parameters.
* **Rust toolchain (`cargo`)**: Used to build `rust-bridge/` (pinned to `1.97.0` in this repository).
* **`wasm-tools` CLI**: Extracts the WIT JSON AST from `.wit` or `.wasm` files (verified in CI with `1.258.0`).

```bash
cargo install wasm-tools --version 1.258.0 --locked
```

> The Gradle daemon launches on JDK 21 per `gradle/gradle-daemon-jvm.properties`. If Gradle cannot find a Homebrew-installed JDK 21, add `org.gradle.java.installations.paths=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home` to `~/.gradle/gradle.properties`.

## 2. Build the Native Wasmtime Bridge

From the repository root, build the `rust-bridge` shared library (macOS: `libwasm2kt_wasmtime_bridge.dylib` / Linux: `libwasm2kt_wasmtime_bridge.so` / Windows: `wasm2kt_wasmtime_bridge.dll`).

```bash
cargo build --release --manifest-path rust-bridge/Cargo.toml
```

`BridgeLibrary` searches for the library in the following order:

1. JVM system property `-Dwasm2kt.bridge.lib=/path/to/lib...` or environment variable `WASM2KT_BRIDGE_LIB`
2. `META-INF/wasm2kt/native/<platform>/` on the classpath (when a typed bridge is bundled in a jar)
3. `rust-bridge/target/release/` (and `debug/`) under the current or parent directories

## 3. Generate Kotlin Bindings

Pass a `.wit` file or `.wasm` binary to `wasm2kt` (`./gradlew :cli:run` or `./gradlew run`).

```bash
# Generate from a .wit file
./gradlew run --args="fixtures/arithmetic.wit -o build/generated -p com.example.arithmetic"

# Generate directly from a .wasm component binary (embedded WIT uses world name `root`)
./gradlew run --args="fixtures/arithmetic.wasm -o build/generated -p com.example.arithmetic"
```

The following files are generated in the output directory:

* `WitSupport.kt`: Session implementations (`Session`, `FfmWasmtimeSession`, `JniWasmtimeSession`, `InMemoryWasmtimeSession`, etc.)
* `ArithmeticWorld.kt` (or `RootWorld.kt` when generated from `.wasm`): Top-level `withSession`, `openSession`, `imports(...)`, and exported functions/types for the world ([ADR-0012](../../adr/0012-world-at-package-top-level.md), Japanese)
* For imported/exported interfaces, files under `<package>/<ns>/<pkg>/<iface>/` and `<package>/exports/<ns>/<pkg>/<iface>/` ([ADR-0011](../../adr/0011-qualified-interface-keys.md), Japanese)

## 4. Configure Your Host Gradle Project

Generated code depends on `io.github.wasm2kt:runtime-wasmtime` (and transitively `io.github.wasm2kt:runtime-api`). Neither `kotlin-reflect` nor `kotlinx-serialization` is required.

Because artifacts are not yet published, add `includeBuild("/path/to/wasm-component-kotlin")` to `settings.gradle.kts`, or run `./gradlew publishToMavenLocal` in this repository and resolve from `mavenLocal()`.

```kotlin
// build.gradle.kts
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm") version "2.5.0"
}

dependencies {
    implementation("io.github.wasm2kt:runtime-wasmtime:0.2.0-SNAPSHOT")
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
        freeCompilerArgs.addAll(
            "-Xcontext-parameters",
            "-Xjdk-release=21",
        )
    }
}

// Enable Java 21 FFM API and native access at runtime
tasks.withType<JavaExec>().configureEach {
    jvmArgs("--enable-preview", "--enable-native-access=ALL-UNNAMED")
}

tasks.test {
    useJUnitPlatform()
    jvmArgs("--enable-preview", "--enable-native-access=ALL-UNNAMED")
}
```

## 5. Call from Your Application

Invoke exported functions inside the generated top-level `withSession(wasmPath) { ... }` block. Exiting the block closes the Wasmtime `Store`.

```kotlin
package com.example.arithmetic

import java.nio.file.Paths

fun main() {
    val wasmPath = Paths.get("fixtures/arithmetic.wasm")

    withSession(wasmPath) {
        println("20 + 7 = ${add(20, 7)}")
        println("50 - 8 = ${sub(50, 8)}")
        println("-6 * -7 = ${mul(-6, -7)}")
        println("84 / 2 = ${div(84, 2)}")
    }
}
```

## 6. Precompilation (`.cwasm`)

`openSession` compiles the `.wasm` binary on every call. To skip startup compilation, create a `.cwasm` file using `FfmWasmtimeBridge.getDefault().precompileComponent(wasmPath)` and load it with `withPrecompiledSession` / `openPrecompiledSession`.

```kotlin
withPrecompiledSession(Paths.get("build/arithmetic.cwasm")) {
    println(add(1, 2))
}
```

> **Warning**: A `.cwasm` file contains native machine code that Wasmtime does not verify when loading. Passing a tampered `.cwasm` executes code outside the sandbox, so **only pass trusted `.cwasm` files produced by your own build**. `withSession` / `openSession` accept only `.wasm` files and reject `.cwasm`. Additionally, a `.cwasm` file can only be loaded by a bridge built with the exact same Wasmtime version.

## 7. (Optional) Typed Bridge (`wasm2kt bridge`)

The generic bridge (step 2) works with any component out of the box, at the cost of converting values element-by-element via Wasmtime `Val`.
If you frequently transfer large payloads such as `list<u8>`, you can generate and build a component-specific typed bridge with `wasm2kt bridge` ([ADR-0016](../../adr/0016-typed-bridge-from-wit-json.md), Japanese).

```bash
# 1. Generate bindings with a component ID matching the bridge
./gradlew run --args="generate fixtures/counter.wasm -o build/generated -p com.example.counter --bridge-id counter"

# 2. Generate and build the typed bridge crate, writing resources for the classpath
./gradlew run --args="bridge -o build/typed-bridge --component counter=fixtures/counter.wasm --build --resources-output build/typed-bridge-resources"
```

When `build/typed-bridge-resources` is on the classpath (or packaged inside a jar), `runtime-wasmtime` automatically loads that library. See the [CLI Reference](../reference/cli.md) for details.
