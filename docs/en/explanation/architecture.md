# Architecture

> [日本語](../../explanation/architecture.md)

This document describes the module layout, build-time pipeline, and `AOT` runtime architecture of `wasm2kt`.
For build ordering see [Build Pipeline](build-pipeline.md), for per-call flow see [Call Path](call-path.md), and for individual design decisions see [ADRs (Japanese)](../../adr/README.md).

## 1. Overview

`wasm2kt` is an AOT-only toolchain under [ADR-0027](../../adr/0027-aot-only-recorded-oracle-and-self-hosted-decomposer.md) (Japanese). The legacy `rust-bridge`, `:runtime-wasmtime`, and `:runtime-chicory` backends have been removed. Components are decomposed at build time and compiled into static JVM bytecode for pure-JVM and Android execution.

```mermaid
flowchart TD
    subgraph Build["Build Time"]
        WASM[".wasm / .wit"] -->|"tooling (self-hosted Decomposer)"| WIT["wit.json + plan.json + coreN.wasm"]
        WIT -->|"ast + generator / tooling"| KT["Generated Kotlin (World DSL)"]
        WIT -->|"aot-compiler (AotComponentCompiler)"| AOTJAR["Static JVM classes + .data"]
    end

    subgraph Runtime["Runtime"]
        KT -->|"DirectCanonicalAbi (AOT sync)"| AOTRT["runtime-aot"]
        AOTRT --> AOTJAR
        KT -->|"WitWriter / WitReader (binary wire)"| API["runtime-api"]
        API -->|"ComponentBackend (AOT async / WASI 0.3)"| AOTRT
        API -->|"AotMappedImportBridge (ADR-0014 with)"| AOTRT
        CANON["runtime-canonical (DirectCanonicalAbi / AsyncAbi)"] --> AOTRT
        WASI["runtime-wasi"] --> API
    end

    subgraph Verify["Verification"]
        ORACLE["oracle/ (recorded Wasmtime 48 LTS)"] -->|"oracle/golden/"| TESTS["integration-tests (RecordedWasmtimeOracleTest)"]
        AOTRT --> TESTS
    end
```

## 2. Module Layout

| Module | Role | JVM |
| :--- | :--- | :--- |
| `ast` | Deserialization model (`WitResolve`) for `wit.json` | 21 |
| `generator` | KotlinPoet host binding generator (`WitToKotlinPoetConverter`) and interface manifests (`InterfaceManifest`) | 21 |
| `cli` | `wasm2kt` CLI (`generate` subcommand) | 21 |
| `aot-compiler` | Core AOT compiler module independent of `:ast`, `:generator`, and `Decomposer` (`AotCoreCompiler`, `AotComponentCompiler`, typed IR, `BuildPlan`) | 21 |
| `tooling` | Build-time self-hosted `Decomposer` generation and execution, `AotComponentCodegen`, `DirectAotComponentEmitter`, and `PlanCheck` | 21 |
| `gradle-plugin` | `io.github.wasm2kt` plugin; runs `tooling` inside an isolated Gradle Worker classloader ([ADR-0004](../../adr/0004-isolated-tooling-classloader.md), Japanese) | 21 |
| `runtime-api` | Contract between generated code and the runtime (`ComponentBackend`, `Linker`, `HostResourceTable`, binary `WitWriter` / `WitReader`) | 17 (Android API 26 compatible) |
| `runtime-canonical` | Shared Canonical ABI and Async ABI layer (`DirectCanonicalAbi`, `CanonicalAbi`, `AsyncAbi`, `Concurrency`, `ComponentGuard`, `HandleTable`) | 17 (Android API 26 compatible) |
| `runtime-aot` | Static AOT runtime foundation (`AotComponentFactory`, `AotComponentRuntime`, `AotMappedImportBridge`, `LinearMemory`, `AotComponentBackend`); exposes `:runtime-aot-relaxed-simd` via `runtimeOnly` | 17 (Android API 26 compatible) |
| `runtime-aot-relaxed-simd` | Isolated `Math.fma` helpers (`WasmRelaxedSimdFmaOps`) for Core Wasm Relaxed SIMD ([ADR-0028](../../adr/0028-relaxed-simd-android-api-33-requirement.md), Japanese) | 17 (Android API 33 compatible) |
| `runtime-wasi` | Pure-JVM and Android host implementations for WASI 0.3 (`random`, `clocks`, `cli`, `filesystem`) | 17 (Android API 26 compatible) |
| `decomposer/` | Rust workspace built on `wasmtime-environ` 48 LTS: shared library, native CLI, and zero-import `wasm32-unknown-unknown` WIT component | — |
| `oracle/` | Recorded Wasmtime 48 LTS oracle generating `oracle/golden/` from `oracle/scenarios/` | — |
| `test-support` / `integration-tests` | Test helpers, `RecordedWasmtimeOracleTest`, AOT differential/strictness/E2E tests, and official conformance suites | 21 |

`decomposer/dist/` stores reproducible `plan.json`, `wit.json`, `core0.wasm`, and `THIRD_PARTY_LICENSES.txt` artifacts. Build-time Core Wasm binary parsing uses the self-contained Kotlin `CoreWasmParser` in `:aot-compiler` ([ADR-0030](../../adr/0030-self-contained-core-wasm-binary-parser.md), Japanese), leaving zero Chicory dependencies anywhere in the repository.

## 3. Code Generation and Value Boundary

`wit.json` emitted by `Decomposer` is parsed into `WitResolve`. World functions, `Session`, `withSession`, and `imports(...)` are emitted at the top level of the configured package ([ADR-0012](../../adr/0012-world-at-package-top-level.md), Japanese). Imported and exported interfaces live under `<base>.<ns>.<pkg>.<iface>` and `<base>.exports.<ns>.<pkg>.<iface>` ([ADR-0011](../../adr/0011-qualified-interface-keys.md), Japanese).

The value boundary depends on component kind. Local boundaries of synchronous components use statically generated `DirectCanonicalAbi` code with no binary serialization. Asynchronous components, WASI 0.3 components, and external interfaces mapped with `with` ([ADR-0014](../../adr/0014-interface-mappings.md), Japanese) use statically generated `WitWriter` / `WitReader` binary serialization with no reflection or JSON ([ADR-0015](../../adr/0015-binary-value-boundary.md), Japanese).

## 4. Self-Hosted `decomposer` and Build-Time AOT Compilation

`decomposer/` flattens `.wasm` components into core modules, `plan.json`, and `wit.json` using `wasmtime-environ` 48 LTS, and also embeds in-memory `.wit` parsing via `wit-parser`. It compiles to a zero-import `wasm32-unknown-unknown` target and is componentized with pure-Rust `ComponentEncoder`.

During the `:tooling` build, `decomposer/dist/` is AOT-compiled with `:aot-compiler` using `AotCompileOptions(emitLineNumbers = false)` so both core and component compilation and `verifyAll` complete within the default 512 MB heap. The emitted `.class` files, `.data` segments, and direct-bound Kotlin bindings are bundled directly into the `:tooling` JAR, eliminating runtime dependencies on Rust, Chicory, and external `wasm-tools` CLI for consumers.

For user components, `CoreWasmParser` converts Core Wasm modules to typed IR, and `AotCoreCompiler` / `IrMethodSplitter` emit `CoreNInstance` JVM bytecode and static `.data` segment files directly. Runtime execution requires no `plan.json`, `.meta`, Chicory, or reflection.

All 236 Core Wasm 2.0 Fixed-Width SIMD128 instructions and all 20 Core Wasm 3.0 Relaxed SIMD instructions compile using the 2-`long` representation defined in [ADR-0029](../../adr/0029-core-wasm-simd128-and-relaxed-simd-aot-design.md) (Japanese). Complex lane operations are factored into stateless top-level helpers in `:runtime-aot` to preserve Android API 26 compatibility and R8 tree-shaking, while the 4 `Math.fma`-backed Relaxed SIMD FMA instructions are isolated in `:runtime-aot-relaxed-simd` with per-variant Android `minSdk` 33+ build-time verification per [ADR-0028](../../adr/0028-relaxed-simd-android-api-33-requirement.md) (Japanese).

## 5. Runtime Execution Paths

### Synchronous Components

`DirectAotComponentEmitter` expands `plan.json` instantiation steps and host call boundaries into static Kotlin code. The generated `<Name>Component` implements `AotComponentFactory` and connects directly to the direct-bound `Session`. Exports and world-local host imports access `LinearMemory` directly through `DirectCanonicalAbi` and `AotComponentRuntime`.

Only external library interfaces mapped via `with` bridge into `Linker` through `AotMappedImportBridge`. In release builds of purely synchronous components without mapped libraries, R8 strips `WitWriter`, `WitReader`, `Linker`, `CanonicalAbi`, and `AsyncAbi`.

### Asynchronous and WASI 0.3 Components

`AotComponentCodegen` emits `ComponentBackendFactory` wiring backed by `AotComponentBackend`. Generated code exchanges values through `BackendComponentSession` (implementing `ComponentSession`) using `WitWriter` and `WitReader`.

`AotComponentBackend` implements `AsyncBackendHost` via its private `AotAsyncHost` inner class and delegates to `AsyncAbi` and `Concurrency` in `:runtime-canonical` to execute callback and stackful tasks, `stream`s, `future`s, cooperative threads, and WASI 0.3 hosts. `FuncRef` values passed through fused adapters are dispatched by `RawCallableCoreModule` and `AotComponentBackend.packFuncRef`.

`AsyncBackendHost` is intentionally retained as the test seam allowing `:runtime-canonical` unit tests to exercise `AsyncAbi` without depending on `:runtime-aot`, and without exposing internal host methods on `AotComponentBackend`. Following the Phase 5 re-evaluation of [ADR-0025](../../adr/0025-async-aot-wire-layer-r8-stripping.md) (Japanese), wire-layer R8 stripping remains declined for async and WASI 0.3 components; see [adr-0027-phase5-evaluation.md](../../notes/adr-0027-phase5-evaluation.md) (Japanese) for current DEX measurements.

## 6. Verification with the Recorded Wasmtime Oracle

Replacing the removed `rust-bridge` live differential tests, the standalone Rust crate `oracle/` invokes Wasmtime 48 LTS's `Val` API directly against declarative scenarios in `oracle/scenarios/` and writes committed golden outputs to `oracle/golden/`.

`RecordedWasmtimeOracleTest` runs the same scenarios on the `AOT` backend and compares against the golden files. Regular PR test runs need no native shared library, FFM preview flags, or Rust builds; the CI `oracle` job regenerates and checks `git diff` whenever oracle sources, scenarios, or fixtures change.
