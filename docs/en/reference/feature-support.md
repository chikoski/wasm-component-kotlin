# Feature Support Matrix

> [日本語](../../reference/feature-support.md)

Backend-by-backend support for WIT, Canonical ABI, and Component Model features.

## 1. WIT Types and Functions

| Category | Feature | AOT (default) / CHICORY | Wasmtime (generic / typed) | Notes |
| :--- | :--- | :--- | :--- | :--- |
| Primitives | `bool`, `s8`–`s64`, `u8`–`u64`, `f32`, `f64`, `char`, `string` | Supported | Supported | Strings support UTF-8 / UTF-16 / Latin1+UTF-16. NaNs are canonicalized ([ADR-0007](../../adr/0007-canonical-abi-validation.md), Japanese) |
| Composites | `record`, `variant`, `enum`, `flags` (≤32), `tuple`, `list<T>`, `option<T>`, `result<T, E>` | Supported | Supported | Nested `option<option<T>>` supported |
| Flags | `flags` with 33+ flags | — | — | Rejected by `wasm-tools` 1.258 per spec |
| Maps | `map<K, V>` | Supported | Supported | Maps to `Map<K, V>` in Kotlin; keys limited to 11 primitive types, values cannot contain handles ([#71](https://github.com/chikoski/wasm-component-kotlin/issues/71), [ADR-0026](../../adr/0026-map-type-support.md), Japanese) |
| Functions & interfaces | Top-level functions, imported/exported interfaces, colliding short names (`example:http/types` and `example:fs/types`) | Supported | Supported | Keyed by fully qualified name ([ADR-0011](../../adr/0011-qualified-interface-keys.md), Japanese) |
| Functions & interfaces | Mixing multiple versions of the same package (`@0.2.0` and `@0.3.0`) in one generation run | Unsupported | Unsupported | Errors because Kotlin package names omit versions |
| ABI | >16 flat params / ≥2 flat results (via memory), `cabi_realloc`, `post-return` | Supported | Supported | |

## 2. Resources (`resource`)

| Feature | AOT (default) / CHICORY | Wasmtime (generic / typed) | Notes |
| :--- | :--- | :--- | :--- |
| Component-defined `resource` (exported `constructor` / `method` / `static` / `drop`, `own` / `borrow`) | Supported | Supported | Returned `own` handles are removed from the component's table ([#31](https://github.com/chikoski/wasm-component-kotlin/issues/31)) |
| Host-defined `resource` (imported `own` / `borrow`, `close()` on drop) | Supported | Supported | [ADR-0008](../../adr/0008-host-defined-resources.md) (Japanese). Wasmtime approximates host `borrow` with a temporary owned handle |
| Guest passing a component-defined `resource` as `own` / `borrow` to a host import | Unsupported | Supported | |

## 3. Composed Components, Async, WASI, and Limits

| Feature | AOT (default) / CHICORY | Wasmtime | Notes |
| :--- | :--- | :--- | :--- |
| Composing sub-components with separate memories (string/`list` transcode, `trap`) | Supported | Supported | Supports 12 string transcoders ([#47](https://github.com/chikoski/wasm-component-kotlin/issues/47), [ADR-0013](../../adr/0013-multi-memory-adapters.md), Japanese) |
| Passing `resource`s between composed sub-components (`resource.transfer-own`, etc.) | Supported | Supported | Supports fused adapter `resource-transfer-own`, `resource-transfer-borrow`, `enter-sync-call`, `exit-sync-call`, and shared table adaptation ([#16](https://github.com/chikoski/wasm-component-kotlin/issues/16), [#70](https://github.com/chikoski/wasm-component-kotlin/issues/70)) |
| Component Model Async (`async func`, `future<T>`, `stream<T>`, `error-context`, callback & stackful forms, cooperative threading built-ins) | Supported | Not planned ([ADR-0005](../../adr/0005-async-and-wasi03-chicory-only.md), Japanese) | Per [ADR-0018](../../adr/0018-async-abi-on-chicory.md), [ADR-0019](../../adr/0019-suspending-async-boundary.md), and [ADR-0023](../../adr/0023-custom-wasm-compiler-and-static-jvm-backend.md) Phase 3 (Japanese), Chicory and AOT share `AsyncAbi` in `:runtime-canonical`. Async exports and imports become `suspend fun` with concurrency and cancellation. `stream` and `future` are supported at top level and nested in records/tuples when elements do not themselves contain resource/stream/future |
| WASI 0.3 host implementation | Supported | Not planned ([ADR-0005](../../adr/0005-async-and-wasi03-chicory-only.md), Japanese) | `runtime-wasi` provides `wasi:random@0.3.0`, `wasi:clocks@0.3.0`, `wasi:cli@0.3.0`, and `wasi:filesystem@0.3.0`. The unstable `wasi:clocks/timezone@0.3.0` interface (`@unstable(feature = clocks-timezone)`) is omitted by default and requires explicit opt-in via `Wasi03.Builder.includeUnstableTimezone = true`, `Linker.addWasiClocks(timezone = ...)`, or `Linker.addWasiTimezone`. `wasi:http` ([#117](https://github.com/chikoski/wasm-component-kotlin/issues/117)) and `wasi:sockets` ([#118](https://github.com/chikoski/wasm-component-kotlin/issues/118)) are split out as P2 ([ADR-0022](../../adr/0022-wasi03-scope-and-host-configuration.md), [ADR-0034](../../adr/0034-wasi-clocks-timezone-unstable-and-wit-sync.md), Japanese) |
| Execution time / memory limits and forced interruption | Unsupported | Unsupported | [#77](https://github.com/chikoski/wasm-component-kotlin/issues/77). Assumes trusted components |
| Core Wasm Fixed-Width SIMD128 | Supported | — | All 236 instructions implemented with 2-`long` representation and stateless R8-tree-shakeable helpers while preserving Android API 26 compatibility ([#326](https://github.com/chikoski/wasm-component-kotlin/issues/326), [ADR-0029](../../adr/0029-core-wasm-simd128-and-relaxed-simd-aot-design.md), Japanese) |
| Core Wasm 3.0 Relaxed SIMD | Supported | — | All 20 instructions implemented: 16 match the WebAssembly 3.0 Deterministic Profile, and the 4 FMA ops use single-rounding `Math.fma` (Full Profile, consistent across JVM and Android API 33+) isolated in `:runtime-aot-relaxed-simd`, requiring Android `minSdk` 33+ at build time only when Relaxed SIMD is used ([#345](https://github.com/chikoski/wasm-component-kotlin/issues/345), [ADR-0028](../../adr/0028-relaxed-simd-android-api-33-requirement.md), [ADR-0029](../../adr/0029-core-wasm-simd128-and-relaxed-simd-aot-design.md), Japanese) |
| Core Wasm 3.0 Extended Constant Expressions | Supported | — | `CoreWasmParser` and `AotModuleClassEmitter` support `i32`/`i64` `{add,sub,mul}` and `global.get` of earlier module-defined immutable globals across global, element, and data constant expressions. `decomposer` enables `WasmFeatures::EXTENDED_CONST` for arithmetic constant expressions; `global.get` of locally defined globals remains gated behind `WasmFeatures::GC` in `wasmparser` 0.254 ([#339](https://github.com/chikoski/wasm-component-kotlin/issues/339)) |

## 4. Official Conformance Test Suite

The official Component Model conformance suites `values/`, `resources/`, and `async/` are mirrored in `conformance/component-model/` and run via `AotConformanceTest` and `AotPhase2ConformanceTest` ([ADR-0017](../../adr/0017-component-model-conformance-suite.md), Japanese; [#30](https://github.com/chikoski/wasm-component-kotlin/issues/30), [#188](https://github.com/chikoski/wasm-component-kotlin/issues/188), [#315](https://github.com/chikoski/wasm-component-kotlin/issues/315)).

On `AotConformanceTest`, `values/` and `resources/` pass 190 of 192 commands, and `async/` passes 481 of 514 commands (counting each file listed in the spec's `nyi.txt` as 1 entry). The remaining 30 entries hit `wasmtime-environ` 48's constraint of trapping on re-entry into the same or ancestor instance, and are recorded in `conformance/skip-aot.txt`. Support for `map<K, V>` is implemented under [#71](https://github.com/chikoski/wasm-component-kotlin/issues/71) and [ADR-0026](../../adr/0026-map-type-support.md) (Japanese).

For Core Wasm, `conformance/core-wasm/spec/` mirrors 260 `.wast` files from WebAssembly 3.0 spec commit `7296ef2a` (97 core root files, 8 `bulk-memory/`, 41 `multi-memory/`, 59 `simd/`, 7 `relaxed-simd/`, 5 `exceptions/`, 26 `memory64/`, and 17 `gc/` files) executed by `CoreWasmConformanceTest`. All `multi-memory/`, `simd/`, and `relaxed-simd/` suites pass with zero `skip.txt` entries. Unimplemented 3.0 features (Tail Call, Exception Handling, Memory64, Function References, and GC) are grouped in `conformance/core-wasm/skip.txt` by tracking issue, and Custom Annotations is treated as out of scope because it is a text-format-only specification.
