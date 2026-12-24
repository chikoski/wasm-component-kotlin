# バックエンドの選び方

> [English](../en/guides/choosing-a-backend.md)

> [!NOTE]
> [ADR-0027](../adr/0027-aot-only-recorded-oracle-and-self-hosted-decomposer.md) Phase 3 に基づき、`rust-bridge`、`:runtime-wasmtime`、`:runtime-chicory`、`Wasm2KtBackend.CHICORY`、および `wasm2kt bridge` は削除しました。現在の対象バックエンドは `AOT` のみです。

`wasm2kt` は、同じ生成コードのワールド DSL に対して純 JVM バックエンドの `AOT` と `CHICORY`、および `Wasmtime` の汎用ブリッジと型付きブリッジを提供します。Gradle プラグインでは既定が `AOT` であり、オプトアウト設定で `CHICORY` へ切り替えられます。
実行環境、ビルド時のツール要件、コンポーネントの特性に合わせて選んでください。

## 比較

| 項目 | AOT と CHICORY（Gradle プラグイン） | Wasmtime（汎用ブリッジ） | Wasmtime（型付きブリッジ） |
| :--- | :--- | :--- | :--- |
| **実行方式** | 既定 `AOT` は静的 JVM バイトコードへ直接変換、オプトアウト `CHICORY` は Chicory コンパイラで変換し純 JVM で実行 | 実行時に `.wasm`（または `.cwasm`）を Wasmtime でネイティブ実行。値は `Val` を経由 | 実行時に Wasmtime でネイティブ実行。値は生成した Rust の型で直接受け渡す |
| **対象環境** | Android（`minSdk 26+`）、JVM 17 以上 | デスクトップ / サーバー JVM（JDK 21+） | デスクトップ / サーバー JVM（JDK 21+） |
| **ビルド時の要件** | JDK 21 のみ（`cargo`・`wasm-tools` 不要） | `cargo`（1 回のみ）、`wasm-tools` | コンポーネント変更時に `cargo`、`wasm-tools` |
| **ネイティブライブラリ** | 不要（`.jar` / `.dex` のみ） | 共通の共有ライブラリ 1 つ | プロジェクト専用の共有ライブラリ 1 つ |
| **小さな呼び出し（`add(s32, s32)`）** | JVM 約 0.2 µs / ART 約 2〜6 µs | JVM 約 0.5〜1.0 µs | JVM 約 0.7〜0.9 µs |
| **64 KiB の `list<u8>` 往復** | JVM 約 12〜27 µs / ART 約 0.3 ms | JVM 約 3.4〜5.7 ms | JVM 約 29 µs |
| **計算性能（小さな関数）** | Wasmtime の約 1.1〜3 倍 | 基準（1x） | 基準（1x） |
| **大きな wasm 関数** | ビルド時に 7,500 バイト単位で自動分割します。64 KB 超の関数はインタプリタ実行になり、分割後に 8,000 バイトを超えるメソッドは HotSpot で要フラグです | 影響なし | 影響なし |
| **async / WASI 0.3** | async と WASI 0.3 に対応（[ADR-0018](../adr/0018-async-abi-on-chicory.md)、[ADR-0022](../adr/0022-wasi03-scope-and-host-configuration.md)、[機能の対応表](../reference/feature-support.md)） | 予定なし（同期の参照実装として維持。[ADR-0005](../adr/0005-async-and-wasi03-chicory-only.md)） | 予定なし |

数値の計測条件と内訳は [性能とサイズ](../explanation/performance.md) にあります。

## 選び方の目安

### 1. Gradle プラグインの既定 `AOT` とオプトアウト `CHICORY` を選ぶ場合

* Android アプリで動かす場合
* 純 JVM でネイティブ配布物を避けたい場合

Android アプリでは JNI 配置や ABI 別ビルドが不要で、R8 縮小もそのまま適用できます。同期コンポーネントに既定の `AOT` を使うと直接結合コードが生成され、release ビルドでは未使用のランタイム層も R8 で除去されます。未対応の Core Wasm 機能や巨大関数のメソッド分割フォールバックが必要な場合に限り、`backend.set(Wasm2KtBackend.CHICORY)` を指定してください。
* **純 JVM で配布したい場合**: 実行環境に JDK 21 の FFM フラグやネイティブライブラリを要求せず、JVM 17 以上で動かせます
* **ビルド環境に Rust や `wasm-tools` を入れたくない場合**: 分解ツールは WebAssembly としてプラグインに同梱されています

コンポーネント内に 64 KB を超える巨大な wasm 関数がある場合や、自動分割後も 8,000 バイトを超えるディスパッチメソッドが残る場合は、インタプリタフォールバックや HotSpot の JIT 制限により計算が遅くなることがあります。対処方法は [トラブルシューティング](troubleshooting.md) と [ADR-0021](../adr/0021-split-large-chicory-methods.md) を参照してください。

### 2. Wasmtime（汎用ブリッジ）を選ぶ場合

* **サーバー / デスクトップ JVM（JDK 21+）で、大きな計算を行うコンポーネントを動かす場合**: Wasmtime のネイティブ JIT（Cranelift）でコンパイルされるため、関数の大きさに左右されません
* **実行時に任意の `.wasm` ファイルを読み替えたい場合**: `rust-bridge` を 1 度ビルドしておけば、どのコンポーネントでも再ビルドなしで実行できます

### 3. Wasmtime（型付きブリッジ）を選ぶ場合

* **Wasmtime を使いつつ、`list<u8>` や複合型で大きなデータをやり取りする場合**: 汎用ブリッジでは `list<u8>` が要素ごとに `Val::U8` へ変換されるため 64 KiB で数 ms かかりますが、型付きブリッジ（`wasm2kt bridge`、[ADR-0016](../adr/0016-typed-bridge-from-wit-json.md)）では `Vec<u8>` としてまとめてコピーされるため数十 µs になります
