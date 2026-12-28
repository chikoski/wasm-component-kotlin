# Troubleshooting

> [日本語](../../guides/troubleshooting.md)

> [!NOTE]
> Under [ADR-0027](../../adr/0027-aot-only-recorded-oracle-and-self-hosted-decomposer.md) Phase 3, `rust-bridge`, `:runtime-wasmtime`, `:runtime-chicory`, `Wasm2KtBackend.CHICORY`, and `wasm2kt bridge` have been removed. `AOT` is now the only supported backend.

Common symptoms, causes, and fixes.

## Build and Environment

### Gradle fails immediately because JDK 21 cannot be found

* **Cause**: The build-time tools (`tooling` and `gradle-plugin`) are compiled for JDK 21, so the Gradle daemon must run on JDK 21.
* **Fix**:
  1. Ensure `gradle/gradle-daemon-jvm.properties` contains `toolchainVersion=21` (already configured in this repository and `samples/android`).
  2. If JDK 21 is installed but Gradle cannot find it, set the path in `~/.gradle/gradle.properties` (example for macOS Homebrew):
     ```properties
     org.gradle.java.installations.paths=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home
     ```

### `wasm-tools exited with code ...` or `wasm-tools` not found

* **Cause**: The CLI (`wasm2kt generate` / `wasm2kt bridge`) and `integration-tests` invoke `wasm-tools` to extract the JSON AST from `.wit` / `.wasm` files. (The Gradle plugin's pure-JVM path does not use `wasm-tools`.)
* **Fix**: `wasm2kt generate` uses the self-hosted `Decomposer` and requires no external `wasm-tools`. For conformance tests or fixture generation, install `wasm-tools` (CI uses `1.258.0`) or set the `WASM_TOOLS_BIN` environment variable.
  ```bash
  cargo install wasm-tools --version 1.258.0 --locked
  ```

### Generation fails on WIT containing multiple versions of the same package

* **Cause**: Kotlin package names omit versions (`<base>.<ns>.<pkg>.<iface>`), so a single generation run cannot include two different versions of the same package (e.g., `wasi:http@0.2.0` and `wasi:http@0.3.0`) ([ADR-0011](../../adr/0011-qualified-interface-keys.md), Japanese).
* **Fix**: Align the versions of your WIT dependencies or generate separate worlds.

---

## Wasmtime Backend (Runtime)

### Native bridge (`libwasm2kt_wasmtime_bridge`) not found

* **Cause**: `runtime-wasmtime` could not locate the shared library.
* **Fix**: `BridgeLibrary` searches in the following order ([#65](https://github.com/chikoski/wasm-component-kotlin/issues/65)). Place the library in one of these locations:
  1. JVM system property `-Dwasm2kt.bridge.lib=/path/to/libwasm2kt_wasmtime_bridge.dylib` (`.so` on Linux, `.dll` on Windows)
  2. Environment variable `WASM2KT_BRIDGE_LIB`
  3. `META-INF/wasm2kt/native/<platform>/` on the classpath (output directory from `wasm2kt bridge --build --resources-output`)
  4. `rust-bridge/target/release/` under the repository root (requires running `cargo build --release --manifest-path rust-bridge/Cargo.toml`)

### `UnsupportedOperationException` or `IllegalCallerException` (`java.lang.foreign`)

* **Cause**: Missing JVM arguments required for the FFM API on Java 21.
* **Fix**: Add `--enable-preview` and `--enable-native-access=ALL-UNNAMED` to `jvmArgs`.

### Passing `.cwasm` to `withSession` fails

* **Cause**: `.cwasm` files contain unverified native machine code, so `withSession` / `openSession` reject them to prevent accidental loading ([#33](https://github.com/chikoski/wasm-component-kotlin/issues/33)).
* **Fix**: Use `withPrecompiledSession` / `openPrecompiledSession` for trusted `.cwasm` files created by your own build.

---

## AOT (Default) and CHICORY Backends (Build & Runtime)

### `UnsupportedWasmFeatureException` on the default AOT backend

If a component uses a Core Wasm feature or instruction not yet supported by the `AOT` backend, the compile task throws `UnsupportedWasmFeatureException`. The message lists the core module index, function index, feature/instruction name, and instructions to switch to `Wasm2KtBackend.CHICORY`. Set `backend.set(Wasm2KtBackend.CHICORY)` on that component or globally in the `wasm2kt` extension block.

### Build warning: `uses features this backend does not support yet`

* **Cause**: The component uses features unsupported by the backend (such as fixed-length lists `list<T, N>` or unsupported built-ins; [#39](https://github.com/chikoski/wasm-component-kotlin/issues/39)).
* **Fix**: It still runs as long as those code paths are not invoked; calling them throws at runtime. To fail at build time instead, set `wasm2kt { failOnUnsupportedFeatures.set(true) }`.

### Build warnings about method sizes

The `wasm2ktCompileWarnings<Name>` task emits 3 kinds of size-limit warnings after Chicory compilation:

* Interpreter fallback warning
* Android ART compiler instruction-limit warning
* HotSpot JIT limit warning

`are too large for a JVM method and will be interpreted` means the original wasm function exceeded the 64 KB JVM method limit; Chicory emits no bytecode for it, so `JvmMethodSplitter` cannot split it. Split the function in the guest source.

`exceed ART's compiler instruction limit` means methods that may exceed the 16,383 DEX code-unit limit remain even after automatic splitting. `JvmMethodSplitter` targets 7,500 JVM bytes, but dispatch methods excluded by name filtering or methods that cannot satisfy extraction criteria can stay over the limit. Those methods are skipped by `dex2oat` and JIT and run in the ART interpreter.

`exceed HotSpot's 8,000-byte JIT limit` means methods over 8,000 JVM bytes remain after splitting (e.g., dispatch methods containing table branches). On desktop or server JVMs, pass `-XX:-DontCompileHugeMethods`.

When benchmarking compute performance on Android, use a non-`debuggable` build such as `nonMinifiedRelease` instead of `debug`. With `debuggable` enabled, `cmd package compile -m everything` leaves `dexopt` in `verify` mode and AOT compilation does not take effect. See [ADR-0021](../../adr/0021-split-large-chicory-methods.md) (Japanese) and [Performance and Size](../explanation/performance.md).
