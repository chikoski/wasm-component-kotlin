# Examples

> [日本語](README.ja.md)

Feature-by-feature sample code for `wasm-component-kotlin`. Every `examples/*/Main.kt` is built, compiled, and executed in CI.

| Directory | Summary | Backend / Build |
|---|---|---|
| [01-arithmetic](01-arithmetic/README.md) | Calling a minimal arithmetic component | Wasmtime (FFM) / CLI |
| [02-host-imports](02-host-imports/README.md) | Host function imports (`Imports` / `imports(...)`) and callbacks | Wasmtime (FFM) / CLI |
| [03-counter-resource](03-counter-resource/README.md) | `resource` lifecycle management (`use` / `borrow` / `own`) | Wasmtime (FFM) / CLI |
| [04-algebraic-types-and-mock](04-algebraic-types-and-mock/README.md) | Algebraic data types (`record`, `variant`, `flags`, `option`, `result`) and unit testing with `InMemoryComponentSession` | `InMemoryComponentSession` |
| [05-aot-gradle-plugin](05-aot-gradle-plugin/README.md) | `.wasm` decomposition, AOT compilation, and pure-JVM execution via the `io.github.wasm2kt` Gradle plugin | AOT (Pure JVM) / Gradle plugin |
| [06-async-streams](06-async-streams/README.md) | Pipeline combining async host imports, bidirectional `stream`, and `future` | AOT / Kotlin Coroutines |
| [07-wasi-cli](07-wasi-cli/README.md) | Standard `wasi:cli/run` component with args, env vars, stdin, and file I/O | AOT / WASI 0.3 |

For Android app samples, see [samples/android](../samples/android/README.md) and [samples/android-wasi-fs](../samples/android-wasi-fs/README.md).
