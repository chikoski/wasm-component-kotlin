# Example 05: Pure-JVM Execution with the Gradle Plugin and Default AOT Backend (`roundtrip`)

> [日本語](README.ja.md)

Uses the `io.github.wasm2kt` Gradle plugin to decompose a `.wasm` component and compile it to static JVM bytecode at build time, running on pure JVM (default `AOT` backend) without native libraries (JNI / FFM). Also supports opting out via `backend.set(Wasm2KtBackend.CHICORY)`.

---

## 1. WIT Definition ([roundtrip.wit](../../fixtures/roundtrip.wit))

Defines `import env-provider`, `export math-api`, and `flags` / `enum` / `record` / `variant` types.

---

## 2. Gradle Build Configuration ([build.gradle.kts](build.gradle.kts))

Registering a `.wasm` component and package name inside the `wasm2kt` block automatically wires up:

1. `wasm2ktDecomposeRoundtrip`: Decomposes the component into core modules, `plan.json`, and `wit.json`.
2. `wasm2ktCompileRoundtrip`: Compiles core modules to static JVM bytecode using the selected backend (default `AOT`).
3. `wasm2ktGenerateRoundtrip`: Generates Kotlin host bindings and the `RoundtripComponent` entry point.

```kotlin
plugins {
    kotlin("jvm")
    id("io.github.wasm2kt")
    application
}

wasm2kt {
    components {
        register("roundtrip") {
            source.set(file("roundtrip.wasm"))
            packageName.set("com.example.aot")
        }
    }
}
```

---

## 3. Calling from Host Code ([Main.kt](Main.kt))

Uses the same DSL (`withSession` / `imports`) as the Wasmtime backend, passing the generated `RoundtripComponent` as the first argument.

```kotlin
package com.example.aot

import com.example.aot.example.roundtrip.env_provider.EnvProvider
import com.example.aot.exports.example.roundtrip.math_api.scale

fun main() {
    val hostImports = imports(
        exampleRoundtripEnvProvider = {
            object : EnvProvider {
                override fun getMultiplier(): Int = 6
                override fun formatTag(prefix: String, code: UInt): String = "$prefix#$code"
            }
        },
    )

    withSession(RoundtripComponent, hostImports) {
        val scaled = scale(7)
        val tag = describeCode("ERR", 404u)
        val initial = ItemSummary(
            count = 10u,
            perms = Permissions.READ or Permissions.EXECUTE,
            prio = Priority.LOW,
        )
        val updated = transformSummary(initial, Action.AddCount(5u))
        println("scaled = $scaled, tag = $tag, count = ${updated.count}")
    }
}
```
