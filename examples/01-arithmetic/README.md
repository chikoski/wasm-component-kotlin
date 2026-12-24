# Example 01: Calling a Basic Arithmetic Component (`arithmetic`)

> [日本語](README.ja.md)

Generates Kotlin host bindings from a minimal WIT file with no imports (`arithmetic.wit`) and runs four arithmetic operations (`add`, `sub`, `mul`, `div`) on native Wasmtime.

---

## 1. WIT Definition ([arithmetic.wit](../../fixtures/arithmetic.wit))

```wit
package example:arithmetic@0.1.0;

/// Four basic arithmetic operations on 32-bit signed integers (s32 -> Kotlin Int)
world arithmetic {
    export add: func(a: s32, b: s32) -> s32;
    export sub: func(a: s32, b: s32) -> s32;
    export mul: func(a: s32, b: s32) -> s32;
    export div: func(a: s32, b: s32) -> s32;
}
```

---

## 2. Generate Bindings

```bash
./gradlew run --args="fixtures/arithmetic.wit -o build/examples/01-arithmetic -p com.example.arithmetic"
```

### Generated `ArithmeticWorld.kt` (excerpt)

```kotlin
package com.example.arithmetic

import java.nio.file.Path

class Session internal constructor(
    runtimeSession: ComponentSession,
) : WitSession(runtimeSession)

fun openSession(wasmPath: Path, imports: ImportsFactory = ImportsFactory.EMPTY): Session { /* ... */ }

inline fun <R> withSession(
    wasmPath: Path,
    imports: ImportsFactory = ImportsFactory.EMPTY,
    block: context(Session) () -> R,
): R = openSession(wasmPath, imports).use { session -> context(session) { block() } }

context(session: Session)
fun add(a: Int, b: Int): Int =
    session.runtimeSession.invoke(
        "add",
        listOf(a, b),
        { writer ->
            writer.int(a)
            writer.int(b)
        },
        { reader -> reader.int() },
    )
```

---

## 3. Calling from Host Code (`Main.kt`)

As shown in [Main.kt](Main.kt), call `add(...)` and sibling functions directly inside `withSession(wasmPath)`:

```kotlin
package com.example.arithmetic

import java.nio.file.Paths

fun main() {
    val wasmPath = Paths.get("fixtures/arithmetic.wasm")

    withSession(wasmPath) {
        val sum = add(20, 7)
        val diff = sub(50, 8)
        val prod = mul(-6, -7)
        val quot = div(84, 2)

        println("20 + 7   = $sum")   // 27
        println("50 - 8   = $diff")  // 42
        println("-6 * -7  = $prod")  // 42
        println("84 / 2   = $quot")  // 42
    }
}
```
