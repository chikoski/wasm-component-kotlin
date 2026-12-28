# Host Imports and Sharing Interfaces

> [日本語](../../guides/host-imports.md)

This guide explains how to implement and pass imported functions, interfaces, and host-defined `resource`s from Kotlin, as well as how to share interface types across multiple worlds and libraries.

## 1. Implementing Host Imports and `imports(...)`

Functions and interfaces imported in WIT are implemented on the host (Kotlin) and supplied when opening a session ([ADR-0011](../../adr/0011-qualified-interface-keys.md), Japanese).

* **World-level imports**: Implement `interface Imports` at the root of the generated package.
* **Imported interfaces (e.g., `example:roundtrip/env-provider`)**: Implement the Kotlin interface (e.g., `EnvProvider`) generated in `<base>.<ns>.<pkg>.<iface>`.

The world file provides an `imports(...)` helper requiring every needed import as a mandatory parameter. Omitting one is a compile-time error.

```kotlin
import com.example.roundtrip.Imports
import com.example.roundtrip.RoundtripComponent
import com.example.roundtrip.example.roundtrip.env_provider.EnvProvider
import com.example.roundtrip.imports
import com.example.roundtrip.withSession

val hostImports = imports(
    exampleRoundtripEnvProvider = {
        object : EnvProvider {
            override fun getMultiplier(): Int = 6
            override fun formatTag(prefix: String, code: UInt): String = "$prefix#$code"
        }
    },
    // If world-level imports exist, `world = { object : Imports { ... } }` is also a parameter
)

withSession(RoundtripComponent, hostImports) {
    // ...
}
```

Each lambda is invoked every time a session opens, so stateful implementations do not leak state across sessions. To share an instance across sessions, return the same object from the lambda.

For synchronous AOT components, `imports(...)` returns `AotImports` and local host imports are invoked directly without going through `Linker`. For asynchronous components and standalone CLI generation, `imports(...)` returns `ImportsFactory`. In both cases, passing per-interface factory lambdas to `imports(...)` and supplying the result to `withSession`, `withSessionBlocking`, or `openSession` is the standard, portable call pattern.

## 2. Role and Direct Usage of `Linker` and `ImportsFactory`

`Linker` dispatches host imports by fully qualified key over the binary wire format, and `ImportsFactory` supplies a `Linker` when a session opens (typically creating a fresh `Linker` per session).

Synchronous AOT components—those that do not use async features such as `async func`, `stream`, `future`, or `error-context`—never generate `fun Linker.add` for local imports, even when combined with `with` or `:runtime-wasi`. Their `withSession`, `withSessionBlocking`, and `openSession` accept only `AotImports`, so a `Linker` cannot be passed directly to a synchronous component. Conversely, components that use `stream`, `future`, or `error-context` (even without any `async func`) take the asynchronous path (`AotComponentBackend`, `ImportsFactory`, and `Linker`).

`Linker` and `ImportsFactory` are used in three main scenarios:

* Registering and sharing host imports for asynchronous components and standalone CLI bindings
* Composing and overriding precompiled external library (`with` / `--interfaces-only`) and WASI 0.3 implementations
* Invoking host import handlers directly via `Linker.call` in unit tests and in-memory mocks

For asynchronous components and full world bindings generated via `wasm2kt generate` (without `--interfaces-only`), each imported interface and any world-level `Imports` interface generates `fun Linker.add(impl)`, and `withSession`, `withSessionBlocking`, and `openSession` accept an `ImportsFactory` or `Linker` directly. (With `--interfaces-only`, only interface types, `fun Linker.add`, and the manifest are generated, without `withSession` or `openSession`.) Wrap `Linker` creation in `ImportsFactory` when each session needs isolated state:

```kotlin
import com.example.asyncapp.AsyncAppComponent
import com.example.asyncapp.example.async_app.logger.add
import com.example.asyncapp.withSession
import wasm2kt.runtime.ImportsFactory
import wasm2kt.runtime.Linker

val hostImports = ImportsFactory {
    Linker().apply {
        add(MyLogger())
    }
}

withSession(AsyncAppComponent, hostImports) {
    // ...
}
```

`Linker` itself implements `ImportsFactory` by returning `this`, so passing a `Linker` directly shares its handlers across every session opened with it. Complete all registrations before opening a session; do not mutate a `Linker` while a session is using it. When passing a `Linker` or `ImportsFactory` directly, missing required keys are checked when the session opens and throw `IllegalArgumentException`.

When a synchronous component uses mapped external libraries via `with` or `:runtime-wasi`, pass the `ImportsFactory` (such as `wasi03Imports { ... }`) to the generated `imports(base = ...)` overload instead of passing a `Linker` directly to `withSession`. Local imports remain checked at compile time, while missing mapped keys in `base` throw `IllegalArgumentException` when the session opens. See sections 4 and 5 for details.

There is a release-size trade-off: synchronous AOT components without `with` emit no references to `Linker` or the binary wire layer, allowing R8 to strip them, whereas components using `with` mappings or async features retain `Linker` and the binary wire layer in release builds.

## 3. Host-Defined Resources (Imported Resources)

A `resource` declared at the world level or in an imported interface is implemented by the host ([ADR-0008](../../adr/0008-host-defined-resources.md), Japanese).

* The resource itself is generated as a Kotlin `interface` extending `WitHostResource` (which extends `AutoCloseable`) containing only instance methods.
* `constructor` (`new<Resource>`) and `static` functions (`<resource><Func>`) are members of the enclosing host interface (or `Imports`).

```wit
package example:host-res@0.1.0;

interface store {
    resource blob {
        constructor(init: list<u8>);
        size: func() -> u32;
        read: func() -> list<u8>;
        merge: static func(a: borrow<blob>, b: own<blob>) -> blob;
    }
}

world host-res {
    import store;
    export measure: func(b: borrow<blob>) -> u32;
}
```

```kotlin
import com.example.hostres.example.host_res.store.Blob
import com.example.hostres.example.host_res.store.Store
import com.example.hostres.imports
import com.example.hostres.measure
import com.example.hostres.withSession

class MemoryBlob(private val bytes: ByteArray) : Blob {
    override fun size(): UInt = bytes.size.toUInt()
    override fun read(): ByteArray = bytes
    override fun close() {
        // Called when the component drops its last own handle, or when the session closes
    }
}

val hostImports = imports(
    exampleHostResStore = {
        object : Store {
            override fun newBlob(init: ByteArray): Blob = MemoryBlob(init)
            override fun blobMerge(a: Blob, b: Blob): Blob = MemoryBlob(a.read() + b.read())
        }
    },
)

withSession(component, hostImports) {
    // borrow: lent only for the duration of this call; remains usable on the host afterward
    val len = measure(MemoryBlob(byteArrayOf(1, 2, 3)))
}
```

### Ownership and Lifecycle Rules

* **Passing `own` to the guest**: Ownership transfers to the component; `close()` is called when the component drops it. Passing the same object again as `own` or `borrow` while held by the component is an error ([#37](https://github.com/chikoski/wasm-component-kotlin/issues/37)).
* **Returning `own` from the guest**: Ownership returns to the host, so `close()` is not called automatically.
* **Passing `borrow` to the guest**: The object is lent only for that call. Once the call returns, the loan ends and the host can keep using it.
* **When the session closes**: `close()` is called on any `own` objects still held by the component.
* **Threading constraint**: Host-defined `resource` handles may only be exchanged during calls on the same session (same thread). Concurrent calls to the same session are serialized within the session ([#75](https://github.com/chikoski/wasm-component-kotlin/issues/75)).

## 4. Sharing Interfaces from Existing Packages (`with`)

When multiple components import the same WIT interface (such as `wasi:cli` or a shared types interface), separate Kotlin types are generated inside each component's package by default.
Using `with` maps an imported interface to an existing package so multiple components share the same precompiled types and `Linker.add` implementations ([ADR-0014](../../adr/0014-interface-mappings.md), Japanese). Even in synchronous AOT components, mapped external library boundaries connect into `Linker` via `AotMappedImportBridge`.

### Sharing via the Gradle Plugin

1. **Automatic detection (enabled by default)**: If a dependency (jar or sibling module) on the compile classpath contains `META-INF/wasm2kt/interfaces/*.json` manifests matching an imported interface version, the plugin automatically reuses that library's package (disable with `wasm2kt { useLibraryInterfaces.set(false) }`).
2. **Explicit mapping**: Call `with(interfaceName, packageName)` inside a component block.

```kotlin
wasm2kt {
    components {
        register("app") {
            source.set(file("src/main/wasm/app.wasm"))
            packageName.set("com.example.app")
            with("example:shared/types@0.1.0", "com.example.shared.example.shared.types")
        }
    }
}
```

### Sharing via the CLI

Use `--interfaces-only` to generate a shared interface library, and pass `--library` or `--with` when generating consumers.

```bash
# 1. Generate only the shared interfaces and manifest
./gradlew run --args="generate shared.wit -o build/shared-src --resources-output build/shared-res -p com.example.shared --interfaces-only"

# 2. Generate the consumer using the manifest directory/jar (or specify mappings with --with)
./gradlew run --args="generate app.wasm -o build/app-src -p com.example.app --library build/shared-res"
```

> **Limitation**: `with` can only share **imported interfaces**. Exported interface types are always generated per world.

## 5. Using the WASI 0.3 Host Implementation

On the AOT runtime, the `runtime-wasi` module provides standard WASI 0.3 host implementations for 4 packages:

* `wasi:random`
* `wasi:clocks`
* `wasi:cli`
* `wasi:filesystem`

`wasi:random` generates cryptographic and non-cryptographic random bytes. `wasi:clocks` provides monotonic and wall clocks plus asynchronous waiting. `wasi:cli` provides arguments, environment variables, exit codes, and async stdio streams. `wasi:filesystem` provides capability-based sandboxed mounts to host directories. See [ADR-0020](../../adr/0020-wasi03-filesystem-sandboxing-and-mounts.md), [ADR-0022](../../adr/0022-wasi03-scope-and-host-configuration.md), and [ADR-0034](../../adr/0034-wasi-clocks-timezone-unstable-and-wit-sync.md) (Japanese) for design details.

### Gradle Plugin Configuration

Enabling `addWasiDependency` adds `runtime-wasi` matching the plugin version. When `useLibraryInterfaces` is enabled, the manifest bundled in `runtime-wasi` is detected automatically and WASI 0.3 interface type generation is skipped.

```kotlin
wasm2kt {
    addWasiDependency.set(true)
    components {
        register("wasi-app") {
            source.set(file("src/main/wasm/app.wasm"))
            packageName.set("com.example.app")
        }
    }
}
```

### Composing `wasi03Imports` with Generated `imports`

`wasi03Imports` returns an `ImportsFactory` that builds an isolated WASI 0.3 environment per session. The configuration block is re-evaluated each time `withSession` or `openSession` opens a session, so provider lambdas for `stdin` or `stdout` allocate fresh streams per session.

Pass the result as the `base` argument to the generated world's `imports` function to supply only your app-specific imports. Providing an explicit factory for a mapped WASI parameter overrides the `base` implementation. `ImportsFactory` instances can also be combined with `+` or `Linker.addAll`.

```kotlin
val sessionOutputs = mutableListOf<ByteArrayOutputStream>()

val wasiBase = wasi03Imports {
    args("app", "--verbose")
    env("MODE" to "prod")
    stdin { ByteArrayInputStream("hello".encodeToByteArray()) }
    stdout { ByteArrayOutputStream().also { sessionOutputs += it } }
    mounts {
        readOnly("/assets", Paths.get("assets"))
        readWrite("/work", Paths.get("work"))
    }
}

val appImports = imports(
    base = wasiBase,
    exampleWasiAppAudit = { MyAuditImpl() },
)

withSession(AppComponent, appImports) {
    runSummary()
}
```

To restrict which WASI packages are exposed, set `includeRandom`, `includeClocks`, `includeCli`, or `includeFilesystem` to `false` (all default to `true`). Setting `includeFilesystem` to `false` forbids configuring `mounts`. Note that `wasi03Imports` still instantiates filesystem helper classes inside its builder even when `includeFilesystem` is `false`, so R8 cannot strip `WasiFilesystem` classes; if your component does not import `wasi:filesystem` and APK size matters, register only the packages you need (such as `Linker.addWasiRandom` or `Linker.addWasiClocks`) inside an `ImportsFactory`. `wasi:http` and `wasi:sockets` are tracked as P2.

`wasi:clocks/timezone@0.3.0` is an unstable interface (`@unstable(feature = clocks-timezone)`) in the upstream WASI specification and is omitted by default by `wasi03Imports`, `Linker.addWasi03`, and `Linker.addWasiClocks()`. Opt in explicitly by setting `includeUnstableTimezone = true` on `Wasi03.Builder`, passing a non-null `timezone` argument to `Linker.addWasiClocks`, or calling `Linker.addWasiTimezone`. `Wasi03.Builder.build` throws `IllegalArgumentException` if `includeUnstableTimezone = true` when `includeClocks = false`, or if `zoneSupplier` is assigned while either `includeClocks` or `includeUnstableTimezone` is `false`. Calling `Linker.addWasiClocks()` with its default arguments avoids referencing `WasiTimezone`, allowing R8 to strip it when unused.

### `wasi:filesystem` Sandboxing and Symlink Behavior

The standard `WasiPathDescriptor` strictly confines all operations to the preopened directory under [ADR-0020](../../adr/0020-wasi03-filesystem-sandboxing-and-mounts.md) (Japanese). Leading slashes, backslashes, NUL bytes, and `..` segments escaping the base directory fail with `ErrorCode.NotPermitted` or `ErrorCode.Invalid`.

There is an intentional specification difference from upstream `wasi:filesystem` `path-resolution.md` regarding symbolic links. Upstream `path-resolution.md` permits creating or renaming relative symlinks whose targets point outside the preopened root and enforces confinement during path resolution. Following ADR-0020, `WasiPathDescriptor` also eagerly rejects absolute or out-of-base symlinks during `symlink-at`, `rename-at`, and `readlink-at` with `ErrorCode.NotPermitted` in addition to validating during path resolution. Because `java.nio.file.Path` on JVM 17 and Android API 26 does not expose fd-relative `openat`, this design prevents out-of-sandbox links from being introduced at creation or rename time.
