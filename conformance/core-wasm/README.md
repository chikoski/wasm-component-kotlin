# Core Wasm 3.0 公式テストスイート

`spec/` は WebAssembly 仕様リポジトリの [WebAssembly/spec](https://github.com/WebAssembly/spec) から Core WebAssembly 3.0 のテストファイル群を取り込んだディレクトリです。`test/core/` 直下の `.wast` ファイルに加えて、7 つの機能別サブディレクトリを含みます。取り込み元のコミットは `spec/COMMIT` に記録しており、ライセンスは `spec/LICENSE` に従います。

* `bulk-memory/`
* `exceptions/`
* `gc/`
* `memory64/`
* `multi-memory/`
* `relaxed-simd/`
* `simd/`

静的 JVM バックエンドの設計方針については [ADR-0023](../../docs/adr/0023-custom-wasm-compiler-and-static-jvm-backend.md) を参照してください。固定長 SIMD128 と Relaxed SIMD の設計は [ADR-0028](../../docs/adr/0028-relaxed-simd-android-api-33-requirement.md) および [ADR-0029](../../docs/adr/0029-core-wasm-simd128-and-relaxed-simd-aot-design.md) にまとめています。自前バイナリパーサーの設計は [ADR-0030](../../docs/adr/0030-self-contained-core-wasm-binary-parser.md) を参照してください。このスイートは、自作の `CoreWasmParser`・型付き IR・ASM バイトコード生成系が Core WebAssembly 3.0 の演算、制御フロー、トラップ、複数メモリ、SIMD、およびリンク規則に適合しているかを検証します。

## 実行手順

テストは `:integration-tests` サブプロジェクトの `CoreWasmConformanceTest` として実行します。実行には `wasm-tools` が必要です。テストランナーは環境変数 `WASM_TOOLS_BIN`、`~/.cargo/bin/wasm-tools`、`PATH` の順に実行ファイルを探索します。

```bash
./gradlew :integration-tests:test --tests 'wasm2kt.conformance.CoreWasmConformanceTest'
```

## 検証内容

`CoreWasmConformanceTest` は各 `.wast` ファイルを `wasm-tools json-from-wast` で JSON と `.wasm` バイナリへ変換して処理します。各コアモジュールは `CoreWasmParser` と `AotCoreCompiler` で JVM バイトコードへコンパイルし、`AotCoreCompiler.verifyAll` で検証したうえでメモリ上にロードして実行します。

主な検証対象は次のとおりです。

* 関数の呼び出しと戻り値検証
* 整数・浮動小数点・`v128` 演算とトラップ検証
* 正規化 NaN・算術 NaN・`either` 候補値の判定
* `spectest` および名前登録モジュールの動的リンク
* `module_definition` と `module_instance` の分離定義と複数インスタンス化
* リンカ異常とインスタンス化失敗の検証
* 無効および不正形式モジュールの拒否
* スタック枯渇の検出
* スキップ設定の陳腐化検査

バイナリ形式の `assert_malformed` と `assert_invalid` は、`CoreWasmParser.parse` が `IllegalArgumentException` または `UnsupportedWasmFeatureException` を送出して拒否することを検証します。なお、これらの検証では `assert_trap` と異なり、テスト定義側の期待エラーメッセージ文字列との一致までは検査していません。テキスト形式の `assert_malformed` と `assert_invalid` は WAT テキスト構文の検査であり、バイナリコンパイラの検証範囲外です。そのため、テストランナーは `TestAbortedException` でスキップ対象として記録します。WebAssembly 3.0 で追加された Custom Annotations もテキスト形式向けの仕様です。`annotations.wast` のテキスト形式検証は同様に本適合テストの範囲外とし、`wasm-tools` がバイナリへ変換したモジュールのみを実行対象とします。

`assert_trap` では `ComponentTrapException` の送出に加えて想定トラップ種別との一致も検査します。コマンドあたりの実行時間は 30 秒で制限しており、無限ループによる全体の停止を防いでいます。

## スキップ管理と 3.0 機能別の進捗

未実装の WebAssembly 3.0 機能に対応するテストは `skip.txt` で機能単位に管理します。`skip.txt` では 3 種類の指定形式を使用できます。

* ディレクトリ単位の指定
* ファイル単位の指定
* コマンド行単位の指定

ディレクトリ単位の `<ディレクトリ名>/` は配下の全 `.wast` ファイルをスキップします。ファイル単位の `<相対パス.wast>` は対象ファイルの全コマンドをスキップします。コマンド行単位の `<相対パス.wast>:<行番号>` は指定行のコマンドだけをスキップします。

WebAssembly 3.0 テストスイートへ移行したことで、複数メモリ導入前の否定アサーションとモジュール内定義不変グローバルを拒否する旧 WebAssembly 2.0 否定アサーションはすべて撤去しました。`multi-memory/` の 41 ファイル、`simd/` の 59 ファイル、および `relaxed-simd/` の 7 ファイルは `skip.txt` の対象を 0 件とした状態で全件通過します。`bulk-memory/` の 8 ファイルも基本機能は通過します。型付き関数参照テーブルを扱う `bulk-memory/table-sub.wast:1` と GC 配列型を含む `bulk-memory/table_init.wast:2272` のみを `skip.txt` に残しています。

未実装の 5 機能は追跡 Issue ごとに `skip.txt` へ分類しています。

* Tail Call の `#340`
* Exception Handling の `#341`
* Memory64 および Table64 の `#342`
* Typed Function References と一般化参照型の `#343`
* Garbage Collection の `#344`

`skip.txt` に残されたコマンド行単位の項目が通過するようになった場合、テストは陳腐化エラーとして失敗します。一方で、ディレクトリ単位とファイル単位の指定は `TestAbortedException` で実行自体をスキップするため、自動的な通過検知の対象にはなりません。`skip.txt has no unmatched entries` テストは指定されたディレクトリ・ファイル・行番号が実在するかを検査します。機能の実装が完了した時点で、該当エントリを手動で `skip.txt` から削除してください。

## `decomposer` の Wasm 3.0 検証フラグ引き上げ手順

`decomposer/src/lib.rs` は `wasmparser` の下書き定数 `WasmFeatures::WASM3` を一括で有効にせず、`core_wasm_features` 関数で実装済みの Core WebAssembly 3.0 機能のみを個別に有効化しています。`wasmparser` 0.254 の `WasmFeatures::WASM3` には公開版 Core WebAssembly 3.0 の範囲外である `WasmFeatures::THREADS` が含まれているため、機能単位の明示的な管理を維持します。なお、`decomposer` はコンポーネント構造とコアモジュールのセクション単位を検証し、関数本体の命令検証は `:aot-compiler` の `CoreWasmParser` がコンパイル時に実施します。

現在は `WASM2` に加えて `MULTI_MEMORY`、`RELAXED_SIMD`、および `EXTENDED_CONST` を有効化しています。ただし、`wasmparser` 0.254 では同一モジュール内で定義した不変グローバルへの `global.get` が `WasmFeatures::GC` 依存となっています。そのため、`:aot-compiler` 側で `#339` に対応済みであっても、その構文を含むコンポーネントの分解は `#344` で `GC` が有効になるまで拒否されます。`TAIL_CALL`、`EXCEPTIONS`、`MEMORY64`、`FUNCTION_REFERENCES`、および `GC` は意図的に無効のまま保持しています。特に `EXCEPTIONS` は、`wasmtime-environ` が生成するアダプターへ AOT 側で未対応の `try_table` バリアが挿入されないよう `decompose_features` で明示的に除外しています。

個別機能の実装に合わせてフラグを引き上げるときは、次の順序で更新します。

* `:aot-compiler` と `:runtime-aot` への機能実装および `skip.txt` の該当項目削除
* `decomposer/src/lib.rs` の `core_wasm_features` 更新と単体テスト更新
* `decomposer` クレートの `cargo clippy` と `cargo test` 実行
* `decomposer/build-wasm.sh` と `decomposer/regenerate-fixtures.sh` による成果物再生成

まず AOT コンパイラとランタイムへ対象機能を実装し、`conformance/core-wasm/skip.txt` から対応エントリを外して `CoreWasmConformanceTest` を通します。次に `decomposer/src/lib.rs` の `core_wasm_features` へ該当する `WasmFeatures` フラグを追加し、`wasm3_feature_flags_match_implemented_subset` と `unimplemented_wasm3_features_are_rejected_by_decomposer` を更新します。`#341` の Exception Handling 対応時には、`decompose_features` にある `EXCEPTIONS` 除外指定もあわせて見直します。

コード変更後は `decomposer/` 配下で `cargo clippy --locked --workspace --release --all-targets -- -D warnings` と `cargo test --locked --workspace --release` を実行します。その後リポジトリルートへ戻り、`decomposer/build-wasm.sh` と `decomposer/regenerate-fixtures.sh` を実行します。更新された `decomposer/dist/` とフィクスチャをコミットへ含めて完了です。

## テストの更新

仕様の新しいコミットを取り込むには `update.sh` を実行します。コミットハッシュを省略した場合はスクリプトに固定された WebAssembly 3.0 仕様コミットを使用します。

```bash
./conformance/core-wasm/update.sh
```

更新後は `CoreWasmConformanceTest` を実行し、新しく追加されたテストと `skip.txt` の整合性を確認します。
