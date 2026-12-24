# WIT Type Mapping and DSL Reference

> [日本語](../../reference/type-mapping.md)

This document defines how `wasm2kt` converts WIT (WebAssembly Interface Type) constructs into Kotlin code.
Design rationale is recorded in [ADR-0006](../../adr/0006-type-mapping.md), [ADR-0011](../../adr/0011-qualified-interface-keys.md), [ADR-0012](../../adr/0012-world-at-package-top-level.md), and [ADR-0026](../../adr/0026-map-type-support.md) (Japanese).

## Quick Reference

| WIT | Kotlin |
| :--- | :--- |
| `world foo` / `world foo-world` | Top-level `Session`, `withSession`, `openSession`, `imports(...)`, and world functions/types in the configured package. File name is `FooWorld.kt` (`World` is not duplicated if already present). One world per generation ([ADR-0012](../../adr/0012-world-at-package-top-level.md), Japanese) |
| Imported `interface ns:pkg/iface` | Types in `<base>.<ns>.<pkg>.<iface>` and host-implemented `interface Iface`. Async components, standalone CLI generation, and `--interfaces-only` libraries also generate `fun Linker.add(impl: Iface)` ([ADR-0011](../../adr/0011-qualified-interface-keys.md), Japanese) |
| Exported `interface ns:pkg/iface` | Types in `<base>.exports.<ns>.<pkg>.<iface>` and top-level functions taking context parameter `IfaceExports` |
| Package name segments | Lowercase with `-` converted to `_` (`outgoing-handler` → `outgoing_handler`). Kotlin keywords get a trailing `_` (`object` → `object_`) |
| `bool` / `s8`–`s64` / `u8`–`u64` / `f32` / `f64` | `Boolean` / `Byte`–`Long` / `UByte`–`ULong` / `Float` / `Double` |
| `char` | `CodePoint` (`value: Int`; `CodePoint.of('a')`, `CodePoint.of("🎌")`) |
| `string` | `String` |
| `list<u8>` | `ByteArray` |
| `list<T>` | `List<T>` |
| `map<K, V>` | `Map<K, V>` (lifted into `LinkedHashMap`; duplicate keys use last-key-wins semantics; [ADR-0026](../../adr/0026-map-type-support.md), Japanese) |
| `option<T>` | `T?` |
| `option<T>` (where `T` is nullable, e.g., `option<option<U>>`) | `WitOption<T>` (e.g., `WitOption<U?>`) |
| `result<T, E>` | `WitResult<T, E>` (`getOrThrow()` / `getOrNull()` / `errorOrNull()` / `fold` / `map` …) |
| `tuple<A, B>` | `Tuple2<A, B>` |
| `record` / `variant` / `enum` / `flags` | `data class` / `sealed interface` / `enum class` / `@JvmInline value class` |
| `resource` (component-exported) | `AutoCloseable` class (host holds a handle) |
| `resource` (component-imported; world-level or imported interface) | Host-implemented `interface` (`WitHostResource`). Constructors and statics are members of the enclosing interface (or `Imports`) |
| `async func` (export) | `suspend fun` (AOT runtime). Suspends until the component returns without tying up the caller thread. Concurrent calls to the same session proceed in parallel; cancelling the coroutine cancels the component task ([ADR-0019](../../adr/0019-suspending-async-boundary.md), Japanese) |
| `async func` (import) | Host-implemented `suspend fun`. Other component tasks keep running while suspended; subtask cancellation cancels the coroutine. Wrap blocking APIs in `withContext(Dispatchers.IO)`. Throwing becomes a trap |
| `future<T>` | `kotlinx.coroutines.Deferred<T>`. Returned futures read when `await()`ed; passed futures are `await()`ed when read by the component |
| `stream<T>` | `kotlinx.coroutines.flow.Flow<T>` (`stream<u8>` is `Flow<ByteArray>`). Returned streams can be collected once, suspend while waiting for data, and propagate drop if stopped early. Passed streams are collected at the guest's reading pace |

Generated code depends on `org.jetbrains.kotlinx:kotlinx-coroutines-core` transitively through `runtime-api` (ADR-0019). Non-async functions are ordinary Kotlin functions that execute on the calling thread (use `withContext(Dispatchers.Default)` when calling from a UI thread). `stream` / `future` are supported at the top level of export arguments and results (nesting inside records etc. throws `UnsupportedOperationException` at runtime).

Each generated function's KDoc includes the original WIT definition (e.g., ``WIT: `lookup: func(k: string) -> option<option<s32>>` ``).

---

## 1. World and Execution Session (`Session` & Context Parameters)

A WIT `world` is generated at the **top level** of the target package (`-p` / `packageName`) ([ADR-0012](../../adr/0012-world-at-package-top-level.md), Japanese).
The file is named `<WorldName>World.kt` (`World` is not appended if the name already ends with `World`).
Because everything is placed at package top level, each invocation generates one world. If a WIT file defines multiple worlds, select one with `--world` (or `world.set(...)` in the Gradle plugin) and generate each world into its own package.

Below is the generated world structure for a default synchronous AOT component:

```kotlin
package com.example.calc

/** World-level imports (implemented by the host) */
interface Imports {
    fun log(msg: String)
}

/** Requires every import used by the world as a mandatory parameter */
fun imports(world: () -> Imports): AotImports = ...

/** Also implements marker interfaces for exported interfaces (e.g., CountersExports) */
abstract class Session internal constructor() : AutoCloseable, CountersExports

fun openSession(component: AotComponentFactory<AotImports, Session>, imports: AotImports): Session = ...

inline fun <R> withSession(
    component: AotComponentFactory<AotImports, Session>,
    imports: AotImports,
    block: context(Session) () -> R,
): R = openSession(component, imports).use { session -> context(session) { block() } }

context(session: Session)
fun add(a: Int, b: Int): Int = ...
```

For asynchronous components and standalone CLI generation, `imports(...)` returns `ImportsFactory`, `Session` extends `WitSession(runtimeSession)`, and `openSession`, `withSession`, and `withSessionBlocking` take `ComponentBackendFactory` as the first argument (plus `Path` / `ByteArray` overloads for CLI-generated mocks) and `ImportsFactory` as the second.

When using two components in the same file, `withSession` names collide; alias them with `import ... as` or qualify them with the package name.

### 1.1 `withSession` and `openSession`

* **`withSession`**: Automatically supplies `context(session: Session)` inside the block and calls `close()` on exit.
* **`openSession`**: For long-lived sessions, obtain `val session = openSession(...)`, invoke functions inside `context(session) { func() }`, and call `session.close()` when finished.

If a world has no host imports, the second parameter `imports` on `withSession`, `withSessionBlocking`, and `openSession` defaults to `AotImports.EMPTY` for synchronous AOT components and `ImportsFactory.EMPTY` for asynchronous components or standalone CLI bindings, so the second argument can be omitted (`withSession(component) { ... }`).

### 1.2 Interfaces and Package Layout ([ADR-0011](../../adr/0011-qualified-interface-keys.md), Japanese)

Interfaces map directly from WIT's `namespace:package/interface` into Kotlin packages, distinguishing interfaces with the same short name (such as `wasi:http/types` and `wasi:filesystem/types`).

```text
<base>/
  CalculatorWorld.kt                         world (Session, withSession, imports(...), world functions and types)
  WitSupport.kt                              shared helpers (WitOption, WitResult, CodePoint, etc.; plus WitSession for async/CLI bindings)
  example/calc/types/Types.kt                types and host-implemented interface for imported example:calc/types
  exports/example/calc/counters/Counters.kt  types, CountersExports marker, and top-level functions for exported example:calc/counters
```

* Package segments are lowercased with `-` replaced by `_`, and Kotlin keywords receive a trailing `_` (`object` → `object_`).
* A world that both imports and exports the same interface generates separate packages for each side.
* Mixing two versions of the same package (e.g., `wasi:http@0.2.0` and `@0.3.0`) in a single generation run is an error.
* When an interface contains a type with the same name as the interface (e.g., `resource error` in `wasi:io/error`), the interface receives an `Interface` suffix (`ErrorInterface`).

Functions in an exported interface are generated as top-level functions taking that interface's marker (e.g., `MathApiExports`) as a context parameter. Only a `Session` from a world that exports that interface implements the marker ([ADR-0012](../../adr/0012-world-at-package-top-level.md), Japanese).

```kotlin
import com.example.app.exports.example.roundtrip.math_api.scale

withSession(component, imports) {
    scale(7) // context(exports: MathApiExports)
}
```

See [Host Imports and Sharing Interfaces](../guides/host-imports.md) for host import implementation and sharing interfaces with `with`.

---

## 2. Primitive Type Mapping

| WIT Type | Kotlin Type | Notes |
| :--- | :--- | :--- |
| `bool` | `kotlin.Boolean` | |
| `s8` / `u8` | `kotlin.Byte` / `kotlin.UByte` | |
| `s16` / `u16` | `kotlin.Short` / `kotlin.UShort` | |
| `s32` / `u32` | `kotlin.Int` / `kotlin.UInt` | |
| `s64` / `u64` | `kotlin.Long` / `kotlin.ULong` | |
| `f32` (`float32`) | `kotlin.Float` | |
| `f64` (`float64`) | `kotlin.Double` | |
| `char` | `CodePoint` (`@JvmInline value class`, `value: Int`) | WIT `char` is a Unicode scalar value (up to U+10FFFF); Kotlin `Char` cannot represent surrogate pairs in one value |
| `string` | `kotlin.String` | UTF-8 string |
| `list<u8>` | `kotlin.ByteArray` | Other `list<T>` map to `List<T>`. Records/variants containing `ByteArray` generate content-based `equals` / `hashCode` / `toString` |

---

## 3. Composite and Algebraic Data Type Mapping

### 3.1 `record` → `data class`

WIT field names (`kebab-case`) convert to Kotlin property names (`camelCase`). Empty records generate ordinary classes.

```wit
record point {
    x: f32,
    y: f32,
}
```

```kotlin
data class Point(
    val x: Float,
    val y: Float,
)
```

### 3.2 `enum` → `enum class`

Each case converts to `UPPER_SNAKE_CASE`.

```wit
enum color { red, green, blue }
```

```kotlin
enum class Color {
    RED,
    GREEN,
    BLUE,
}
```

### 3.3 `flags` → `@JvmInline value class`

Generates `Boolean` properties for each flag, `or` / `and` infix operators, and constants (`UInt` for up to 32 flags, `ULong` for 33+).

```wit
flags permissions { read, write, execute }
```

```kotlin
@JvmInline
value class Permissions(val raw: UInt = 0u) {
    val read: Boolean get() = (raw and (1u shl 0)) != 0u
    val write: Boolean get() = (raw and (1u shl 1)) != 0u
    val execute: Boolean get() = (raw and (1u shl 2)) != 0u

    infix fun or(other: Permissions): Permissions = Permissions(raw or other.raw)
    infix fun and(other: Permissions): Permissions = Permissions(raw and other.raw)

    companion object {
        val NONE: Permissions = Permissions(0u)
        val READ: Permissions = Permissions((1u shl 0))
        val WRITE: Permissions = Permissions((1u shl 1))
        val EXECUTE: Permissions = Permissions((1u shl 2))
    }
}
```

### 3.4 `variant` → `sealed interface`

Payload-less cases generate `data object`; cases with payloads generate `data class`.

```wit
variant status {
    ok,
    err(string),
    code(u32),
}
```

```kotlin
sealed interface Status {
    data object Ok : Status
    data class Err(val value: String) : Status
    data class Code(val value: UInt) : Status
}
```

### 3.5 `option<T>` → `T?` (`WitOption<T>` Only When Nested)

`option<T>` maps to nullable Kotlin type `T?`.
When the inner type itself is nullable (such as `option<option<U>>`), the outer option maps to `WitOption<T>` to distinguish outer `none` from inner `none` (`Some(null)`).

```kotlin
sealed interface WitOption<out T> {
    fun getOrNull(): T? = when (this) {
        is Some -> value
        is None -> null
    }
    data class Some<out T>(val value: T) : WitOption<T>
    data object None : WitOption<Nothing>
}
```

### 3.6 `result<T, E>` → `WitResult<T, E>`

Maps to `WitResult<out T, out E>` to preserve the typed WIT error `E`. Omitted ok or error types become `Unit`.

```kotlin
sealed interface WitResult<out T, out E> {
    data class Ok<out T>(val value: T) : WitResult<T, Nothing>
    data class Err<out E>(val error: E) : WitResult<Nothing, E>
}
```

| Helper / Property | Description |
| :--- | :--- |
| `getOrThrow()` | Returns the `Ok` value, or throws `WitResultException` (holding `error`) on `Err` |
| `getOrNull()` / `errorOrNull()` | Returns the `Ok` / `Err` value, or `null` otherwise |
| `getOrElse { e -> ... }` | Returns the `Ok` value, or computes a fallback from `Err` |
| `map { }` / `mapError { }` / `fold({ }, { })` | Transformation and branching helpers |
| `isOk` / `isErr` | State checks |

### 3.7 `map<K, V>` → `Map<K, V>`

`map<K, V>` maps to Kotlin's `kotlin.collections.Map<K, V>`. Lifted maps are backed by `java.util.LinkedHashMap<K, V>`, preserving the first occurrence order of keys while applying last-key-wins semantics for duplicate keys.

Valid key types `K` are limited to the 11 non-float, non-`error-context` primitive types (`bool`, `s8`, `u8`, `s16`, `u16`, `s32`, `u32`, `s64`, `u64`, `char`, `string`) and type aliases to them. Value types `V` must not contain handle types (`own`, `borrow`, `stream`, `future`, or `error-context`).

Known constraints: records and variants containing `map<K, list<u8>>` compare `ByteArray` values inside the `Map` by reference rather than by content, and Wasmtime's typed bridge uses Rust's `std::collections::HashMap<K, V>`, so entry iteration order is unspecified on that path. See [ADR-0026](../../adr/0026-map-type-support.md) (Japanese) for details.

### 3.8 `tuple<T0, T1, ...>` and `type` Aliases

* **Tuples**: Generate `data class Tuple2<out T0, out T1>(val f0: T0, val f1: T1)` and corresponding arities.
* **Type aliases**: `type user-id = u64` generates `typealias UserId = ULong`.

---

## 4. Resources (`resource`)

* **Component-exported `resource`**: Generates a class implementing `AutoCloseable`. See [Resources and Ownership](../guides/resources-and-ownership.md) for usage and `borrow` / `own` rules.
* **Component-imported `resource` (host-defined)**: Generates an `interface` extending `WitHostResource`. See [Host Imports and Sharing Interfaces](../guides/host-imports.md#3-host-defined-resources-imported-resources).
