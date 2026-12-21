# Example 06: Async Pipeline and Streams

> [日本語](README.ja.md)

Runs a component combining WIT `async func`, `stream`, and `future` on pure JVM, providing suspending host imports and consuming bidirectional streams and result futures with Kotlin Coroutines.

## WIT Definition

[async-pipeline.wit](../../fixtures/async-pipeline.wit) defines the host-implemented `enricher` interface and three async exports: `produce-numbers` returns a stream of integers; `process-items` accepts a stream of strings, calls the async host function, and returns a transformed stream alongside a future of the processed count; `sum-stream` consumes a stream of integers and returns their sum.

```wit
package example:async-pipeline@0.1.0;

interface enricher {
    format-item: async func(id: u32, payload: string) -> string;
}

world async-pipeline {
    import enricher;

    export produce-numbers: async func(start: u32, count: u32) -> stream<u32>;
    export process-items: async func(items: stream<string>) -> tuple<stream<string>, future<u32>>;
    export sum-stream: async func(values: stream<u32>) -> u32;
}
```

## Gradle Configuration

[build.gradle.kts](build.gradle.kts) applies `io.github.wasm2kt` and registers `async-pipeline`, automatically wiring `wasm2ktCompileAsyncPipeline` and binding generation. The generated `AsyncPipelineComponent` and support code run on the default `AOT` backend (`runtime-aot`) with no native libraries.

Key features demonstrated:

- Host `suspend fun` import implementation
- Blocking execution via `withSessionBlocking`
- Bidirectional `stream` transfer with `Flow`
- Awaiting `future` values with `Deferred`
- Concurrent consumption of a stream and future using `async`

`Enricher.formatItem` is generated as a `suspend fun`; [Main.kt](Main.kt) calls `delay` before returning the formatted string.

Returned `stream`s map to `kotlinx.coroutines.flow.Flow` and `future`s map to `kotlinx.coroutines.Deferred`. `withSessionBlocking` places the session in context and runs the block with a `CoroutineScope` receiver. For the `Pair` returned by `processItems`, collecting the `Flow` completes guest writes and resolves the paired `Deferred`; consuming both concurrently in separate `async` coroutines avoids deadlocks.

## Running

Copy `fixtures/async-pipeline.wasm` into this directory as `async-pipeline.wasm` before running:

```bash
cp ../../fixtures/async-pipeline.wasm .
./gradlew run
```

Expected output:

```text
numbers = [10, 11, 12, 13], doubledSum = 92, count = 3, formatted = [#1:ALPHA, #2:BETA, #3:GAMMA]
```
