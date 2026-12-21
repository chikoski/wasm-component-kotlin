# Example 02: Host Function Imports and FFM Upcall Callbacks (`live-calc`)

> [日本語](README.ja.md)

Demonstrates a wasm component that calls a host-provided function (`import record-calc: func(a: s32, b: s32)`).
When you implement the `Imports` interface on the host and pass it to `withSession` via `imports(...)`, the Kotlin method is invoked through a JVM Foreign Function & Memory (FFM) API upcall stub during wasm execution.

---

## 1. WIT Definition ([live_calc.wit](../../fixtures/live_calc.wit))

```wit
package example:livecalc@0.1.0;

world live-calc {
    import record-calc: func(a: s32, b: s32);
    export add: func(a: s32, b: s32) -> s32;
    export multiply: func(a: s32, b: s32) -> s32;
}
```

---

## 2. Generate Bindings

```bash
./gradlew run --args="fixtures/live_calc.wit -o build/examples/02-host-imports -p com.example.live"
```

---

## 3. Calling from Host Code ([Main.kt](Main.kt))

```kotlin
package com.example.live

import java.nio.file.Paths

fun main() {
    val wasmPath = Paths.get("fixtures/live_calc.wasm")
    val auditLog = mutableListOf<String>()

    // 1. Implement the host Imports interface and pass it to imports(...)
    //    (For imported interfaces, implement the Kotlin interface in each interface package; ADR-0011)
    val hostImports = imports(
        world = {
            object : Imports {
                override fun recordCalc(a: Int, b: Int) {
                    auditLog += "Guest requested calculation with ($a, $b)"
                }
            }
        },
    )

    // 2. Pass wasmPath and hostImports to withSession
    withSession(wasmPath, hostImports) {
        val sum = add(15, 27)
        val product = multiply(6, 7)

        println("sum = $sum, product = $product")
    }

    // 3. Inspect callbacks recorded from inside the wasm component
    auditLog.forEach(::println)
}
```
