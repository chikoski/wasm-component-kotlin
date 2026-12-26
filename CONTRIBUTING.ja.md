# Contributing to `wasm2kt`

> [English](CONTRIBUTING.md)

`wasm2kt` の開発環境・ビルドとテストの手順・開発時のルールをまとめています。
外部からのプルリクエストは受け付けておらず、本ファイルはコラボレーター向けの開発メモとして維持しています。
プロジェクトの現在の状態と優先課題は [docs/STATUS.md](docs/STATUS.md)、設計判断の理由は [docs/adr/](docs/adr/README.md)、全体構造は [docs/explanation/architecture.md](docs/explanation/architecture.md) を参照してください。

## 1. 必要なツール

* JDK 21
* Rust ツールチェーン
* `wasm-tools`
* Android SDK

Gradle デーモンは `gradle/gradle-daemon-jvm.properties` の指定により JDK 21 で起動します。Gradle が JDK 21 を見つけられない場合は、`~/.gradle/gradle.properties` に `org.gradle.java.installations.paths` を追加してください。

Rust ツールチェーンは `decomposer/rust-toolchain.toml` と `oracle/rust-toolchain.toml` で `1.97.0` に固定しています。`decomposer/`、`oracle/`、および `fixtures/` を更新する場合のみ必要です。

`wasm-tools` の `1.258.0` は `integration-tests` の実行に必要です。`WASM_TOOLS_BIN`、`~/.cargo/bin`、または `PATH` から探索します。`cargo install wasm-tools --version 1.258.0 --locked` で導入できます。

`gradle-plugin` の `functionalTest` を含む `./gradlew check` と `samples/android` のビルドには、Android SDK Platform 35 と `ANDROID_HOME` 環境変数が必要です。`samples/android` 単体のビルドでは `local.properties` の `sdk.dir` 指定にも対応しています。

## 2. よく使うコマンド

```bash
# テストの実行
./gradlew test                                  # 全モジュールのユニットテスト + integration-tests
./gradlew check -x :integration-tests:test      # integration-tests 以外の全体検査（animalsniffer と functionalTest を含む）
./gradlew :integration-tests:prTest             # AOT 統合テスト、記録型 Wasmtime オラクル比較、適合テスト
./gradlew :runtime-aot:test                     # AOT ランタイム単体テスト
./gradlew :integration-tests:test --tests 'wasm2kt.RecordedWasmtimeOracleTest'

# Android サンプルのテスト・ビルド
./gradlew -p samples/android :app:testDebugUnitTest :app:assembleRelease

# decomposer を変更したとき（両方とも実行してコミットに含める）
decomposer/build-wasm.sh
decomposer/regenerate-fixtures.sh

# Rust コードの検査
cargo clippy --manifest-path decomposer/Cargo.toml --all-targets -- -D warnings
cargo test --manifest-path decomposer/Cargo.toml
cargo clippy --manifest-path oracle/Cargo.toml --all-targets -- -D warnings
cargo test --manifest-path oracle/Cargo.toml
cargo run --locked --manifest-path oracle/Cargo.toml

# ベンチマーク
./gradlew -Pwasm2kt.bench :benchmarks:bench

# Kotlin モジュール向けの試験的な Pitest 実行
./gradlew :runtime-api:pitest
```

`decomposer` には差分ミューテーション検査用の `.cargo/mutants.toml` を配置しています。`cargo-mutants` が未インストールの環境では差分検査を省略して通常の検証へ進めます。

Kotlin 側では `:runtime-api` の純粋な同期クラス群に限定して Pitest を試験導入しています。`./gradlew :runtime-api:pitest` を実行すると `runtime-api/build/reports/pitest/` に HTML と XML のレポートが出力されます。計測結果と等価変異体の分析は [docs/notes/kotlin-pitest-phase1-evaluation.md](docs/notes/kotlin-pitest-phase1-evaluation.md) にまとめています。

CI の [`.github/workflows/ci.yml`](.github/workflows/ci.yml) は次の 6 ジョブで構成されています。

* `jvm`
* `decomposer`
* `oracle`
* `native`
* `android`
* `emulator`

`decomposer` ジョブは `decomposer/dist/` の `plan.json`、`wit.json`、`core0.wasm`、`THIRD_PARTY_LICENSES.txt` および `fixtures/decomposed/` が最新でない場合に失敗します。あわせて `plan.json` のインポートが空であることを検証します。`oracle` ジョブは `oracle/` や `fixtures/` の変更時および定期実行時に Rust オラクルを再実行し、`oracle/golden/` に差分がないことを検証します。`native` ジョブは `wasm-tools` を導入して `:integration-tests:prTest` を実行します。

## 3. 守ること

* JVM 17 と Android API 26 互換の維持
* `plan.json` のバージョン同期
* Wasmtime LTS の固定
* 記録型オラクル出力の変更統制
* Gradle プラグインのクラスローダー分離
* AOT ランタイム整合性と Canonical ABI 検証

`runtime-api`、`runtime-canonical`、`runtime-aot`、および `runtime-wasi` には JVM 17 を超える API や `java.lang.foreign` を持ち込まないでください。Android API 26 に存在しない API も使えません。Relaxed SIMD の `Math.fma` ヘルパーは [ADR-0028](docs/adr/0028-relaxed-simd-android-api-33-requirement.md) に従い `runtime-aot-relaxed-simd` へ隔離し、Android API 33 署名に対して検査します。いずれの検査も `./gradlew check` の `animalsnifferMain` で実施します。

`plan.json` のスキーマを変更するときは `decomposer/src/main.rs` の `PLAN_VERSION` と `:runtime-canonical` の `PlanSchema.SUPPORTED_VERSION` を同時に上げます。あわせて `decomposer/build-wasm.sh` と `decomposer/regenerate-fixtures.sh` を実行します。`BuildPlan.SUPPORTED_VERSION` は `PlanSchema.SUPPORTED_VERSION` を参照します。

`decomposer` の `wasmtime-environ` と `oracle` の `wasmtime` は同じ LTS パッチ版である `=48.0.12` に固定します。詳細は [ADR-0010](docs/adr/0010-wasmtime-lts.md) と [ADR-0027](docs/adr/0027-aot-only-recorded-oracle-and-self-hosted-decomposer.md) を参照してください。

`oracle/golden/**` の手編集は禁止です。入力シナリオ、フィクスチャ、または Wasmtime LTS を更新した際は Rust オラクルの再実行によってのみ生成します。オラクルの Wasmtime エンジンは `Config::relaxed_simd_deterministic(true)` を有効にしています。Wasmtime の決定論プロファイルは `relaxed_madd` と `relaxed_nmadd` に二重丸めを用いる一方、AOT ランタイムは単一丸めの `Math.fma` を使用します。そのため Relaxed SIMD のオラクルシナリオでは、丸め差が生じない入力を使用してください。

`gradle-plugin` では設定時に `tooling` のクラスや Kotlin Gradle Plugin の型を直接参照しないでください。詳細は [ADR-0004](docs/adr/0004-isolated-tooling-classloader.md) を参照してください。

[ADR-0023](docs/adr/0023-custom-wasm-compiler-and-static-jvm-backend.md) に基づき、同期コンポーネントでは `DirectCanonicalAbi` と静的直接結合を使用します。`with` 指定の外部ライブラリ interface と非同期コンポーネントでは `AotComponentBackend` と `:runtime-canonical` の共有 `AsyncAbi` を使用します。いずれの経路でも ADR-0011 のキー規則、ADR-0007 のトラップと poison 分離、および ADR-0008 の資源寿命規則を維持します。ゲスト起因の違反は `ComponentTrapException` としてインスタンスを poison し、ホスト側の引数エラーは `IllegalArgumentException` または `IllegalStateException` として poison しません。

## 4. コミット・PR・ドキュメントの更新

* コミットメッセージ
* Issue 管理
* ドキュメント更新

コミットメッセージは Conventional Commits 形式で書き、本文に背景と理由を記載してください。作業は GitHub Issues で管理し、コミットや PR では `#番号` で関連 Issue を参照します。プロジェクトの現状が変わったら [docs/STATUS.md](docs/STATUS.md) を更新し、重要な設計判断は [docs/adr/](docs/adr/README.md) に追加します。PR 作成時は [.github/pull_request_template.md](.github/pull_request_template.md) のチェックリストを確認してください。
