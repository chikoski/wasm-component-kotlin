# Build Pipeline

> [日本語](../../explanation/build-pipeline.md)

This document explains build artifacts and execution order for both the Gradle plugin and the CLI.

## 1. Artifacts and When They Are Used

| Artifact | Producer | When Used | Consumer |
| :--- | :--- | :--- | :--- |
| `wit.json` (WIT AST) | `decomposer` / `wasm-tools component wit --json` | Build time | Kotlin code generator, typed bridge generator |
| `plan.json`, `coreN.wasm` | `decomposer` | Build time, `CHICORY` runtime | `AotComponentCompiler`, `CoreModuleCompiler`, `ChicoryComponent` |
| Static JVM classes, `.data` | `AotComponentCompiler` (default `AOT`) | Runtime | `runtime-aot`, generated `<Name>Component` |
| Machine classes (`.class`), `.meta` | `CoreModuleCompiler` (`CHICORY`) | Runtime | `ChicoryComponent` |
| Generated Kotlin code | `generator` / `ComponentCodegen` | Build time (compile) | Kotlin compiler |
| `rust-bridge` (generic `cdylib`) | `cargo build --manifest-path rust-bridge/Cargo.toml` | Runtime | `runtime-wasmtime` |
| Typed bridge crate and `cdylib` | `wasm2kt bridge` (`TypedBridge` + `cargo build`) | Runtime | `runtime-wasmtime` |

---

## 2. Gradle Plugin

```mermaid
flowchart LR
    wasm[".wasm"] --> D["wasm2ktDecompose&lt;Cap&gt;<br/>Run decomposer (wasm) on Chicory"]
    D --> dec["decomposed/<br/>plan.json, wit.json, coreN.wasm"]
    dec --> V["wasm2ktCheck&lt;Cap&gt;<br/>PlanCheck"]
    dec --> C["wasm2ktCompile&lt;Cap&gt;<br/>CoreModuleCompiler or AotComponentCompiler"]
    dec --> G["wasm2ktGenerate&lt;Cap&gt;<br/>ComponentCodegen or AotComponentCodegen"]
    V -.-> C
    V -.-> G
    C --> jar["wasm2kt-&lt;name&gt;.jar<br/>Chicory: machine classes, .meta, plan.json<br/>AOT: classes, .data"]
    G --> kt["Generated Kotlin<br/>bindings + &lt;Cap&gt;Component"]
    lib["Dependency jar<br/>manifests (ADR-0014)"] --> G
    kt --> K["compileKotlin"]
    jar --> K
    K --> app["App"]
```

* `Wasm2KtDecomposeTask`, `Wasm2KtCheckTask`, `Wasm2KtCompileTask`, `Wasm2KtGenerateTask`, `Wasm2KtWarningsTask`
* Worker classloader isolation
* Source set and variant registration
* Dependency jar attachment
* Bundled WebAssembly decomposer

The tasks above are registered per component. Because unsupported-feature and async checks live in `Wasm2KtCheckTask`, switching backends shares the cached decomposition output. `Wasm2KtWarningsTask` replays warnings even when upstream tasks are restored from cache. `tooling` resolves via the `wasm2ktTooling` configuration and executes inside isolated Gradle Worker classloaders ([ADR-0004](../../adr/0004-isolated-tooling-classloader.md), Japanese). Generated Kotlin sources are registered in the `main` source set on Kotlin/JVM or `variant.sources.java` per variant on Android. The compiled jar is added to `implementation` and dexed like any other library on Android. Because `decomposer` is bundled in `tooling` as WebAssembly, consumers do not need Rust or `wasm-tools`.

---

## 3. CLI (Wasmtime Generic Bridge)

```mermaid
flowchart LR
    in[".wit / .wasm"] --> WT["wasm-tools component wit --json"]
    WT --> GEN["wasm2kt generate"]
    GEN --> kt["Generated Kotlin"]
    kt --> K["Consumer build"]
    RB["cargo build --release<br/>in rust-bridge/"] --> so["libwasm2kt_wasmtime_bridge"]
    K --> run["Runtime"]
    so --> run
    w[".wasm / .cwasm"] --> run
```

* `rust-bridge` is built once with `cargo build --release`, independently of code generation, and is shared by all components.
* At runtime, `BridgeLibrary` loads the shared library and instantiates the `.wasm` passed to `openSession(wasmPath)` (or `.cwasm` passed to `openPrecompiledSession`).

---

## 4. CLI (Wasmtime Typed Bridge)

Typed bridge build flow per [ADR-0016](../../adr/0016-typed-bridge-from-wit-json.md) (Japanese):

```mermaid
flowchart LR
    in[".wasm / .wit (per component)"] --> WT["wasm-tools component wit --json"]
    WT --> GEN["wasm2kt generate --bridge-id &lt;id&gt;"]
    WT --> BR["wasm2kt bridge --component &lt;id&gt;=&lt;path&gt;<br/>--build --resources-output &lt;dir&gt;"]
    GEN --> kt["Generated Kotlin"]
    BR --> res["META-INF/wasm2kt/native/&lt;platform&gt;/<br/>libwasm2kt_wasmtime_bridge"]
    kt --> K["Consumer build"]
    res --> K
```

* **One bridge per process**: Because only one Wasmtime library is loaded per process, pass every component your project uses to a single `wasm2kt bridge` invocation to produce one crate and shared library.
* **Independent Kotlin and Rust generation**: The two sides are linked solely by component ID (`--bridge-id` and `--component <id>=...`) and function names; neither reads the other's output.
* **Loading from the classpath ([#65](https://github.com/chikoski/wasm-component-kotlin/issues/65))**: Adding the `--resources-output` directory to a jar or classpath lets `BridgeLibrary` extract and load the library matching the host platform (`linux-x86_64`, `macos-aarch64`, `windows-x86_64`, etc.).
* **Cargo cache**: Passing a shared `--target-dir` skips recompiling Wasmtime crates on subsequent builds.
