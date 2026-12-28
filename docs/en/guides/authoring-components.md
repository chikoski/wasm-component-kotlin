# Authoring Components

> [日本語](../../guides/authoring-components.md)

> [!NOTE]
> Under [ADR-0027](../../adr/0027-aot-only-recorded-oracle-and-self-hosted-decomposer.md) Phase 3, `rust-bridge`, `:runtime-wasmtime`, `:runtime-chicory`, `Wasm2KtBackend.CHICORY`, and `wasm2kt bridge` have been removed. `AOT` is now the only supported backend.

This guide covers requirements and tips for building WebAssembly components (`.wasm`) in Rust or other languages to run on a `wasm2kt` host.

## 1. Component Requirements

The `.wasm` input expected by `wasm2kt` must be a **WebAssembly Component Model binary**, not a bare Core WebAssembly module.
See the [Feature Support Matrix](../reference/feature-support.md) for supported WIT types and features.

When targeting the Chicory backend, keep in mind WASI 0.3 coverage, `flags` limits, and composed component support.

WASI 0.3 host implementations are provided by `runtime-wasi`. Currently `wasi:random`, `wasi:clocks`, `wasi:cli`, and `wasi:filesystem` are supported; `wasi:http` and `wasi:sockets` are not yet supported. For library components that do not depend on WASI, use the `wasm32-unknown-unknown` target with `wit-bindgen`.

Starting with `wasm-tools` 1.258, `flags` types with 33 or more flags are rejected per spec limits.

For composed components with multiple sub-components, passing strings and `list`s across separate memories as well as passing `resource`s and shared tables are supported. See [ADR-0013](../../adr/0013-multi-memory-adapters.md) (Japanese) for multi-memory adapter design, and the [Feature Support Matrix](../reference/feature-support.md) for current coverage.

## 2. Example: Building a Component in Rust

This minimal workflow mirrors `fixtures/` in this repository using `wasm32-unknown-unknown`, `wit-bindgen`, and `wasm-tools component new`.

### `Cargo.toml`

```toml
[package]
name = "my-component"
version = "0.1.0"
edition = "2021"

[lib]
crate-type = ["cdylib"]

[dependencies]
wit-bindgen = "0.41"
```

### Build Commands

```bash
# 1. Build the core wasm module
cargo build --release --target wasm32-unknown-unknown

# 2. Embed the WIT definition and wrap it as a Component Model .wasm
wasm-tools component embed wit/ target/wasm32-unknown-unknown/release/my_component.wasm -o embedded.wasm
wasm-tools component new embedded.wasm -o my-component.wasm
```

If you use `cargo component` and want to avoid pulling in WASI imports, target `wasm32-unknown-unknown` or avoid stdout and environment variable access.

## 3. Pre-Checking Unsupported Features (`failOnUnsupportedFeatures`)

During Gradle builds, the `wasm2ktCheck<Name>` task inspects the decomposed `plan.json` and emits warnings if features unsupported by the chosen backend are detected (see [#39](https://github.com/chikoski/wasm-component-kotlin/issues/39) and [#78](https://github.com/chikoski/wasm-component-kotlin/issues/78)). Both `AOT` and `CHICORY` support async and WASI 0.3. If the default `AOT` backend encounters an unsupported Core Wasm feature, the compile task throws `UnsupportedWasmFeatureException` suggesting a switch to `Wasm2KtBackend.CHICORY`.

To turn unsupported feature warnings into build errors in CI, set `failOnUnsupportedFeatures.set(true)` in `build.gradle.kts`.

```kotlin
wasm2kt {
    failOnUnsupportedFeatures.set(true)
    components {
        register("myComponent") {
            source.set(file("src/main/wasm/my-component.wasm"))
            packageName.set("com.example.mycomponent")
        }
    }
}
```

## 4. Function Size and Performance

Chicory's build-time compiler lowers each wasm function into a JVM method, and `JvmMethodSplitter` in the build pipeline automatically splits large methods around a 7,500-byte target. This lets both HotSpot JVM and Android ART natively compile most functions. See [ADR-0021](../../adr/0021-split-large-chicory-methods.md) (Japanese) for details.

There are 4 size boundaries in the build pipeline:

* 64 KB JVM class file method limit
* 8,000-byte HotSpot JIT limit
* 16,383 DEX code-unit Android ART compiler limit
* 7,500-byte automatic splitting target

Functions that already exceed 64 KB during Chicory code generation emit no bytecode and fall back to the Chicory interpreter; `JvmMethodSplitter` cannot split them. If you see this warning for very large functions (such as `regex` DFAs), consider refactoring the guest function into smaller pieces.

If methods exceeding 21,000 JVM bytes or 8,000 JVM bytes remain after splitting, `wasm2ktCompileWarnings<Name>` warns about ART or HotSpot limits. On desktop or server JVMs, passing `-XX:-DontCompileHugeMethods` addresses HotSpot limit warnings. See [Troubleshooting](troubleshooting.md) and [Performance and Size](../explanation/performance.md).

## 5. Optimizing Memory, Size, and Boundary Cost for Rust Components

Rust wasm components built with default `std` have higher initial memory, larger binary size, and higher call overhead on small inputs compared to hand-written WAT. The 4 main causes are:

* Default 1 MiB stack inflating initial linear memory
* General-purpose `dlmalloc` and `std` panic formatting code increasing binary size
* One-time initialization guards at the entry of exported functions
* Allocating and freeing `Vec` and `String` on every call

Optimizations can be applied incrementally, from changing only a few flags with `std` intact to adopting `no_std` with a lightweight allocator. Reproducible comparison configurations and build scripts live in [`fixtures/src/overhead-rust-opt`](../../../fixtures/src/overhead-rust-opt).

### Shrinking Stack Size

Rust's `wasm32-unknown-unknown` target reserves a 1 MiB stack by default, giving 17 pages (1,088 KiB) of initial linear memory. Because every page is zero-initialized on session creation, the first and second `openSession` calls take longer.

Passing `-C link-arg=-zstack-size=65536` reduces the stack to 64 KiB and drops initial linear memory to 2 pages (128 KiB). When `.data` is small enough that total size stays under 64 KiB, `-zstack-size=32768` brings initial linear memory down to 1 page (verified with the `alloc-talc` configuration of `overhead-rust-opt`). Configure this persistently in `.cargo/config.toml`:

```toml
[target.wasm32-unknown-unknown]
rustflags = ["-C", "link-arg=-zstack-size=65536"]
```

Shrinking the stack increases the risk of stack overflow for deep recursion or large local arrays. Because `rustc` links `wasm32-unknown-unknown` with `--stack-first` by default, the stack grows downward from `__stack_pointer` toward address 0 while `.data` sits above it. Exceeding the stack causes an out-of-bounds access below address 0, surfaced to the host as `ComponentTrapException`. Estimate maximum call depth and stack usage and leave headroom.

### Lightweight Allocators and `no_std`

Default `std` links `dlmalloc` and panic message formatting, increasing core function count and `.data` size even for small components. Replacing `#[global_allocator]` with a lightweight allocator and moving to `#![no_std]` with `extern crate alloc` reduces both code size and static data.

Three lightweight allocators were evaluated:

* `talc`
* `lol_alloc`
* Resettable bump allocator

`talc` is a general-purpose allocator with a WebAssembly binning strategy (`WasmBinning`). It supports arbitrary allocation/deallocation order, stateful components, and holding `resource`s. Building `overhead-rust-opt` with `std` kept (`--no-default-features --features std,alloc-talc` and `-zstack-size=65536`) reduced `.wasm` size from `17,547 B` to `5,066 B` with `13` core functions and `12 B` of `.data`. However, that `std` + `talc` combination was only inspected structurally and was not included in R8 size or `:benchmarks:benchOverhead` measurements. Because `talc` maintains metadata with fixed instructions, very small single 16 B allocations can occasionally take longer than `dlmalloc`. `lol_alloc` is a compact free-list allocator paired with single-threaded `AssumeSingleThreaded` to minimize code size. Because searching the free list is linear in list length, it is not suited for workloads that retain many long-lived fragmented blocks.

Minimal `#![no_std]` + `talc` `Cargo.toml` and `src/lib.rs`:

```toml
[package]
name = "my-opt-component"
version = "0.1.0"
edition = "2021"

[lib]
crate-type = ["cdylib"]

[dependencies]
wit-bindgen = { version = "=0.63.0", default-features = false, features = ["macros", "realloc"] }
talc = "=5.2.0"

[profile.release]
opt-level = 3
lto = true
strip = true
codegen-units = 1
panic = "abort"
```

```rust
#![no_std]

extern crate alloc;

use alloc::string::String;
use alloc::vec::Vec;

#[panic_handler]
fn panic(_info: &core::panic::PanicInfo) -> ! {
    core::arch::wasm32::unreachable();
}

#[global_allocator]
static ALLOCATOR: talc::cell::TalcSyncCell<talc::wasm::WasmGrowAndClaim, talc::wasm::WasmBinning> =
    talc::cell::TalcSyncCell::new_wasm(talc::wasm::WasmGrowAndClaim);
```

To reduce allocation cost on small calls even further, you can use a resettable bump allocator. By tracking the number of live allocations and resetting the bump pointer to `__heap_base` when the count hits zero, `GlobalAlloc` behaves similarly to hand-written WAT scratch resets. However, if heap allocations persist across calls in `static`s or `resource`s, the live count never reaches zero and intermediate frees are not reclaimed. Even within a single call, memory freed by `realloc` or `Vec` growth is not reclaimed until the live count reaches zero, so peak linear memory can exceed payload size. Use it only for stateless request/response components with minimal reallocations per call.

`no_std` carries functional and maintenance trade-offs. Standard library types like `std::io`, `std::fs`, and `std::collections::HashMap` as well as many general crates are unavailable. Calling `core::arch::wasm32::unreachable` directly in `#[panic_handler]` omits panic message strings, so error messages are unavailable on failure. Setting `opt-level = "z"` shrinks `.wasm` further, but disables LLVM loop unrolling; keep `opt-level = 3` when loop throughput matters.

### Disabling the `wit-bindgen` Init Guard

By default, `wit-bindgen` inserts `run_ctors_once` at the start of every exported function. It reads a flag and branches on every call to ensure static constructors (`__wasm_call_ctors`) run only once. In pure Rust components without C/C++ static initializers or the `ctor` crate, `__wasm_call_ctors` is empty. Setting `disable_run_ctors_once_workaround: true` in `generate!` removes that load and branch.

```rust
wit_bindgen::generate!({
    path: "overhead.wit",
    world: "overhead",
    disable_run_ctors_once_workaround: true,
});
```

Enabling this option when linking crates or C libraries with static constructors skips initialization and causes misbehavior. Build without `strip = true`, inspect with `wasm-tools print` or `wasm-tools objdump`, and confirm `__wasm_call_ctors` is empty before enabling it.

### Binary Optimization with `wasm-opt`

When Binaryen's `wasm-opt` is available, you can optimize the Core Wasm module produced by `cargo build` before running `wasm-tools component new`. Rust 1.100.1's `wasm32-unknown-unknown` output emits `memory.copy`, so `--enable-bulk-memory-opt` is mandatory with `wasm-opt` version 134. The reproducible build script also enables standard flags `--enable-multivalue`, `--enable-mutable-globals`, `--enable-nontrapping-float-to-int`, and `--enable-sign-ext`. Normal Gradle builds and CI do not require `wasm-opt`.

```bash
wasm-opt -Os --strip-debug \
  --enable-bulk-memory-opt --enable-multivalue --enable-mutable-globals \
  --enable-nontrapping-float-to-int --enable-sign-ext \
  target/wasm32-unknown-unknown/release/my_opt_component.wasm \
  -o target/wasm32-unknown-unknown/release/my_opt_component.opt.wasm
wasm-tools component new \
  target/wasm32-unknown-unknown/release/my_opt_component.opt.wasm \
  -o my-opt-component.wasm
wasm-tools validate my-opt-component.wasm
```

All 4 configurations of `overhead-rust-opt` plus a baseline `std` rebuild were tested with `wasm-opt` version 134 using `-Os`, `-Oz`, and `-O3` with `--strip-debug`. For these small components, `-Os` and `-Oz` produced identical or within-2-byte outputs in most configurations; even `no_std` builds shrank ~5–7% in `.wasm` size and ~5% in uncompressed R8 DEX size. For `talc`, `lol_alloc`, and the resettable bump allocator, dead function tables and `elem` segments are eliminated, removing the indirect call table class from AOT output and dropping DEX classes from 18 to 16.

On `rust-stack64k` (with `std`), `.wasm` size dropped from `17,547 B` to `14,970 B`, core functions from 50 to 37, and `.data` from `1,117 B` to `657 B`. Because empty `__wasm_call_ctors` calls are inlined away, Host JVM `uppercase-ascii` 4 KiB dropped from `10.04 µs` to `6.67 µs` and Android ART `checksum-bytes` 16 B dropped from `128.30 ns` to `49.65 ns`.

Use these guidelines when choosing an optimization level:

* `-Os` as the default balance of code size and boundary speed
* `-Oz` to prioritize smallest code size
* `-O3` to prioritize execution speed with more aggressive inlining

In these measurements, `-Oz` did not regress `lcg-sum` (1M iterations) or 64 KiB byte-array loops on either Host JVM or ART. However, on larger components with complex control flow, `-Oz` may suppress loop unrolling or branch expansion, so `-Os` is recommended by default. Pick `-Oz` when squeezing out every byte, and `-O3` when willing to accept larger code for inlining. Specify only the required feature flags rather than `--all-features` to avoid emitting `simd128`, `tail-call`, or exception-handling instructions not yet supported by the AOT backend. Reproduce comparisons with `fixtures/src/overhead-rust-opt/build.sh --with-wasm-opt`.

### Measured Sizes and Parity Across Configurations

The 5 functions in `overhead.wit` were implemented identically across pure Kotlin, hand-written WAT, standard Rust, and `wasm-opt`-processed variants. `AotOverheadParityTest` and `OverheadParityTest` verified identical outputs across all inputs, confirmed linear memory page count does not grow across 500 repetitions of 64 KiB inputs, and verified `memory.grow` works for 128 KiB inputs. Measurements below are on `origin/main` after `#217`, with `wasm-opt` columns using version 134 `-Os --strip-debug`.

| Configuration | `.wasm` Size | Core Functions | `.data` Size | Initial Pages | R8 APK Size | Uncompressed DEX Size | DEX Methods |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `wat-aot` | 1,419 B | 7 | 0 B | 2 | 29,043 B | 16,240 B | 117 |
| `rust-aot` | 12,444 B | 25 | 186 B | 17 | 41,080 B | 37,096 B | 176 |
| `rust-stack64k-aot` | 17,547 B | 50 | 1,117 B | 2 | 45,321 B | 45,804 B | 205 |
| `rust-stack64k-wasmopt-aot` | 14,970 B | 37 | 657 B | 2 | 45,244 B | 45,540 B | 204 |
| `rust-talc-aot` | 4,868 B | 11 | 12 B | 2 | 34,173 B | 25,156 B | 161 |
| `rust-talc-wasmopt-aot` | 4,522 B | 11 | 9 B | 2 | 33,824 B | 23,872 B | 152 |
| `rust-lolalloc-aot` | 4,051 B | 11 | 23 B | 2 | 33,265 B | 23,944 B | 157 |
| `rust-lolalloc-wasmopt-aot` | 3,860 B | 10 | 20 B | 2 | 32,756 B | 22,664 B | 147 |
| `rust-bump-aot` | 2,542 B | 8 | 12 B | 2 | 31,617 B | 20,812 B | 146 |
| `rust-bump-wasmopt-aot` | 2,414 B | 8 | 9 B | 2 | 31,204 B | 19,724 B | 139 |

Rebuilding the standard `overhead-rust.wasm` baseline with current `rustc` 1.100.1 increases `std` panic code to `17,550 B`, 50 functions, `.data` `1,119 B`, and 17 initial pages (or `15,358 B`, 37 functions, `.data` `659 B` after `wasm-opt -Os --strip-debug`). `rust-stack64k-aot` uses `overhead-rust-opt` with `std` and `panic = "abort"` plus `-zstack-size=65536`, matching the baseline rebuilt on the same toolchain. Shrinking the stack alone drops initial memory from 17 pages to 2 while leaving `dlmalloc` and `std` code intact.

Combining `no_std`, a lightweight allocator, and removing the init guard (`rust-talc-aot`) cuts `.wasm` from `17,547 B` to `4,868 B` and uncompressed DEX from `45,804 B` to `25,156 B` relative to `rust-stack64k-aot` on the same `rustc` 1.100.1 toolchain. Adding `wasm-opt -Os --strip-debug` (`rust-bump-wasmopt-aot`) reaches `2,414 B` `.wasm`, `19,724 B` uncompressed DEX, 16 DEX classes, and 139 methods. On Host JVM `:benchmarks:benchOverhead`, `open-close-session` dropped from `28.96 µs` (`rust-aot`) to `19.90–21.17 µs` across all 2-page configurations. See section 16 of [Performance and Size](../explanation/performance.md) for `-Oz` / `-O3` deltas and ARM64 Android 16 emulator ART benchmarks.

### Choosing a Configuration

Three patterns cover most use cases:

* `std`-compatible configuration
* General lightweight `no_std` configuration
* Specialized stateless small-payload configuration

When existing crates or `std` APIs are needed, start with `-zstack-size=65536` and consider swapping `#[global_allocator]` to `talc` (note that R8 and benchmark numbers were not collected for `std` + `talc`). When `std` can be dropped, `#![no_std]` + `talc` + `disable_run_ctors_once_workaround: true` balances functionality and size. For stateless hot paths whose allocations finish within a single call with minimal reallocations, the resettable bump allocator achieved the smallest DEX size and fastest 16 B call time in these comparisons.
