# Documentation Index

> [日本語](../index.md)

`wasm2kt` generates Kotlin host bindings from WebAssembly components.
It provides the pure-JVM `AOT` and `CHICORY` execution backends (with Android support) as well as native execution via `Wasmtime` through a Rust bridge. In the `io.github.wasm2kt` Gradle plugin, the custom `AOT` backend is the default for both synchronous and asynchronous components.

Choose a starting point based on your role and goal.

## By Audience

| Audience | Goal | Reading Order |
| :--- | :--- | :--- |
| **Android app developers** | Embed and call a `.wasm` component in an Android app | [Android Quickstart](tutorials/android-quickstart.md) → [Gradle Plugin](reference/gradle-plugin.md) → [Type Mapping](reference/type-mapping.md) |
| **Kotlin/JVM developers (pure JVM)** | Compile `.wasm` at build time and call it without native libraries | [Kotlin/JVM Quickstart](tutorials/jvm-quickstart.md) → [Gradle Plugin](reference/gradle-plugin.md) → [Type Mapping](reference/type-mapping.md) |
| **Server JVM developers (Wasmtime)** | Generate bindings via CLI and execute natively with Wasmtime | [Wasmtime Quickstart](tutorials/wasmtime-quickstart.md) → [CLI Reference](reference/cli.md) → [Choosing a Backend](guides/choosing-a-backend.md) |
| **Component authors** | Build `.wasm` components that run on a `wasm2kt` host | [Authoring Components](guides/authoring-components.md) → [Feature Support Matrix](reference/feature-support.md) |
| **Contributors and maintainers** | Check build/test workflows, internals, and design decisions | [CONTRIBUTING.md](../../CONTRIBUTING.md) → [Architecture](explanation/architecture.md) → [ADRs (Japanese)](../adr/README.md) → [STATUS.md (Japanese)](../STATUS.md) |

---

## All Documents

### Tutorials (`tutorials/`)

* [Android Quickstart](tutorials/android-quickstart.md): Compile `.wasm` at build time with the Gradle plugin and call it from an Android app
* [Kotlin/JVM Quickstart](tutorials/jvm-quickstart.md): Call components from Kotlin/JVM using the Gradle plugin and the default `AOT` backend
* [Wasmtime Quickstart](tutorials/wasmtime-quickstart.md): Generate bindings with the `wasm2kt` CLI and run them on the Wasmtime bridge
* [Examples (`examples/`)](../../examples/README.md): Runnable samples covering arithmetic, host imports, `resource`, unit testing, the Gradle plugin, async streams, and WASI 0.3 CLI

### Guides (`guides/`)

* [Choosing a Backend](guides/choosing-a-backend.md): Differences between `AOT`, `CHICORY`, and Wasmtime's generic vs. typed bridges
* [Host Imports and Sharing Interfaces](guides/host-imports.md): `imports(...)`, `Linker`, host-defined `resource`s, and mapping existing packages (`with`)
* [Resources and Ownership](guides/resources-and-ownership.md): Component-defined `resource`s, `own` vs. `borrow`, and `AutoCloseable`
* [Errors and Traps](guides/errors-and-traps.md): `ComponentTrapException`, instance poisoning, and how host argument errors differ
* [Testing](guides/testing.md): Unit tests with Gradle-generated bindings, `InMemoryComponentSession`, and `ChicoryComponent.fromDirectory`
* [Authoring Components](guides/authoring-components.md): Supported WIT features, building with Rust, and pre-checking unsupported features
* [Troubleshooting](guides/troubleshooting.md): JDK and Gradle daemon setup, native bridge discovery, large wasm functions, and more

### Reference (`reference/`)

* [WIT Type Mapping and DSL](reference/type-mapping.md): Mapping from WIT types, worlds, and interfaces to generated Kotlin code
* [Gradle Plugin](reference/gradle-plugin.md): `wasm2kt` extension DSL, generated tasks, outputs, and caching behavior
* [CLI Reference](reference/cli.md): Options for `wasm2kt generate` and `wasm2kt bridge`
* [Feature Support Matrix](reference/feature-support.md): Backend-by-backend support for WIT, Canonical ABI, and WASI
* [Compatibility and Version Requirements](reference/compatibility.md): JDK, Kotlin, Gradle, AGP, Android `minSdk`, Wasmtime, Rust, and `wasm-tools`

### Explanation and Benchmarks (`explanation/`)

* [Architecture](explanation/architecture.md): Module layout, code generation, pure-JVM `AOT` and `CHICORY` backends, and the Wasmtime bridge
* [Build Pipeline](explanation/build-pipeline.md): Decomposition, AOT compilation, code generation, and typed bridge build pipelines
* [Call Path](explanation/call-path.md): Direct `DirectCanonicalAbi` binding path for default `AOT` sync vs. the binary `WitWriter` / `WitReader` path
* [Performance and Size](explanation/performance.md): JVM and ART per-call timings, initial instantiation, and APK size measurements

### Records (`adr/`, `notes/`, `archive/` — Japanese)

* [Project Status and Action Items (`STATUS.md`)](../STATUS.md)
* [Architecture Decision Records (`adr/`)](../adr/README.md)
* [Working Notes (`notes/`)](../notes/phase1-implementation-tasks.md)
* [Historical Records (`archive/`)](../archive/SPEC.md)
* [Changelog (`CHANGELOG.md`)](../../CHANGELOG.md)
