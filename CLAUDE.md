# CLAUDE.md

コーディングエージェント（Claude Code など）向けの作業メモです。
人間向けの説明は [README.ja.md](README.ja.md) と [docs/index.md](docs/index.md)、ビルド・テスト手順と不変条件は [CONTRIBUTING.ja.md](CONTRIBUTING.ja.md) にまとめています。
作業を始める前に、現状とやることは [docs/STATUS.md](docs/STATUS.md)、設計判断は [docs/adr/](docs/adr/README.md)、開発ルールは [CONTRIBUTING.ja.md](CONTRIBUTING.ja.md) を先に読んでください。

## プロジェクト

WebAssembly コンポーネント（WIT）から Kotlin ホストバインディングを生成します。実行バックエンドは 3 つあります。
Wasmtime（`rust-bridge` + FFM / JNI）、AOT（純 JVM 既定。自作コンパイラで静的 JVM バイトコードを生成し、Android 対応）、および Chicory（オプトアウト・検証用の純 JVM バックエンド）です。

## モジュール

* `:`（ルート）: 集約のみ（コードなし）。共通の publishing 設定
* `ast`: WIT JSON のモデル（`wasm2kt.ast`）。JVM 21
* `generator`: KotlinPoet によるバインディング生成（`wasm2kt.generator`）。JVM 21
* `cli`: `wasm2kt` コマンド（`wasm2kt.cli`）。サブコマンドは `generate`（サブコマンドなしも同じ）と `bridge`（型付きブリッジ）。`./gradlew run --args=...` はリポジトリルート基準
* `runtime-wasmtime`: Wasmtime ブリッジの Kotlin 側（FFM / JNI、`wasm2kt.runtime`）。JVM 21 + preview
* `runtime-api`: `ComponentBackend`、`WitHostImportDispatcher`、値のバイナリ形式（`WitWriter` / `WitReader`、ADR-0015）。JVM 17 を維持（Android で使うため）
* `runtime-canonical`: Chicory 非依存の共通 Canonical ABI 層。JVM 17 と Android API 26 互換を維持
* `runtime-aot`: 自作 Core Wasm コンパイラ向けの純 JVM と Android 実行時基盤。JVM 17 と Android API 26 互換を維持
* `runtime-chicory`: Chicory バックエンド。JVM 17 を維持
* `runtime-wasi`: WASI 0.3 の純 JVM と Android 向けホスト実装。JVM 17 と Android API 26 互換を維持
* `tooling`: 分解（`Decomposer`）、AOT コンパイル（`CoreModuleCompiler`）、生成（`ComponentCodegen`）、一括実行（`ComponentBuild`）、型付きブリッジのクレートの生成と `cargo build`（`TypedBridge`、ADR-0016）
* `gradle-plugin`: `io.github.wasm2kt`
* `decomposer/`: Rust（ツールチェーンは `rust-toolchain.toml` で固定）。`dist/wasm2kt-decompose.wasm` は tooling のリソースとして同梱
* `rust-bridge/`: Rust のワークスペース。`core/`（`wasm2kt-bridge-core`: セッション、形式、C ABI / JNI を `export_bridge!` で公開）と、汎用ブリッジの cdylib（`src/`）。`core/` と `Cargo.lock` は tooling のリソースとして型付きブリッジに同梱される
* `test-support`: テスト専用。plan.json の型に沿って JSON とバイナリ形式を変換し、テストを JSON で書けるようにする
* `integration-tests`: CLI で生成 → コンパイル → Wasmtime / Chicory で実行する E2E テストと差分テスト（テストの作業ディレクトリはリポジトリルート）
* `conformance/`: Component Model の公式テストスイートの写し `component-model/`、Core Wasm 2.0 適合テスト `core-wasm/`、および既知の失敗 `skip.txt` と `skip-aot.txt`。`ConformanceTest` が Chicory、`AotConformanceTest` が AOT で実行する。詳細は ADR-0017 を参照
* `fixtures/`: テスト用のコンポーネント（`.wasm` / `.wit`）。integration-tests、tooling、gradle-plugin、decomposer で共有
* `samples/android`: composite build。ルートの wrapper で `./gradlew -p samples/android ...`
* `samples/android-wasi-fs`: composite build。`wasi:filesystem@0.3.0` の Android ストレージ統合検証アプリ（`./gradlew -p samples/android-wasi-fs ...`）

## コマンド

```bash
./gradlew test                                  # 全モジュールのテスト（generator のユニットテストは fixtures/*.json を入力に使う）
./gradlew check -x :integration-tests:test      # integration-tests 以外の検査（animalsniffer と functionalTest を含む）
./gradlew :integration-tests:prTest             # PR 向けの既定統合テスト（AOT 全体 + Chicory async / fromDirectory）
./gradlew :integration-tests:chicorySyncTest    # Chicory 同期スイート（ChicoryDifferentialTest と ConformanceTest values / resources）
./gradlew :runtime-aot:test                     # AOT バックエンド単体
./gradlew :runtime-chicory:test                 # Chicory バックエンド単体
./gradlew :integration-tests:test --tests 'wasm2kt.ChicoryDifferentialTest'   # Wasmtime との差分テスト（Chicory）
./gradlew :integration-tests:test --tests 'wasm2kt.AotPhase2DifferentialTest' # Wasmtime との差分テスト（AOT Phase 2）
./gradlew :integration-tests:test --tests 'wasm2kt.conformance.ConformanceTest'   # 公式テストスイート（Chicory）
./gradlew :integration-tests:test --tests 'wasm2kt.conformance.AotConformanceTest' # 公式テストスイート（values/・resources/・async/）を AOT で実行
conformance/update.sh <commit>                 # 公式テストスイートを更新する（そのあと skip.txt を見直す）
./gradlew :integration-tests:typedBridgeTest    # 型付きブリッジで同じ差分テスト（cargo で fixtures の型付きブリッジを作る。別の JVM）
./gradlew -p samples/android :app:testDebugUnitTest :app:assembleRelease
./gradlew -p samples/android-wasi-fs :app:testDebugUnitTest :app:assembleRelease :app:assembleDebugAndroidTest
# ART での確認（ヘッドレスエミュレーター、Android CLI）は samples/android/README.ja.md を参照
cargo build --release --manifest-path rust-bridge/Cargo.toml  # integration-tests に必要
decomposer/build-wasm.sh                        # decomposer を変更したら必ず実行（dist を更新。再現可能ビルド）
decomposer/regenerate-fixtures.sh               # 同上（fixtures/decomposed/ のテスト用分解結果を更新）
./gradlew -Pwasm2kt.bench :benchmarks:bench     # 性能の計測（JVM）。ART は samples/android/benchmark。docs/performance.md
./gradlew -Pwasm2kt.bench :benchmarks:benchTyped  # 型付きブリッジの計測（cargo で作る）
```

CI（`.github/workflows/ci.yml`）は jvm / decomposer / native / android / emulator の 5 ジョブです。decomposer ジョブは、同梱 wasm とテスト用分解結果が最新でないと失敗します。ローカルで同じことを確認するには上のコマンドを使います。
integration-tests には `wasm-tools` が必要です（CI は 1.258.0 に固定。`cargo install wasm-tools --version 1.258.0 --locked`。`WASM_TOOLS_BIN` か `~/.cargo/bin` か PATH から探します）。
`gradle-plugin` の `functionalTest` を含む `./gradlew check` と `samples/android` のビルドには、Android SDK Platform 35 と `ANDROID_HOME` の設定が必要です。`samples/android` 単体では `local.properties` の `sdk.dir` 指定も利用できます。
`rust-bridge` と `decomposer` は `rust-toolchain.toml` で同じ Rust に固定し、CI で `cargo clippy -- -D warnings` と `cargo test` を実行します。
Wasmtime は、decomposer の `wasmtime-environ` と rust-bridge の `wasmtime` を、同じ LTS の同じパッチ版に固定します（今は `=48.0.12`。ADR-0010）。上げるときは両方を同じ PR で上げ、`build-wasm.sh` と `regenerate-fixtures.sh` も実行します。
Gradle デーモンは `gradle/gradle-daemon-jvm.properties` の指定で **JDK 21** で動きます（`./gradlew` を起動した JDK や `JAVA_HOME` とは無関係）。
JDK 21 がインストールされていれば、Gradle が自動で見つけます。見つからない場合は `~/.gradle/gradle.properties` に
`org.gradle.java.installations.paths=<JDK 21 のパス>`（Homebrew なら `/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home`）を追加してください。
ビルド時ツールとプラグインが JVM 21 を対象としているため、この設定を外さないでください。

## 守ること

* `runtime-api`、`runtime-canonical`、`runtime-aot`、`runtime-chicory`、および `runtime-wasi` に JVM 17 を超える API や `java.lang.foreign` を持ち込まない。Android の API 26 にない API も使わない。`check` の `animalsnifferMain` が検査する。関連する課題は `#80`
* `plan.json` の形式を変えるときは、`decomposer/src/main.rs` の `PLAN_VERSION` と `PlanSchema.SUPPORTED_VERSION` を同時に上げる。`ComponentPlan.SUPPORTED_VERSION` と `BuildPlan.SUPPORTED_VERSION` は `PlanSchema.SUPPORTED_VERSION` を参照する。
  `decomposer/regenerate-fixtures.sh` で `fixtures/decomposed/` の分解結果も再生成する
* gradle-plugin では、設定時（configuration time）に tooling のクラスを参照しない（ADR-0004）。Kotlin プラグインの型も直接使わない
* 値のバイナリ形式、関数名の解決、ホスト import のキーは `AOT`、`CHICORY`、および `Wasmtime` で揃える（ADR-0015、ADR-0011）。Chicory 側の挙動を変えたら `chicorySyncTest` と `prTest` を通す。[ADR-0023](docs/adr/0023-custom-wasm-compiler-and-static-jvm-backend.md) と [ADR-0024](docs/adr/0024-default-backend-and-chicory-role.md) に基づく既定 `AOT` バックエンドの同期コンポーネント（`usesAsync` が false）では、エクスポートとワールドローカルなホスト import に `WitWriter` と `WitReader` を通さず `DirectCanonicalAbi` と静的直接結合を使う。外部ライブラリと共有する `with` 指定済み interface と非同期コンポーネントは `ComponentBackend` 互換層および共有 `AsyncAbi` 経由で動作し、ADR-0011 のキー規則、ADR-0007 のトラップ・poison、ADR-0008 の資源契約、および `#75` の直列化契約は共通に保つ
* 汎用ブリッジと型付きブリッジは同じ C ABI / JNI の関数を公開する（`rust-bridge/core` の `export_bridge!`）。resource の規則は `core` の関数を両方から使う。`core` か `TypedBridge.kt` を変えたら `typedBridgeTest` も通す（ADR-0016）
* Chicory の挙動を直したら `chicorySyncTest` と `prTest`（async）も通し、通るようになった項目を `conformance/skip.txt` から消す。AOT バックエンドの配線や実行時を変えた場合は `prTest` 内の `AotConformanceTest` と `AotPhase2ConformanceTest` および `conformance/skip-aot.txt` もあわせて確認する（ADR-0017）。週次スケジュール等で `chicorySyncTest` が失敗した場合は、直近マージ PR から原因モジュールを切り分けて独立パッチまたは差し戻しで修正し、`prTest` の条件を緩和して回避しない
* `runtime-chicory` の Canonical ABI は仕様の `trap_if` に従う。ゲスト起因の違反は `ComponentTrapException`（インスタンスを poison）、ホストの値の誤りは `IllegalArgumentException` / `IllegalStateException`（poison しない）。ゲストのコードを動かす箇所は `guest { }` で囲む（ADR-0007）
* ホスト定義 resource（world 直下か、import した interface の resource）は、値の境界では rep（整数）で受け渡す。オブジェクトとの対応は生成セッションが束縛する `HostResourceTable` が持ち、drop は `[resource-drop]<name>` の dispatch で伝える。両バックエンドで揃える（ADR-0008）
* async と WASI 0.3 は既定 `AOT` バックエンドおよびオプトアウト `CHICORY` バックエンドでサポートし、Wasmtime バックエンドは同期機能の参照実装として維持する（ADR-0005、ADR-0023 Phase 3、ADR-0024）
* async（`Concurrency.kt`、`AsyncAbi.kt`、`AsyncBackendHost.kt`）は `:runtime-canonical` で仕様の参照定義（`definitions.py`）を移植した共通実装で、継続を JVM のスレッドで表す（ADR-0018）。async を使わないコンポーネント（`usesAsync` が false）の実行経路と Phase 2 の R8 除去対象クラス境界は変えない。ホストとの境界はコルーチンで、async の状態はインスタンスのスケジューラーのスレッド（`SessionLoop`）だけが触る（ADR-0019）。async を変えたら `ConformanceTest`（`async/`）、`AotConformanceTest`（`async/`）、`AotAsyncE2ETest`、`Wasi03E2ETest`、`AsyncAbiTest`、`SuspendingCallsTest` を通す
* 生成コードの公開 API（ワールド DSL）を変えるときは、Wasmtime 側と Chicory 側の両方の E2E テストを確認する
* commit メッセージは Conventional Commits 形式（`feat(scope): ...`、`fix: ...`）。本文に理由を書く
* 作業は GitHub Issues（優先度ラベル `P0`/`P1`/`P2`、分野ラベル `area:*`）で管理する。commit や PR では `#番号` で関連 Issue を参照する。状態が変わったら docs/STATUS.md を更新する。設計判断をしたら docs/adr/ に追加する

## PR 作成後の CI モニタリング

PR を作成または更新した直後は、`gh pr checks` の `--watch` オプションなどを用いて CI の完了まで自動的にモニターします。対象となる CI ジョブは `jvm`、`decomposer`、`native`、`android`、`emulator` の 5 つです。

失敗したジョブがある場合は `gh run view --log-failed` で原因を特定します。修正コミットをプッシュした上で、再度すべてのチェックが通過するまで監視を続けます。テストのスキップや無効化、アサーションの緩和でチェックを通過させてはなりません。
