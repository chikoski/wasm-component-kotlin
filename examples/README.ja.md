# Examples

> [English](README.md)

`wasm-component-kotlin` の機能別サンプルコード一覧です。すべての `examples/*/Main.kt` は CI でバインディング生成・コンパイル・実行が検証されています。

| ディレクトリ | 概要 | バックエンド / ビルド手段 |
|---|---|---|
| [01-arithmetic](01-arithmetic/README.ja.md) | 最小構成の四則演算コンポーネントの呼び出し | Wasmtime (FFM) / CLI |
| [02-host-imports](02-host-imports/README.ja.md) | ホスト関数のインポート（`Imports` / `imports(...)`）とコールバック | Wasmtime (FFM) / CLI |
| [03-counter-resource](03-counter-resource/README.ja.md) | `resource` のライフサイクル管理（`use` / `borrow` / `own`） | Wasmtime (FFM) / CLI |
| [04-algebraic-types-and-mock](04-algebraic-types-and-mock/README.ja.md) | 代数的データ型（`record`, `variant`, `flags`, `option`, `result`）と `InMemoryComponentSession` による単体テスト | `InMemoryComponentSession` |
| [05-aot-gradle-plugin](05-aot-gradle-plugin/README.ja.md) | `io.github.wasm2kt` Gradle プラグインによる `.wasm` 分解・AOT コンパイルと Pure JVM 実行 | AOT (Pure JVM) / Gradle プラグイン |
| [06-async-streams](06-async-streams/README.ja.md) | 非同期ホストインポート、双方向 `stream`、`future` を組み合わせたパイプライン実行 | AOT / Kotlin Coroutines |
| [07-wasi-cli](07-wasi-cli/README.ja.md) | 標準 `wasi:cli/run` コンポーネントによる引数・環境変数・標準入力・ファイル読み書きの実行 | AOT / WASI 0.3 |

Android アプリへの組み込みサンプルは [samples/android](../samples/android/README.ja.md) と [samples/android-wasi-fs](../samples/android-wasi-fs/README.ja.md) を参照してください。
