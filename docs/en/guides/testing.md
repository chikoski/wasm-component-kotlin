# Testing

> [日本語](../../guides/testing.md)

> [!NOTE]
> Under [ADR-0027](../../adr/0027-aot-only-recorded-oracle-and-self-hosted-decomposer.md) Phase 3, `rust-bridge`, `:runtime-wasmtime`, `:runtime-chicory`, `Wasm2KtBackend.CHICORY`, and `wasm2kt bridge` have been removed. `AOT` is now the only supported backend.

This guide covers 3 ways to test code that uses `wasm2kt`-generated bindings.

## 1. Run Gradle Plugin Outputs Directly in Unit Tests (Recommended)

Because Gradle plugin outputs default to the pure-JVM `AOT` backend, you can execute the real component directly in Android local unit tests (`testDebugUnitTest`) without an emulator or physical device.

```kotlin
// app/src/test/kotlin/com/example/app/CounterTest.kt
import com.example.app.counter.CounterComponent
import com.example.app.counter.exports.example.counter.counter_api.Counter
import com.example.app.counter.withSession
import org.junit.Assert.assertEquals
import org.junit.Test

class CounterTest {
    @Test
    fun mergeCounters() {
        val result = withSession(CounterComponent) {
            Counter(10).use { a ->
                a.increment()
                val b = Counter(31)
                Counter.merge(a, b).use { it.getValue() }
            }
        }
        assertEquals(42, result)
    }
}
```

## 2. Mock Components with `InMemoryWasmtimeSession`

When the `.wasm` binary is not yet available, or when you only want to test host logic and resource disposal (e.g. forgotten `close()` calls), you can use the generated `InMemoryWasmtimeSession` (included when generating without `--no-wasmtime`).

Replacing `WasmtimeSession.factory` makes `withSession(Paths.get("mock.wasm"))` return an in-memory mock session instead of loading the native library.

```kotlin
import com.example.arithmetic.InMemoryWasmtimeSession
import com.example.arithmetic.WasmtimeSession
import com.example.arithmetic.add
import com.example.arithmetic.withSession
import java.nio.file.Paths
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MockArithmeticTest {
    @AfterTest
    fun resetFactory() {
        WasmtimeSession.resetFactory()
    }

    @Test
    fun mockAdd() {
        var session: InMemoryWasmtimeSession? = null
        WasmtimeSession.factory = { _, imports ->
            InMemoryWasmtimeSession(imports).apply {
                session = this
                registerFunction("add") { args ->
                    (args[0] as Int) + (args[1] as Int)
                }
            }
        }

        val sum = withSession(Paths.get("unused.wasm")) {
            add(20, 22)
        }

        assertEquals(42, sum)
        assertTrue(session!!.isClosed)
    }
}
```

For an example covering resource constructors (`[constructor]counter`), methods (`[method]counter.increment`), and host imports, see [`examples/04-algebraic-types-and-mock`](../../../examples/04-algebraic-types-and-mock/README.md).

## 3. Interpret Decomposed Output with `ChicoryComponent.fromDirectory`

You can load and interpret the directory emitted by `Decomposer` (`plan.json` and `core*.wasm`) directly with Chicory without running AOT compilation. This is useful for `wasm2kt`'s own integration tests and verifying decomposition outputs. Note that when a synchronous component is generated with the default `AOT` backend, its `<Name>Component` helpers expect an `AotComponentFactory`, so set `backend.set(Wasm2KtBackend.CHICORY)` on components passed to `ChicoryComponent.fromDirectory`.

```kotlin
import wasm2kt.runtime.chicory.ChicoryComponent
import java.nio.file.Paths

val component = ChicoryComponent.fromDirectory(Paths.get("build/wasm2kt/counter/decomposed"))
withSession(component) {
    // ...
}
```
