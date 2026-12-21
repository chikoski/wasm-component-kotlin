# Architecture

> [日本語](../../explanation/architecture.md)

This document describes the module layout of `wasm2kt`, code generation, the pure-JVM `AOT` and `CHICORY` backends, and the `Wasmtime` bridge.
For build ordering see [Build Pipeline](build-pipeline.md), for per-call flow see [Call Path](call-path.md), and for individual design decisions see [ADRs (Japanese)](../../adr/README.md).

## 1. Overview

`wasm2kt` is split into a build-time pipeline and execution runtimes. In the Gradle plugin, the default `AOT` backend runs synchronous components over a direct binding path and asynchronous components over the shared `AsyncAbi` path. Opt-out `CHICORY` and CLI `Wasmtime` connect to their backends through the shared binary wire boundary (`WitWriter` and `WitReader`).

```mermaid
flowchart TD
    subgraph Build["Build Time"]
        WASM[".wasm / .wit"] -->|"decomposer (wasm) or wasm-tools"| WIT["wit.json + plan.json + coreN.wasm"]
        WIT -->|"ast + generator / tooling"| KT["Generated Kotlin (World DSL)"]
        WIT -->|"tooling (AotComponentCompiler)"| AOTJAR["Static JVM classes + .data (default AOT)"]
        WIT -->|"tooling (CoreModuleCompiler)"| JAR["Chicory AOT jar + .meta + plan.json (CHICORY)"]
        WIT -->|"tooling (TypedBridge) + cargo"| TB["Typed bridge cdylib (optional)"]
    end

    subgraph Runtime["Runtime"]
        KT -->|"DirectCanonicalAbi (AOT sync)"| AOTRT["runtime-aot (default)"]
        AOTRT --> AOTJAR
        KT -->|"WitWriter / WitReader (binary wire)"| API["runtime-api"]
        API -->|"ComponentBackend (AOT async)"| AOTRT
        API -->|"ComponentBackend"| CH["runtime-chicory (Chicory JVM / Android)"]
        CH --> JAR
        API -->|"FFM / JNI"| WT["runtime-wasmtime"]
        WT -->|"C ABI / JNI"| RB["rust-bridge (generic) / typed bridge"]
    end
```

## 2. Module Layout

| Module | Role | JVM |
| :--- | :--- | :--- |
| `ast` | Deserialization model (`WitResolve`) for `wit.json` (`wasm-tools component wit --json` format) | 21 |
| `generator` | KotlinPoet host binding generator (`WitToKotlinPoetConverter`) and interface manifests (`InterfaceManifest`) | 21 |
| `cli` | `wasm2kt` CLI (`generate` and `bridge` subcommands) | 21 |
| `tooling` | Decomposition (`Decomposer`), AOT compilation (`CoreModuleCompiler`, `AotComponentCompiler`), `<Name>Component` generation (`ComponentCodegen`, `DirectAotComponentEmitter`), unsupported-feature checking (`PlanCheck`), and typed bridge generation (`TypedBridge`) | 21 |
| `gradle-plugin` | `io.github.wasm2kt` plugin; runs `tooling` inside an isolated Gradle Worker classloader ([ADR-0004](../../adr/0004-isolated-tooling-classloader.md), Japanese) | 21 |
| `runtime-api` | Contract between generated code and backends (`ComponentBackend`, `Linker`, `HostResourceTable`, binary `WitWriter` / `WitReader`) | 17 (Android API 26 compatible) |
| `runtime-canonical` | Shared Canonical ABI and Async ABI layer (`DirectCanonicalAbi`, `CanonicalAbi`, `AsyncAbi`, `ComponentGuard`, `HandleTable`) | 17 (Android API 26 compatible) |
| `runtime-aot` | Runtime foundation for the default `AOT` backend (`AotComponentFactory`, `AotComponentRuntime`, `AotMappedImportBridge`, `LinearMemory`, `AotComponentBackend`) | 17 (Android API 26 compatible) |
| `runtime-chicory` | `plan.json` playback backend for `CHICORY` opt-out and tests (`ChicoryComponent`) | 17 (Android API 26 compatible) |
| `runtime-wasmtime` | Kotlin side of the Wasmtime bridge (`FfmWasmtimeBridge`, `JniWasmtimeBridge`, `BridgeLibrary`) | 21 (`--enable-preview`) |
| `decomposer/` | Rust tool using `wasmtime-environ` to decompose `.wasm` into core modules, `plan.json`, and `wit.json`. Built to `wasm32-wasip1` and bundled in `tooling` ([ADR-0002](../../adr/0002-wasmtime-environ-decomposer.md), Japanese) | — |
| `rust-bridge/` | Rust workspace for the Wasmtime bridge: shared `core/` (`wasm2kt-bridge-core`) and generic bridge `cdylib` | — |
| `test-support` / `integration-tests` | Test-only JSON ⇄ binary conversion (`JsonWire`), cross-backend differential tests, and official conformance suites | 21 |

## 3. Code Generation and Value Boundary

* **WIT JSON AST**: Parses JSON emitted by `wasm-tools component wit --json` (CLI) or `decomposer` (Gradle plugin) into `WitResolve`.
* **Package and world layout**: World functions, `Session`, `withSession`, and `imports(...)` live at the top level of the configured package ([ADR-0012](../../adr/0012-world-at-package-top-level.md), Japanese). Imported/exported interfaces live under `<base>.<ns>.<pkg>.<iface>` and `<base>.exports.<ns>.<pkg>.<iface>` ([ADR-0011](../../adr/0011-qualified-interface-keys.md), Japanese).
* **Typed binary boundary ([ADR-0015](../../adr/0015-binary-value-boundary.md), Japanese)**: On the wire path, generated code exchanges bytes with backends using statically generated `WitWriter` / `WitReader` code with no reflection or JSON. Generated code compiles against `runtime-api` alone, and `ByteArray` / `String` values are copied in bulk without per-element conversion.

## 4. CHICORY Backend (`decomposer` + `tooling` + `runtime-chicory`)

Opt-out pure-JVM backend used when `Wasm2KtBackend.CHICORY` is explicitly selected or via `ChicoryComponent.fromDirectory` ([ADR-0001](../../adr/0001-chicory-backend-for-android.md), [ADR-0024](../../adr/0024-default-backend-and-chicory-role.md), Japanese). Choose it for components requiring Core Wasm extensions not yet supported by `AOT` or relying on method splitting for very large functions.

1. **Decomposition (`decomposer`)**: Flattens the component with `wasmtime-environ` (Wasmtime 48 LTS), emitting core modules (`core0.wasm`, …), instantiation plan (`plan.json`), and WIT definitions (`wit.json`). The decomposer itself is compiled to `wasm32-wasip1`, bundled in `tooling`, and executed on Chicory at build time so consumers need neither Rust nor `wasm-tools`.
2. **AOT compilation (`CoreModuleCompiler` + `JvmMethodSplitter`)**: Uses Chicory's build-time compiler and method splitting to emit JVM bytecode `Machine` classes and `.meta` files into a jar.
3. **Execution (`ChicoryComponent`)**: Wires core instances, memories, tables, and trampolines (host imports, resource operations, multi-memory string/list transcoders) from `plan.json`, and lifts/lowers via Canonical ABI following spec `trap_if` rules ([ADR-0007](../../adr/0007-canonical-abi-validation.md), [ADR-0013](../../adr/0013-multi-memory-adapters.md), Japanese).

Chicory runs with `InterpreterFallback.SILENT`, excluding wasm functions exceeding the 64 KB JVM method limit from AOT bytecode generation so they run in the Chicory interpreter.

Methods under 64 KB still face runtime compiler limits. HotSpot enables `-XX:+DontCompileHugeMethods` by default and skips JIT-compiling methods larger than 8,000 bytes. Android ART's `dex2oat` skips methods exceeding 16,383 DEX code units and falls back to the interpreter.

To mitigate this, `CoreModuleCompiler` invokes `JvmMethodSplitter` ([ADR-0021](../../adr/0021-split-large-chicory-methods.md), Japanese), which splits `func_<N>` methods larger than 7,500 JVM bytes into static helper methods. Functions already dropped to the interpreter at 64 KB cannot be split, nor can `call_dispatch_0` generated as a single method by Chicory's `com.dylibso.chicory.compiler.internal.CompilerUtil`. If `call_dispatch_0` exceeds 8,000 bytes, passing `-XX:-DontCompileHugeMethods` on desktop JVMs enables JIT compilation.

Any remaining oversized functions are reported by `wasm2ktCompileWarnings<Cap>` in 3 warnings: interpreter-fallback function count (64 KB Chicory limit), methods ≥21,000 JVM bytes (conservative threshold for ART's 16,383 DEX code units), and methods >8,000 bytes (HotSpot limit).

## 4.5 Custom AOT Backend Wiring and Execution Paths

In the `AOT` backend ([ADR-0023](../../adr/0023-custom-wasm-compiler-and-static-jvm-backend.md), Japanese), `ChicoryWasmAdapter` converts Core Wasm modules to typed IR, and `AotCoreCompiler` emits `CoreNInstance` JVM bytecode and static `.data` segment files directly. This removes runtime dependencies on `plan.json`, `.meta`, Chicory, and reflection.

For synchronous components, `DirectAotComponentEmitter` expands `plan.json` instantiation steps and host call boundaries into static Kotlin code wired directly to the `Session` generated by `WitToKotlinPoetConverter` in direct-binding mode. `<Name>Component` implements `AotComponentFactory`; exports and world-local host imports access `LinearMemory` directly through `DirectCanonicalAbi` and `AotComponentRuntime`. Only external interfaces mapped with `with` bridge into `Linker` through `AotMappedImportBridge`, allowing R8 to strip the wire layer and `AsyncAbi` classes in release builds of purely synchronous components.

For asynchronous and WASI 0.3 components, `AotComponentCodegen` selects `ComponentBackendFactory` wiring backed by `AotComponentBackend` and the standard `WitToKotlinPoetConverter` path. `AotComponentBackend` implements `AsyncBackendHost`, sharing `AsyncAbi` and `Concurrency` in `:runtime-canonical` to run callback and stackful tasks, `stream`s, `future`s, and cooperative threads. `FuncRef` values passed by core modules to `prepare-call` or `start-call` through fused adapters are dispatched by `RawCallableCoreModule` and `AotComponentBackend.packFuncRef`.

## 5. Wasmtime Backend (`runtime-wasmtime` + `rust-bridge`)

Native execution backend for desktop / server JVMs (JDK 21+):

* **FFM and JNI**: `FfmWasmtimeBridge` calls C ABI functions via Java 21 `java.lang.foreign` (downcall / upcall stubs); `JniWasmtimeBridge` calls JNI entry points in the same shared library.
* **Shared crate (`rust-bridge/core`)**: Provides session management, resource tables (mapping `ResourceAny` to host integer handles), the binary wire format (`wire`), and C ABI / JNI export macros (`export_bridge!`).
* **Generic bridge and typed bridge ([ADR-0016](../../adr/0016-typed-bridge-from-wit-json.md), Japanese)**:
  * **Generic bridge (`rust-bridge/src`)**: Works with any component by converting between the binary format and `wasmtime::component::Val` around `Func::call`.
  * **Typed bridge (`TypedBridge`)**: Generates Rust structs/enums (deriving `ComponentType` / `Lift` / `Lower`) from `wit.json` and calls `TypedFunc::call` and `LinkerInstance::func_wrap` without going through `Val`.
