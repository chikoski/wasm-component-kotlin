# Gradle Plugin Reference (`io.github.wasm2kt`)

> [日本語](../../reference/gradle-plugin.md)

> [!NOTE]
> Under [ADR-0027](../../adr/0027-aot-only-recorded-oracle-and-self-hosted-decomposer.md) Phase 3, `rust-bridge`, `:runtime-wasmtime`, `:runtime-chicory`, `Wasm2KtBackend.CHICORY`, and `wasm2kt bridge` have been removed. `AOT` is now the only supported backend.

`io.github.wasm2kt` is a Gradle plugin that decomposes and compiles `.wasm` components and generates Kotlin bindings at build time.
It supports Kotlin/JVM and Android application and library projects. The default backend is `AOT`, and you can switch to `CHICORY` via the `backend` property.

## 1. Configuration DSL (`wasm2kt`)

```kotlin
import wasm2kt.gradle.Wasm2KtBackend

plugins {
    id("io.github.wasm2kt")
}

wasm2kt {
    // Optional (all values below are defaults)
    backend.set(Wasm2KtBackend.AOT)
    addRuntimeDependency.set(true)
    failOnUnsupportedFeatures.set(false)
    useLibraryInterfaces.set(true)

    components {
        register("calculator") {
            source.set(file("src/main/wasm/calculator.wasm"))
            packageName.set("com.example.calculator")
            // backend.set(Wasm2KtBackend.CHICORY)
            // world.set("calculator")
            // with("wasi:filesystem/types@0.3.0", "wasm2kt.wasi.wasi.filesystem.types")
        }
    }
}
```

### `Wasm2KtExtension` Properties

| Property | Type | Default | Description |
| :--- | :--- | :--- | :--- |
| `backend` | `Property<Wasm2KtBackend>` | `Wasm2KtBackend.AOT` | Default backend for components that do not override `backend` |
| `addRuntimeDependency` | `Property<Boolean>` | `true` | Adds only the required runtime (`runtime-aot` and/or `runtime-chicory`) to `implementation` based on registered components |
| `failOnUnsupportedFeatures` | `Property<Boolean>` | `false` | Fails the build instead of warning when the check task detects unsupported types or built-ins |
| `useLibraryInterfaces` | `Property<Boolean>` | `true` | Reads `META-INF/wasm2kt/interfaces/*.json` on the classpath to skip regenerating shared interfaces |
| `addWasiDependency` | `Property<Boolean>` | `false` | Adds `io.github.wasm2kt:runtime-wasi` to `implementation` |
| `components` | `NamedDomainObjectContainer<Wasm2KtComponent>` | empty | Container for component definitions to build |

When `addRuntimeDependency` is enabled and all components use the default `Wasm2KtBackend.AOT`, only `runtime-aot` is added to `implementation` (not `runtime-chicory`). Mixed configurations add both. When `addWasiDependency` is enabled, WASI 0.3 components work on both `AOT` and `CHICORY` without extra configuration.

### `Wasm2KtComponent` (`components.register("<name>")`) Properties and Methods

| Property / Method | Type | Required | Description |
| :--- | :--- | :--- | :--- |
| `source` | `RegularFileProperty` | Required | Input `.wasm` component binary |
| `packageName` | `Property<String>` | Required | Target package name for generated Kotlin bindings and `<Name>Component` |
| `backend` | `Property<Wasm2KtBackend>` | Optional | Backend override for this component; inherits `wasm2kt.backend` when unset |
| `world` | `Property<String>` | Optional | Selects the target world when the component WIT defines multiple worlds |
| `interfaceMappings` | `MapProperty<String, String>` | Optional | Maps imported fully qualified interface names to existing Kotlin packages |
| `with(interfaceName, packageName)` | function | — | Convenience wrapper for `interfaceMappings.put(interfaceName, packageName)` |

---

## 2. Outputs

For each registered component (e.g., `register("calculator")`), the plugin generates:

| Output | Location | Contents |
| :--- | :--- | :--- |
| Kotlin bindings | `build/wasm2kt/<name>/kotlin/` | Generated WIT types, `Session`, `withSession`, `openSession`, `imports(...)`, and exported functions |
| `<Name>Component` | Same directory, at `packageName` root | Implements `AotComponentFactory` for `AOT` sync, or `ComponentBackendFactory` for `CHICORY` and `AOT` async |
| `wasm2kt-<name>.jar` | `build/wasm2kt/<name>/wasm2kt-<name>.jar` | Compiled core modules and resources, automatically added to `implementation` |

The contents of `wasm2kt-<name>.jar` depend on the selected backend. `AOT` packages only the ASM-generated `CoreNInstance` classes and static `.data` segment files (no `.meta` or `plan.json`). `CHICORY` packages core classes plus `.meta` files and `plan.json`. When a synchronous component uses the default `AOT` backend, `openSession`, `withSession`, and `withSessionBlocking` accept only `AotComponentFactory`, rejecting `ComponentBackendFactory` or `Path` at compile time. For async and WASI 0.3 components on `AOT`, `<Name>Component` implements `ComponentBackendFactory` backed by `AotComponentBackend`, preserving the existing async session API. The plugin also automatically adds `-Xcontext-parameters` to Kotlin compile tasks.

---

## 3. Registered Gradle Tasks

Where `<Cap>` is the PascalCase form of `<name>`:

| Task Name | Type | Description |
| :--- | :--- | :--- |
| `wasm2ktDecompose<Cap>` | `Wasm2KtDecomposeTask` | Decomposes `.wasm` into `core*.wasm`, `plan.json`, and `wit.json` using the self-hosted `Decomposer` |
| `wasm2ktCheck<Cap>` | `Wasm2KtCheckTask` | Validates the decomposed plan against the selected backend and scans `core*.wasm` for SIMD feature flags |
| `wasm2ktVerifyAndroidApi<Cap><Variant>` | `Wasm2KtVerifyAndroidApiTask` | Verifies per-variant Android `minSdk >= 33` requirements when a component uses Relaxed SIMD ([ADR-0028](../../adr/0028-relaxed-simd-android-api-33-requirement.md), Japanese) |
| `wasm2ktCompile<Cap>` | `Wasm2KtCompileTask` | Emits JVM bytecode and packages the jar using Chicory AOT or the custom AOT compiler |
| `wasm2ktGenerate<Cap>` | `Wasm2KtGenerateTask` | Generates Kotlin bindings and static `<Name>Component` wiring for the selected backend |
| `wasm2ktCheckWarnings<Cap>` / `wasm2ktCompileWarnings<Cap>` | `Wasm2KtWarningsTask` | Replays check and compile warnings on every build, including cache hits |

Because unsupported feature checks live in `wasm2ktCheck<Cap>`, switching the same `.wasm` between `CHICORY` and `AOT` reuses the cached `wasm2ktDecompose<Cap>` output. `wasm2ktCheck<Cap>` runs the feature checks from [#39](https://github.com/chikoski/wasm-component-kotlin/issues/39) and accepts both sync and async components on `Wasm2KtBackend.AOT`. The replay mechanism ([#78](https://github.com/chikoski/wasm-component-kotlin/issues/78)) ensures warnings stay visible even when upstream tasks hit the cache.

On the Chicory backend, `wasm2ktCompile<Cap>` runs `JvmMethodSplitter` per [ADR-0021](../../adr/0021-split-large-chicory-methods.md) (Japanese) to split `func_<N>` methods exceeding 7,500 JVM bytes. If methods such as `call_dispatch_0` still trigger the 8,000-byte warning, desktop/server JVMs can pass `-XX:-DontCompileHugeMethods` to keep them JIT-compiled. On the `AOT` backend, IR splitting runs on the structured CFG before bytecode emission, so there is no 64 KB interpreter fallback; `AotComponentCompiler.warningsFor` reports only methods exceeding both the Android ART instruction limit and HotSpot's 8,000-byte limit.

---

## 4. Caching and Classloader Isolation

Key build-time caching and isolation mechanisms:

* Build cache support
* Warning replay on cache hits
* Configuration cache compatibility
* Worker classloader isolation

`Decompose`, `Check`, `VerifyAndroidApi`, `Compile`, and `Generate` are all `@CacheableTask` tasks, and jar outputs use fixed timestamps for reproducibility. Only the lightweight per-variant `wasm2ktVerifyAndroidApi<Cap><Variant>` task takes Android `minSdk` as an input, keeping `Decompose`, `Check`, `Compile`, and `Generate` build caches unpolluted while failing hard (regardless of `failOnUnsupportedFeatures`) when a Relaxed SIMD component targets an Android variant with `minSdk < 33`. Output-less `Wasm2KtWarningsTask` tasks are attached via `finalizedBy` so warnings still print when upstream tasks are `UP-TO-DATE` or `FROM-CACHE`. Because configuration time never references `tooling` classes and passes the backend as a string to workers, the Gradle Configuration Cache remains intact. Build-time tools execute inside `classLoaderIsolation` workers via the `wasm2ktTooling` configuration, avoiding ASM version conflicts with the Android Gradle Plugin. See [ADR-0004](../../adr/0004-isolated-tooling-classloader.md) and [ADR-0028](../../adr/0028-relaxed-simd-android-api-33-requirement.md) (Japanese).

---

## 5. Migration Guide from `CHICORY`

Starting with `0.2.0-SNAPSHOT`, the default backend switched from `Wasm2KtBackend.CHICORY` to `Wasm2KtBackend.AOT`. Check the following when upgrading or reverting specific components to `CHICORY`:

* Entry-point parameter type changes on `openSession`, `withSession`, and `withSessionBlocking`
* Build errors on unsupported Core Wasm features and how to opt out
* Dependency changes when using `addRuntimeDependency.set(false)`
* Notes for `with` mappings and shared libraries

### Entry-Point Type Change to `AotComponentFactory`

When a synchronous component uses the default `AOT` backend, generated `openSession`, `withSession`, and `withSessionBlocking` accept only `AotComponentFactory` instead of `ComponentBackendFactory`. Callers abstracted over `ComponentBackendFactory` or tests passing `ChicoryComponent.fromDirectory` directly will fail to compile. Explicitly set `Wasm2KtBackend.CHICORY` on components that need the `ComponentBackendFactory` contract or `fromDirectory`. Async and WASI 0.3 components continue to implement `ComponentBackendFactory` on `<Name>Component` even under default `AOT`.

```kotlin
// Opt out a single component back to CHICORY in build.gradle.kts
wasm2kt {
    components {
        register("legacyComponent") {
            source.set(file("src/main/wasm/legacy-component.wasm"))
            packageName.set("com.example.legacy")
            backend.set(Wasm2KtBackend.CHICORY)
        }
    }
}
```

### Handling `UnsupportedWasmFeatureException`

If the default `AOT` backend encounters an unsupported Core Wasm instruction or feature, `wasm2ktCompile` (or in-memory generation) throws `UnsupportedWasmFeatureException`. The message includes module index, function index, feature name, and instructions to set `backend.set(Wasm2KtBackend.CHICORY)`. You can switch either an individual component or the entire extension block to `CHICORY`.

```kotlin
// Switch the project-wide default back to CHICORY
wasm2kt {
    backend.set(Wasm2KtBackend.CHICORY)
}
```

### Dependencies When `addRuntimeDependency.set(false)`

With the default `addRuntimeDependency = true`, `runtime-aot` and/or `runtime-chicory` are added automatically. If you disable it and declare dependencies manually, replace `io.github.wasm2kt:runtime-chicory:0.2.0-SNAPSHOT` with `io.github.wasm2kt:runtime-aot:0.2.0-SNAPSHOT` (keep both if mixing `AOT` and `CHICORY` components).

```kotlin
dependencies {
    implementation("io.github.wasm2kt:runtime-aot:0.2.0-SNAPSHOT")
    // Add only if some components still use CHICORY
    // implementation("io.github.wasm2kt:runtime-chicory:0.2.0-SNAPSHOT")
}
```

### Behavior with `with` Mappings and External Libraries

Components that share interfaces with external libraries via `with` work on default `AOT` with no extra setup. Local exports and world-local host imports bind directly via `DirectCanonicalAbi`, while only external interfaces mapped with `with` go through `AotMappedImportBridge` to `Linker`. For purely synchronous components without `with` mappings, R8 shrinking in release builds removes `WitWriter`, `Linker`, and `AsyncAbi` classes.
