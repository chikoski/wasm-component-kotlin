# Performance and Size Measurements

> [日本語](../../explanation/performance.md)

This document collects per-call timings, initial instantiation times, and binary (APK / DEX) sizes for the Chicory backend (JVM / Android ART), custom AOT backend (JVM / Android ART), and Wasmtime backend (generic / typed bridges).

## 1. Highlights (Binary Wire Boundary + Typed Bridge Baseline)

Key figures after moving the generated-code boundary to the binary format (`WitWriter` / `WitReader`, [ADR-0015](../../adr/0015-binary-value-boundary.md), Japanese) and adding the Wasmtime typed bridge ([ADR-0016](../../adr/0016-typed-bridge-from-wit-json.md), Japanese):

* **Small call (`add(s32, s32) -> s32`)**:
  * Chicory AOT (JVM): ~**0.19–0.31 µs**
  * Chicory AOT (ART emulator): ~**2.3–5.8 µs**
  * Wasmtime (JVM, FFM / JNI): ~**0.48–1.05 µs**
* **64 KiB `list<u8>` round trip (`echo-bytes`)**:
  * Chicory AOT (JVM): ~**12–27 µs**
  * Wasmtime typed bridge (JVM): ~**28–29 µs**
  * Wasmtime generic bridge (JVM): ~**3.4–5.7 ms** (due to per-element `Val::U8` conversion)
  * Chicory AOT (ART emulator): ~**0.26–0.38 ms**
* **Compute**:
  * Small-function loops (`lcg-sum`) are nearly equal between Chicory AOT and Wasmtime (~1.1x; ~168x faster than interpreter).
  * For large wasm functions, build-time `JvmMethodSplitter` splits methods targeting 7,500 bytes ([ADR-0021](../../adr/0021-split-large-chicory-methods.md), Japanese).
  * Methods remaining above 8,000 bytes (e.g., dispatchers) improve with `-XX:-DontCompileHugeMethods` on desktop JVM; functions over 64 KB fall back to the Chicory interpreter.
* **First `openSession`**:
  * ART: 57 ms (minimal component) to 239 ms (1.2 MB component). Subsequent calls: 0.2–10 ms.
* **Android APK size (release, R8)**:
  * Runtime + 2 sample components: **+181 KB**; 1.2 MB `heavy` component: **+920 KB**.

---

## 2. Environment and Methodology

| Item | Details |
| :--- | :--- |
| JVM | GitHub Actions `ubuntu-latest` (2 vCPU), Temurin 21.0.13. Median of 5 × 0.7 s runs after 2 s warmup |
| ART | Android 14 (API 34, x86_64) emulator on the same runner (KVM, 4 cores), Jetpack Microbenchmark 1.3.4, non-debuggable release test APK |
| Components | `arithmetic` (minimal), `types` (strings, bytes, records), `heavy` (Rust `std` + `regex` + `serde_json`, 1.19 MB, [`fixtures/src/heavy`](../../../fixtures/src/heavy)) |
| Cold start | Median of 9 runs measuring `openSession` + first call in a fresh process |

> ART numbers come from an emulator, not physical hardware. Absolute timings vary by ~30–70% across GitHub Actions runners due to CPU variance; compare values within the same table.

---

## 3. Call and Payload Transfer Times

### 3.1 Binary Wire Boundary (JVM and ART)

Measurements taken on GitHub Actions CI prior to the `#58` optimizations. Before/after comparisons appear later in this section.

| Call | Chicory AOT (JVM) | Wasmtime Generic FFM (JVM) | Chicory AOT (ART) |
| :--- | ---: | ---: | ---: |
| `add(s32, s32)` (direct core) | 50 ns | — | 43–49 ns |
| `add(s32, s32)` (`ComponentBackend.invoke`) | 153 ns | — | 0.86–1.9 µs |
| `add(s32, s32)` (generated DSL) | **186 ns** | **705 ns** (JNI: 479 ns) | **2.3–5.8 µs** |
| `echo-name` (5-char string) | 1.5 µs | 0.97 µs | 8.3–29 µs |
| `echo-bytes` (16 B) | 0.76 µs | 1.4 µs | 3.9–4.8 µs |
| `echo-bytes` (1 KiB) | 0.99 µs | 29 µs | 6.1–9.2 µs |
| `echo-bytes` (64 KiB) | **12.4 µs** | **3.4 ms** | **0.26–0.38 ms** |
| `echo-blob` (record with 1 KiB) | 4.1 µs | 30 µs | 21–43 µs |
| `sort-bytes` (64 KiB) | 4.9 ms | 2.3 ms | 25–27 ms |
| `json-roundtrip` (13 KiB string) | 752 µs | 119 µs | 4.2–4.5 ms |

64 KiB `echo-bytes` (JVM Chicory AOT: 12.4 µs) breaks down into 5.3 µs for generated `WitWriter` / `WitReader` conversion and 6.9 µs for `ComponentBackend.invoke` (lower/lift and wasm execution).

At that point, passing the 5-char string `echo-name` took longer than 16 B `echo-bytes` (JVM: 1.5 µs vs. 0.76 µs; ART: 8.3–29 µs vs. 3.9–4.8 µs).

Investigation and before/after comparisons were run on a local ARM64 Android 16 emulator with a non-debuggable release test APK. Traces revealed repeated `CanonicalAbi` layout computations and `Intrinsics.areEqual` chains for `option<string>` inside `echo-name` alongside `WitWriter.string` and `Utf8.isValid`: `echoName5_aot_dsl` hit `Intrinsics.areEqual` 430 times, `WitType$Str.equals` 221 times, `WitType$Variant.equals` 169 times, `WitType$Tuple.equals` 39 times, `Arrays$ArrayItr.hasNext` 51 times, and `Integer.valueOf` 44 times.

In response, `runtime-chicory` boundary handling was optimized: alignment, size, and flattened representations on `WitType`, as well as argument types and flat counts on `FuncType`, are lazily cached per instance. `Lowerer` and `Lifter` cut temporary `MutableList<Long>`, `LongArray`, `Pair`, and `Triple` allocations on variant and list paths (though `storeString` still boxes `Long` because `WitReader.region` is non-inline). `ChicoryComponentInstance` caches `ExportFunction`, `CanonOptions`, `Memory`, `cabi_realloc`, and `post_return` at `resolve` time, and resource-tracking collections inside `Context` are allocated lazily only when handles are passed.

On the same Android 16 ARM64 emulator:

| Metric | `echoName5_aot_dsl` before | `echoName5_aot_dsl` after | `echoBytes16_aot_dsl` before | `echoBytes16_aot_dsl` after |
| :--- | ---: | ---: | ---: | ---: |
| Min | 8,309 ns | 770.71 ns | 5,170 ns | 721.58 ns |
| Median | 11,331.95 ns | 846.18 ns | 6,899.99 ns | 794.56 ns |
| Allocations | 113.0 | 26.0 | 61.0 | 25.0 |
| Method entries | 2,915 | 1,229 | 1,877 | 1,147 |

After the change, the gap between `echoName5_aot_dsl` and `echoBytes16_aot_dsl` dropped to 49.13 ns (min) and 1 allocation, eliminating the extra string overhead targeted by `#58`. Note that these figures come from an emulator; physical-device measurements and updating the CI table in 3.1 are handled separately.

Post-change `echo` benchmarks were also run on an Apple Silicon Host JVM (OpenJDK 21, macOS). `chicory-aot/dsl` recorded `echo-name` 355 ns, `echo-bytes` 16 B 328 ns, 1 KiB 354 ns, 64 KiB 7.17 µs, and `echo-blob` 1 KiB record 713 ns. On the same machine, `echo-name` took 638 ns on `wasmtime-jni/dsl` and 853 ns on `wasmtime-ffm/dsl`. No pre-change Apple Silicon baseline was collected, so these serve only as same-machine reference values.

Separately, `Transcoder` (used only for multi-memory component composition, not `echo-name`) replaced `CharsetDecoder` UTF-8 validation and intermediate UTF-16→UTF-8 `String` allocations with `Utf8.isValid` and `Utf8.isValidUtf16`, writing UTF-8 bytes directly into memory (`readUtf16` still allocates `CharArray` / `ByteArrayOutputStream`). ART re-measurement after that change has not yet been performed.

### 3.2 Wasmtime Generic Bridge vs. Typed Bridge (JVM)

Comparing the generic and typed paths ([ADR-0016](../../adr/0016-typed-bridge-from-wit-json.md), Japanese) on the same runner (AMD EPYC 7763) against the same bridge library:

| Call | Generic FFM | Typed FFM | Generic JNI | Typed JNI | Chicory AOT (ref) |
| :--- | ---: | ---: | ---: | ---: | ---: |
| `add(s32, s32)` | 1.05 µs | 872 ns | 837 ns | 654 ns | 313 ns |
| `echo-name` (5 chars) | 1.47 µs | 1.21 µs | 1.33 µs | 1.07 µs | — |
| `echo-bytes` (16 B) | 2.28 µs | 1.18 µs | 2.14 µs | 1.02 µs | 1.33 µs |
| `echo-bytes` (1 KiB) | 57 µs | **1.6 µs** | 58 µs | 1.5 µs | 1.6 µs |
| `echo-bytes` (64 KiB) | 5.72 ms | **28.8 µs** | 5.74 ms | 28.3 µs | 27.4 µs |
| `echo-blob` (record, 1 KiB) | 61 µs | 2.35 µs | 61 µs | 2.19 µs | 6.8 µs |
| `sort-bytes` (64 KiB) | 4.84 ms | **1.27 ms** | — | — | 8.9 ms |
| `json-roundtrip` (13 KiB) | 218 µs | 217 µs | — | — | 1.2 ms |
| `regex-count` (14 KiB) | 106 µs | 106 µs | — | — | — |

---

## 4. Compute Performance and Large Wasm Functions (`heavy`)

| Call | Chicory AOT (JVM) | Chicory AOT (`-XX:-DontCompileHugeMethods`) | Chicory Interpreter (JVM) | Wasmtime FFM | Chicory AOT (ART) |
| :--- | ---: | ---: | ---: | ---: | ---: |
| `lcg-sum` (1M integer iterations) | 593 µs | 611 µs | 99.7 ms | 513 µs | 5.6 ms |
| `json-roundtrip` (13 KiB) | 752–914 µs | 937 µs | 51.3 ms | 119–306 µs | 4.2–6.3 ms |
| `regex-count` (16 B, mostly compile) | 1.2 ms | 1.7 ms | 5.8 ms | 20 µs | 2.0 ms |
| `regex-count` (14 KiB) | 3.7 ms | **1.1 ms** | 16.7 ms | 70 µs | 16.4 ms |

* Table above is the baseline before `JvmMethodSplitter`.
* Before splitting, 13 methods (including `regex-count` paths) exceeded 8,000 JVM bytecode bytes and were skipped by HotSpot under default `-XX:+DontCompileHugeMethods`. Passing `-XX:-DontCompileHugeMethods` cut 14 KiB `regex-count` from 3.7 ms to 1.1 ms.

### 4.1 After Method Splitting and ART Limit Mitigation

Build-time `JvmMethodSplitter` automatically splits methods larger than 7,500 bytes. In `heavy`, 13 methods were split, leaving 1 method above HotSpot's limit (max 8,121 bytes) and 0 methods above ART's 16,383 DEX code-unit limit ([ADR-0021](../../adr/0021-split-large-chicory-methods.md), Japanese).

In `png-glitch-component.wasm` from `samples/android-glitch-camera`, 31 methods per core module exceeded HotSpot's 8,000-byte limit before splitting, and `dex2oat64` skipped 4 `func_*` methods on `nonMinifiedRelease` builds on `emulator-5554`. After splitting 34 methods in core module 0, every `func_*` method fit within 6,724 DEX code units. Dispatch method `call_dispatch_0` is excluded by name filter and stays at 15,377 JVM bytes / 13,440 DEX code units, producing 0 `dex2oat64` limit-exceeded logs on both `app-nonMinifiedRelease` and R8 `app-release`.

Per-frame timings using the `cyber_sort` preset at 960×540, `PngFilterOption.NONE`, 10 warmup runs, 20 measured runs (desktop OpenJDK 21; Android `nonMinifiedRelease` on `emulator-5554`):

| Environment and Mode | Median Before | Median After | Mean Before | Mean After |
| :--- | ---: | ---: | ---: | ---: |
| Host JVM default | 198.27 ms | 10.50 ms | 195.75 ms | 10.57 ms |
| Host JVM huge-method limit disabled | 19.71 ms | 10.99 ms | 19.48 ms | 11.02 ms |
| Android ART AOT max optimization | 558.92 ms | 334.01 ms | 569.87 ms | 335.11 ms |
| Android ART verify + JIT | 528.24 ms | 337.19 ms | 544.23 ms | 348.75 ms |

On Host JVM default settings, latency dropped from 198.27 ms to 10.50 ms without needing `-XX:-DontCompileHugeMethods`. On Android ART, eliminating the 4 interpreter fallbacks cut latency from 558.92 ms to 334.01 ms.

Note that `debuggable` `debug` builds stay in `dexopt` `verify` state even after `cmd package compile -m everything`, measuring 1,148.60–1,173.16 ms on the same emulator. Always benchmark Android with a non-`debuggable` build.

---

## 5. Initial Instantiation

| Item | Chicory AOT (JVM) | Wasmtime FFM (JVM) | Chicory AOT (ART) |
| :--- | ---: | ---: | ---: |
| `arithmetic`: first `openSession` | 147–205 ms | 244 ms | 57 ms |
| `arithmetic`: second `openSession` | 0.2 ms | 2.2 ms | 0.2 ms |
| `heavy`: first `openSession` | 276–373 ms | 853–1144 ms | 239 ms |
| `heavy`: second `openSession` | 1.9 ms | 904 ms | 9.8 ms |

* On Chicory, only the first call loads machine classes and parses `.meta` / `plan.json`; subsequent calls only allocate an instance.
* Wasmtime's `openSession` compiles `.wasm` on every call (skip with `precompileComponent` + `openPrecompiledSession`).

---

## 6. Size

### 6.1 Build-Time Outputs (Chicory AOT)

| Component | `.wasm` | Functions | Interpreted | Machine Classes | `.meta` | Build Time |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: |
| `arithmetic` | 0.4 KB | 4 | 0 | 43 KB | 0.1 KB | — |
| `types` | 19 KB | 70 | 0 | 83 KB | 1.6 KB | 0.3 s |
| `heavy` | 1.19 MB | 1,012 | 1 | 1.33 MB | 432 KB | 1.6 s |

### 6.2 Android APK Size (release, R8)

| App Configuration | APK Size | Delta |
| :--- | ---: | ---: |
| No component (empty Activity) | 24.6 KB | — |
| `samples/android` (`roundtrip` + `counter`) | 205 KB | **+181 KB** |
| `heavy` only | 944 KB | **+920 KB** |

`samples/android` DEX breakdown (333 KB after R8): Chicory (runtime + wasm) 147 KB, Kotlin stdlib 68 KB, `kotlinx.serialization` (for `plan.json`) 59 KB, `wasm2kt` runtime 44 KB, generated code 11 KB.

---

## 7. Same-Commit Comparison: Chicory vs. AOT Backend

For `#186`, `CHICORY` and `AOT` were measured on the same commit. In [ADR-0023](../../adr/0023-custom-wasm-compiler-and-static-jvm-backend.md) (Japanese) Phase 1, calls still traversed the `ComponentBackend` binary wire boundary, so this section focuses on R8 shrinking, ART AOT compilation, cold start, and Core Wasm execution.

### 7.1 Environment and Targets

Desktop measurements used OpenJDK 21.0.13 on Apple Silicon macOS. Build statistics recorded generation time and output sizes for `arithmetic`, `types`, and `heavy`.

Android release size comparisons used `compileSdk 35`, `minSdk 26`, `JavaVersion.VERSION_17`, `isMinifyEnabled = true`, and `proguard-android-optimize.txt` across `samples` (`roundtrip` + `counter`), standalone `heavy.wasm`, and `1.8 MiB` `png-glitch-component.wasm`, building pure `CHICORY` and pure `AOT` APKs separately.

ART runtime and `dex2oat64` checks used local ARM64 Android 16 emulator `Medium_Phone_API_36.1` with non-`debuggable` release test APKs and R8-shrunk release APKs compiled via `adb shell cmd package compile -m speed -f`.

### 7.2 Build Outputs and R8 APK Sizes

Host JVM build output differences:

| Component | Functions | Interpreted | Split / Helper Methods | Total Class Size | Meta / Data Size | Build Time |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: |
| `arithmetic` Chicory | 4 | 0 | — | 42,999 B | `.meta` 70 B | 1,452 ms |
| `arithmetic` AOT | 4 | 0 | 0 / 0 | 1,755 B | `.data` 0 B | 35 ms |
| `types` Chicory | 70 | 0 | — | 83,062 B | `.meta` 1,562 B | 97 ms |
| `types` AOT | 70 | 0 | 1 / 2 | 65,492 B | `.data` 640 B | 107 ms |
| `heavy` Chicory | 1,012 | 1 | — | 1,349,649 B | `.meta` 432,255 B | 1,774 ms |
| `heavy` AOT | 1,012 | 0 | 46 / 185 | 3,044,102 B | `.data` 369,924 B | 877 ms |

For large components like `heavy`, raw `.class` size is larger under `AOT` (`3.04 MB`) because all Core Wasm functions are statically split and emitted as bytecode, leaving 0 interpreted functions and 0 8,000-byte warnings while cutting compile time from `1,774 ms` to `877 ms`.

After Android R8 shrinking removes `runtime-chicory`, `kotlinx.serialization`, `.meta`, and `plan.json`, the comparison reverses:

| Config & Backend | Release APK | Uncompressed DEX | DEX Classes | DEX Method IDs | `.meta` + `plan.json` | `.data` | `wasm2ktCompile` | R8 Time | Total Build |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `samples` Chicory | 243,797 B | 488,664 B | 589 | 3,061 | 19,492 B | 0 B | 0.22 s | 9.18 s | 18.85 s |
| `samples` AOT | 55,847 B | 76,468 B | 103 | 618 | 0 B | 24 B | 0.15 s | 3.15 s | 13.53 s |
| `heavy` Chicory | 990,410 B | 1,859,204 B | 580 | 5,059 | 436,851 B | 0 B | 2.08 s | 15.43 s | 26.18 s |
| `heavy` AOT | 805,797 B | 1,359,168 B | 82 | 1,429 | 0 B | 369,924 B | 0.84 s | 13.60 s | 24.10 s |
| `png-glitch` Chicory | 1,524,654 B | 3,209,448 B | 604 | 6,992 | 168,179 B | 0 B | 4.45 s | 25.28 s | 39.07 s |
| `png-glitch` AOT | 1,290,954 B | 2,454,168 B | 122 | 2,144 | 0 B | 125,200 B | 1.42 s | 16.95 s | 29.28 s |

On `samples`, APK shrank from `243,797 B` to `55,847 B` and uncompressed DEX from `488,664 B` to `76,468 B`. On `heavy` and `png-glitch`, DEX class and method ID counts dropped ~70%, reducing both `wasm2ktCompile` and R8 time.

### 7.3 ARM64 `dex2oat64` Ahead-of-Time Compilation

Installing R8 release APKs for `heavy` and `png-glitch` on `emulator-5554` and running `cmd package compile -m speed -f` succeeded with exit code 0 and 0 instruction-limit skips across all 4 APKs.

Under `Chicory`, function index 262 remained an interpreter fallback. Under `AOT`, all functions emitted DEX bytecode; `heavy` `dex2oat` wall time dropped from `1,810 ms` to `652 ms` (`.odex`: `8,199,224 B` → `5,262,696 B`), and `png-glitch` dropped from `1,421 ms` to `1,026 ms` (`.odex`: `13,601,108 B` → `8,611,148 B`).

### 7.4 Initial Instantiation and `.data` Loading Cost

Fresh-process startup medians (9 runs on Host JVM, 5 runs on ARM64 ART):

| Target & Environment | `CHICORY` First Open | `CHICORY` First Total | `AOT` First Open | `AOT` First Total |
| :--- | ---: | ---: | ---: | ---: |
| `arithmetic` Host JVM | 79.34 ms | 93.46 ms | 18.62 ms | 41.55 ms |
| `heavy` Host JVM | 125.69 ms | 155.83 ms | 26.39 ms | 49.94 ms |
| `arithmetic` ARM64 ART | 7.312 ms | 7.613 ms | 0.501 ms | 0.662 ms |
| `heavy` ARM64 ART | 74.184 ms | 75.446 ms | 3.841 ms | 4.357 ms |

`AOT` eliminates runtime `plan.json` parsing, `.meta` loading, and Chicory machine initialization, leaving only static `.data` loading. On ART, `heavy` first total dropped from `75.446 ms` to `4.357 ms`; subsequent `openSession` calls took `0.59 ms` on Host JVM and `0.920 ms` on ART.

### 7.5 Steady-State Execution and NaN Bit Preservation

Steady-state medians on the same Apple Silicon Host JVM:

| Call | `aot/dsl` | `chicory-aot/dsl` | `chicory-interp/dsl` | `wasmtime-ffm/dsl` | `wasmtime-jni/dsl` |
| :--- | ---: | ---: | ---: | ---: | ---: |
| `add(s32, s32)` | 169.3 ns | 181.8 ns | 256.0 ns | 701.3 ns | 622.5 ns |
| `echo-name` 5 chars | 334.4 ns | 442.6 ns | 3.42 µs | 859.8 ns | 788.1 ns |
| `echo-bytes` 16 B | 311.9 ns | 371.6 ns | 3.18 µs | 1.20 µs | 1.13 µs |
| `echo-bytes` 1 KiB | 320.0 ns | 402.3 ns | 3.01 µs | 19.21 µs | 19.01 µs |
| `echo-bytes` 64 KiB | 9.44 µs | 11.93 µs | 14.66 µs | 1.08 ms | 1.08 ms |
| `echo-blob` 1 KiB record | 649.8 ns | 770.9 ns | 6.95 µs | 19.63 µs | 19.53 µs |
| `lcg-sum` 1M | 303.5 µs | 307.9 µs | 62.82 ms | 324.2 µs | 324.0 µs |
| `regex-count` 16 B | 42.0 µs | 132.0 µs | 2.73 ms | 10.6 µs | 10.5 µs |
| `regex-count` 14 KiB | 179.3 µs | 403.2 µs | 8.17 ms | 51.3 µs | 49.1 µs |
| `json-roundtrip` 13 KiB | 366.5 µs | 626.9 µs | 25.66 ms | 106.9 µs | 107.3 µs |
| `sort-bytes` 64 KiB | 582.0 µs | 4.19 ms | 91.35 ms | 1.35 ms | 1.36 ms |

On `png-glitch-component.wasm` (256×256 `Invert`), `CHICORY` vs. `AOT` measured `open+listFilters` `119.15 ms` vs. `32.53 ms`, `processFrame` `2.727 ms` vs. `1.732 ms`, and PNG `glitch` `11.271 ms` vs. `10.410 ms`. `AOT` leads on `sort-bytes` and improves `regex-count`, though Wasmtime remains ~3.6x faster on `regex-count`.

On ARM64 Android 16 emulator `CallBenchmark`, 8 of 32 cases completed before Perfetto trace storage ran out: `add_staticAot_dsl` `263.53 ns`, `add_staticAot_backend` `97.56 ns`, `add_aot_core` `14.72 ns`, `add_interp_dsl` `548.94 ns`, `codecBytes1024_wire` `345.82 ns`, `echoBlob1024_aot_dsl` `2,295.26 ns`, `regexCount16B_staticAot_dsl` `135.24 µs`, and `jsonRoundtrip13KiB_staticAot_dsl` `825.86 µs`. The remaining 24 paired cases were deferred to CI Linux KVM or physical hardware.

`AotComponentInstrumentedTest` on `emulator-5554` verified E2E execution and NaN bit-pattern preservation on ART (including signaling NaNs across `WasmNumerics` `reinterpret`, `LinearMemory` `F32`/`F64` loads/stores, and `intBitsToFloat`/`floatToRawIntBits`). Because CI's `emulator` job runs `x86_64`, ARM64 verification relies on these local measurements.

### 7.6 Constraints and Progression to Phase 2 and Phase 3

Phase 1 of the `AOT` backend had three main constraints:

* No async component support
* Remaining binary wire boundary
* `ByteArray` load/store implementation

Removing the binary boundary for synchronous components completed in Phase 2 (`#187`), and async / WASI 0.3 support completed in Phase 3 (`#188`). `LinearMemory` still implements 4-byte and 8-byte accesses via byte shifts on `ByteArray` for Android API 26 compatibility; alternative representations remain future work.

---

## 8. Phase 2 Direct-Bound AOT Measurements

`#187` introduced static Canonical ABI wiring that calls generated Core Wasm functions directly from the World DSL, bypassing `WitWriter`, `WitReader`, and `ComponentBackend.invoke` via `DirectCanonicalAbi`.

### 8.1 Host JVM Steady-State Comparison (Phase 2 vs. Phase 1)

Measured on Apple Silicon macOS with OpenJDK 21.0.13:

| Call | `aot/dsl` | `aot-p1/dsl` | `chicory-aot/dsl` | `chicory-interp/dsl` | `wasmtime-ffm/dsl` | `wasmtime-jni/dsl` |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: |
| `add(s32, s32)` | 14.8 ns | 183.5 ns | 196.7 ns | 270.2 ns | 736.6 ns | 660.8 ns |
| `echo-name` 5 chars | 77.9 ns | 339.7 ns | 453.6 ns | 4.15 µs | 895.4 ns | 820.1 ns |
| `echo-bytes` 16 B | 42.3 ns | 326.3 ns | 408.3 ns | 3.85 µs | 1.24 µs | 1.18 µs |
| `echo-bytes` 1 KiB | 73.6 ns | 342.5 ns | 443.1 ns | 3.60 µs | 19.63 µs | 19.44 µs |
| `echo-bytes` 64 KiB | 3.01 µs | 9.61 µs | 12.08 µs | 15.53 µs | 1.11 ms | 1.10 ms |
| `echo-blob` 1 KiB record | 214.5 ns | 669.9 ns | 797.9 ns | 8.39 µs | 20.44 µs | 19.87 µs |
| `lcg-sum` 1M | 311.2 µs | 311.3 µs | 314.2 µs | 60.95 ms | 332.3 µs | 331.7 µs |
| `regex-count` 16 B | 41.9 µs | 43.2 µs | 132.6 µs | 2.74 ms | 10.8 µs | 10.7 µs |
| `regex-count` 14 KiB | 178.1 µs | 174.1 µs | 371.7 µs | 8.25 ms | 54.3 µs | 52.6 µs |
| `json-roundtrip` 13 KiB | 376.3 µs | 374.6 µs | 621.0 µs | 25.56 ms | 109.0 µs | 108.4 µs |
| `sort-bytes` 64 KiB | 579.4 µs | 585.1 µs | 4.64 ms | 92.47 ms | 1.38 ms | 1.38 ms |

`add(s32, s32)` dropped from `183.5 ns` (`aot-p1/dsl`) to `14.8 ns`. Boundary-heavy calls like `echo-bytes` 1 KiB and `echo-blob` also improved by eliminating wire serialization and boxing, while compute-bound calls (`regex-count`, `json-roundtrip`) matched Phase 1.

### 8.2 R8 Dead-Export and Wire-Layer Stripping

Direct binding between `Session` and `<Name>Component` lets R8 strip unused exports and unreachable Core Wasm functions. Measured with an empty `Activity` and `isMinifyEnabled = true`:

| App & Called Exports | Release APK | Uncompressed DEX | DEX Classes | DEX Method IDs | Remaining Wire Classes | Remaining `__export_` Methods |
| :--- | ---: | ---: | ---: | ---: | ---: | :--- |
| `heavy` calling only `lcgSum` | 153,084 B | 26,224 B | 15 | 54 | 0 | `__export_2_lcgSum` only |
| `heavy` calling all 4 exports | 791,673 B | 1,324,716 B | 23 | 1,039 | 0 | All 4 |
| `png-glitch` calling only `validateRecipe` | 1,274,059 B | 2,407,276 B | 42 | 1,587 | 0 | `__export_10_validateRecipe` only |

Calling only `lcgSum` in `heavy` cut `classes.dex` from `1,324,716 B` to `26,224 B` (1,039 → 54 methods), with zero `WitWriter`, `WitReader`, `ComponentBackend`, `Linker`, `CanonicalAbi`, `FuncType`, or `WitType` classes remaining. Indirect-call targets registered via `elem` segments remain reachable from `<init>` and are kept by R8.

### 8.3 Cold Start and Android 16 ARM64 ART Measurements

Host JVM cold-start medians (9 runs) comparing Phase 1 `aot-p1` vs. Phase 2 `aot`:

| Target & Phase | `aot-p1` | `aot` |
| :--- | ---: | ---: |
| `arithmetic` first open | 18.65 ms | 5.24 ms |
| `arithmetic` first total | 41.44 ms | 24.48 ms |
| `heavy` first open | 26.47 ms | 12.95 ms |
| `heavy` first total | 49.92 ms | 34.27 ms |

`ColdStartProbe` and `CallBenchmark` on local ARM64 Android 16 emulator `Medium_Phone_API_36.1`:

| ART Metric | `CHICORY` | Phase 2 `AOT` |
| :--- | ---: | ---: |
| `arithmetic` first open / total | 3.687 ms / 3.836 ms | 0.185 ms / 0.238 ms |
| `heavy` first open / total | 80.531 ms / 84.646 ms | 4.952 ms / 5.607 ms |
| `CallBenchmark` `add` median | 864.3 ns | 11.6 ns |
| `CallBenchmark` `echoName5` median | 7,124.8 ns | 500.2 ns |
| `CallBenchmark` `echoBytes1024` median | 1,325.2 ns | 2,193.5 ns |
| `CallBenchmark` `echoBlob1024` median | 2,462.2 ns | 655.9 ns |

Although `echoBytes1024` had a lower minimum under Phase 2 (`748.4 ns` vs. `1,184.4 ns`), its median appeared higher than `CHICORY`. This was investigated in [#205](https://github.com/chikoski/wasm-component-kotlin/issues/205) below.

#### `#205` `echoBytes1024` Investigation and Re-Measurement

Inspecting `dex2oat` state, `oatdump` output, DEX bytecode, `logcat`, and distributions on `Medium_Phone_API_36.1` showed the median inversion did not reproduce. The script used in `#187` ran all 31 `CallBenchmark` tests consecutively in `verify` mode with `benchmark-junit4:1.3.4`'s default Perfetto/method tracing enabled; reproducing that run emitted ~794 MB of traces across 11 tests before hitting `ENOSPC` creating `trace_config.pb`.

After `dex2oat -m speed`, `oatdump` confirmed `TypesAotComponent$Instance.__export_2_echoBytes`, `Core0FuncGroup_0.func_21`, `AotComponentRuntime.lowerByteArray`, `DirectCanonicalAbi.liftByteArray`, and `LinearMemory.readBytes`/`writeBytes` were all compiled to native ARM64 code with no interpreter fallback.

DEX inspection also uncovered `CanonicalMemory.writeBytes$default` indirection from default arguments in `lowerByteArray` and `lowerString`, which were replaced with explicit 4-argument calls. `CallBenchmark` moved `Payloads.bytes.getValue` boxing and `Blob` allocation outside the loop, and `run-on-device.sh` added `cmd package compile -m speed -f`, default `profiling.mode None`, and output cleanup before runs.

Re-measuring with `speed` mode, `profiling.mode None`, and per-test output cleanup (alternating `echoBytes1024` 3 times):

| Fixed ART Metric | `CHICORY` Min | `CHICORY` Median | `CHICORY` Allocs | Phase 2 `AOT` Min | Phase 2 `AOT` Median | Phase 2 `AOT` p90 | Phase 2 `AOT` Allocs |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `add` | 427.0 ns | 469.6 ns | 22 | 15.2 ns | 15.6 ns | 16.0 ns | 0 |
| `echoName5` | 1,101.1 ns | 1,184.3 ns | 28 | 174.6 ns | 180.9 ns | 195.2 ns | 5 |
| `echoBytes16` | 1,447.0 ns | 1,492.3 ns | 27 | 126.8 ns | 138.0 ns | 155.6 ns | 1 |
| `echoBytes1024` run 1 | 1,894.7 ns | 1,997.3 ns | 29 | 208.3 ns | 285.7 ns | 351.1 ns | 1 |
| `echoBytes1024` run 2 | 1,485.4 ns | 1,609.0 ns | 29 | 343.1 ns | 376.2 ns | 429.3 ns | 1 |
| `echoBytes1024` run 3 | 1,439.7 ns | 1,522.8 ns | 29 | 256.8 ns | 286.7 ns | 609.6 ns | 1 |
| `echoBytes65536` | 70,686.0 ns | 78,579.6 ns | 34 | 16,102.7 ns | 17,333.7 ns | 19,929.4 ns | 1 |
| `echoBlob1024` | 3,099.0 ns | 3,353.7 ns | 39 | 470.1 ns | 504.9 ns | 543.1 ns | 7 |

Phase 2 `AOT` medians for `echoBytes1024` consistently stayed at `285.7–376.2 ns` vs. `CHICORY`'s `1,522.8–1,997.3 ns`, with allocations dropping from 2 to 1 (return `ByteArray` only) for `echoBytes1024`/`echoBytes65536` and 10 to 7 for `echoBlob1024`. Even before the fix, standalone `verify` runs gave `262.5–338.5 ns` and `speed` runs gave `356.5–370.2 ns` on `AOT`.

Five compute workloads measured separately on the same `Medium_Phone_API_36.1` (`google/sdk_gphone64_arm64/emu64a:16/BP41.250916.009.A1/14246511:user/release-keys`, `aarch64`) with `cmd package compile -m speed -f` and `profiling.mode None`:

| ART Compute Metric | `CHICORY` Median | `CHICORY` Allocs | Phase 2 `AOT` Median | Phase 2 `AOT` Allocs |
| :--- | ---: | ---: | ---: | ---: |
| `lcgSum1e6` | 2.18 ms | 25 | 1.43 ms | 0 |
| `regexCount16B` | 797.6 µs | 8,802 | 132.4 µs | 6 |
| `regexCount14KiB` | 1.17 ms | 9,349 | 908.2 µs | 6 |
| `jsonRoundtrip13KiB` | 5.51 ms | 9,341 | 1.26 ms | 4 |
| `sortBytes64KiB` | 12.90 ms | 34 | 5.06 ms | 1 |

Phase 2 `AOT` beat `CHICORY` on all 5 workloads, cutting allocations from 8,802–9,349 down to 4–6 on regex and JSON (and 0 on `lcgSum1e6`, min `291.4 µs` vs. `2.14 ms`).

---

## 9. Phase 3 Async and WASI 0.3 AOT Measurements

For `#188` and `#207`, the async and WASI 0.3 execution paths added to the custom `AOT` backend were compared against `CHICORY` across build outputs, Host JVM steady-state/cold-start, and Android R8 APK sizes.

### 9.1 Build Outputs and Compile Time

Measured on Apple Silicon macOS (OpenJDK 21.0.13). In `PrepareAsync`, `CHICORY` build times include decomposition via `ComponentBuild.run`, while `AOT` reuses decomposed outputs and measures only `AotComponentCompiler` + `AotComponentCodegen`.

| Component & Backend | Functions | Split / Helper Methods | Classes / Total Size | Meta / Data | Build Time |
| :--- | ---: | :--- | :--- | :--- | ---: |
| `async-stream` Chicory | 16 | — | 6 / 91,862 B | `.meta` 604 B / `plan.json` 12,862 B | 2,212 ms |
| `async-stream` AOT | 16 | 0 / 0 | 4 / 9,603 B | `.data` 0 B | 124 ms |
| `async-pipeline` Chicory | 217 | — | 12 / 270,149 B | `.meta` 11,234 B / `plan.json` 23,765 B | 164 ms |
| `async-pipeline` AOT | 217 | 2 / 5 | 11 / 244,765 B | `.data` 7,780 B | 374 ms |
| `wasi-03` Chicory | 206 | — | 12 / 282,310 B | `.meta` 15,323 B / `plan.json` 46,580 B | 230 ms |
| `wasi-03` AOT | 206 | 3 / 7 | 10 / 267,044 B | `.data` 11,008 B | 223 ms |

The `2,212 ms` `async-stream` Chicory time includes first-run Chicory and `wasm-tools` warmup in the same process. `AOT` emits no `.meta` or `plan.json`, only static `.data`.

### 9.2 Host JVM Steady-State and Cold Start

Steady-state medians and 9-run fresh-process cold-start medians on Apple Silicon macOS (OpenJDK 21.0.13). `count-up` uses a non-freeing bump allocator in a single 64 KiB page, so steady-state benchmarks measure `double` and `sum`. `wasi-03` `run-summary` includes a 1.0 ms `monotonic_clock::wait_for`, so only `aot` and `chicory-aot` are compared.

| Target & Backend | `aot` | `chicory-aot` | `chicory-interp` |
| :--- | ---: | ---: | ---: |
| `async-stream` `double(21)` | 18.5 µs | 19.2 µs | 16.6 µs |
| `async-stream` `sum(32)` | 195.3 µs | 199.1 µs | 219.2 µs |
| `async-pipeline` `process-items(3)` | 114.4 µs | 122.5 µs | 558.5 µs |
| `wasi-03` `run-summary` | 1.98 ms | 1.96 ms | — |

Steady-state timings are close where async scheduling or the 1.0 ms timer dominates, while cold starts are faster on `AOT`:

| Target & Phase | `aot` Median | `chicory-aot` Median |
| :--- | ---: | ---: |
| `async-pipeline` first `open` | 36.25 ms | 99.57 ms |
| `async-pipeline` first total | 93.66 ms | 149.33 ms |
| `async-pipeline` second `open` | 0.33 ms | 1.48 ms |
| `wasi-03` first `open` | 75.03 ms | 123.40 ms |
| `wasi-03` first total | 135.43 ms | 180.77 ms |
| `wasi-03` second `open` | 0.41 ms | 1.50 ms |

### 9.3 Android R8 Release APK and DEX Sizes

Measured with a temporary composite-build Android app (`compileSdk 35`, `minSdk 26`, `JavaVersion.VERSION_17`, `isMinifyEnabled = true`, `proguard-android-optimize.txt`) calling async exports from an empty `Activity` for `async-pipeline` and `wasi-03` (`addWasiDependency` enabled). Permanent verification is handled by `Wasm2KtPluginFunctionalTest`.

| Config & Backend | Release APK | Uncompressed DEX | DEX Classes | DEX Method IDs | `.meta` + `plan.json` | `.data` | `wasm2ktCompile` | R8 Time |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `async-pipeline` Chicory | 313,234 B | 634,020 B | 657 | 3,481 | 34,999 B | 0 B | 0.291 s | 9.941 s |
| `async-pipeline` AOT | 184,337 B | 329,308 B | 375 | 1,832 | 0 B | 7,780 B | 0.495 s | 8.302 s |
| `wasi-03` Chicory | 339,633 B | 677,476 B | 727 | 3,754 | 61,903 B | 0 B | 0.361 s | 7.419 s |
| `wasi-03` AOT | 218,026 B | 398,052 B | 462 | 2,238 | 0 B | 11,008 B | 0.522 s | 4.286 s |

`AOT` reduced `async-pipeline` APK size from `313,234 B` to `184,337 B` (DEX `634,020 B` → `329,308 B`) and `wasi-03` APK size from `339,633 B` to `218,026 B` (DEX `677,476 B` → `398,052 B`). Because the async path goes through `AotComponentBackend`, wire and async ABI classes (`WitWriter`, `WitReader`, `ComponentBackend`, `AsyncAbi`, `CanonicalAbi`) remain in the DEX; stripping them was evaluated in [#206](https://github.com/chikoski/wasm-component-kotlin/issues/206) and deferred in [ADR-0025](../../adr/0025-async-aot-wire-layer-r8-stripping.md) (Japanese).

---

## 10. Android ART Comparison: Pure Kotlin vs. Hand-Written WAT vs. Rust Components

For `#212`, identical algorithms were implemented in pure Kotlin, hand-written WAT, and Rust on the default `AOT` backend to isolate runtime/ABI overhead from Rust toolchain overhead.

### 10.1 Setup and Workloads

Measured on local ARM64 Android 16 emulator `Medium_Phone_API_36.1` (`google/sdk_gphone64_arm64/emu64a:16/BP41.250916.009.A1/14246511:user/release-keys`) using `OverheadBenchmark` and `OverheadColdStartProbe` under `samples/android/benchmark` after `cmd package compile -m speed -f` with `profiling.mode None`.

Five workloads:

* Minimal call `add`
* Pure compute `lcg-sum`
* Byte-array aggregation `checksum-bytes`
* Byte-array transform `transform-bytes`
* String transform `uppercase-ascii`

[`overhead-wat`](../../../fixtures/src/overhead-wat) uses 2 initial linear-memory pages (128 KiB) and a bump allocator resetting to `0x100` (`cabi_post_reset` for `transform-bytes`/`uppercase-ascii`, inside the body for `checksum-bytes`). [`overhead-rust`](../../../fixtures/src/overhead-rust) builds with `wasm32-unknown-unknown`, `wit-bindgen` 0.63.0, `opt-level = 3`, `lto = true`, `strip = true`, `codegen-units = 1`, `std`, and `dlmalloc`.

### 10.2 Steady-State Timing and Allocations

All 30 `OverheadBenchmark` cases (inputs read from non-`final` fields and results accumulated to prevent constant folding / dead-code elimination):

| Workload | Kotlin Median | Kotlin Min | Kotlin Allocs | WAT AOT Median | WAT AOT Min | WAT AOT Allocs | Rust AOT Median | Rust AOT Min | Rust AOT Allocs |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `add` | 0.76 ns | 0.73 ns | 0 | 15.17 ns | 14.72 ns | 0 | 15.40 ns | 14.77 ns | 0 |
| `lcg-sum` 1M | 952.82 µs | 938.13 µs | 0 | 962.72 µs | 950.25 µs | 0 | 314.33 µs | 305.91 µs | 0 |
| `checksum-bytes` 16 B | 5.74 ns | 5.54 ns | 0 | 102.68 ns | 100.69 ns | 0 | 165.28 ns | 163.11 ns | 0 |
| `checksum-bytes` 1 KiB | 906.77 ns | 894.10 ns | 0 | 4,009.84 ns | 3,950.02 ns | 0 | 1,602.12 ns | 1,578.68 ns | 0 |
| `checksum-bytes` 64 KiB | 60.89 µs | 60.21 µs | 0 | 255.57 µs | 251.71 µs | 0 | 93.49 µs | 92.55 µs | 0 |
| `transform-bytes` 16 B | 10.56 ns | 10.09 ns | 1 | 135.49 ns | 100.47 ns | 1 | 339.81 ns | 332.81 ns | 1 |
| `transform-bytes` 1 KiB | 568.86 ns | 530.13 ns | 1 | 8,283.21 ns | 8,013.41 ns | 1 | 8,239.38 ns | 8,094.10 ns | 1 |
| `transform-bytes` 64 KiB | 36.59 µs | 33.23 µs | 1 | 522.54 µs | 512.32 µs | 1 | 522.45 µs | 509.85 µs | 1 |
| `uppercase-ascii` 16 B | 25.62 ns | 22.38 ns | 2 | 237.35 ns | 229.66 ns | 3 | 410.81 ns | 398.98 ns | 3 |
| `uppercase-ascii` 4 KiB | 7.23 µs | 6.87 µs | 2 | 40.19 µs | 38.51 µs | 3 | 44.91 µs | 43.49 µs | 3 |

### 10.3 Cold Start

Median of 9 fresh-process `OverheadColdStartProbe` runs (timestamps captured before `Log.i`):

| Target | First `open` | First Call | First Total | Second Call | Second `open` |
| :--- | ---: | ---: | ---: | ---: | ---: |
| Kotlin | — | 0.034 ms | 0.034 ms | 0.004 ms | — |
| WAT AOT | 0.178 ms | 0.046 ms | 0.224 ms | 0.006 ms | 0.006 ms |
| Rust AOT | 0.326 ms | 0.040 ms | 0.368 ms | 0.005 ms | 0.025 ms |

### 10.4 R8 Release APK and DEX Sizes

Built with `compileSdk 35`, `minSdk 26`, `isMinifyEnabled = true`, and `proguard-android-optimize.txt`:

| Configuration | `.wasm` | Release APK | Uncompressed DEX | DEX Classes | DEX Method IDs | `.data` | Wire Classes | `.meta` + `plan.json` |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `kotlin-only` | 0 B | 20,870 B | 2,604 B | 1 | 22 | 0 B | 0 | 0 |
| `wat-aot` | 1,419 B | 29,987 B | 18,996 B | 16 | 120 | 0 B | 0 | 0 |
| `rust-aot` | 12,444 B | 40,276 B | 37,268 B | 19 | 168 | 184 B | 0 | 0 |

### 10.5 Breakdown and Analysis

The fixed overhead of the custom `AOT` backend is ~14.41 ns (`add`: Kotlin 0.76 ns vs. WAT 15.17 ns) from `enterDirect`, `exitDirect`, `guardGuest`, and instance indirection. Allocations match pure Kotlin on `add`, `lcg-sum`, `checksum-bytes`, and `transform-bytes`, adding 1 allocation only on `uppercase-ascii` (UTF-8 encoding `ByteArray`).

For bytes and strings, linear-memory copies and bounds checks dominate (`checksum-bytes` 64 KiB: Kotlin 60.89 µs vs. WAT 255.57 µs; `transform-bytes` 64 KiB: Kotlin 36.59 µs vs. WAT 522.54 µs and Rust 522.45 µs).

Rust overhead appears on small calls, cold start, and binary size: at 16 B, WAT vs. Rust differed by ~62.6 ns on `checksum-bytes`, ~173.5 ns on `uppercase-ascii`, and ~204.3 ns on `transform-bytes` due to `run_ctors_once`, `dlmalloc` `cabi_realloc`/`post-return`, and `Vec` handling. `.wasm` grew from 1,419 B to 12,444 B (25 functions, 184 B `.data`, 17 initial pages vs. 2), uncompressed DEX from 18,996 B to 37,268 B (120 → 168 methods), first `openSession` from 0.178 ms to 0.326 ms, and second `openSession` from 0.006 ms to 0.025 ms.

On tight loops, LLVM's optimizations beat hand-written WAT and Kotlin: `lcg-sum` took 314.33 µs in Rust vs. 952.82 µs Kotlin / 962.72 µs WAT (4× loop unrolling under `opt-level = 3`), and 8× unrolling made Rust faster on 1 KiB / 64 KiB `checksum-bytes`.

---

## 11. `LinearMemory` Bounds Checks and AOT Optimizations

[#225](https://github.com/chikoski/wasm-component-kotlin/issues/225) revised `LinearMemory` bounds checks/growth and `AOT` load/store emission:

* 32-bit integer bounds checks
* Dedicated zero-offset overloads
* Geometric `grow` separating logical size from backing array capacity
* Fixed-size array specialization when a memory has no `memory.grow`

Capping logical memory at 32,767 pages lets effective-address computation and bounds checks use 32-bit `Int` instead of `Long` (negative/overflow wraparound traps naturally). Offset-0 instructions call dedicated `LinearMemory` / `AotOps` overloads directly from `WasmBytecodeEmitter`.

`LinearMemory.grow` separates `byteLength` from `data.size`, reallocating only when needed with excess capped at 1,024 pages (64 MiB), falling back to exact-size allocation on `OutOfMemoryError` and returning `-1` as required. Non-growable memories store `mem_N_data` directly on the instance class with `ByteArray` overloads and constant `memory.size`.

### 11.1 Host JVM Comparison and `memory.grow`

Measured on Apple Silicon macOS (OpenJDK 21.0.13). `arithmetic` and `types` use fixed-size memory; `heavy` uses `memory.grow`.

| Workload `aot/dsl` | Before | After |
| :--- | ---: | ---: |
| `add(s32, s32)` | 14 ns | 15 ns |
| `echo-name` 5 chars | 78 ns | 75 ns |
| `echo-bytes` 16 B | 42 ns | 42 ns |
| `echo-bytes` 1 KiB | 72 ns | 72 ns |
| `echo-bytes` 64 KiB | 2.54 µs | 2.77 µs |
| `echo-blob` 1 KiB record | 210 ns | 213 ns |
| `lcg-sum` 1M | 300.15 µs | 306.35 µs |
| `regex-count` 16 B | 41.98 µs | 41.94 µs |
| `regex-count` 14 KiB | 173.56 µs | 169.46 µs |
| `json-roundtrip` 13 KiB | 372.67 µs | 358.86 µs |
| `sort-bytes` 64 KiB | 569.26 µs | 618.68 µs |

Host JVM steady-state stayed roughly within noise. Growing 1 → 256 pages one page at a time (255 calls) dropped from `54,256.36 µs` to `606.84 µs` (`595.03 µs` inside `:benchmarks:bench` `memory / grow`).

### 11.2 Android ART Comparison and R8 Sizes

Measured on ARM64 Android 16 emulator `Medium_Phone_API_36.1` (`overhead-wat` and `overhead-rust` both call `memory.grow`). Five of 30 cases were re-run after clearing emulator trace storage:

| ART `OverheadBenchmark` | Kotlin Before | Kotlin After | WAT AOT Before | WAT AOT After | Rust AOT Before | Rust AOT After |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: |
| `add` | 0.74 ns | 0.74 ns | 12.70 ns | 17.36 ns | 13.10 ns | 17.04 ns |
| `lcg-sum` 1M | 948.17 µs | 947.60 µs | 960.39 µs | 955.81 µs | 308.03 µs | 309.51 µs |
| `checksum-bytes` 16 B | 5.92 ns | 5.83 ns | 52.57 ns | 47.02 ns | 90.21 ns | 73.55 ns |
| `checksum-bytes` 1 KiB | 903.08 ns | 901.58 ns | 2,059.90 ns | 1,775.43 ns | 1,487.75 ns | 1,098.51 ns |
| `checksum-bytes` 64 KiB | 60.79 µs | 60.65 µs | 129.61 µs | 113.71 µs | 92.71 µs | 68.03 µs |
| `transform-bytes` 16 B | 10.91 ns | 10.49 ns | 104.68 ns | 104.10 ns | 154.17 ns | 122.78 ns |
| `transform-bytes` 1 KiB | 481.62 ns | 540.54 ns | 3,224.31 ns | 2,231.24 ns | 3,135.10 ns | 1,610.40 ns |
| `transform-bytes` 64 KiB | 34.46 µs | 34.95 µs | 200.99 µs | 140.48 µs | 205.83 µs | 102.90 µs |
| `uppercase-ascii` 16 B | 36.10 ns | 35.95 ns | 166.49 ns | 160.80 ns | 225.01 ns | 191.40 ns |
| `uppercase-ascii` 4 KiB | 7.57 µs | 7.29 µs | 23.78 µs | 21.75 µs | 26.14 µs | 20.21 µs |

Memory-bound ART workloads improved across the board (`transform-bytes` 64 KiB: Rust `205.83 µs` → `102.90 µs`, WAT `200.99 µs` → `140.48 µs`; `checksum-bytes` 64 KiB: Rust `92.71 µs` → `68.03 µs`, WAT `129.61 µs` → `113.71 µs`). Small `add` variance reflected emulator jitter (`12.71 ns` / `13.05 ns` in intermediate runs).

| Target | First `open` Before | First `open` After | First Total Before | First Total After |
| :--- | ---: | ---: | ---: | ---: |
| Kotlin | — | — | 0.028 ms | 0.028 ms |
| WAT AOT | 0.204 ms | 0.179 ms | 0.251 ms | 0.223 ms |
| Rust AOT | 0.298 ms | 0.310 ms | 0.339 ms | 0.355 ms |

| Configuration | APK Before | APK After | DEX Before | DEX After | Methods Before | Methods After |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: |
| `kotlin-only` | 20,870 B | 20,870 B | 2,604 B | 2,604 B | 22 | 22 |
| `wat-aot` | 29,987 B | 30,411 B | 18,996 B | 19,264 B | 120 | 122 |
| `rust-aot` | 40,276 B | 41,120 B | 37,268 B | 38,624 B | 168 | 170 |

Offset-0 overloads added 268–1,356 B DEX (2 methods each) after R8.

---

## 12. Reducing Boundary Copies and Hoisting Loop Arrays

[#216](https://github.com/chikoski/wasm-component-kotlin/issues/216) built on `#225` to eliminate boundary copies and hoist array references out of pure loops, and evaluated alternatives for 4/8-byte little-endian access:

* Direct encoding/validation against the linear-memory array in `lowerString` and `liftString`
* Removing redundant bounds checks and intermediate copies in `lowerByteArray` and `liftByteArray`
* `Integer.compareUnsigned` for 1-byte checks and outlining cold error formatting
* Hoisting array references and `byteLength` into locals for pure functions and loops without `memory.grow` or calls

`AotComponentRuntime.lowerString` validates lengths and rejects lone surrogates via `DirectCanonicalAbi` (`measureUtf8`, `measureUtf16`, `isLatin1AndValidate`), calls `cabi_realloc`, fetches `mem.backingArray()`, and encodes directly (`encodeUtf8Into`, `encodeUtf16LeInto`, `encodeLatin1Into`). `DirectCanonicalAbi.liftString` and `liftByteArray` validate slices via `CanonicalMemory.backingByteArrayOrNull`, and `lowerByteArray` uses `writeBytesVerified`.

`WasmBytecodeEmitter` detects pure loops/functions free of `Call`, `CallIndirect`, `OutlinedCallNode`, and non-fixed `MemoryGrow`, hoisting `mem_N_data` (fixed) or `backingArray` + `byteLength` (growable) into JVM locals and shifting local `byteLength` for `memory.size`.

### 12.1 Evaluating 4-Byte and 8-Byte Read/Write Alternatives

Comparing manual byte shifts against `ByteBuffer.wrap` with `ByteOrder.LITTLE_ENDIAN` across a 64 KiB array (sum of write + read) on Host JVM:

| Width & Approach | Time per 64 KiB |
| :--- | ---: |
| 32-bit manual shifts | 18.85 µs |
| 32-bit fresh `ByteBuffer.wrap` | 3.81 µs |
| 32-bit cached `ByteBuffer` | 3.72 µs |
| 64-bit manual shifts | 10.97 µs |
| 64-bit cached `ByteBuffer` | 2.35 µs |

Despite faster Host JVM microbenchmarks, `ByteBuffer` was rejected in favor of manual shifts: array hoisting assumes a plain `ByteArray` (wrapping incurs allocation or virtual calls and `Buffer` bounds checks on ART), and `VarHandle` / `byteArrayViewVarHandle` requires Android API 33+, breaking API 26 compatibility.

### 12.2 Host JVM and Android ART Comparison (`#225` → `#216`)

Host JVM (`:benchmarks:bench`, OpenJDK 21.0.13, Apple Silicon macOS):

| Workload `aot/dsl` | `#225` | `#216` |
| :--- | ---: | ---: |
| `add(s32, s32)` | 15 ns | 14 ns |
| `echo-name` 5 chars | 75 ns | 50 ns |
| `echo-bytes` 16 B | 42 ns | 42 ns |
| `echo-bytes` 1 KiB | 72 ns | 71 ns |
| `echo-bytes` 64 KiB | 2.77 µs | 2.46 µs |
| `echo-blob` 1 KiB record | 213 ns | 206 ns |
| `lcg-sum` 1M | 306.35 µs | 298.04 µs |
| `regex-count` 16 B | 41.94 µs | 39.45 µs |
| `regex-count` 14 KiB | 169.46 µs | 181.28 µs |
| `json-roundtrip` 13 KiB | 358.86 µs | 354.14 µs |
| `sort-bytes` 64 KiB | 618.68 µs | 584.03 µs |
| Consecutive `grow` 1 → 256 pages | 595.03 µs | 592.29 µs |

Android ART (`Medium_Phone_API_36.1`, split into two batches of 15 plus 2 trailing reruns to avoid Perfetto `ENOSPC`):

| ART `OverheadBenchmark` | WAT `#225` | WAT `#216` | WAT Allocs | Rust `#225` | Rust `#216` | Rust Allocs | Kotlin `#216` | Kotlin Allocs |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `add` | 17.36 ns | 12.26 ns | 0 → 0 | 17.04 ns | 12.98 ns | 0 → 0 | 0.77 ns | 0 |
| `lcg-sum` 1M | 955.81 µs | 952.18 µs | 0 → 0 | 309.51 µs | 307.09 µs | 0 → 0 | 944.41 µs | 0 |
| `checksum-bytes` 16 B | 47.02 ns | 34.26 ns | 0 → 0 | 73.55 ns | 63.69 ns | 0 → 0 | 5.65 ns | 0 |
| `checksum-bytes` 1 KiB | 1,775.43 ns | 1,035.16 ns | 0 → 0 | 1,098.51 ns | 990.87 ns | 0 → 0 | 899.93 ns | 0 |
| `checksum-bytes` 64 KiB | 113.71 µs | 64.97 µs | 0 → 0 | 68.03 µs | 61.66 µs | 0 → 0 | 60.52 µs | 0 |
| `transform-bytes` 16 B | 104.10 ns | 65.25 ns | 1 → 1 | 122.78 ns | 93.16 ns | 1 → 1 | 11.33 ns | 1 |
| `transform-bytes` 1 KiB | 2,231.24 ns | 1,310.28 ns | 1 → 1 | 1,610.40 ns | 679.89 ns | 1 → 1 | 547.08 ns | 1 |
| `transform-bytes` 64 KiB | 140.48 µs | 82.15 µs | 1 → 1 | 102.90 µs | 39.62 µs | 1 → 1 | 35.97 µs | 1 |
| `uppercase-ascii` 16 B | 160.80 ns | 129.11 ns | 3 → 1 | 191.40 ns | 155.74 ns | 3 → 1 | 35.24 ns | 2 |
| `uppercase-ascii` 4 KiB | 21.75 µs | 16.42 µs | 3 → 1 | 20.21 µs | 13.83 µs | 3 → 1 | 7.44 µs | 2 |

`uppercase-ascii` allocations dropped from 3 to 1 (return `String` only) on both WAT and Rust, `checksum-bytes` 64 KiB approached pure Kotlin (`61.66 µs` Rust / `64.97 µs` WAT vs. `60.52 µs` Kotlin), and `transform-bytes` 64 KiB fell from `102.90 µs` to `39.62 µs` (Rust).

| Target | First `open` Before | First `open` After | First Total Before | First Total After |
| :--- | ---: | ---: | ---: | ---: |
| Kotlin | — | — | 0.028 ms | 0.028 ms |
| WAT AOT | 0.179 ms | 0.188 ms | 0.223 ms | 0.235 ms |
| Rust AOT | 0.310 ms | 0.311 ms | 0.355 ms | 0.357 ms |

| Configuration | APK Before | APK After | DEX Before | DEX After | Methods Before | Methods After |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: |
| `kotlin-only` | 20,870 B | 20,870 B | 2,604 B | 2,604 B | 22 | 22 |
| `wat-aot` | 30,411 B | 30,067 B | 19,264 B | 19,016 B | 122 | 120 |
| `rust-aot` | 41,120 B | 41,692 B | 38,624 B | 39,900 B | 170 | 175 |

---

## 13. Reducing Fixed Per-Call AOT Overhead

[#215](https://github.com/chikoski/wasm-component-kotlin/issues/215) reduced branching and inlined bytecode on the export hot path:

* Packed `ComponentGuard` flags into `stateFlags` and outlined cold error paths
* Elided `syncCallStack` handling (`enterDirectNoSync`/`exitDirectNoSync`) when no `EnterSyncCall` trampoline exists
* Dropped redundant second `rt.guardGuest` for non-trapping single-slot flat lifts
* Outlined exception classification and `onPoison` inside `AotComponentRuntime.guardGuest` into `failGuest`

### 13.1 Host JVM Comparison

Measured on Apple Silicon macOS (OpenJDK 21.0.13.0.2). No Android emulator/device was connected, so ART and R8 deltas were not collected in this run.

| Workload `aot/dsl` | Before | After |
| :--- | ---: | ---: |
| `add(s32, s32)` | 14.5 ns | 14.2 ns |
| `echo-name` 5 chars | 55.8 ns | 48.9 ns |
| `echo-bytes` 16 B | 41.7 ns | 41.9 ns |
| `echo-bytes` 1 KiB | 70.8 ns | 73.6 ns |
| `echo-bytes` 64 KiB | 2,501.4 ns | 2,813.0 ns |
| `echo-blob` 1 KiB record | 204.1 ns | 203.9 ns |
| `lcg-sum` 1M | 300.93 µs | 356.37 µs |
| `regex-count` 16 B | 41.22 µs | 41.69 µs |
| `regex-count` 14 KiB | 185.85 µs | 169.30 µs |
| `json-roundtrip` 13 KiB | 356.03 µs | 342.89 µs |
| `sort-bytes` 64 KiB | 586.91 µs | 588.35 µs |
| Consecutive `grow` 1 → 256 pages | 595.67 µs | 595.04 µs |

Because HotSpot C2 already optimized many checks, `add` moved `14.5 ns` → `14.2 ns` (min `14.2 ns` → `13.4 ns`) and `echo-name` moved `55.8 ns` → `48.9 ns`.

---

## 14. Direct `cabi_realloc` Calls and `guardGuest` Consolidation

[#217](https://github.com/chikoski/wasm-component-kotlin/issues/217) optimized `DirectAotComponentEmitter` in three ways:

* Direct static `cabi_realloc` helpers (`__alloc_<idx>`), removing unused `AotRealloc` wrappers except for ADR-0014 mapped imports, plus compile-time string encoding specialization (fetching `mem.backingArray()` after `__alloc_<idx>` in case `memory.grow` runs)
* Merging export body, `checkBorrowsDropped`, owned-handle move marks, return lifting, and `post-return` into a single `rt.guardGuest` block (host argument checks stay outside so host errors do not poison)
* Eliding `rt.guard.withoutLeaving` when a component has no `canLeave` trampolines or mapped imports

### 14.1 Host JVM and R8 Release Size Comparison

Measured on Apple Silicon macOS (OpenJDK 21.0.13.0.2); ART measurements were not collected without a connected emulator/device.

| Workload `aot/dsl` | Before | After |
| :--- | ---: | ---: |
| `add(s32, s32)` | 13.9 ns | 14.8 ns |
| `echo-name` 5 chars | 52.2 ns | 46.3 ns |
| `echo-bytes` 16 B | 41.9 ns | 40.5 ns |
| `echo-bytes` 1 KiB | 80.0 ns | 69.1 ns |
| `echo-bytes` 64 KiB | 2,797.6 ns | 2,533.1 ns |
| `echo-blob` 1 KiB record | 206.5 ns | 202.3 ns |

| Configuration | APK Before | APK After | DEX Before | DEX After | Classes Before | Classes After | Methods Before | Methods After |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `kotlin-only` | 20,870 B | 20,870 B | 2,604 B | 2,604 B | 1 | 1 | 22 | 22 |
| `wat-aot` | 29,275 B | 29,043 B | 16,604 B | 16,240 B | 16 | 15 | 119 | 117 |
| `rust-aot` | 41,128 B | 41,080 B | 37,496 B | 37,096 B | 20 | 19 | 177 | 176 |

Removing `AotRealloc` lambdas dropped 1 DEX class on both `wat-aot` and `rust-aot`, with 0 `wire_classes` and 0 `meta_or_plan`.

---

## 15. Rust Guest Build Optimization Measurements

[#233](https://github.com/chikoski/wasm-component-kotlin/issues/233) evaluated 4 Rust guest configurations in [`fixtures/src/overhead-rust-opt`](../../../fixtures/src/overhead-rust-opt) implementing `overhead.wit` after `#217`:

* `rust-stack64k-aot`
* `rust-talc-aot`
* `rust-lolalloc-aot`
* `rust-bump-aot`

`rust-stack64k-aot` keeps `std` and `dlmalloc` while shrinking the stack from 1 MiB to 64 KiB (`-C link-arg=-zstack-size=65536`). The other three add `#![no_std]` and `disable_run_ctors_once_workaround: true`, using `talc` 5.2.0, `lol_alloc` 0.4.1, and a resettable bump allocator respectively. Because `wasm-opt` was not installed in this measurement environment, post-optimization deltas are not included here (see section 16). See [Authoring Components](../guides/authoring-components.md) for trade-offs.

### 15.1 Binary Structure and Android R8 Sizes

Built with `rustc` 1.100.1 and `wasm-tools` 1.258.0; measured with `measure-overhead-r8-size.sh`:

| Configuration | `.wasm` Size | Core Functions | `.data` Size | Initial Pages | APK Size | Uncompressed DEX | DEX Classes | DEX Methods |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `kotlin-only` | 0 B | — | 0 B | — | 20,870 B | 2,604 B | 1 | 22 |
| `wat-aot` | 1,419 B | 7 | 0 B | 2 | 29,043 B | 16,240 B | 15 | 117 |
| `rust-aot` | 12,444 B | 25 | 186 B | 17 | 41,080 B | 37,096 B | 19 | 176 |
| `rust-stack64k-aot` | 17,547 B | 50 | 1,117 B | 2 | 45,321 B | 45,804 B | 19 | 205 |
| `rust-talc-aot` | 4,868 B | 11 | 12 B | 2 | 34,173 B | 25,156 B | 18 | 161 |
| `rust-lolalloc-aot` | 4,051 B | 11 | 23 B | 2 | 33,265 B | 23,944 B | 18 | 157 |
| `rust-bump-aot` | 2,542 B | 8 | 12 B | 2 | 31,617 B | 20,812 B | 18 | 146 |

All configurations had 0 `wire_classes` and 0 `meta_or_plan`, and `-zstack-size=65536` lowered initial memory from 17 pages (1,088 KiB) to 2 pages (128 KiB). Note that prebuilt `rust-aot` came from an older compiler (12,444 B, 25 functions, 186 B `.data`), whereas rebuilding `fixtures/src/overhead-rust` with `rustc` 1.100.1 yields 17,550 B, 50 functions, 1,119 B `.data`, 17 pages. Compare `no_std` builds against `rust-stack64k-aot` or the 1.100.1 rebuild for same-toolchain accuracy.

### 15.2 Host JVM Steady-State and Session Creation

Measured with `:benchmarks:benchOverhead` on Apple Silicon macOS (OpenJDK 21.0.13.0.2; no Android device/emulator connected):

| Workload | `kotlin` | `wat-aot` | `rust-aot` | `rust-stack64k-aot` | `rust-talc-aot` | `rust-lolalloc-aot` | `rust-bump-aot` |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `add` | 10.1 ns | 15.0 ns | 16.5 ns | 16.5 ns | 16.1 ns | 16.2 ns | 16.2 ns |
| `lcg-sum` 1M | 317.10 µs | 936.47 µs | 295.13 µs | 296.48 µs | 295.76 µs | 296.20 µs | 296.54 µs |
| `checksum-bytes` 16 B | 17.3 ns | 31.3 ns | 41.3 ns | 39.4 ns | 57.2 ns | 29.0 ns | 25.5 ns |
| `checksum-bytes` 1 KiB | 894.3 ns | 934.3 ns | 963.7 ns | 963.4 ns | 982.4 ns | 949.8 ns | 949.5 ns |
| `checksum-bytes` 64 KiB | 59.82 µs | 60.32 µs | 60.80 µs | 60.86 µs | 60.59 µs | 60.49 µs | 60.68 µs |
| `transform-bytes` 16 B | 17.9 ns | 29.0 ns | 41.5 ns | 39.6 ns | 66.3 ns | 41.8 ns | 30.6 ns |
| `transform-bytes` 1 KiB | 98.0 ns | 463.2 ns | 346.1 ns | 347.8 ns | 375.2 ns | 340.6 ns | 336.5 ns |
| `transform-bytes` 64 KiB | 5.37 µs | 29.92 µs | 20.93 µs | 20.97 µs | 20.72 µs | 20.68 µs | 20.67 µs |
| `uppercase-ascii` 16 B | 23.8 ns | 43.9 ns | 79.7 ns | 75.7 ns | 87.6 ns | 59.5 ns | 48.9 ns |
| `uppercase-ascii` 4 KiB | 2.61 µs | 6.74 µs | 11.38 µs | 10.43 µs | 6.60 µs | 6.62 µs | 6.65 µs |
| `open-close-session` | — | 1.44 µs | 28.74 µs | 20.22 µs | 19.69 µs | 19.92 µs | 19.67 µs |

Shrinking initial memory to 2 pages cut `open-close-session` from `28.74 µs` to `19.67–20.22 µs` (the remaining gap to `wat-aot`'s `1.44 µs` is uninvestigated). `no_std` builds dropped `uppercase-ascii` 4 KiB from `11.38 µs` to `6.60–6.65 µs` while preserving `opt-level = 3` loop speeds. At 16 B, `rust-bump-aot` was fastest (`25.5 ns` / `30.6 ns` / `48.9 ns`), while `talc`'s binning metadata was slightly slower than `dlmalloc`.

---

## 16. `wasm-opt` Size and Performance Comparison

[#236](https://github.com/chikoski/wasm-component-kotlin/issues/236) applied Binaryen `wasm-opt` version 134 (`-Os`, `-Oz`, `-O3` with `--strip-debug`) before `wasm-tools component new` across section 15's variants plus a `rustc` 1.100.1 `std` rebuild. Required flags: `--enable-bulk-memory-opt` (for `memory.copy`), `--enable-multivalue`, `--enable-mutable-globals`, `--enable-nontrapping-float-to-int`, and `--enable-sign-ext`. Regenerate via `fixtures/src/overhead-rust-opt/build.sh --with-wasm-opt`; regular Gradle builds and CI do not depend on `wasm-opt`.

### 16.1 Binary Structure by Optimization Flag

| Configuration & Flag | `.wasm` Size | Core Functions | `.data` Size | Initial Pages |
| :--- | ---: | ---: | ---: | ---: |
| `rust-std-1.100` unoptimized | 17,550 B | 50 | 1,119 B | 17 |
| `rust-std-1.100` `-Os` / `-Oz` | 15,358 B | 37 | 659 B | 17 |
| `rust-std-1.100` `-O3` | 15,361 B | 36 | 659 B | 17 |
| `rust-stack64k` unoptimized | 17,547 B | 50 | 1,117 B | 2 |
| `rust-stack64k` `-Os` / `-Oz` | 14,970 B | 37 | 657 B | 2 |
| `rust-stack64k` `-O3` | 14,971 B | 36 | 657 B | 2 |
| `rust-talc` unoptimized | 4,868 B | 11 | 12 B | 2 |
| `rust-talc` `-Os` / `-Oz` | 4,522 B | 11 | 9 B | 2 |
| `rust-talc` `-O3` | 4,525 B | 11 | 9 B | 2 |
| `rust-lolalloc` unoptimized | 4,051 B | 11 | 23 B | 2 |
| `rust-lolalloc` `-Os` | 3,860 B | 10 | 20 B | 2 |
| `rust-lolalloc` `-Oz` / `-O3` | 3,858 B | 10 | 20 B | 2 |
| `rust-bump` unoptimized | 2,542 B | 8 | 12 B | 2 |
| `rust-bump` `-Os` / `-Oz` / `-O3` | 2,414 B | 8 | 9 B | 2 |

`rust-bump` produced byte-identical outputs across `-Os`, `-Oz`, and `-O3`; `talc` matched on `-Os`/`-Oz`; `lolalloc` matched on `-Oz`/`-O3`. All variants dropped `.data` via `memory-packing`, and the three `no_std` allocators dropped unused `table` and `elem` segments.

### 16.2 R8 APK and DEX Sizes

Measured with `samples/android/benchmark/measure-overhead-r8-size.sh` (SDK 35, `minSdk 26`, AGP `9.5.3`, Kotlin `2.5.0`, `isMinifyEnabled = true`; 0 `wire_classes` and 0 `meta_or_plan` across all rows):

| Configuration | `.wasm` Size | APK Size | Uncompressed DEX | DEX Classes | DEX Methods | `.data` |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: |
| `kotlin-only` | 0 B | 20,902 B | 2,604 B | 1 | 22 | 0 B |
| `wat-aot` | 1,419 B | 29,043 B | 16,240 B | 15 | 117 | 0 B |
| `rust-aot` | 12,444 B | 41,080 B | 37,096 B | 19 | 176 | 184 B |
| `rust-std-1.100` unoptimized | 17,550 B | 45,261 B | 45,760 B | 19 | 205 | 1,112 B |
| `rust-std-1.100-wasmopt` `-Os` / `-Oz` | 15,358 B | 45,105 B | 45,468 B | 19 | 204 | 653 B |
| `rust-std-1.100-wasmopt` `-O3` | 15,361 B | 45,073 B | 45,384 B | 19 | 204 | 653 B |
| `rust-stack64k-aot` | 17,547 B | 45,321 B | 45,804 B | 19 | 205 | 1,112 B |
| `rust-stack64k-wasmopt-aot` `-Os` | 14,970 B | 45,244 B | 45,540 B | 19 | 204 | 653 B |
| `rust-stack64k-wasmopt-oz-aot` `-Oz` | 14,970 B | 45,269 B | 45,552 B | 19 | 204 | 653 B |
| `rust-stack64k-wasmopt-o3-aot` `-O3` | 14,971 B | 45,213 B | 45,468 B | 19 | 204 | 653 B |
| `rust-talc-aot` | 4,868 B | 34,173 B | 25,156 B | 18 | 161 | 12 B |
| `rust-talc-wasmopt-aot` `-Os` / `-Oz` | 4,522 B | 33,824 B | 23,872 B | 16 | 152 | 9 B |
| `rust-talc-wasmopt-o3-aot` `-O3` | 4,525 B | 33,793 B | 23,788 B | 16 | 152 | 9 B |
| `rust-lolalloc-aot` | 4,051 B | 33,265 B | 23,944 B | 18 | 157 | 20 B |
| `rust-lolalloc-wasmopt-aot` `-Os` | 3,860 B | 32,756 B | 22,664 B | 16 | 147 | 17 B |
| `rust-lolalloc-wasmopt-oz-aot` `-Oz` / `-O3` | 3,858 B | 32,773 B | 22,672 B | 16 | 147 | 17 B |
| `rust-bump-aot` | 2,542 B | 31,617 B | 20,812 B | 18 | 146 | 12 B |
| `rust-bump-wasmopt-aot` `-Os` / `-Oz` / `-O3` | 2,414 B | 31,204 B | 19,724 B | 16 | 139 | 9 B |

Removing dead `table` / `elem` segments dropped DEX classes from 18 to 16 on all three `no_std` builds (`rust-talc` −9 methods, `rust-lolalloc` −10 methods, `rust-bump` −7 methods; `rust-bump-wasmopt-aot` DEX `20,812 B` → `19,724 B`). On `rust-stack64k`, `dlmalloc` keeps the function table (19 classes), while `.data` fell from `1,112 B` to `653 B`. All `wasm-opt` builds passed parity, `memory.grow`, and repeated-call memory checks in `AotOverheadParityTest` and `OverheadParityTest`.

### 16.3 Host JVM Steady-State and Session Creation

Measured with `./gradlew -Pwasm2kt.bench :benchmarks:benchOverhead` on Apple Silicon macOS (OpenJDK 21.0.13.0.2):

| Workload | `rust-stack64k` unopt | `rust-stack64k` `-Os` | `rust-stack64k` `-Oz` | `rust-stack64k` `-O3` | `rust-talc` unopt | `rust-talc` `-Os` | `rust-talc` `-O3` |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `add` | 16.7 ns | 16.6 ns | 16.1 ns | 16.4 ns | 15.9 ns | 16.1 ns | 16.0 ns |
| `lcg-sum` 1M | 301.11 µs | 300.11 µs | 300.94 µs | 300.75 µs | 299.30 µs | 298.73 µs | 299.26 µs |
| `checksum-bytes` 16 B | 39.3 ns | 37.8 ns | 38.7 ns | 38.6 ns | 58.6 ns | 59.7 ns | 59.7 ns |
| `checksum-bytes` 1 KiB | 961.2 ns | 960.6 ns | 960.3 ns | 957.4 ns | 970.1 ns | 970.6 ns | 970.1 ns |
| `checksum-bytes` 64 KiB | 60.84 µs | 60.94 µs | 60.99 µs | 61.03 µs | 60.31 µs | 60.61 µs | 60.70 µs |
| `transform-bytes` 16 B | 38.6 ns | 38.7 ns | 39.5 ns | 39.3 ns | 63.4 ns | 61.5 ns | 62.5 ns |
| `transform-bytes` 1 KiB | 349.4 ns | 345.6 ns | 350.1 ns | 345.2 ns | 374.0 ns | 372.0 ns | 375.5 ns |
| `transform-bytes` 64 KiB | 21.18 µs | 21.14 µs | 21.10 µs | 21.08 µs | 20.88 µs | 20.88 µs | 20.88 µs |
| `uppercase-ascii` 16 B | 72.2 ns | 60.5 ns | 60.5 ns | 60.5 ns | 83.9 ns | 82.3 ns | 84.2 ns |
| `uppercase-ascii` 4 KiB | 10.04 µs | 6.67 µs | 6.65 µs | 6.63 µs | 6.57 µs | 6.58 µs | 6.59 µs |
| `open-close-session` | 20.54 µs | 20.90 µs | 21.17 µs | 21.08 µs | 20.02 µs | 20.36 µs | 20.54 µs |

| Workload | `rust-lolalloc` unopt | `rust-lolalloc` `-Os` | `rust-lolalloc` `-Oz` | `rust-bump` unopt | `rust-bump` `-Os` | `wat-aot` | `rust-aot` |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `add` | 16.1 ns | 16.0 ns | 16.1 ns | 15.9 ns | 16.1 ns | 15.5 ns | 16.5 ns |
| `lcg-sum` 1M | 298.99 µs | 298.95 µs | 298.71 µs | 299.02 µs | 300.59 µs | 941.47 µs | 302.76 µs |
| `checksum-bytes` 16 B | 28.7 ns | 27.8 ns | 28.5 ns | 29.9 ns | 29.1 ns | 30.0 ns | 41.9 ns |
| `checksum-bytes` 1 KiB | 946.4 ns | 943.2 ns | 942.2 ns | 939.5 ns | 939.9 ns | 959.3 ns | 956.2 ns |
| `checksum-bytes` 64 KiB | 60.64 µs | 60.75 µs | 60.67 µs | 61.06 µs | 60.63 µs | 61.52 µs | 60.89 µs |
| `transform-bytes` 16 B | 41.6 ns | 41.1 ns | 41.8 ns | 31.5 ns | 31.5 ns | 29.4 ns | 41.7 ns |
| `transform-bytes` 1 KiB | 346.6 ns | 350.6 ns | 351.0 ns | 338.4 ns | 338.5 ns | 446.4 ns | 353.0 ns |
| `transform-bytes` 64 KiB | 20.68 µs | 20.61 µs | 20.68 µs | 20.86 µs | 21.16 µs | 30.58 µs | 21.16 µs |
| `uppercase-ascii` 16 B | 61.8 ns | 61.7 ns | 61.3 ns | 49.1 ns | 49.2 ns | 44.0 ns | 65.2 ns |
| `uppercase-ascii` 4 KiB | 6.67 µs | 6.61 µs | 6.60 µs | 6.68 µs | 6.72 µs | 6.86 µs | 11.71 µs |
| `open-close-session` | 20.33 µs | 20.66 µs | 20.84 µs | 19.90 µs | 20.32 µs | 1.44 µs | 28.96 µs |

Inlining away the empty `__wasm_call_ctors` call in `rust-stack64k` enabled `WasmBytecodeEmitter` array hoisting, cutting `uppercase-ascii` 16 B from `72.2 ns` to `60.5 ns` and 4 KiB from `10.04 µs` to `6.63–6.67 µs`. `-Oz` caused no loop regression on `lcg-sum` or 64 KiB workloads.

### 16.4 Android ART Execution Time and Cold Start

Measured on local ARM64 Android 16 emulator `Medium_Phone_API_36.1` (`google/sdk_gphone64_arm64/emu64a:16/BP41.250916.009.A1/14246511:user/release-keys`) after `cmd package compile -m speed -f` with `profiling.mode None` (remaining 41 of 84 tests run in 3 batches of ≤15 after an `ENOSPC` at test 43).

Fresh-process 9-run cold-start medians:

| Target | First `open` | First Call | First Total | Second Call | Second `open` |
| :--- | ---: | ---: | ---: | ---: | ---: |
| `kotlin` | — | 0.029 ms | 0.029 ms | 0.005 ms | — |
| `wat-aot` | 0.175 ms | 0.044 ms | 0.222 ms | 0.006 ms | 0.006 ms |
| `rust-aot` | 0.336 ms | 0.047 ms | 0.382 ms | 0.005 ms | 0.026 ms |
| `rust-stack64k-aot` | 0.326 ms | 0.049 ms | 0.375 ms | 0.005 ms | 0.038 ms |
| `rust-stack64k-wasmopt-aot` `-Os` | 0.321 ms | 0.051 ms | 0.376 ms | 0.006 ms | 0.036 ms |
| `rust-stack64k-wasmopt-oz-aot` `-Oz` | 0.311 ms | 0.050 ms | 0.363 ms | 0.006 ms | 0.036 ms |
| `rust-talc-aot` | 0.308 ms | 0.030 ms | 0.337 ms | 0.005 ms | 0.022 ms |
| `rust-talc-wasmopt-aot` `-Os` | 0.277 ms | 0.034 ms | 0.312 ms | 0.006 ms | 0.021 ms |
| `rust-lolalloc-aot` | 0.300 ms | 0.030 ms | 0.330 ms | 0.005 ms | 0.023 ms |
| `rust-lolalloc-wasmopt-aot` `-Os` | 0.278 ms | 0.036 ms | 0.315 ms | 0.006 ms | 0.022 ms |
| `rust-bump-aot` | 0.288 ms | 0.029 ms | 0.317 ms | 0.005 ms | 0.022 ms |
| `rust-bump-wasmopt-aot` `-Os` | 0.271 ms | 0.036 ms | 0.315 ms | 0.006 ms | 0.022 ms |

`wasm-opt` trimmed first `open` by `0.005–0.031 ms`. Steady-state `OverheadBenchmark` medians:

| ART Workload | `rust-stack64k` unopt | `rust-stack64k` `-Os` | `rust-talc` unopt | `rust-talc` `-Os` | `rust-lolalloc` unopt | `rust-lolalloc` `-Os` | `rust-bump` unopt | `rust-bump` `-Os` |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `add` | 9.34 ns | 8.61 ns | 7.99 ns | 7.91 ns | 7.88 ns | 7.99 ns | 8.06 ns | 7.91 ns |
| `lcg-sum` 1M | 312.87 µs | 313.17 µs | 320.08 µs | 316.75 µs | 313.30 µs | 313.26 µs | 312.65 µs | 313.08 µs |
| `checksum-bytes` 16 B | 128.30 ns | 49.65 ns | 105.40 ns | 105.01 ns | 71.13 ns | 48.41 ns | 56.45 ns | 30.67 ns |
| `transform-bytes` 16 B | 86.62 ns | 171.91 ns | 139.52 ns | 134.46 ns | 91.93 ns | 86.01 ns | 54.57 ns | 51.62 ns |
| `uppercase-ascii` 16 B | 145.64 ns | 143.48 ns | 203.36 ns | 201.05 ns | 132.59 ns | 127.54 ns | 115.97 ns | 113.96 ns |

Same-emulator baselines: `wat-aot` medians were `add` `8.20 ns`, `lcg-sum` 1M `960.22 µs`, `checksum-bytes` 16 B `28.40 ns`, `transform-bytes` 16 B `52.82 ns`, `uppercase-ascii` 16 B `111.97 ns`. Pure Kotlin medians were `add` `0.75 ns`, `lcg-sum` 1M `978.34 µs`, `checksum-bytes` 16 B `5.80 ns`, `transform-bytes` 16 B `11.23 ns`, `uppercase-ascii` 16 B `36.28 ns`.

On `rust-stack64k`, `lcg-sum` 1M was `313.04 µs` (`-Oz`) and `312.40 µs` (`-O3`). On 64 KiB and 4 KiB workloads, `LinearMemory` access dominated and stayed flat across `wasm-opt`: `checksum-bytes` 64 KiB `62.41 µs` → `62.07 µs` (`stack64k`) and `61.38 µs` → `62.02 µs` (`bump`); `transform-bytes` 64 KiB `41.19 µs` → `39.56 µs` and `36.94 µs` → `38.28 µs`; `uppercase-ascii` 4 KiB `14.06 µs` → `14.02 µs` and `14.84 µs` → `14.91 µs`.

At 16 B `checksum-bytes`, `wasm-opt` lowered `rust-stack64k` `128.30 ns` → `49.65 ns` (empty `__wasm_call_ctors` removed), `rust-lolalloc` `71.13 ns` → `48.41 ns`, and `rust-bump` `56.45 ns` → `30.67 ns` (folding `i32.const 0` into load offsets and simplifying branches, nearing `wat-aot`'s `28.40 ns`). On `transform-bytes` 16 B, `rust-stack64k-wasmopt-aot` had the same minimum (`78.40 ns` vs. `78.63 ns`), though late-run jitter raised the median to `171.91 ns`.

---

## 17. Fixed-Width SIMD128 R8 Size Impact and Host JVM Measurements

Issues `#352` and `#353` implement all 236 Fixed-Width SIMD128 instructions using the 2-`long` (`lo`, `hi`) representation defined in [ADR-0029](../../adr/0029-core-wasm-simd128-and-relaxed-simd-aot-design.md), with complex lane operations factored into stateless top-level static methods in `:runtime-aot` so R8 can tree-shake unused instructions.

### 17.1 Android R8 DEX Size Impact

Building `samples/android :app:assembleRelease` (`compileSdk 35`, `minSdk 26`, AGP `9.5.3`, Kotlin `2.5.0`, `isMinifyEnabled = true`) produced a `69,757 B` APK with `93,932 B` total uncompressed DEX (`classes.dex` `67,320 B`, `classes2.dex` `26,612 B`). None of `WasmSimdMemOps`, `WasmSimdIntOps`, `WasmSimdFloatOps`, `WasmSimdShuffleOps`, `V128Result`, or `V128Global` appeared in the R8 mapping file, confirming `0 B` DEX overhead for components that do not use SIMD128.

To establish the upper bound when every SIMD128 runtime helper is retained, all six classes were compiled directly with `d8 --release --min-api 26`:

| Target | Raw `.class` Total | Uncompressed DEX | DEX Classes | DEX Method IDs |
| :--- | ---: | ---: | ---: | ---: |
| Retained in non-SIMD Android app (`samples/android`) | — | 0 B | 0 | 0 |
| All 6 SIMD runtime classes unshaken (`d8`) | 50,281 B | 30,728 B | 6 | 218 |

Raw `.class` breakdown: `WasmSimdIntOps` `23,040 B`, `WasmSimdMemOps` `12,828 B`, `WasmSimdFloatOps` `9,846 B`, `WasmSimdShuffleOps` `1,477 B`, and `V128Result` + `V128Global` `3,090 B`. Because R8 strips unused static methods individually, the SIMD128 runtime helper overhead for a component falls between `0 B` and at most `30,728 B` depending on which instructions it uses.

### 17.2 Host JVM Scalar vs. SIMD128 Execution Time

Measured on Apple Silicon macOS with OpenJDK `21.0.13.0.2` via `./gradlew -Pwasm2kt.bench :benchmarks:benchSimd` (2 s warmup, median of five 0.7 s rounds, with exact output parity verified before timing):

| Kernel | Variant | Median | Min | Max |
| :--- | :--- | ---: | ---: | ---: |
| `xor-32k` (32 KiB byte XOR) | Scalar `i8` | 5.78 µs | 5.75 µs | 5.79 µs |
| `xor-32k` (32 KiB byte XOR) | Scalar `i64` | 10.59 µs | 10.53 µs | 10.91 µs |
| `xor-32k` (32 KiB byte XOR) | SIMD128 `v128.xor` | 13.28 µs | 13.22 µs | 13.30 µs |
| `i8-add-32k` (32 KiB wrapping byte add) | Scalar `i8` | 5.94 µs | 5.92 µs | 5.96 µs |
| `i8-add-32k` (32 KiB wrapping byte add) | SIMD128 `i8x16.add` | 13.64 µs | 13.57 µs | 13.70 µs |
| `i16-dot-16k` (16,384-element signed dot product) | Scalar `i16` | 15.95 µs | 15.92 µs | 16.03 µs |
| `i16-dot-16k` (16,384-element signed dot product) | SIMD128 `i32x4.dot_i16x8_s` | 12.00 µs | 11.97 µs | 12.04 µs |
| `f32-add-8k` (8,192-element float add) | Scalar `f32` | 12.37 µs | 12.35 µs | 12.48 µs |
| `f32-add-8k` (8,192-element float add) | SIMD128 `f32x4.add` | 16.14 µs | 16.09 µs | 16.25 µs |

On `i16-dot-16k`, coalescing 8 pairs of `i16` loads and bounds checks into each 16-byte `v128.load` reduced median runtime from `15.95 µs` to `12.00 µs`. On `xor-32k` and `i8-add-32k`, scalar `i8` loops were faster because HotSpot C2 auto-vectorizes simple byte-array loops to ARM64 NEON, whereas `LinearMemory` 64-bit loads and stores assemble bytes with shift operations for Android API 26 compatibility (also visible in `scalar-i64` at `10.59 µs`). On `f32-add-8k`, per-lane bit reinterpretation and 2-`long` packing add overhead (`16.14 µs` vs. `12.37 µs`). The primary goal of this 2-`long` SIMD128 implementation is specification-compliant compatibility for prebuilt `+simd128` components on JVM 17 and Android API 26, rather than hardware SIMD speedup. Android ART device/emulator runtime measurements for SIMD128 kernels were not collected in this step.

---

## 18. Re-Running Benchmarks

```bash
./gradlew -Pwasm2kt.bench :benchmarks:bench          # Steady state (JVM); filter with -Pwasm2kt.bench.filter=<regex>
./gradlew -Pwasm2kt.bench :benchmarks:benchOverhead  # Rust overhead variants (JVM)
./gradlew -Pwasm2kt.bench :benchmarks:benchSimd      # Scalar vs. SIMD128 core kernels (JVM)
./gradlew -Pwasm2kt.bench :benchmarks:benchTyped     # Typed bridge (builds via cargo)
./gradlew -Pwasm2kt.bench :benchmarks:coldStart      # Initial instantiation (JVM)
./gradlew -Pwasm2kt.bench :benchmarks:benchAsync     # Async & WASI 0.3 steady state (JVM)
./gradlew -Pwasm2kt.bench :benchmarks:coldStartAsync # Async & WASI 0.3 cold start (JVM)
./gradlew -Pwasm2kt.bench :benchmarks:profile -Pwasm2kt.bench.filter=regex
./gradlew :gradle-plugin:functionalTest --tests "*Wasm2KtPluginFunctionalTest*"  # Verifies R8 wire-layer stripping
./gradlew -p samples/android :benchmark:assembleReleaseAndroidTest && samples/android/benchmark/run-on-device.sh
./gradlew -p samples/android :benchmark:assembleReleaseAndroidTest && samples/android/benchmark/run-overhead-on-device.sh
samples/android/benchmark/measure-overhead-r8-size.sh
```
