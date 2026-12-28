# CLAUDE.md

コーディングエージェント向けの作業メモです。
人間向けの説明は [README.ja.md](README.ja.md) と [docs/index.md](docs/index.md)、ビルド・テスト手順と不変条件は [CONTRIBUTING.ja.md](CONTRIBUTING.ja.md) にまとめています。
作業を始める前に、現状とやることは [docs/STATUS.md](docs/STATUS.md)、設計判断は [docs/adr/](docs/adr/README.md)、開発ルールは [CONTRIBUTING.ja.md](CONTRIBUTING.ja.md) を先に読んでください。

## プロジェクト

WebAssembly コンポーネントから Kotlin ホストバインディングを生成する AOT 専用ツールとランタイムです。
[ADR-0027](docs/adr/0027-aot-only-recorded-oracle-and-self-hosted-decomposer.md) の Phase 3 から Phase 5 に基づき、実行バックエンドは純 JVM および Android 対応の AOT バックエンドへ一本化しました。`rust-bridge`、`:runtime-wasmtime`、および `:runtime-chicory` は削除済みです。外部実装である Wasmtime との整合性は、独立した Rust クレート `oracle/` が生成した記録型ゴールデン出力と `RecordedWasmtimeOracleTest` の比較で確認します。バイナリ境界用の生成セッション契約は `ComponentSession`、`BackendComponentSession`、および `InMemoryComponentSession` を使用します。

## モジュール

* `:`
* `ast`
* `generator`
* `cli`
* `runtime-api`
* `runtime-canonical`
* `runtime-aot`
* `runtime-aot-relaxed-simd`
* `runtime-wasi`
* `aot-compiler`
* `tooling`
* `gradle-plugin`
* `decomposer/`
* `oracle/`
* `test-support`
* `integration-tests`
* `conformance/`
* `fixtures/`
* `samples/android`
* `samples/android-wasi-fs`

ルートプロジェクトは集約と共通の公開設定のみを担当します。`ast` は `wasm2kt.ast` の WIT JSON モデル、`generator` は KotlinPoet によるバインディング生成、`cli` は `generate` サブコマンドを持つ `wasm2kt` コマンドです。これらは JVM 21 を対象とします。

ランタイム層である `runtime-api`、`runtime-canonical`、`runtime-aot`、および `runtime-wasi` は JVM 17 と Android API 26 互換を維持します。`runtime-aot-relaxed-simd` は [ADR-0028](docs/adr/0028-relaxed-simd-android-api-33-requirement.md) に基づく Relaxed SIMD の `Math.fma` 専用隔離モジュールであり、JVM 17 と Android API 33 互換を維持し `runtime-aot` から `runtimeOnly` で推移提供します。`runtime-api` は `ComponentBackend`、`WitHostImportDispatcher`、およびバイナリ値境界 `WitWriter` / `WitReader` を持ちます。`runtime-canonical` は共通 Canonical ABI と Async ABI 層です。`runtime-aot` は静的 AOT 実行時基盤、`runtime-wasi` は WASI 0.3 の純 JVM および Android 向けホスト実装です。

ビルド時ツールである `aot-compiler` は `:ast`、`:generator`、および `Decomposer` に依存しないコア AOT コンパイラ層であり、自前バイナリパーサー `CoreWasmParser`、`AotCoreCompiler`、`AotComponentCompiler`、IR、および `BuildPlan` を提供します。`chicory-wasm` 依存は [ADR-0030](docs/adr/0030-self-contained-core-wasm-binary-parser.md) に従い完全に撤去済みです。`tooling` はビルド時に `decomposer/dist/` を `:aot-compiler` の `emitLineNumbers = false` 設定で JVM バイトコードと直接結合 Kotlin バインディングへコンパイルして同梱します。`Decomposer` はこのセルフホスト版を実行し、外部 `wasm-tools` なしでコンポーネント分解とインメモリ `.wit` パースを行います。`gradle-plugin` は `io.github.wasm2kt` プラグインです。

Rust 側の `decomposer/` は `rust-toolchain.toml` でツールチェーンを固定し、共通ライブラリ、ネイティブ CLI、およびインポートを持たない `wasm32-unknown-unknown` 向け WIT コンポーネントのワークスペース構成です。`decomposer/build-wasm.sh` が純正 Rust の `ComponentEncoder` でコンポーネント化し、`dist/` 配下の `plan.json`、`wit.json`、`core0.wasm`、および `THIRD_PARTY_LICENSES.txt` を再現可能に出力します。`oracle/` は Wasmtime 48 LTS に固定した独立の記録型オラクルです。`oracle/scenarios/` を入力として `oracle/golden/` を生成し、`RecordedWasmtimeOracleTest` から AOT の出力と比較します。

テスト補助の `test-support` は `plan.json` の型情報に沿って JSON とバイナリ形式を変換します。`integration-tests` は生成、コンパイル、AOT 実行、記録型オラクル比較、および適合テストを実行します。テストの作業ディレクトリはリポジトリルートです。`conformance/` は Component Model 公式テストスイート `component-model/`、Core Wasm 3.0 適合テスト `core-wasm/`、および既知の失敗一覧 `skip-aot.txt` を持ちます。`fixtures/` はテスト用の `.wasm` と `.wit` および `fixtures/decomposed/` の事前分解フィクスチャを共有します。`samples/android` と `samples/android-wasi-fs` はルートのラッパーでビルドする composite build です。

## コマンド

```bash
./gradlew test                                  # 全モジュールのテスト
./gradlew check -x :integration-tests:test      # integration-tests 以外の検査（animalsniffer と functionalTest を含む）
./gradlew :integration-tests:prTest             # AOT 統合テスト、記録型オラクル比較、公式適合テスト
./gradlew :runtime-aot:test                     # AOT ランタイム単体テスト
./gradlew :integration-tests:test --tests 'wasm2kt.RecordedWasmtimeOracleTest' # 記録型 Wasmtime オラクル比較
./gradlew :integration-tests:test --tests 'wasm2kt.AotPhase2DifferentialTest'  # Phase 2 と Phase 1 の差分テスト
./gradlew :integration-tests:test --tests 'wasm2kt.conformance.AotConformanceTest' # 公式テストスイート（AOT）
conformance/update.sh <commit>                  # 公式テストスイートの更新
runtime-wasi/sync-wit.sh check                  # runtime-wasi/wit と公式 WebAssembly/WASI タグの差分確認
runtime-wasi/sync-wit.sh regenerate             # runtime-wasi/wit.json の再生成（--features clocks-timezone）
./gradlew -p samples/android :app:testDebugUnitTest :app:assembleRelease
./gradlew -p samples/android-wasi-fs :app:testDebugUnitTest :app:assembleRelease :app:assembleDebugAndroidTest
decomposer/build-wasm.sh                        # decomposer 更新時の再現可能ビルド
decomposer/regenerate-fixtures.sh               # fixtures/decomposed/ の再生成
./gradlew -Pwasm2kt.bench :benchmarks:bench     # 性能計測（JVM、AOT）
```

CI の `.github/workflows/ci.yml` は次の 6 ジョブで構成されています。

* `jvm`
* `decomposer`
* `oracle`
* `native`
* `android`
* `emulator`

`decomposer` ジョブは同梱 Wasm と事前分解フィクスチャの鮮度を確認します。`oracle` ジョブは `oracle/` や `fixtures/` などの変更時および定期実行時に Rust オラクルを再実行し、`oracle/golden/` に差分がないことを確認します。`native` ジョブは `wasm-tools` 1.258.0 を導入し、`:integration-tests:prTest` を実行します。

`integration-tests` には `wasm-tools` が必要です。探索先は `WASM_TOOLS_BIN`、`~/.cargo/bin`、および `PATH` です。`gradle-plugin` の `functionalTest` と Android サンプルのビルドには Android SDK Platform 35 と `ANDROID_HOME` が必要です。`decomposer` と `oracle` はそれぞれの `rust-toolchain.toml` で同じ Rust 版に固定しています。Wasmtime は `decomposer` の `wasmtime-environ` と `oracle` の `wasmtime` を同じ LTS パッチ版の `=48.0.12` に揃えます。

Gradle デーモンは `gradle/gradle-daemon-jvm.properties` の指定により JDK 21 で起動します。JDK 21 が見つからない場合は `~/.gradle/gradle.properties` に `org.gradle.java.installations.paths` を追加してください。ビルド時ツールとプラグインが JVM 21 を対象としているため、この設定は維持します。

## 守ること

* `runtime-api`、`runtime-canonical`、`runtime-aot`、および `runtime-wasi` に JVM 17 を超える API や `java.lang.foreign` を持ち込まない。Android API 26 にない API も使わない。Relaxed SIMD の `Math.fma` ヘルパーは `runtime-aot-relaxed-simd` に隔離し、Android API 33 署名で検査する。検査は各モジュールの `animalsnifferMain` で行う
* `plan.json` の形式を変えるときは `decomposer/src/lib.rs` の `PLAN_VERSION` と `PlanSchema.SUPPORTED_VERSION` を同時に上げ、`decomposer/build-wasm.sh` と `decomposer/regenerate-fixtures.sh` を実行する
* `gradle-plugin` では設定時に `tooling` のクラスや Kotlin Gradle Plugin の型を直接参照しない
* `oracle/golden/**` の手編集は禁止する。更新は必ず Rust オラクルの再実行のみで行う
* 同期コンポーネントの既定経路では `DirectCanonicalAbi` と静的直接結合を使用し、外部ライブラリと共有する `with` 指定済み interface および非同期コンポーネントでは `AotComponentBackend` と共有 `AsyncAbi` を使用する
* ADR-0011 のキー規則、ADR-0007 のトラップと poison 分離、ADR-0008 の資源契約、および `#75` の直列化契約を維持する
* Canonical ABI の検査は仕様の `trap_if` に従う。ゲスト起因の違反は `ComponentTrapException` でインスタンスを poison し、ホスト側の値誤りは `IllegalArgumentException` または `IllegalStateException` として poison しない
* async の状態は `SessionLoop` スレッドのみが触る。async 変更時は `AotConformanceTest`、`AotAsyncE2ETest`、`Wasi03E2ETest`、`AotAsyncAbiTest`、および `AotSuspendingCallsTest` を通す
* commit メッセージは Conventional Commits 形式とし、本文に理由を記述する
* 作業は GitHub Issues で管理し、状態変更時は `docs/STATUS.md` を更新する

## PR 作成後の CI モニタリング

PR を作成または更新した直後は `gh pr checks --watch` などを用いて CI の完了まで自動的にモニターします。対象となるジョブは `jvm`、`decomposer`、`oracle`、`native`、`android`、`emulator` の 6 つです。失敗したジョブがある場合は `gh run view --log-failed` で原因を特定し、修正コミットをプッシュして再監視します。テストのスキップや無効化、アサーションの緩和は禁止します。
