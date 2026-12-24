# Choosing a Backend

> [日本語](../../guides/choosing-a-backend.md)

> [!NOTE]
> Under [ADR-0027](../../adr/0027-aot-only-recorded-oracle-and-self-hosted-decomposer.md) Phase 3, `rust-bridge`, `:runtime-wasmtime`, `:runtime-chicory`, `Wasm2KtBackend.CHICORY`, and `wasm2kt bridge` have been removed. `AOT` is now the only supported backend.

`wasm2kt` supports the pure-JVM `AOT` and `CHICORY` backends as well as Wasmtime's generic and typed bridges under the same generated world DSL. The Gradle plugin defaults to `AOT`, and you can switch to `CHICORY` via opt-out configuration.
Choose the backend that fits your target runtime, build-time tool requirements, and component characteristics.

## Comparison

| Item | AOT & CHICORY (Gradle Plugin) | Wasmtime (Generic Bridge) | Wasmtime (Typed Bridge) |
| :--- | :--- | :--- | :--- |
| **Execution model** | Default `AOT` compiles directly to static JVM bytecode; opt-out `CHICORY` compiles via Chicory; both run on pure JVM | Runs `.wasm` (or `.cwasm`) natively on Wasmtime at runtime; values pass through `Val` | Runs natively on Wasmtime at runtime; values pass directly via generated Rust types |
| **Target environment** | Android (`minSdk 26+`), JVM 17+ | Desktop / server JVM (JDK 21+) | Desktop / server JVM (JDK 21+) |
| **Build-time requirements** | JDK 21 only (no `cargo` or `wasm-tools`) | `cargo` (once), `wasm-tools` | `cargo` (when components change), `wasm-tools` |
| **Native libraries** | None (`.jar` / `.dex` only) | One shared library | One project-specific shared library |
| **Small call (`add(s32, s32)`)** | JVM ~0.2 µs / ART ~2–6 µs | JVM ~0.5–1.0 µs | JVM ~0.7–0.9 µs |
| **64 KiB `list<u8>` round trip** | JVM ~12–27 µs / ART ~0.3 ms | JVM ~3.4–5.7 ms | JVM ~29 µs |
| **Compute (small functions)** | ~1.1–3x Wasmtime | Baseline (1x) | Baseline (1x) |
| **Large wasm functions** | Automatically split at 7,500-byte targets at build time; functions >64 KB fall back to interpreter; methods >8,000 bytes after splitting need a HotSpot flag | Unaffected | Unaffected |
| **async / WASI 0.3** | Both async and WASI 0.3 supported ([ADR-0018](../../adr/0018-async-abi-on-chicory.md), [ADR-0022](../../adr/0022-wasi03-scope-and-host-configuration.md), Japanese; see [Feature Support Matrix](../reference/feature-support.md)) | Not planned (maintained as sync reference; [ADR-0005](../../adr/0005-async-and-wasi03-chicory-only.md), Japanese) | Not planned |

Benchmark methodology and breakdowns are in [Performance and Size](../explanation/performance.md).

## Guidelines

### 1. Choose the Gradle Plugin's Default `AOT` (or Opt-Out `CHICORY`) When:

* Running inside an Android app
* Distributing on pure JVM without native artifacts

On Android, you avoid JNI packaging and per-ABI builds, and R8 shrinking works out of the box. For synchronous components, the default `AOT` backend generates direct binding code so unused runtime layers can be stripped by R8 in release builds. Only set `backend.set(Wasm2KtBackend.CHICORY)` when you need a fallback for unsupported Core Wasm features or method splitting of very large functions.

* **Pure JVM distribution**: Runs on JVM 17+ without requiring JDK 21 FFM flags or native libraries at runtime.
* **No Rust or `wasm-tools` in the build**: The decomposer is bundled inside the plugin as WebAssembly.

If a component contains wasm functions larger than 64 KB or leaves dispatch methods over 8,000 bytes after automatic splitting, interpreter fallback or HotSpot JIT limits may slow execution. See [Troubleshooting](troubleshooting.md) and [ADR-0021](../../adr/0021-split-large-chicory-methods.md) (Japanese).

### 2. Choose Wasmtime (Generic Bridge) When:

* **Heavy compute on server / desktop JVM (JDK 21+)**: Wasmtime's native JIT (Cranelift) compiles functions regardless of size.
* **Loading arbitrary `.wasm` files at runtime**: Build `rust-bridge` once and run any component without rebuilding the bridge.

### 3. Choose Wasmtime (Typed Bridge) When:

* **Using Wasmtime while transferring large `list<u8>` or composite payloads**: The generic bridge converts `list<u8>` element-by-element to `Val::U8` (several ms for 64 KiB). A typed bridge (`wasm2kt bridge`, [ADR-0016](../../adr/0016-typed-bridge-from-wit-json.md), Japanese) copies `Vec<u8>` in bulk in tens of microseconds.
