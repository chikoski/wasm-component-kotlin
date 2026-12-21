# Example 03: Resource Lifecycle and `borrow` / `own` Ownership (`counter`)

> [日本語](README.ja.md)

Demonstrates handling WebAssembly Component Model **`resource`s (stateful handle references)** in Kotlin using `AutoCloseable` and context parameters.

---

## 1. WIT Definition ([counter.wit](../../fixtures/counter.wit))

```wit
package example:counter@0.1.0;

interface counter-api {
    /// Stateful counter resource backed by linear memory inside the Wasm component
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

---

## 2. Generate Bindings

```bash
./gradlew run --args="fixtures/counter.wit -o build/examples/03-counter-resource -p com.example.counter"
```

---

## 3. Calling from Host Code ([Main.kt](Main.kt))

```kotlin
package com.example.counter

import com.example.counter.exports.example.counter.counter_api.Counter
import java.nio.file.Paths

fun main() {
    val wasmPath = Paths.get("fixtures/counter.wasm")

    withSession(wasmPath) {
        // 1. Construct a resource: companion object invoke receives Session via context parameter
        Counter(10).use { c1 ->
            c1.increment()
            c1.increment()
            c1.add(5)
            println("c1 initial value = ${c1.getValue()}") // 17

            val c2 = Counter(25)
            c2.increment() // 26

            // 2. static function merge(a: borrow<counter>, b: own<counter>) -> counter
            //    - c1 is borrowed and remains valid after the call
            //    - c2 is owned; ownership moves to the guest and it is marked closed on the host
            Counter.merge(c1, c2).use { merged ->
                println("c1 after merge   = ${c1.getValue()}") // 17 (still alive)
                println("c2 isClosed      = ${c2.isClosed}")   // true (ownership moved)
                println("merged value     = ${merged.getValue()}") // 43
            }
            // merged handle is dropped when leaving its .use block
        }
        // c1 handle is dropped when leaving its .use block
    }
}
```
