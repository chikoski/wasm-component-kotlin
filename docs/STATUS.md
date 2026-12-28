# プロジェクトの現状とアクションアイテム

> 最終更新: 2026-12-29。対象ブランチは `fix/314-wasi-clocks-timezone-unstable`。主な変更点は、[#314](https://github.com/chikoski/wasm-component-kotlin/issues/314) および [ADR-0034](adr/0034-wasi-clocks-timezone-unstable-and-wit-sync.md) に基づく `runtime-wasi/wit` の `wasi:clocks/timezone` の `@unstable(feature = clocks-timezone)` 化、`Wasi03` と `Linker.addWasiClocks` における明示オプトイン化と `Linker.addWasiTimezone` 追加、`runtime-wasi/wit/UPSTREAM` と `runtime-wasi/sync-wit.sh` の整備、ならびに単体・WIT 整合・AOT E2E テストの追加です。
>
> このファイルは「今どうなっていて、次に何をやるか」を書く場所です。変わるたびに更新してください。
> 使い方の説明は [README](../README.ja.md) と [docs/](.)、設計判断の理由は [docs/adr/](adr/) に置き、ここでは重複させずにリンクします。

## 1. 全体像

`wasm2kt` は、WebAssembly コンポーネントから型安全な Kotlin ホストバインディングを生成する AOT 専用のプロジェクトです。
[ADR-0027](adr/0027-aot-only-recorded-oracle-and-self-hosted-decomposer.md) Phase 3 により、`rust-bridge`、`:runtime-wasmtime`、および `:runtime-chicory` の実行時バックエンドを削除し、純 JVM および Android 対応の `AOT` バックエンドへ一本化しました。Wasmtime との整合性確認は、独立した Rust クレート `oracle/` が生成した記録型ゴールデン出力と `RecordedWasmtimeOracleTest` の比較で行います。

| バックエンド | 実行方式 | 主な用途 | 入口 |
| :--- | :--- | :--- | :--- |
| `AOT` | core モジュールを静的 JVM バイトコードへ直接生成し、純 JVM で実行 | Android、デスクトップ JVM、サーバー JVM | `withSession(XxxComponent)` |

```text
component.wasm ── Gradle プラグイン ──▶ 分解: セルフホスト版 AOT decomposer を実行
                                        ├─▶ core モジュールの AOT 静的コンパイル
                                        └─▶ Kotlin バインディング + XxxComponent 生成
アプリ ──▶ 生成 DSL ──▶ 静的直結 / AsyncAbi ──▶ runtime-aot
```

詳細: [ドキュメント目次](index.md) / [アーキテクチャ](explanation/architecture.md) / [Gradle プラグイン](reference/gradle-plugin.md)

### モジュール構成

| モジュール | 役割 | JVM | 状態 |
| :--- | :--- | :--- | :--- |
| `ast` | WIT JSON のモデル | 21 | 稼働 |
| `generator` | KotlinPoet によるバインディング生成 | 21 | 稼働 |
| `cli` | `wasm2kt` コマンド | 21 | 稼働 |
| `integration-tests` | 生成・コンパイル・AOT 実行・記録型オラクル比較・公式適合テスト | 21 | 稼働 |
| `oracle/` | Rust 製の記録型 Wasmtime 48 LTS オラクル | — | 稼働 |
| `decomposer/` | コンポーネント分解とインメモリ WIT パースツール。`dist/` に分解済み成果物を同梱 | — | 稼働 |
| `aot-compiler` | `:ast`・`:generator`・`Decomposer` 非依存のコア AOT コンパイラ層 | 21 | 稼働 |
| `runtime-api` | `ComponentBackend` など共通の契約とバイナリ値境界 | 17 | 稼働 |
| `runtime-canonical` | 共通 Canonical ABI および Async ABI 層 | 17 | 稼働 |
| `runtime-aot` | 自作 Core Wasm コンパイラ向けの純 JVM と Android 実行時基盤 | 17 | 稼働 |
| `runtime-aot-relaxed-simd` | Relaxed SIMD の `Math.fma` 専用隔離モジュール（Android API 33 互換、ADR-0028） | 17 | 稼働 |
| `runtime-wasi` | WASI 0.3 コアインターフェースのホスト実装 | 17 | 稼働 |
| `tooling` | 分解・AOT コンパイル・コード生成のパイプライン | 21 | 稼働 |
| `gradle-plugin` | `io.github.wasm2kt` プラグイン | 21 | 稼働 |
| `samples/android` | Android サンプルアプリ（composite build） | 17 | ART（エミュレーター）で debug / release とも動作確認済み |
| `samples/android-wasi-fs` | `wasi:filesystem@0.3.0` の Android ストレージ統合検証アプリ | 17 | ホスト JVM テスト、R8 release ビルド、および instrumented test を構築済み |

## 2. 現在の状態

### 検証済み

* `./gradlew check`（TestKit の functionalTest と generator のユニットテストを含む）と integration-tests: すべて成功。1 件だけスキップ（wasm-tools が 33 個以上の flags を拒否するため。仕様どおり）。CI ではこれに加えて、decomposer と rust-bridge の `cargo clippy` と `cargo test` を実行
* Component Model の公式テストスイートは [ADR-0017](adr/0017-component-model-conformance-suite.md)、[ADR-0027](adr/0027-aot-only-recorded-oracle-and-self-hosted-decomposer.md)、および [#315](https://github.com/chikoski/wasm-component-kotlin/issues/315) に基づき、`WebAssembly/component-model` の `5a1a972d` へ更新した上で `AotConformanceTest` と `AotPhase2ConformanceTest` を実行しています。`AotConformanceTest` では `values/` と `resources/` は 192 コマンド中 190 件、`async/` は 514 コマンド中 481 件が通過し、仕様の `nyi.txt` を除くスキップ項目は `conformance/skip-aot.txt` の再入 30 件のみです。`AotPhase2ConformanceTest` でも `values/` と `resources/` の 192 コマンド中 190 件が通過します。また上流 PR #767 に合わせて `Concurrency.kt` の `unregisterThread` で未解決タスクの最終スレッド終了時にトラップしないよう修正し、上流 PR #772 の `latin1+utf16` 文字列タグ扱いについても 32 ビット線形メモリ前提の `CanonicalAbi.kt` と `DirectCanonicalAbi.kt` が整合していることを確認しました。再入 30 件と上流 PR #776 の `outer` エイリアス検証は [ADR-0010](adr/0010-wasmtime-lts.md) で固定している Wasmtime 48 LTS の `wasmtime-environ` および `wasmparser` 0.254 に依存するため、次期 LTS への更新時にあわせて解消を追跡します。同期パス向けの `AotPhase2DifferentialTest`、`AotPhase2StrictnessTest`、`AotGeneratedBindingsTest` に加えて、`AotAsyncE2ETest` と `Wasi03E2ETest` で AOT 上の非同期ストリーム・フューチャー・中断可能なホスト import・WASI 0.3 を検証しています。
* ARM64 ART 計算系ベンチマークと非同期・WASI 0.3 計測: `Medium_Phone_API_36.1` で `lcgSum1e6`・`regexCount16B`・`regexCount14KiB`・`jsonRoundtrip13KiB`・`sortBytes64KiB` の 5 組が完了し、全項目で Phase 2 `AOT` が `CHICORY` より短い中央値を記録しました。あわせて Phase 3 の `async-stream`、`async-pipeline`、および `wasi-03` について Host JVM の定常・初回起動計測と Android R8 リリース APK サイズ計測を完了しています。詳細は [performance.md](explanation/performance.md) の 8.3 節と 9 節にまとめています。
* [#225](https://github.com/chikoski/wasm-component-kotlin/issues/225) の `LinearMemory` と `AOT` 最適化の検証を完了しました。Host JVM の 1 ページずつ 255 回連続 `grow` 比較では `54,256.36 µs` から `606.84 µs` へ、ARM64 Android 16 エミュレーター上の `OverheadBenchmark` では `transform-bytes` 1 KiB と 64 KiB の Rust 版・WAT 版および `checksum-bytes` で実行時間が短縮しました。詳細は [performance.md](explanation/performance.md) 第 11 節にまとめています。
* [#216](https://github.com/chikoski/wasm-component-kotlin/issues/216) の直接境界コピー削減と純粋ループ配列巻き上げの検証を完了しました。ARM64 Android 16 エミュレーター上の `OverheadBenchmark` では `transform-bytes` 64 KiB が Rust 版で `102.90 µs` から `39.62 µs` へ、`checksum-bytes` 64 KiB が WAT 版で `113.71 µs` から `64.97 µs` へ短縮し、`uppercase-ascii` のアロケーション回数も 3 回から 1 回へ減りました。詳細は [performance.md](explanation/performance.md) 第 12 節にまとめています。
* [#236](https://github.com/chikoski/wasm-component-kotlin/issues/236) の Rust 製 Wasm コンポーネント向け `wasm-opt` 適用比較を完了しました。既存の比較フィクスチャを保持したまま `wasm-opt` version 134 による `-Os`、`-Oz`、および `-O3` 適用構成を追加し、`AotOverheadParityTest` と `OverheadParityTest` で出力一致と線形メモリ上限維持を確認しました。`measure-overhead-r8-size.sh`、`:benchmarks:benchOverhead`、および ARM64 Android 16 エミュレーター上の `OverheadColdStartProbe` と `OverheadBenchmark` を計測し、未使用テーブル除去による DEX クラス数 18 件から 16 件への削減や `checksum-bytes` 16 B の ART 短縮などの結果を [authoring-components.md](guides/authoring-components.md) 第 5 節および [performance.md](explanation/performance.md) 第 16 節へ反映しています。
* [#233](https://github.com/chikoski/wasm-component-kotlin/issues/233) の Rust 製 Wasm コンポーネント向けゲスト側ビルド最適化検証を完了しました。既存の `fixtures/overhead-rust.wasm` を保持したまま `fixtures/src/overhead-rust-opt` に `rust-stack64k`、`rust-talc`、`rust-lolalloc`、`rust-bump` の 4 比較構成を追加し、`AotOverheadParityTest` と `OverheadParityTest` で出力一致と反復時の線形メモリ上限維持を確認しました。`#217` 統合後の `measure-overhead-r8-size.sh` と Host JVM の `:benchmarks:benchOverhead` を計測し、[authoring-components.md](guides/authoring-components.md) 第 5 節および [performance.md](explanation/performance.md) 第 15 節へ手順・実測値・トレードオフを反映しています。なお、本環境には `wasm-opt` が未導入かつ Android エミュレーター・実機が未接続のため、`wasm-opt` の実測差分と ART 上のベンチマーク再計測は未実施です。
* [#217](https://github.com/chikoski/wasm-component-kotlin/issues/217) の `wit-bindgen` 境界およびホスト側 AOT 呼び出し最適化について、`DirectAotComponentEmitter` での `cabi_realloc` 直接静的呼び出し化と未使用 `AotRealloc` 除去、単一 `guardGuest` への統合、および `canLeave` 判定による `withoutLeaving` 省略を実装しました。`./gradlew check`、`animalsnifferMain`、Phase 2 適合・厳密・差分テスト、Android ユニットテストおよび R8 リリースビルド、Host JVM ベンチマーク、および `measure-overhead-r8-size.sh` による前後比較を完了しています。なお、本環境には Android エミュレーターおよび実機が未接続のため、ART 上のベンチマーク再計測は未実施です。詳細は [performance.md](explanation/performance.md) 第 14 節にまとめています。
* [#215](https://github.com/chikoski/wasm-component-kotlin/issues/215) の AOT 定常呼び出し固定オーバーヘッド削減について、`ComponentGuard` の `stateFlags` 統合、`enterDirectNoSync` と `exitDirectNoSync` の導入、非トラップフラットリフトの第 2 `guardGuest` 省略、および `guardGuest` 例外処理のコールドパス分離を実装し、`./gradlew check`、Phase 2 適合・厳密・差分テスト、Android ユニットテストおよびリリースビルド、Host JVM ベンチマークを完了しました。Android エミュレーター未接続環境での実行のため、ART エミュレーター計測と R8 サイズ前後計測は未実施です。詳細は [performance.md](explanation/performance.md) 第 13 節にまとめています。
* ゲストリソースの `close()` における借用時およびセッション終了後の振る舞い検証: 貸し出し中の破棄拒否時に `isClosed` を保持しつつ、セッション終了後の破棄や重複 `close()` での冪等性を保つ修正を `WitToKotlinPoetConverter` へ反映しました。この挙動は `AotPhase2StrictnessTest`、`ChicoryGeneratedBindingsTest`、および `GeneratorUnitTest` で検証しています。
* async と WASI 0.3 は [ADR-0018](adr/0018-async-abi-on-chicory.md)、[ADR-0019](adr/0019-suspending-async-boundary.md)、[ADR-0020](adr/0020-wasi03-filesystem-sandboxing-and-mounts.md)、および [ADR-0022](adr/0022-wasi03-scope-and-host-configuration.md) に基づき、`runtime-canonical` の `AsyncAbi` と `Concurrency` を `AsyncBackendHost` 経由で Chicory とオプトイン AOT の双方が共有して実行します。callback 形式と stackful 形式の async lift、`task.return`、waitable set、subtask、`stream`、`future`、`error-context`、協調スレッドの組み込み関数、合成コンポーネントの非同期呼び出し、および WASI 0.3 の `random`、`clocks`、`cli`、`filesystem` が両バックエンドで動作します。生成コードとホストの間の `stream`・`future`、ホストの `suspend fun` import、並行呼び出しと取り消しは、`async-stream`、`async-import`、`async-pipeline`、`wasi-03`、および `wasi-cli` の E2E テストで確認しています。
* 差分テストは、Wasmtime の FFM と JNI の両方で流す。型付きブリッジでは、結果とブリッジ自身のエラーメッセージが汎用ブリッジと同じであることも確かめる（Wasmtime の lift のエラーは、種類だけを比べる）。境界値（空と 256 KiB の list、サロゲートペア、char の端、長い list<option>）も含む
* Chicory と Wasmtime の差分テスト: rich types / host import / resource のライフサイクル / Canonical ABI のトラップ（不正な char・判別子・文字列、範囲外やアラインされていないポインタ、`cabi_realloc` の結果、`may_leave`、poison、borrow 中のハンドルの move）で結果が一致
* 短い名前が同じ interface（`example:http/types` と `example:fs/types`）の import と export を、両バックエンドで区別して扱える。キーは完全修飾名で、短い名前と版なしの名前は一意のときだけ受け付け、曖昧ならエラー（`same-name` フィクスチャ、[ADR-0011](adr/0011-qualified-interface-keys.md)、#32）
* ホスト定義 resource: Wasmtime（FFM / JNI）と Chicory で同じハーネスのイベント列が一致（own / borrow / 入れ子の option・result / static / world 直下の resource / drop 時の `close()`、貸し出し中のハンドルの drop の拒否）
* 参照実装の Wasmtime は 48 LTS（decomposer の wasmtime-environ と同じ版。[ADR-0010](adr/0010-wasmtime-lts.md)）。UTF-16 のアラインメントとホストの整数の範囲検査も、差分テストで一致を確認。Wasmtime と挙動が違う唯一の項目（lift で見つかったトラップの後の poison）と再入は、Chicory 単体のテストで確認（[ADR-0007](adr/0007-canonical-abi-validation.md)）
* コンポーネント定義の resource の所有権: own で返したハンドルはコンポーネントの表から取り除かれ、戻すと新しいハンドルになる（仕様の `lift_own` / `lower_own`）。手書きの WAT フィクスチャ `res-edge` で、返したハンドルの再利用などを Chicory 単体のテストで確認（#31）
* 値の境界: Chicory と Wasmtime では型に沿ったバイナリ形式（`WitWriter` / `WitReader`）で受け渡し、`AOT` の Phase 2 ではエクスポートとローカルなホスト import を `DirectCanonicalAbi` による静的直接結合へ切り替え済み（[ADR-0015](adr/0015-binary-value-boundary.md)、[ADR-0023](adr/0023-custom-wasm-compiler-and-static-jvm-backend.md)）。差分テストは、テスト専用の `test-support` で JSON の値を形式に変換して比べる
* Wasmtime の型付きブリッジ（[ADR-0016](adr/0016-typed-bridge-from-wit-json.md)、#64）: tooling が wit.json から Rust の型と型付きの呼び出しを生成し、`wasm2kt bridge` で 1 つのクレートにする。`typedBridgeTest` で、すべてのフィクスチャの差分テストと型マッピングの E2E が、型付きブリッジでも Chicory と一致する。ライブラリは `wasm2kt bridge --build --resources-output` で jar のリソースにでき、`runtime-wasmtime` がクラスパスから読み込む（#65）。Gradle プラグインでの Wasmtime の対応は、今は行わない（2026-11-04 に決定。プラグインは Chicory 向けのまま）
* Wasmtime の FFM ブリッジ: ホスト import の戻り値とエラーメッセージに大きさの上限がない（#35）。事前コンパイル済みの `.cwasm` は `openPrecompiledSession` / `withPrecompiledSession` からだけ読み込む（#33）
* decomposer の出力は決定的（exports と canonical options の順序）。各フィクスチャを繰り返し分解して同じ plan になることを `cargo test` で確認
* Gradle プラグイン機能テストでの Kotlin/JVM と Android ビルド、設定キャッシュ再利用、およびタスクキャッシュ動作の確認
* 性能とサイズ（[performance.md](explanation/performance.md)、#19。バイナリ形式のあとは 3.1 節と 8 節）: 64 KiB の `list<u8>` の往復は JVM（Chicory AOT）12 µs / Wasmtime FFM 3.5 ms / ART 0.3 ms（JSON 境界のときは 6.6 ms / 16.5 ms / 52 ms）。Wasmtime の型付きブリッジでは 29 µs（同じランナーの汎用ブリッジは 5.7 ms。3.2 節）。整数だけの呼び出しは JVM 0.19 µs / ART 2〜6 µs。小さな関数の計算は Wasmtime と同等です。大きな wasm 関数に対しては `JvmMethodSplitter` による 7,500 バイト単位の自動分割を導入済みで、詳細と `cyber_sort` の比較は [performance.md](explanation/performance.md) と [ADR-0021](adr/0021-split-large-chicory-methods.md) にあります。初回の `openSession` は ART で 57〜239 ms。APK はランタイムで +181 KB
* Android サンプル: ホスト JVM のユニットテスト、ART（ヘッドレスエミュレーター）での `connectedAndroidTest`、R8 で縮小した release 版の起動がいずれも成功（初回実行 2 ms）。手順は [samples/android/README.ja.md](../samples/android/README.ja.md)

### 未検証・既知の制約

* 実機（物理端末）での確認はまだ。エミュレーターでは確認済み
* Chicory バックエンドの未対応機能: `wasi:http` は [#117](https://github.com/chikoski/wasm-component-kotlin/issues/117)、`wasi:sockets` は [#118](https://github.com/chikoski/wasm-component-kotlin/issues/118) として P2 に分離しており、詳細は [ADR-0022](adr/0022-wasi03-scope-and-host-configuration.md) を参照してください。固定長リストなどの未対応型は使用時に例外になります。plan から分かるものは Gradle プラグインがビルド時に警告します。WASI 0.3 の `random`、`clocks`、`cli`、`filesystem`、および [ADR-0020](adr/0020-wasi03-filesystem-sandboxing-and-mounts.md) に沿った設定 API と Gradle `addWasiDependency` は実装済みです
* 同じ package の異なるバージョン（`wasi:http@0.2.0` と `@0.3.0`）を 1 回の生成で使うとエラーになる（Kotlin の package にバージョンを含めないため。[ADR-0011](adr/0011-qualified-interface-keys.md)）
* 1 回の生成で扱う world は 1 つ（world の API を package のトップレベルに置くため。[ADR-0012](adr/0012-world-at-package-top-level.md)）。複数の world は `--world` で選び、別々の package に生成する。import した interface の型は、`--interfaces-only` と `--with` で world の間で共有できる（[ADR-0014](adr/0014-interface-mappings.md)）
* 既存の package への対応付け（`with`）は import した interface だけ。export した interface の型は、world ごとに生成される（ADR-0014）
* ホスト resource の受け渡しは、セッションの呼び出し中（同じスレッド）に限られる。Wasmtime ではホストの borrow を一時的な所有ハンドルで代用している（48 でも必要。[ADR-0008](adr/0008-host-defined-resources.md)、[ADR-0010](adr/0010-wasmtime-lts.md)）
* コンポーネント定義の resource を、コンポーネントがホスト import に own / borrow で渡す経路は未対応（Chicory）
* `async` と WASI 0.3 は既定の `AOT` バックエンドと `CHICORY` バックエンドの双方で動作し、`Wasmtime` バックエンドは同期機能の参照実装として維持しています（[ADR-0005](adr/0005-async-and-wasi03-chicory-only.md)、[ADR-0023](adr/0023-custom-wasm-compiler-and-static-jvm-backend.md)、[ADR-0024](adr/0024-default-backend-and-chicory-role.md)）。
* `integration-tests` の CI は `prTest`（AOT 全般 + Chicory の非同期と `fromDirectory` 経路）、`chicorySyncTest`（関連パス変更時および週次スケジュール実行）、および `typedBridgeTest` に整理しました。
* async の制約（[ADR-0018](adr/0018-async-abi-on-chicory.md)、[ADR-0019](adr/0019-suspending-async-boundary.md)）: async の export と import は `suspend fun` だが、ゲストの wasm を実行している間は中断しない（取り消しは、ゲストが次にホストを待つか yield したときに届く）。ホスト境界の `stream` / `future` は仕様どおり `borrow` を含まない要素型（`own` リソース、入れ子の `stream` / `future`、`error-context`、およびこれらを含む複合型）に対応済み（#309）。同じインスタンスや祖先のインスタンスへの再入は、wasmtime-environ 48 がトラップにする
* Gradle デーモンの JDK 21 指定。`tooling` と `gradle-plugin` が JVM 21 を対象とするため、`gradle/gradle-daemon-jvm.properties` で指定しています
* 成果物はまだどこにも公開していない（functionalTest 用のローカル `build/test-repo` のみ）。当面は公開しない方針
* 実行時間とメモリの上限、実行中の中断はない。読み込むコンポーネントは信頼できるものに限る（[README](../README.ja.md) の「安全性の前提」、#77）
* integration-tests には `wasm-tools`（CI は 1.258.0 に固定）と、ビルド済みの `rust-bridge` が必要

## 3. アクションアイテム

アクションアイテムは **GitHub Issues** で管理します。進捗・議論・担当者は Issue 側が正本で、ここには一覧だけを置きます。
優先度はラベル `P0`（すぐ）/ `P1`（公開・運用の前提）/ `P2`（機能拡張）、分野は `area:*` ラベルで表します。
新しい作業は Issue を作り、重要なものだけこの一覧にも追加してください。ID（`A-n`）は過去の記録との対応のために残しています。

* [未完了の Issue 一覧](https://github.com/chikoski/wasm-component-kotlin/issues)
* [P0 の Issue](https://github.com/chikoski/wasm-component-kotlin/issues?q=is%3Aissue+is%3Aopen+label%3AP0)

### P0

なし

### P1

なし（QC レビュー、WASI 0.3 の P1 スコープ、および ADR-0024 第一・第二段階まで完了）

### P2

| Issue | ID | 内容 |
| :--- | :--- | :--- |
| [#117](https://github.com/chikoski/wasm-component-kotlin/issues/117) | — | WASI 0.3 `wasi:http` ホスト実装の追加。[ADR-0022](adr/0022-wasi03-scope-and-host-configuration.md) で P2 へ分離 |
| [#118](https://github.com/chikoski/wasm-component-kotlin/issues/118) | — | WASI 0.3 `wasi:sockets` ホスト実装の追加。[ADR-0022](adr/0022-wasi03-scope-and-host-configuration.md) で P2 へ分離 |
| [#77](https://github.com/chikoski/wasm-component-kotlin/issues/77) | — | 信頼できないコンポーネントの実行時間とメモリの上限・中断。前提は README の「安全性の前提」に明記した（#87）。実装は後で優先度を見直す |
| [#10](https://github.com/chikoski/wasm-component-kotlin/issues/10) | A-7 | Maven Central / Gradle Plugin Portal への公開準備。当面は公開しない。LICENSE は Apache License 2.0 で確定済み。残りは #50 の残りである Dokka と英語版、および #59 から統合した rust-bridge の複数プラットフォーム向けビルド |

### 閉じたもの（対応しない）

2026-11-12 の Issue の見直しで閉じたもの:

* [#60](https://github.com/chikoski/wasm-component-kotlin/issues/60) Android で Wasmtime バックエンドを使う — 使えるようにしない。Android は Chicory（[ADR-0001](adr/0001-chicory-backend-for-android.md)）、Wasmtime はデスクトップ / サーバー JVM 向けの同期の参照実装（[ADR-0005](adr/0005-async-and-wasi03-chicory-only.md)）。`JniWasmtimeBridge` の Android の記述は削除
* [#59](https://github.com/chikoski/wasm-component-kotlin/issues/59) rust-bridge の複数プラットフォーム向けのビルド — 公開するときだけ必要なので #10 に統合
* [#68](https://github.com/chikoski/wasm-component-kotlin/issues/68) 数値だけの関数をバイト列を通さずに呼ぶ — 必要な使い方がないため。案は [ADR-0015](adr/0015-binary-value-boundary.md) の進め方の 3 に残っている

### 完了

* Issue #314 と ADR-0034 の `wasi:clocks/timezone` 不安定機能化、`Wasi03` と `Linker.addWasiClocks` のオプトイン化、`Linker.addWasiTimezone` 新設、および `runtime-wasi/wit/UPSTREAM` と `runtime-wasi/sync-wit.sh` の整備
* Issue #343 と ADR-0033 の Core Wasm 3.0 型付き関数参照と一般化参照型 `function-references` 実装、`decomposer` の `WasmFeatures::FUNCTION_REFERENCES` 有効化、および公式適合テスト `#343` 対象 73 件の全面解除
* Issue #340 と ADR-0032 の Core Wasm 3.0 末尾呼び出し命令 `return_call` と `return_call_indirect` 実装、`decomposer` の `WasmFeatures::TAIL_CALL` 有効化、および公式適合テストと E2E 検証の追加
* Issue #341 と ADR-0031 の Core Wasm 3.0 例外処理 `try_table`・`throw`・`throw_ref`・`exnref`・`nullexnref`・タグセクション実装、`decomposer` の `WasmFeatures::EXCEPTIONS` 有効化、および公式 `exceptions/`・`imports.wast`・`linking.wast` 適合テスト有効化
* Issue #346 の Core Wasm 公式適合テストスイート WebAssembly 3.0 移行、`multi-memory/` 41 ファイル即時有効化、および `decomposer` の段階的 Wasm 3.0 検証フラグ整備
* Issue #339 の Core Wasm 3.0 拡張定数式におけるモジュール内定義不変グローバル参照対応と `decomposer` の `WasmFeatures::EXTENDED_CONST` 有効化
* Issue #345 の Core Wasm 3.0 Relaxed SIMD 全 20 命令実装と公式 `relaxed-simd/` 適合テスト全件通過
* Issue #326・#353 の Core Wasm 2.0 固定長 SIMD128 全 236 命令完成、公式 `simd/` 58 スイート全件通過、および R8・Host JVM 計測の文書化
* Issue #352 の `v128` 2 本 `long` 表現と SIMD128 Phase 1 基盤実装
* Issue #328 の自前 Kotlin Core Wasm バイナリパーサー実装と `chicory-wasm` 依存の撤去
* ADR-0028 先行準備実装として `:runtime-aot-relaxed-simd` モジュール分離、2 系統 `animalsnifferMain`、および Relaxed SIMD 限定 Android API 33 ビルド時検証を追加
* Issue #316 の `WasiPathDescriptor` `readViaStream` と `readDirectory` における読み取り開始前ドロップ時 `Future` 完了修正およびシンボリックリンク仕様差分の文書化
* Issue #315 の Component Model Async 仕様改訂への追従と公式適合テストスイートの `5a1a972d` への更新
* ADR-0027 Phase 5 ADR-0025 再評価と実行時構造・命名・アーキテクチャ文書の整理
* ADR-0027 Phase 4 `:aot-compiler` 分離と `decomposer` セルフホスト化
* ADR-0027 Phase 3 旧バックエンド削除とビルド・CI・ドキュメントの AOT 専用化
* ADR-0027 Phase 1 記録型 Wasmtime オラクル導入と Phase 2 テスト・フィクスチャ移管
* ADR-0027 承認と Phase 0 自己ホスト `decomposer` PoC 検証
* Component Model の `map<K, V>` 型のエンドツーエンド対応と `plan.json` v6 化
* Rust 製 Wasm コンポーネントへの `wasm-opt` 適用比較と ART・Host JVM・R8 計測の文書化
* `:runtime-api` への Pitest 試験導入とフェーズ 1 の実測および境界テスト補強
* `wasi:filesystem@0.3.0` の Android ストレージ統合検証アプリ `samples/android-wasi-fs` の追加
* Android ART 上の `AOT` バックエンドにおける Kotlin・手書き WAT・Rust 製 Wasm コンポーネントのオーバーヘッド比較計測
* 非同期および WASI 0.3 の AOT コンポーネントにおける R8 ワイヤ層除去の検討と ADR-0025 承認
* ARM64 ART `echoBytes1024` の原因調査と `AotComponentRuntime`・ベンチマーク手順の改善
* Gradle プラグインの既定バックエンド `AOT` 切り替えと CI・サンプル・ドキュメント追従
* ADR-0024 第一段階としての ART・非同期計測と Phase 2 適合・厳密検証
* 自作 AOT バックエンドの Component Model Async および WASI 0.3 対応
* 既定バックエンドと `runtime-chicory` の位置づけに関する ADR-0024 策定
* World DSL と自作 AOT バックエンドの静的 Canonical ABI 直結
* Gradle プラグインの AOT バックエンドオプトイン切替と R8・ART 比較の追加
* 静的コンポーネント配線生成と Phase 1 互換層の実装
* Core Wasm の JVM バイトコード直接生成と仕様適合テストの整備
* Core Wasm の型付き IR とビルド時パーサーアダプタの実装
* 共通 Canonical ABI 層と AOT 実行時基盤モジュールの追加
* `samples/android-glitch-camera` の独立リポジトリへの切り出し
* Android カメラグリッチデモの前景と背景の4パス動的切り替え追加
* AGP 9 と Gradle 9 の動作確認と Android 向け機能テストの追加
* Rust クレートに対する差分ミューテーションテストの導入と境界テスト補強
* ランタイムと WASI 0.3 の状態機械・有界並行性・資源寿命テストの追加および書込ストリーム始動前キャンセルの修正
* ツール群と仕様適合テストの境界検査および Android サンプルの録画後始末の修正
* コード生成の名前解決と Rust ブリッジの資源所有権修正
* ランタイムと WASI 0.3 の安定性と境界制御の改善
* 合成コンポーネントの共有テーブルと借用貸与追跡
* ART における文字列と境界呼び出しの最適化と再計測
* 大規模メソッド分割後の制約と回避策の文書化
* プルリクエストテンプレートの整備

[#343](https://github.com/chikoski/wasm-component-kotlin/issues/343) と [ADR-0033](adr/0033-core-wasm-function-references-aot-design.md) に基づき、Core Wasm 3.0 の型付き関数参照と一般化参照型 `function-references` を実装しました。参照型を null 許容性とヒープ型の組へ拡張し、基本部分型関係、非既定ローカル変数の初期化追跡、型付きテーブル初期化式、`call_ref`、`return_call_ref`、`ref.as_non_null`、`br_on_null`、および `br_on_non_null` に対応しています。具象関数型の構造的同値性は 43 文字 Base64URL SHA-256 のマークルダイジェストと LL1 正準シグネチャ文法で表現し、DAG 型グラフでの署名長爆発とプレフィックス衝突を防ぎます。JVM 表現は既存の `FuncRef`、`Object`、および `WasmException` へ消去し、公開 Kotlin DSL API、`:runtime-api`、`:runtime-canonical`、および `PLAN_VERSION = 6` は維持しました。`decomposer` では `WasmFeatures::FUNCTION_REFERENCES` を有効化し、`decomposer/dist/core0.wasm` を再生成しています。公式適合テストでは `conformance/core-wasm/skip.txt` の `#343` 単独 73 件をすべて解除し、`return_call.wast`、`return_call_indirect.wast`、`return_call_ref.wast`、`call_ref.wast`、`br_on_null.wast`、`br_on_non_null.wast`、`ref_as_non_null.wast`、`ref.wast`、`local_init.wast`、`instance.wast`、`linking.wast`、`elem.wast`、`table.wast`、`unreached-valid.wast`、および `unreached-invalid.wast` を含む全 55,971 件を通過しました。GC 抽象ヒープ型、`rec`、`sub`、`struct`、`array`、および `ref.eq` は後続の [#344](https://github.com/chikoski/wasm-component-kotlin/issues/344) の対象として未対応のまま維持しています。

[#340](https://github.com/chikoski/wasm-component-kotlin/issues/340) と [ADR-0032](adr/0032-core-wasm-tail-call-aot-design.md) に基づき、Core Wasm 3.0 の末尾呼び出し命令である `return_call` と `return_call_indirect` を実装しました。純粋な自己末尾再帰は JVM バイトコード内の `goto` ループへ直接低下させます。相互末尾再帰、間接末尾呼び出し、モジュール跨ぎ呼び出し、および `IrMethodSplitter` の分割ヘルパー内末尾呼び出しは、呼び出しごとにローカル変数で割り当てる `TailCallFrame` と例外を使わない `TailCallTrampoline` で定数スタック空間のまま実行します。`return_call_ref` は型付き関数参照を扱う [#343](https://github.com/chikoski/wasm-component-kotlin/issues/343) の対象として `UnsupportedWasmFeatureException` による明示的拒否を維持しています。検証では公式 `exceptions/try_table.wast` の全 47 アサーション、および `return_call.wast` と `return_call_indirect.wast` の型付き関数参照を除く全ケースを通過しました。あわせて 256 KiB スタック上での 100 万回深部再帰、同期 Phase 2・同期 Phase 1・非同期 `StackSwitching` 並行実行の E2E テスト、および `animalsnifferMain` による API 26 互換検証を通過しています。`samples/android` と `samples/android-wasi-fs` の R8 リリースビルドでは、非末尾呼び出しモジュールから `TailCall*` 関連クラスと `importedFuncRefOrNull` がすべて除去されることを確認しました。Host JVM 上の 100 万回反復計測では、自己末尾再帰は通常の `loop` と同じ `0.24 ns/step`、直接相互末尾呼び出しは `2.93 ns/step`、間接相互末尾呼び出しは `4.47 ns/step` です。

[#325](https://github.com/chikoski/wasm-component-kotlin/issues/325) と [ADR-0027](adr/0027-aot-only-recorded-oracle-and-self-hosted-decomposer.md) の Phase 5 として、`:runtime-chicory` 廃止後の [ADR-0025](adr/0025-async-aot-wire-layer-r8-stripping.md) 再評価を実施しました。AGP `9.5.3` と R8 最適化有効の Release APK を計測した結果、純ローカル非同期最小アプリ `async-pipeline-all` の狭義ワイヤ層は Dalvik 命令比 `3.55%`、実用構成の `samples/android-wasi-fs` では `0.64%` にとどまりました。そのため ADR-0025 の非採用方針を維持しています。また `AsyncBackendHost` は `:runtime-canonical` 単体テストの分離境界および `AotComponentBackend` 公開面の抑制のため維持し、レガシー名の `WasmtimeSession`、`BackendWasmtimeSession`、および `InMemoryWasmtimeSession` をそれぞれ `ComponentSession`、`BackendComponentSession`、`InMemoryComponentSession` へ改名しました。あわせて `docs/explanation/architecture.md` と `docs/en/explanation/architecture.md` を AOT 専用構成へ改訂しています。詳細と実測表は [adr-0027-phase5-evaluation.md](notes/adr-0027-phase5-evaluation.md) に記録しています。

[#325](https://github.com/chikoski/wasm-component-kotlin/issues/325) と [ADR-0027](adr/0027-aot-only-recorded-oracle-and-self-hosted-decomposer.md) に基づく Phase 0 技術検証を完了しました。`decompose` 単体の `wasm32-unknown-unknown` WIT コンポーネントを自作 AOT コンパイラで事前変換しました。import は `0` 件、`verifyAll` エラーは `0` 件、`interpretedFunctions` は `0` 件です。全 `33` 件のフィクスチャと自身を加えた `34` 件で Chicory 版 `Decomposer` とバイト単位で一致しました。2 回実行の決定性、4 スレッド並列実行、および `512 KiB` スタックも通過しています。別 JVM 初回起動は `heavy.wasm` が `1,364.82 ms` から `121.35 ms`、`poc-decomposer.wasm` が `1,412.09 ms` から `182.97 ms` に短くなりました。ウォーム中央値比は `0.42` から `0.64` です。`emitLineNumbers = false` では圧縮後サイズの差分が `+492,454` バイトとなり、既定の `512 MB` ヒープでもコア Wasm の変換と検証が完了します。一方で、同じ `512 MB` ヒープ上で既定設定の `AotComponentCompiler.compile` を続けて呼ぶと `OutOfMemoryError` が発生しました。また、`.wit` パース機能、OS 間の決定性、および独立クラスローダー検証は今回の PoC の対象外です。詳細と Phase 4 への引き継ぎ事項は [adr-0027-phase0-poc-evaluation.md](notes/adr-0027-phase0-poc-evaluation.md) に記録しています。

[#236](https://github.com/chikoski/wasm-component-kotlin/issues/236) では、`overhead-rust-opt` の 4 構成および同一 `rustc` 1.100.1 で再ビルドした標準 `std` 構成に対して Binaryen `wasm-opt` version 134 を適用し、バイナリ構造、R8 リリースサイズ、Host JVM 定常速度、および Android ART 性能を比較しました。`wasm-opt` の `--enable-bulk-memory-opt` を含む再現手順を `fixtures/src/overhead-rust-opt/build.sh --with-wasm-opt` へ組み込み、8 つの比較フィクスチャを追加しています。全構成で `AotOverheadParityTest` と `OverheadParityTest` の出力一致を確認し、`no_std` 構成における未使用テーブル除去による DEX 縮小と、`std` 構成の `__wasm_call_ctors` インライン化による配列巻き上げおよび ART 小サイズ境界の短縮を [authoring-components.md](guides/authoring-components.md) と [performance.md](explanation/performance.md) へ記録しました。

[#167](https://github.com/chikoski/wasm-component-kotlin/issues/167) のフェーズ 1 として、`:runtime-api` の `WitWire.kt`、`HostResources.kt`、および `Linker.kt` を対象に `info.solidsoft.pitest` `1.19.0` と PIT `1.30.2` を試験導入しました。`addJUnitPlatformLauncher = false` と `avoidCallsTo` の設定により、Gradle `9.9.3` と JUnit `6.1.3` 環境および設定キャッシュ上で約 10 秒から 16 秒で動作し、`:runtime-api:check` や公開 POM には影響しません。初期実測で見つかった境界・異常系のテスト不足に対して 11 件の単体テストを補強した結果、283 変異体のうち `KILLED` は 230 件から 265 件へ増え、純粋な等価変異体やコンパイラ生成ノイズは 7 件、例外メッセージを含めても 10 件にとどまりました。詳細とフェーズ 2 へ向けた条件整理は [kotlin-pitest-phase1-evaluation.md](notes/kotlin-pitest-phase1-evaluation.md) に記録しています。

[#218](https://github.com/chikoski/wasm-component-kotlin/issues/218) では、`samples/android-wasi-fs` に `wasi:filesystem@0.3.0` の Android ストレージ統合を検証する独立プロジェクトを追加しました。アプリ内部に `AssetManager`、`res/raw`、ZIP アーカイブ、インメモリ、`ContentResolver` URI、SAF ドキュメントツリー、および `MediaStore` コレクション向けのカスタム `Descriptor` 群を配置し、`wasi03Imports` と生成済み `imports` の `base` オーバーロードで結合しています。あわせて共通の Rust 製 WASI 0.3 ゲストコンポーネント `wasi-fs-probe.wasm` を作成し、ホスト JVM ユニットテスト、`isMinifyEnabled = true` の R8 リリースビルド、および API 34 エミュレータ向け `connectedAndroidTest` と CI ワークフローへ組み込みました。この過程で判明した、ゲストから読み取り専用 `WasiPathDescriptor` へ `write-via-stream` を呼ぶ際に生じる `AsyncAbi.drain` の再入デッドロック検知も修正しています。手順は [samples/android-wasi-fs/README.ja.md](../samples/android-wasi-fs/README.ja.md) にまとめています。

[#212](https://github.com/chikoski/wasm-component-kotlin/issues/212) では、Android ART 上で既定の自作 `AOT` バックエンドを使った場合のオーバーヘッドを、純 Kotlin、手書き WAT コンポーネント、および Rust 製 `std` コンポーネントの 3 者で比較計測しました。5 種類の共通ワークロードを実装して出力一致を確認した上で、`Medium_Phone_API_36.1` 上での定常実行時間・アロケーション回数・初回起動時間および R8 縮小後の APK・DEX サイズとメソッド数を測定しました。結果は [performance.md](explanation/performance.md) にまとめています。

[#206](https://github.com/chikoski/wasm-component-kotlin/issues/206) では、Phase 3 の非同期および WASI 0.3 `AOT` コンポーネントにおける R8 ワイヤ層除去の実現性と費用対効果を検討し、[ADR-0025](adr/0025-async-aot-wire-layer-r8-stripping.md) を策定しました。最小の Android Release APK による層別 DEX 解析の結果、`async-pipeline` では `kotlinx.coroutines`、`kotlin-stdlib`、および `AsyncAbi`・`Concurrency` が Dalvik 命令バイト数の `78.84%` を占める一方、純粋なバイナリワイヤ層は `2.34%` であり、`AotComponentBackend` 群を含めた上限でも `7.07%` にとどまることを確認しています。`stream` や `future` の型特化転送コードと二重実装の保守負荷、ならびに [ADR-0014](adr/0014-interface-mappings.md) と [ADR-0022](adr/0022-wasi03-scope-and-host-configuration.md) の外部ライブラリ契約を踏まえ、現時点ではワイヤ層除去を導入せず現行の共有 `AsyncAbi` を維持する方針を決定しました。なお、`:runtime-chicory` を廃止して非同期ランタイムが `AOT` 単独となった時点を主要な再検討トリガーとして記録しています。

[#205](https://github.com/chikoski/wasm-component-kotlin/issues/205) では、ARM64 Android 16 エミュレーター `Medium_Phone_API_36.1` 上の `CallBenchmark` で報告された `echoBytes1024` の中央値逆転を調査しました。`dex2oat` の `speed` と `verify` の双方で再計測したところ逆転は再現せず、`oatdump` でも AOT 経路の対象メソッドがすべて ARM64 ネイティブコードへコンパイルされていることを確認しました。以前の実行条件では `run-on-device.sh` が `verify` 状態のまま `MethodTracing` と Perfetto 出力を有効にして連続実行していた点を確認しています。あわせて `AotComponentRuntime` の `writeBytes` デフォルト引数ブリッジ呼び出し除去、`CallBenchmark` 測定ループ内のボックス化と `Blob` 生成の除去、および `run-on-device.sh` の `speed` 事前コンパイルとトレース出力整理を実施し、詳細を [performance.md](explanation/performance.md) へ反映しました。あわせて、全サブイシューと ADR-0024 切り替えまで完了したエピック [#180](https://github.com/chikoski/wasm-component-kotlin/issues/180) のクローズも反映しています。

[#208](https://github.com/chikoski/wasm-component-kotlin/issues/208) では、[ADR-0024](adr/0024-default-backend-and-chicory-role.md) の第二段階として `io.github.wasm2kt` Gradle プラグインおよび `ComponentBuild.run` の既定バックエンドを同期・非同期ともに `AOT` へ切り替えました。バージョンを `0.2.0-SNAPSHOT` へ更新し、未対応 Core Wasm 機能による `AOT` ビルド失敗時には `Wasm2KtBackend.CHICORY` のオプトアウト案内を表示します。また、CI の `native` ジョブを `prTest` と条件付き・週次の `chicorySyncTest` に分離し、`samples/android`、`:benchmarks`、および各ドキュメントと移行ガイドを更新しました。

[#207](https://github.com/chikoski/wasm-component-kotlin/issues/207) では、[ADR-0024](adr/0024-default-backend-and-chicory-role.md) の第一段階として既定バックエンド切り替え前に必要な検証と計測を完了しました。`AotPhase2ConformanceTest` では `values/` と `resources/` の 190 コマンドを実行し、30 件以上の同期かつ WIT ありコンポーネントを Phase 2 静的直接結合経路で、非同期や WIT なしのコンポーネントを Phase 1 経路で検証しました。あわせて `AotPhase2StrictnessTest` で境界条件と ADR-0014 マッピング契約を確認し、`WitToKotlinPoetConverter` のゲストリソース `close()` における借用時およびセッション終了後の振る舞いを修正して `ChicoryGeneratedBindingsTest` と `GeneratorUnitTest` にも回帰テストを加えました。さらに `Medium_Phone_API_36.1` 上の ARM64 ART 計算系ベンチマーク 5 組、および Phase 3 の `async-stream`・`async-pipeline`・`wasi-03` を対象とした Host JVM ベンチマークと Android R8 リリース APK サイズ計測の結果を [performance.md](explanation/performance.md) へ反映しました。

[#188](https://github.com/chikoski/wasm-component-kotlin/issues/188) の Phase 3 実装では、[ADR-0023](adr/0023-custom-wasm-compiler-and-static-jvm-backend.md) に沿って自作 `AOT` バックエンドへ Component Model Async と WASI 0.3 の実行対応を追加しました。`AsyncAbi` と `Concurrency` は Chicory 非依存の `AsyncBackendHost` インタフェースを介して `:runtime-canonical` へ統合し、`:runtime-chicory` の `ChicoryComponent` と `:runtime-aot` の `AotComponentBackend` の双方から共通利用する構成にしています。コアモジュール側の `prepare-call` や `start-call` が扱う `FuncRef` 境界には `RawCallableCoreModule` と `AotComponentBackend.packFuncRef` を導入し、ビルド時の AOT 非同期拒否と `addWasiDependency` の AOT 警告は解除しました。同期コンポーネント向けの Phase 2 静的直接結合と R8 による `AsyncAbi` 除去経路はそのまま維持しています。検証は `AotConformanceTest` の `values/`、`resources/`、および `async/` の仕様対象ケース、`AotAsyncE2ETest`、`Wasi03E2ETest`、`Wasm2KtPluginFunctionalTest`、`./gradlew check`、および `samples/android` で完了しました。

[#187](https://github.com/chikoski/wasm-component-kotlin/issues/187) では、[ADR-0023](adr/0023-custom-wasm-compiler-and-static-jvm-backend.md) の Phase 2 として、World DSL と自作 `AOT` バックエンドを静的 Canonical ABI コードで直接結合する仕組みを実装しました。`:runtime-canonical` にワイヤ層非依存の `DirectCanonicalAbi` を分離し、`:runtime-aot` へ `AotComponentFactory`、`AotComponentRuntime`、および外部ライブラリ共有向けの `AotMappedImportBridge` を追加しています。`:generator` と `:tooling` の `DirectAotComponentEmitter` により、`AOT` 選択時の `Session` と `<Name>Component` は `WitWriter`、`WitReader`、および `ComponentBackend.invoke` を通らず直接 Lower と Lift を行います。`openSession` などの入口も `AotComponentFactory` 専用型へ分離し、`ComponentBackendFactory` の誤用をコンパイル時に防ぐ設計としました。検証では `./gradlew check :integration-tests:test`、Phase 2 と Phase 1 および Wasmtime を比較する `AotPhase2DifferentialTest`、`heavy.wasm` と `png-glitch-component.wasm` を用いた R8 未使用エクスポート除去確認、Host JVM ベンチマーク、および Android 16 ARM64 エミュレーター上の `ColdStartProbe` と `CallBenchmark` を実施しています。なお、非同期コンポーネントの対応は後続の `#188` で進めます。

[#186](https://github.com/chikoski/wasm-component-kotlin/issues/186) では、[ADR-0023](adr/0023-custom-wasm-compiler-and-static-jvm-backend.md) Phase 1 の締めくくりとして `io.github.wasm2kt` プラグインへ `Wasm2KtBackend` を導入しました。既定値は `CHICORY` のまま維持しつつ、拡張およびコンポーネント単位で `Wasm2KtBackend.AOT` を選択できます。未対応機能と非同期拒否の検査は `Wasm2KtCheckTask` へ分離し、バックエンド切り替え時も分解キャッシュを共有します。全コンポーネントが `AOT` の場合は `runtime-chicory` を `implementation` に追加せず、`addWasiDependency` 有効時に互換警告を出します。あわせて `:benchmarks` と `samples/android` へ `AOT` 経路を追加し、Host JVM、R8 リリース APK サイズ、ARM64 `dex2oat64`、初回起動、および ARM64 ART での NaN ビット保存を検証しました。詳細と実測値は [performance.md](explanation/performance.md) にまとめています。

[#185](https://github.com/chikoski/wasm-component-kotlin/issues/185) では、[ADR-0023](adr/0023-custom-wasm-compiler-and-static-jvm-backend.md) の Phase 1 として `plan.json` から静的な `<Name>Component` 配線コードを生成する機能と `ComponentBackend` 互換層を実装しました。`:tooling` に `BuildPlan`、`AotComponentCompiler`、`AotComponentCodegen`、および `AotComponentBuild` を追加し、`AotModuleClassEmitter` にネスト型向けの `InnerClasses` 属性出力を加えています。`:runtime-aot` には `AotComponentBackend` を実装し、同期アダプターの資源所有権移動、借用貸与追跡、ホスト例外境界、およびインスタンスの poison 処理を `:runtime-canonical` へ委譲しました。ビルド時に生成したコンポーネントとコアモジュールのバイトコードには、実行時の `plan.json`、`.meta`、`kotlinx.serialization`、Chicory、およびリフレクションへの参照が含まれません。非同期コンポーネントはビルド時に拒否する仕様で、非同期実行は `#188` で扱います。検証は `AotComponentBuildTest`、`AotDifferentialTest`、`AotCanonicalAbiStrictnessTest`、`AotGeneratedBindingsTest`、および `AotConformanceTest` で行い、`conformance/skip-aot.txt` に記載した非同期構文を含む `values/variants.wast:83` と関連アサーション、および上流の `nyi.txt` を除いたすべての同期ケースを通過しました。Gradle プラグインの切り替えは `#186`、直接の Lower や Lift 生成は `#187` で進めます。

[#184](https://github.com/chikoski/wasm-component-kotlin/issues/184) では、型付き IR から JVM バイトコードを直接生成する `AotCoreCompiler`、`WasmBytecodeEmitter`、`AotModuleClassEmitter`、および事前分割器 `IrMethodSplitter` を `:tooling` に実装しました。各モジュールのインスタンス状態、`data` セグメント、共有グローバルセル、複数引数スピル用 `AotSpillFrame`、および他モジュールとの `call_indirect` 連携を備えます。事前分割は後行順と適応的サイズ再計算で JVM と ART のメソッド上限内に収め、リポジトリ内の全フィクスチャおよび `runtime-chicory` の全コアモジュールでフォールバックなしのコンパイルと `verifyAll` 検証を通過しました。`pixelfray` の `png-glitch-component.wasm` については `-Dwasm2kt.extraWasm` を用いたローカル検証で同条件の通過を確認しています。さらに `conformance/core-wasm/` に Core Wasm 2.0 公式テストスイート 90 ファイルを取り込み、`:integration-tests` の `CoreWasmConformanceTest` で全 28,018 コマンドを検証しました。テキスト形式の `assert_malformed` 581 件はバイナリ検証の対象外としてスキップし、[ADR-0013](adr/0013-multi-memory-adapters.md) と [ADR-0023](adr/0023-custom-wasm-compiler-and-static-jvm-backend.md) の複数メモリ対応方針と競合する 13 件を `conformance/core-wasm/skip.txt` で管理したうえで、残る 27,424 件のバイナリおよび実行時テストがすべて通過しました。なおコンポーネント全体の統合生成、R8 縮小、および Android ART エミュレーター上での実行検証は、後続の `#185` から `#188` の課題で進めます。

[#183](https://github.com/chikoski/wasm-component-kotlin/issues/183) では、パーサー実装に依存しない Core Wasm の型付き IR とビルド時パーサーアダプタを `:tooling` に追加しました。型付き IR は型、import、export、global、memory、table、data や elem セグメントを保持します。ブロックと分岐ターゲットの解決結果に加え、スタック型とローカル型を持つ命令列と構造化ダンプ `WasmIrDump` も備えます。対応する Core Wasm の範囲は MVP、sign-extension、non-trapping float-to-int、bulk-memory、reference-types、multi-value、multi-memory、extended-const、および mutable-globals です。`com.dylibso.chicory` への参照は `ChicoryWasmAdapter` のみに限定しました。サポート外の機能や命令を検出した場合は `UnsupportedWasmFeatureException` を送出し、対象のコアモジュール番号、関数番号、および機能名や命令名を報告します。なお課題本文に記載のある `samples/android-glitch-camera/png-glitch-component.wasm` は PR #179 で `chikoski/pixelfray` へ移行済みです。今回の変換検査は `heavy.wasm` を含む 18 件の全フィクスチャと `runtime-chicory` 内の 35 件のコアモジュール、および各仕様群と不正系を対象に実施しました。

[#182](https://github.com/chikoski/wasm-component-kotlin/issues/182) では、Chicory に依存しない `:runtime-canonical` と `:runtime-aot` モジュールを新設しました。`CanonicalAbi`、`Transcoder`、`WitType`、検証・poison 補助、`HandleTable`、および `BorrowScope` は `:runtime-canonical` へ抽出しています。生成コード向けの公開境界には `@InternalWasm2KtApi` を付与しました。また、`SYNC_ADAPTER_KINDS` と `usesAsync` の判定規則を `:runtime-canonical` に集約し、`:runtime-chicory` と `:tooling` の双方が単一の定義を参照する構成にしました。`:runtime-aot` には `ByteArray` 直接保持の `LinearMemory`、共有関数テーブルと `FuncRef`、数値演算補助、およびトラップと poison の境界補助を実装しています。両モジュールは JVM 17 ターゲットと `animalsnifferMain` の Android API 26 検査を通過し、`:runtime-chicory` の回帰テストと差分テストの全件通過も確認しました。

Android カメラグリッチデモアプリであった `samples/android-glitch-camera` は、独立した [chikoski/pixelfray](https://github.com/chikoski/pixelfray) リポジトリへ履歴付きで切り出しました。切り出し先ではパッケージ ID を `info.chikoski.pixelfray` へ変更し、`wasm-component-kotlin` と `png-glitch` を Git サブモジュールとして参照しています。

[#175](https://github.com/chikoski/wasm-component-kotlin/issues/175) では、`samples/android-glitch-camera` にエフェクト適用対象を動的に切り替える機能を追加しました。適用対象は全体、前景、背景、なしの4パスです。前景と背景の分離には MediaPipe Tasks Vision の `ImageSegmenter` を使います。Selfie Segmenter モデルはビルド時に公式配布元から取得し、SHA-256 を検証して組み込みます。前景パスと背景パスでは Wasm コンポーネントの実行とセグメンテーション推論を並列に行います。合成にはホスト側の整数補間を使い、元フレームとグリッチ済みフレームを混ぜ合わせます。静止画保存でも4パスすべての最終表示結果と一致した PNG 出力を生成できるようにしました。検証はホスト JVM のユニットテストと debug / release APK ビルドで実施し、いずれも通過しました。一方で、`tasks-vision:0.10.21` は `x86_64` 用ライブラリを含まないため `x86_64` エミュレーターでは全体処理へフォールバックします。この時点では実機およびエミュレーター上での4パス動作は未検証であり、以降の検証は移行先の `chikoski/pixelfray` へ引き継ぎました。

[#20](https://github.com/chikoski/wasm-component-kotlin/issues/20) と [#150](https://github.com/chikoski/wasm-component-kotlin/pull/150) では、Gradle 9.9.1 と Kotlin 2.4.21 および AGP 9.5.1 の動作検証を完了しました。両サンプルを AGP 9 のビルトイン Kotlin 構成へ移行し、ホストテストとリリースビルドおよび ART エミュレーター実行を通過させています。さらに `gradle-plugin` の `functionalTest` へ Android ライブラリ向けテストを追加しました。これにより `com.android.library` のビルド、設定キャッシュの再利用、`variant.sources.java` へのソース登録、および `runtime-wasi` インタフェースの再利用を継続的に検査します。

[#166](https://github.com/chikoski/wasm-component-kotlin/issues/166) では `rust-bridge` と `decomposer` へ `cargo-mutants` を導入しました。各ワークスペースに `.cargo/mutants.toml` を配置しています。FFI と JNI のエントリポイント群および `main` 関数は検査対象から除外しました。`rust-bridge` の `wire.rs`、`typed.rs`、および `lib.rs` では境界値の単体テストを補強しました。対象の純粋ヘルパーとエラー境界関数について変異体がテストで検出されることも確認しています。`decomposer` では隔離作業ディレクトリからもフィクスチャを参照できるよう `WASM2KT_FIXTURES` の解決を追加しました。あわせて開発手順とレビュー手順へ差分ミューテーション検査の運用を組み込んでいます。

[#159](https://github.com/chikoski/wasm-component-kotlin/issues/159) では外部依存を増やさずに JUnit とコルーチン上で動作する状態機械テストと有界並行性テストを追加しました。[#160](https://github.com/chikoski/wasm-component-kotlin/issues/160) では `HostResourceTable` の借用規則と `SessionLoop` のハンドル回収やポイズン遷移を参照モデルと照合しています。[#161](https://github.com/chikoski/wasm-component-kotlin/issues/161) では単一ルートスレッド排他や逆圧、遅延 `newStream` 解放、デッドロック検知、待機セッション終了を確認しました。[#162](https://github.com/chikoski/wasm-component-kotlin/issues/162) では `WasiPathDescriptor` のサンドボックス検査とストリーム解放を検証しました。あわせて `writeViaStream` と `appendViaStream` が開始前キャンセル時に `Flow` を閉じない不具合を修正しています。

[#136](https://github.com/chikoski/wasm-component-kotlin/issues/136) では `JvmMethodSplitter`、`PlanCheck`、`decomposer`、および `ConformanceTest` の境界処理を修正しました。`JvmMethodSplitter` では非静的メソッドのスロット 0 にオーナー型を設定し、2 スロット変数の重複検査と定数プッシュの `LdcInsnNode` 分岐を加えています。`PlanCheck` では `streamTables`、`futureTables`、および `task-return` の結果型を走査対象へ含めました。`decomposer` では `task.return` の結果型に含まれる `borrow` を拒否するようにし、`conformance/skip.txt` の該当 2 件を削除しています。`ConformanceTest` では実行完了時とタイムアウト時のスレッド中断とインスタンス解放を追加しました。

[#138](https://github.com/chikoski/wasm-component-kotlin/issues/138) では `samples/android-glitch-camera` の録画停止ループ、`GlitchEngine.close` の競合、および一時ファイルの残留を修正しました。`Mp4VideoRecorder` では 0 フレーム終了時の送信省略、EOS 待機回数の上限、初期化失敗時の解放、および未確定出力の削除を実装しています。`GlitchEngine` では `closed` フラグとバックグラウンド解放によりメインスレッドの停止と再生成を防ぎました。`MediaStoreHelper` と `GlitchViewModel` では失敗時の保留レコードと一時ファイルを確実に削除します。

[#134](https://github.com/chikoski/wasm-component-kotlin/issues/134) と [#135](https://github.com/chikoski/wasm-component-kotlin/issues/135) では、コード生成の名前解決と Wasmtime 向け Rust ブリッジの資源管理を修正しました。`WitToKotlinPoetConverter` ではリソースハンドルへの型エイリアスを再帰的に解決し、引数やメンバー名の衝突回避と `equals` の修飾を追加しました。ワールド直下の `use` と推移的依存のホストリソースも、コード生成と `TypedBridge` の双方で契約対象へ含めています。`rust-bridge` では引数検証後に移動済みハンドルを確定し、ゲストトラップ時に消費済み `ResourceAny` を復元しないよう改めました。あわせて 65 ビット以上の `flags` 読み取りと重複ハンドル時のエラー文言も揃えています。

[#130](https://github.com/chikoski/wasm-component-kotlin/issues/130) と [#131](https://github.com/chikoski/wasm-component-kotlin/issues/131) では、ホスト資源表の貸出スコープ管理と非同期引数変換のロールバックを修正しました。`HostResourceTable` ではテーブル単位のインスタンスと参照同一性でスコープを管理します。`witFuture` 取り消し時に起きる読み取り側解除との競合と、`WitWriter` の明示的な初期容量の保持も改善しました。非同期エクスポートで引数変換に失敗した際も、実行中の他の呼び出しへ影響させずその呼び出しのみを失敗させます。ロールバックは `stream` と `future` に加えて `error-context` のハンドルも対象とします。

[#132](https://github.com/chikoski/wasm-component-kotlin/issues/132) と [#133](https://github.com/chikoski/wasm-component-kotlin/issues/133) では、内部型の非公開化と WASI 0.3 の入出力およびファイルシステム境界を修正しました。`WitType` と `ComponentPlan` の内部構文木型を `internal` に制限しています。`WasiStdin.readViaStream` の完了 `Deferred` は読み切りまたはクローズ時に完了するよう改めました。`WasiStdin` では出力先で生じた `IOException` を捕捉せず下流へ伝播します。遅延起動の `writeViaStream` と `newStream` は、開始前の取り消し時にも `AutoCloseable` な `Flow` を閉じます。`WasiFilesystem` では末尾スラッシュ判定とキャンセル時のチャネル解放を改めました。さらに `readlinkAt`、`unlinkFileAt`、および `renameAt` で境界外やルート自身を指定した場合は `ErrorCode.NotPermitted` を返します。

[#70](https://github.com/chikoski/wasm-component-kotlin/issues/70) では、`ChicoryComponent` に共有テーブルビューとアダプターモジュールを導入しました。これにより、異なる型インデックスを持つモジュール間の間接呼び出しとデストラクター呼び出しを解決しています。あわせて `AsyncAbi` と `Task` に借用中の貸与追跡を追加し、同期トラップ時の `StackSwitching` 後始末も入れました。その結果、`resources/` の公式テストは 36 件すべてが通過するようになり、`conformance/skip.txt` から該当 2 件を削除しています。

[#58](https://github.com/chikoski/wasm-component-kotlin/issues/58) では、Android 16 ARM64 エミュレーター上のメソッドトレース解析を踏まえ、`runtime-chicory` の境界処理を最適化しました。`WitType` と `FuncType` のレイアウト情報を遅延キャッシュし、`Lowerer` と `Lifter` の一時確保を減らしています。`WitType` は `sealed interface` から `sealed class` へ変更し、その後の [#132](https://github.com/chikoski/wasm-component-kotlin/issues/132) によって `internal` へ移行しました。あわせて `ChicoryComponentInstance` でのエクスポート解決結果の保持と `Context` コレクションの遅延生成、および `Transcoder` からの `CharsetDecoder` と中間 `String` 確保の削除を行いました。その結果、同じエミュレーター上で `echoName5_aot_dsl` は最小値 8,309 ns と 113.0 回のアロケーションから、最小値 770.71 ns と 26.0 回のアロケーションへ変化しました。`echoBytes16_aot_dsl` との差は最小値で 49.13 ns に縮まり、`#58` の課題は完了しています。変更後は Apple Silicon の Host JVM 上で `echo-name` が 355 ns となることも確認しました。ローカル機には変更前の Host JVM 計測値がないため単独の参照値とし、セクション 3.1 の CI 表全体の更新や実機計測は通常運用の課題として分けています。詳細は [performance.md](explanation/performance.md) に記載しています。

[#57](https://github.com/chikoski/wasm-component-kotlin/issues/57) では、`JvmMethodSplitter` による分割後も残る制約と回避策を [architecture.md](explanation/architecture.md) と [gradle-plugin.md](reference/gradle-plugin.md) へ明文化しました。対象は未分割の `call_dispatch_0` と Chicory の 64 KB 上限および `-XX:-DontCompileHugeMethods` です。これにより [#106](https://github.com/chikoski/wasm-component-kotlin/issues/106) と [ADR-0021](adr/0021-split-large-chicory-methods.md) の実装とあわせて #57 の全項目を完了しました。

[#95](https://github.com/chikoski/wasm-component-kotlin/issues/95) では、PR テンプレートを `.github/pull_request_template.md` に追加し、`CONTRIBUTING.md` から参照しました。

* 設計・実装レビュー改善と E2E 検証の拡充

[#124](https://github.com/chikoski/wasm-component-kotlin/issues/124) では `runtime-api` に共通インタフェース `WitResultValue` を導入しました。生成される `WitResult` がこの契約を実装し、`runWasiCommand` で直接受け取れるようにしています。[#125](https://github.com/chikoski/wasm-component-kotlin/issues/125) では同期呼び出し向けに非インラインの `withSessionBlocking` ヘルパーを生成しました。これに合わせて `examples/06-async-streams` と `examples/07-wasi-cli` のコードも簡潔に更新しています。

[#126](https://github.com/chikoski/wasm-component-kotlin/issues/126) では `ComponentExitException` を導入し、Chicory ランタイムで終了後再利用とトラップ後再利用の診断を分けました。[#127](https://github.com/chikoski/wasm-component-kotlin/issues/127) では `wasi-cli` ゲストフィクスチャへ最長一致マウント解決と終了フラグを追加し、異常系と終了系および部分ストリーム消費の E2E テストを整備しました。[#128](https://github.com/chikoski/wasm-component-kotlin/issues/128) では重複していたフィクスチャ WIT 定義を `runtime-wasi/wit` へ統合しました。さらに `ComponentBuildTest` へ事前分解コンポーネントのドリフト検証を追加しています。

* [#13](https://github.com/chikoski/wasm-component-kotlin/issues/13) WASI 0.3 ホスト実装と設定 API の完結。[#98](https://github.com/chikoski/wasm-component-kotlin/issues/98) と [#99](https://github.com/chikoski/wasm-component-kotlin/issues/99) の各パッケージ実装に加え、[#100](https://github.com/chikoski/wasm-component-kotlin/issues/100) の `wasi:http` と `wasi:sockets` の対応方針決定、[#101](https://github.com/chikoski/wasm-component-kotlin/issues/101) のホスト設定・選択 API と Gradle `addWasiDependency` 連携、[#102](https://github.com/chikoski/wasm-component-kotlin/issues/102) の Rust 製フィクスチャ `wasi-03` と結合テストを完了しました。設計詳細は [ADR-0020](adr/0020-wasi03-filesystem-sandboxing-and-mounts.md) と [ADR-0022](adr/0022-wasi03-scope-and-host-configuration.md) に記録しています。`wasi:http` と `wasi:sockets` はそれぞれ [#117](https://github.com/chikoski/wasm-component-kotlin/issues/117) と [#118](https://github.com/chikoski/wasm-component-kotlin/issues/118) として P2 に分離しました。

* [#106](https://github.com/chikoski/wasm-component-kotlin/issues/106) ART でコンパイル上限を超える大きな wasm 関数の対策 — [ADR-0021](adr/0021-split-large-chicory-methods.md)。`JvmMethodSplitter` による 7,500 バイト単位のバイトコード自動分割と、HotSpot 8,000 バイト / ART 16,383 DEX コード単位 / 64 KB インタプリタのビルド時警告を実装。`samples/android-glitch-camera` で `dex2oat64` 上限超過を 4 件から 0 件へ解消

* [#16](https://github.com/chikoski/wasm-component-kotlin/issues/16) Component Model Async（Chicory のみ）— [ADR-0018](adr/0018-async-abi-on-chicory.md)（参照定義の移植、継続をスレッドで表す。plan v5。生成コードの `suspend fun` / `Flow` / `Deferred`。公式テストの `async/`。fused adapter の resource の受け渡しも実装し、共有テーブル経由のデストラクターは別項の #70 で完了）
* [#50](https://github.com/chikoski/wasm-component-kotlin/issues/50) ドキュメントの組み直し（読者別の構成、古い記述の修正、`examples/05-chicory-gradle-plugin` の追加、`examples/*/Main.kt` のコンパイル・実行検査と Markdown 相対リンク検査の CI 組み込み）— #89、#90（KDoc / Dokka、LICENSE、英語版は #10、PR テンプレートは #95 へ移した）
* [#30](https://github.com/chikoski/wasm-component-kotlin/issues/30) Component Model の公式テストスイートの取り込み — #72（[ADR-0017](adr/0017-component-model-conformance-suite.md)）
* [#63](https://github.com/chikoski/wasm-component-kotlin/issues/63) 分解タスクがまれに `Stream closed` で失敗する — #73（jar のキャッシュを使わずに読む。原因は推定）
* [#15](https://github.com/chikoski/wasm-component-kotlin/issues/15) JSON 境界をやめ、型に沿ったバイナリ形式と Wasmtime の型付きブリッジにする — #62（[ADR-0015](adr/0015-binary-value-boundary.md)）、#64（[ADR-0016](adr/0016-typed-bridge-from-wit-json.md)）、#67（#65。ライブラリをクラスパスから読み込む）。Gradle プラグインでの Wasmtime の対応は見送り
* [#19](https://github.com/chikoski/wasm-component-kotlin/issues/19) 性能・サイズの計測 — [docs/performance.md](performance.md)（`benchmarks/`、`samples/android/benchmark`、`Bench` ワークフロー、`heavy` フィクスチャ）

QC レビュー（2026-11-04）で見つかったもの:

* [#75](https://github.com/chikoski/wasm-component-kotlin/issues/75) 同じセッションを複数のスレッドから使うと、ホスト resource の貸し出しが混ざる — #82（`HostResourceTable` の束縛も直列化の中で行う）
* [#76](https://github.com/chikoski/wasm-component-kotlin/issues/76) ゲスト resource のハンドルを検証する（閉じたもの・別セッションのもの）。own は呼び出しが成功してから手放す — #83
* [#79](https://github.com/chikoski/wasm-component-kotlin/issues/79) 型付きブリッジの `cargo build` に `--locked` とタイムアウト — #84
* [#80](https://github.com/chikoski/wasm-component-kotlin/issues/80) `runtime-api` / `runtime-chicory` を Android API 26 のシグネチャで検査する（animal-sniffer）— #85
* [#78](https://github.com/chikoski/wasm-component-kotlin/issues/78) ビルド時の警告を UP-TO-DATE / FROM-CACHE のときも出す — #86（警告をファイルに出力し、キャッシュしないタスクで表示）
* [#77](https://github.com/chikoski/wasm-component-kotlin/issues/77) のうちドキュメント（コンポーネントは信頼できるものに限る）— #87。上限の実装は P2 に残す

QC レビュー（2026-10-31）で見つかったもの:

* [#31](https://github.com/chikoski/wasm-component-kotlin/issues/31) Chicory の own ハンドルの受け渡しを仕様どおりにする — #40（decomposer の出力の決定性も修正）
* [#33](https://github.com/chikoski/wasm-component-kotlin/issues/33) `.cwasm` を明示的な入口からだけ読み込む — #41
* [#37](https://github.com/chikoski/wasm-component-kotlin/issues/37) 所有権を移したホスト resource の再度の own / borrow を拒否する — #42
* [#35](https://github.com/chikoski/wasm-component-kotlin/issues/35) FFM のホスト import の戻り値の 64 KiB 制限をなくす — #43
* [#36](https://github.com/chikoski/wasm-component-kotlin/issues/36) JSON 境界のスカラーの型の検査と option のタグの判定 — #44、[ADR-0009](adr/0009-json-boundary-option-tag-and-scalar-types.md)
* [#38](https://github.com/chikoski/wasm-component-kotlin/issues/38) wasm-tools と Rust の版の固定、Rust の clippy / test、generator のユニットテスト — #45
* [#39](https://github.com/chikoski/wasm-component-kotlin/issues/39) Chicory 未対応の機能をビルド時に報告する — #46
* [#54](https://github.com/chikoski/wasm-component-kotlin/issues/54) 既存の package の interface を使う対応表（wit-bindgen の `with`）— [ADR-0014](adr/0014-interface-mappings.md)（`--with`、`--interfaces-only` とマニフェスト、Gradle プラグインの `with(...)` と依存関係からの自動設定）
* [#47](https://github.com/chikoski/wasm-component-kotlin/issues/47) メモリを持つ子コンポーネント同士の合成（decomposer の panic）— [ADR-0013](adr/0013-multi-memory-adapters.md)（multi-memory、plan v4 の `trap` / `transcode` トランポリン、Chicory の transcoder）
* world を package のトップレベルに生成し、export した interface はマーカーを context に取る — [ADR-0012](adr/0012-world-at-package-top-level.md)（ADR-0011 で残った、export していない interface を呼べる制約を解消）
* [#32](https://github.com/chikoski/wasm-component-kotlin/issues/32) interface を完全修飾名で識別し、Kotlin では WIT の構造を package に写す — [ADR-0011](adr/0011-qualified-interface-keys.md)（`Linker` と型付きの `imports(...)`、`WitSession`）
* [#34](https://github.com/chikoski/wasm-component-kotlin/issues/34) decomposer と rust-bridge を Wasmtime 48 LTS に揃える — [ADR-0010](adr/0010-wasmtime-lts.md)（plan v3、import した resource 型ごとの動的なホスト型、ブリッジの整数の範囲検査）

それ以前:

* [#14](https://github.com/chikoski/wasm-component-kotlin/issues/14) ホスト定義 resource — [ADR-0008](adr/0008-host-defined-resources.md)（`WitHostResource` の interface と `Imports` の constructor / static、`HostResourceTable`、Chicory と Wasmtime ブリッジの両方、plan v2。現在は v4）
* [#18](https://github.com/chikoski/wasm-component-kotlin/issues/18) Canonical ABI の検証の厳密化 — [ADR-0007](adr/0007-canonical-abi-validation.md)（`ComponentTrapException` と poison、`may_enter` / `may_leave`、ポインタ・長さ・エンコーディング・判別子・`char` の検査、ハンドルの貸し出し数、ホストの値の範囲検査、NaN の正規化）
* [#17](https://github.com/chikoski/wasm-component-kotlin/issues/17) 型マッピングの見直し — [ADR-0006](adr/0006-type-mapping.md)（option → `T?`、`list<u8>` → `ByteArray`、char → `CodePoint`、world 名、`WitResult` の補助関数、WIT シグネチャの KDoc）。async の型は #16 で実装
* [#11](https://github.com/chikoski/wasm-component-kotlin/issues/11) ルートのモジュール分割 — ast / generator / cli / runtime-wasmtime / integration-tests、fixtures を共有ディレクトリに
* [#8](https://github.com/chikoski/wasm-component-kotlin/issues/8) GitHub Actions で CI — #23
* [#12](https://github.com/chikoski/wasm-component-kotlin/issues/12) `decomposer/dist` の検証 — 再現可能ビルド + CI の decomposer ジョブ
* [#5](https://github.com/chikoski/wasm-component-kotlin/issues/5) ART での動作確認 — ヘッドレスエミュレーターで debug / release とも確認（2026-10-31）
* [#6](https://github.com/chikoski/wasm-component-kotlin/issues/6) `feat/gradle-plugin` を `main` にマージ — #21
* [#7](https://github.com/chikoski/wasm-component-kotlin/issues/7) 計画メモ 2 件の扱い — `docs/notes/` にコミット
* [#9](https://github.com/chikoski/wasm-component-kotlin/issues/9) `org.gradle.java.home` の固定を外す — デーモン JVM 指定に置き換え
* A-3 ローカルの `main` を `origin/main` に同期する — `feat/chicory-backend` は PR #4 でマージ済み。手元で `git switch main && git pull` するだけなので、Issue にはしていません

## 4. 既存ドキュメントの位置づけ

全体の目次は [`docs/index.md`](index.md) にあります（#50 で読者別の構成に再編）。

| ファイル / ディレクトリ | 位置づけ |
| :--- | :--- |
| `README.md` / `README.ja.md`、`docs/index.md` / `docs/en/index.md` | 概要・読者別の入口 |
| `docs/tutorials/`（`android-quickstart.md`、`jvm-quickstart.md`、`wasmtime-quickstart.md`） | チュートリアル（バックエンド・環境別の導入手順） |
| `docs/guides/`（`choosing-a-backend.md`、`host-imports.md`、`resources-and-ownership.md`、`errors-and-traps.md`、`testing.md`、`authoring-components.md`、`troubleshooting.md`） | 目的別のハウツーガイド |
| `docs/reference/`（`type-mapping.md`、`gradle-plugin.md`、`cli.md`、`feature-support.md`、`compatibility.md`） | リファレンス（型対応表、DSL、CLI、対応機能、バージョン要件） |
| `docs/explanation/`（`architecture.md`、`build-pipeline.md`、`call-path.md`、`performance.md`） | 内部構造・ビルド順序・呼び出し経路・性能とサイズの計測結果 |
| `CONTRIBUTING.md` / `CONTRIBUTING.ja.md`、`CHANGELOG.md` | 開発手順・不変条件（人間向け）、および破壊的変更・主要変更の記録 |
| `docs/adr/` | 設計判断の記録（追記のみ） |
| `docs/notes/`（[`phase1-implementation-tasks.md`](notes/phase1-implementation-tasks.md)、[`wit-async-guide.md`](notes/wit-async-guide.md)、[`android-glitch-camera-demo.md`](notes/android-glitch-camera-demo.md)、[`kotlin-pitest-phase1-evaluation.md`](notes/kotlin-pitest-phase1-evaluation.md)、[`adr-0027-phase0-poc-evaluation.md`](notes/adr-0027-phase0-poc-evaluation.md)） | 作業計画・async 調査メモ（#16 の前提資料）・[chikoski/pixelfray](https://github.com/chikoski/pixelfray) へ移行したデモアプリの設計記録・Pitest フェーズ 1 検証メモ・ADR-0027 Phase 0 PoC 検証記録 |
| `docs/archive/`（`SPEC.md`、`SPEC_REVIEW.md`、`ANDROID_INTEGRATION_PLAN.md`、`CODE_REVIEW.md`、`TEST_PROPOSALS.md`） | 過去の記録（プロジェクト初期の仕様書・レビュー記録） |
