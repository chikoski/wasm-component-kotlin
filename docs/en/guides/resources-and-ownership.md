# Resources and Ownership

> [日本語](../../guides/resources-and-ownership.md)

This guide explains the lifecycle of component-exported `resource`s (guest-defined resources) and ownership semantics for `borrow<T>` and `own<T>`.
For component-imported `resource`s (host-defined resources), see [Host Imports and Sharing Interfaces](host-imports.md#3-host-defined-resources-imported-resources).

## 1. Generated Class

A `resource` inside an exported interface is generated in that interface's package (`<base>.exports.<ns>.<pkg>.<iface>`) as a class implementing `AutoCloseable`.

```wit
package example:counter@0.1.0;

interface counter-api {
    resource counter {
        constructor(init: s32);
        increment: func();
        add: func(delta: s32);
        get-value: func() -> s32;
        merge: static func(a: borrow<counter>, b: own<counter>) -> counter;
    }
}

world counter-world {
    export counter-api;
}
```

The generated `Counter` class looks like this:

```kotlin
package com.example.counter.exports.example.counter.counter_api

class Counter internal constructor(
    private val session: WitSession?,
    val handle: Int,
) : AutoCloseable {
    var isClosed: Boolean = false
        internal set

    fun increment() { /* ... */ }
    fun add(delta: Int) { /* ... */ }
    fun getValue(): Int { /* ... */ }

    override fun close() {
        if (!isClosed) {
            isClosed = true
            session?.runtimeSession?.dropResource(handle)
        }
    }

    companion object {
        context(exports: CounterApiExports)
        operator fun invoke(init: Int): Counter { /* ... */ }

        context(exports: CounterApiExports)
        fun merge(a: Counter, b: Counter): Counter { /* ... */ }
    }
}
```

## 2. Construction and Disposal (`.use { ... }`)

* `companion object`'s `operator fun invoke` takes `context(exports: CounterApiExports)` (a marker interface implemented by the world's `Session`), so you can construct instances with `Counter(10)` inside a `withSession` block.
* The instance retains its `session` internally, so `close()` needs no context parameter. Exiting Kotlin's standard `.use { ... }` block calls `dropResource`.

```kotlin
withSession(CounterComponent) {
    Counter(10).use { c ->
        c.increment()
        println(c.getValue()) // 11
    } // resource.drop runs here
}
```

## 3. `borrow<T>` vs. `own<T>`

WIT distinguishes borrowing a resource (`borrow<T>`) from transferring ownership (`own<T>`). Both map to the same Kotlin type `Counter`, but their post-call state differs:

* **`borrow<T>`**: Passes only the handle. After the call finishes, `isClosed` stays `false` and you can continue calling methods on it.
* **`own<T>`**: Transfers ownership to the component. When the call returns successfully, `isClosed` becomes `true`. Even if wrapped in an outer `.use` block, it will not be double-dropped.

```kotlin
withSession(CounterComponent) {
    Counter(10).use { a ->
        val b = Counter(32)
        // merge(a: borrow<counter>, b: own<counter>) -> counter
        Counter.merge(a, b).use { merged ->
            println(a.getValue())      // 10 (borrowed, still usable)
            println(b.isClosed)        // true (consumed as own)
            println(merged.getValue()) // 42
        }
    }
}
```

## 4. Handle Validation ([#76](https://github.com/chikoski/wasm-component-kotlin/issues/76))

Before entering the component, generated code validates resource arguments and receivers:

* **Already closed or moved resource**: Throws `IllegalStateException` (`"Resource Counter(handle=...) is already closed or moved"`).
* **Resource from another session**: Handles are scoped per session, so passing a resource belonging to a different session throws `IllegalStateException` (`"Resource Counter(handle=...) belongs to another session"`).
* **Pre-call argument error**: If another argument fails validation before entering the component, `own` arguments are not consumed and remain valid.

Because these are treated as host usage errors, the session is not poisoned and remains usable ([Errors and Traps](errors-and-traps.md)).
