# トラブルシューティング

> [English](../en/guides/troubleshooting.md)

> [!NOTE]
> [ADR-0027](../adr/0027-aot-only-recorded-oracle-and-self-hosted-decomposer.md) Phase 3 に基づき、`rust-bridge`、`:runtime-wasmtime`、`:runtime-chicory`、`Wasm2KtBackend.CHICORY`、および `wasm2kt bridge` は削除しました。現在の対象バックエンドは `AOT` のみです。

よくある症状と原因・対処方法をまとめています。

## ビルド・環境まわり

### JDK 21 が見つからず Gradle が起動直後に失敗する

* 原因として、`wasm2kt` のビルド時ツールである `tooling` と `gradle-plugin` が JDK 21 向けにコンパイルされています。そのため Gradle デーモンにも JDK 21 が必要です
* **対処**:
  1. プロジェクトに `gradle/gradle-daemon-jvm.properties`（`toolchainVersion=21`）があることを確認してください（このリポジトリと `samples/android` には設定済みです）
  2. JDK 21 がインストールされているにもかかわらず Gradle が見つけられない場合は、`~/.gradle/gradle.properties` に JDK 21 のパスを指定してください（macOS Homebrew の例）：
     ```properties
     org.gradle.java.installations.paths=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home
     ```

### `wasm-tools exited with code ...` または `wasm-tools` が見つからない

* **原因**: CLI（`wasm2kt generate` / `wasm2kt bridge`）や `integration-tests` は、`.wit` / `.wasm` から JSON AST を抽出するために `wasm-tools` を呼び出します（Gradle プラグインの Chicory 経路では `wasm-tools` は使われません）
* **対処**: `wasm2kt generate` はセルフホスト版 `Decomposer` を使うため外部 `wasm-tools` は不要です。適合テストやフィクスチャ生成で `wasm-tools` を使う場合は、`wasm-tools` を導入するかテスト時の環境変数 `WASM_TOOLS_BIN` でパスを指定してください
  ```bash
  cargo install wasm-tools --version 1.258.0 --locked
  ```

### 同じ package の異なるバージョンを含む WIT で生成が失敗する

* **原因**: Kotlin のパッケージ名にはバージョン番号を含めないため（`<base>.<ns>.<pkg>.<iface>`）、1 回の生成で同じパッケージの異なるバージョン（例: `wasi:http@0.2.0` と `wasi:http@0.3.0`）を同時に扱うことはできません（[ADR-0011](../adr/0011-qualified-interface-keys.md)）
* **対処**: 使用する WIT 依存のバージョンを揃えるか、world ごとに生成を分けてください

---

## Wasmtime バックエンド（実行時）

### ネイティブブリッジ（`libwasm2kt_wasmtime_bridge`）が見つからない

* **原因**: `runtime-wasmtime` が共有ライブラリを見つけられていません
* **対処**: `BridgeLibrary` は以下の順序で探します。いずれかの場所に配置してください（[#65](https://github.com/chikoski/wasm-component-kotlin/issues/65)）
  1. JVM システムプロパティ `-Dwasm2kt.bridge.lib=/path/to/libwasm2kt_wasmtime_bridge.dylib`（Linux は `.so`、Windows は `.dll`）
  2. 環境変数 `WASM2KT_BRIDGE_LIB`
  3. クラスパス上の `META-INF/wasm2kt/native/<platform>/`（`wasm2kt bridge --build --resources-output` で出力したディレクトリ）
  4. リポジトリルートの `rust-bridge/target/release/`（事前に `cargo build --release --manifest-path rust-bridge/Cargo.toml` が必要です）

### `UnsupportedOperationException` や `IllegalCallerException`（`java.lang.foreign`）が出る

* **原因**: Java 21 で FFM API を使うための JVM 引数が不足しています
* **対処**: 実行時の `jvmArgs` に `--enable-preview` と `--enable-native-access=ALL-UNNAMED` を追加してください

### `withSession` に `.cwasm` を渡すと失敗する

* **原因**: `.cwasm` は未検証のネイティブ機械語を含むため、意図しない読み込みを防ぐ目的で `withSession` / `openSession` からは拒否されます（[#33](https://github.com/chikoski/wasm-component-kotlin/issues/33)）
* **対処**: 自分のビルドで作成した信頼できる `.cwasm` を読み込む場合は、`withPrecompiledSession` / `openPrecompiledSession` を使ってください

---

## AOT バックエンド（既定）と CHICORY バックエンド（ビルド時・実行時）

### 既定の AOT バックエンドで `UnsupportedWasmFeatureException` が発生する

ビルド時にコンポーネントが `AOT` バックエンド未対応の Core Wasm 機能や命令を含んでいると、コンパイルタスクが `UnsupportedWasmFeatureException` を送出して失敗します。メッセージには対象のコアモジュール番号、関数番号、機能名または命令名に加えて、回避策として `Wasm2KtBackend.CHICORY` への切り替え手順が表示されます。対象コンポーネント、またはプロジェクト全体の `wasm2kt` 拡張ブロックで `backend.set(Wasm2KtBackend.CHICORY)` を指定してください。

### ビルド時に `uses features this backend does not support yet` と警告が出る

* **原因**: コンポーネントがバックエンドの未対応機能（`list<T, N>` などの固定長リスト型や未対応の組み込み関数）を含んでいます（[#39](https://github.com/chikoski/wasm-component-kotlin/issues/39)）
* **対処**: 該当するコード経路を実行時に呼ばなければ動作しますが、呼ぶと例外になります。ビルド時点で失敗させたい場合は `wasm2kt { failOnUnsupportedFeatures.set(true) }` を設定してください

### ビルド時にメソッドサイズに関する警告が出る

ビルド時の `wasm2ktCompileWarnings<Name>` タスクは、Chicory コンパイル後のサイズ制限に関する 3 種類の警告を出力します。

* インタプリタフォールバック警告
* Android ART コンパイラ命令数上限の警告
* HotSpot JIT 上限の警告

インタプリタフォールバック警告である `are too large for a JVM method and will be interpreted` は、変換前の wasm 関数が JVM の 64 KB メソッド上限を超えた場合に出ます。この段階を超えた関数は Chicory 自身がバイトコードを出力しないため、`JvmMethodSplitter` でも分割できません。wasm 側の該当関数を小さく分割すると解消できます。

ART 上限の警告である `exceed ART's compiler instruction limit` は、自動分割後も DEX コード単位の上限である 16,383 を超えるおそれがあるメソッドが残った場合に出ます。`JvmMethodSplitter` は 7,500 JVM バイトを目安に自動分割を行いますが、ディスパッチ用メソッドなど名前フィルタにより分割対象外となるメソッドや、切り出し条件を満たせない大きなメソッドでは上限を超える場合があります。そのようなメソッドは実機やエミュレーターの `dex2oat` と JIT でスキップされ、ART のインタプリタで動きます。

HotSpot JIT 上限の警告である `exceed HotSpot's 8,000-byte JIT limit` は、分割後も JVM バイトコードで 8,000 バイトを超えるメソッドが残った場合に出ます。たとえばテーブル分岐を含むディスパッチ用メソッドなどが該当します。デスクトップやサーバーの JVM で実行する場合は、JVM 引数に `-XX:-DontCompileHugeMethods` を追加してください。

Android 上で計算性能を検証する場合は、`debug` ビルドではなく `nonMinifiedRelease` などの非 `debuggable` ビルドを使う必要があります。`debuggable` が有効なビルドでは、端末側で `cmd package compile -m everything` を実行しても `dexopt` が `verify` 状態に留まり、AOT コンパイルが効きません。詳細は [ADR-0021](../adr/0021-split-large-chicory-methods.md) と [性能とサイズ](../explanation/performance.md) にまとめています。
