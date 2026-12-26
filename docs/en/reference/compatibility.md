# Compatibility and Version Requirements

> [日本語](../../reference/compatibility.md)

> [!NOTE]
> Under [ADR-0027](../../adr/0027-aot-only-recorded-oracle-and-self-hosted-decomposer.md) Phase 3, `rust-bridge`, `:runtime-wasmtime`, `:runtime-chicory`, `Wasm2KtBackend.CHICORY`, and `wasm2kt bridge` have been removed. `AOT` is now the only supported backend.

Tool and runtime versions verified and pinned in this repository.

## 1. Consumer Requirements

| Item | AOT / CHICORY + Gradle Plugin | Wasmtime + CLI | Notes |
| :--- | :--- | :--- | :--- |
| Build-time JDK | JDK 21 | JDK 21 | `tooling` and `gradle-plugin` target JVM 21; `gradle/gradle-daemon-jvm.properties` pins JDK 21 |
| **Runtime JVM / Android** | **JVM 17+** / **Android `minSdk 26`+** (`minSdk 33`+ when using Relaxed SIMD) | **JVM 21+** | `runtime-api`, `runtime-canonical`, `runtime-aot`, and `runtime-wasi` target JVM 17 and pass `animalsnifferMain` against Android API 26 signatures ([#80](https://github.com/chikoski/wasm-component-kotlin/issues/80)). `runtime-aot-relaxed-simd` passes `animalsnifferMain` against classifier-free Android API 33 signatures ([ADR-0028](../../adr/0028-relaxed-simd-android-api-33-requirement.md), Japanese) and requires `compileSdk` 33+ with verified AGP/D8. Build-time verification (`wasm2ktVerifyAndroidApi<Cap><Variant>`) runs on `com.android.application` and `com.android.library` projects using `io.github.wasm2kt`; consumers wiring generated code and runtime JARs manually must enforce `minSdk` 33+ themselves |
| Kotlin | Verified with 2.5.0 | Verified with 2.5.0 | Generated code uses context parameters. Built with Kotlin 2.5.0 without pinning `apiVersion`, so artifacts emit Kotlin 2.5 metadata; consumers need Kotlin 2.4+ |
| Gradle | Verified with 9.9.4 | Verified with 9.9.4 | Configuration cache reuse verified on Kotlin/JVM and Android `functionalTest` and sample builds |
| Android Gradle Plugin | Verified with `gradle-api` 9.5.1, samples 9.5.3 | — | Plugin builds against `gradle-api` 9.5.1; `samples/android` and `samples/android-wasi-fs` use AGP 9.5.3 built-in Kotlin. AGP 8.x is outside verified scope |

## 2. Component Processing and Native Toolchain Versions

| Tool / Library | Version | Purpose and Policy |
| :--- | :--- | :--- |
| **Chicory** | `1.7.5` | `runtime-chicory` (runtime) and `tooling` (build-time compiler, WASI runner for the decomposer) |
| **Wasmtime / `wasmtime-environ`** | `=48.0.12` (LTS) | `wasmtime` in `rust-bridge` and `wasmtime-environ` in `decomposer` are pinned to the exact same LTS patch release ([ADR-0010](../../adr/0010-wasmtime-lts.md), Japanese) |
| **Rust toolchain** | `1.97.0` | Pinned in `rust-bridge/rust-toolchain.toml` and `decomposer/rust-toolchain.toml` ([#38](https://github.com/chikoski/wasm-component-kotlin/issues/38)) |
| **`wasm-tools`** | `1.258.0` | Used in CI and local `integration-tests` / CLI (`cargo install wasm-tools --version 1.258.0 --locked`). Not needed when using only the Gradle plugin |

## 3. Target JVM by Module

| Module | JVM Target | Android API Check |
| :--- | :--- | :--- |
| `runtime-api` | 17 | API 26 (`animalsnifferMain`) |
| `runtime-canonical` | 17 | API 26 (`animalsnifferMain`) |
| `runtime-aot` | 17 | API 26 (`animalsnifferMain`) |
| `runtime-aot-relaxed-simd` | 17 | API 33 (`animalsnifferMain`, classifier-free `gummy-bears-api-33`) |
| `runtime-wasi` | 17 | API 26 (`animalsnifferMain`) |
| `ast` / `generator` / `cli` / `aot-compiler` / `tooling` / `gradle-plugin` | 21 | — (build-time / host only) |
