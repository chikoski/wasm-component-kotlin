# ADR-0027 Phase 5 ADR-0025 再検討と実行時構造の整理記録

本ドキュメントは [#325](https://github.com/chikoski/wasm-component-kotlin/issues/325) および [ADR-0027](../adr/0027-aot-only-recorded-oracle-and-self-hosted-decomposer.md) に基づく Phase 5 の再検討と整理結果の記録です。Phase 3 による `:runtime-chicory` 廃止と Phase 4 による `decomposer` セルフホスト化を踏まえ、[ADR-0025](../adr/0025-async-aot-wire-layer-r8-stripping.md) の再検討トリガー第 1 項を定量的に評価しました。あわせて `AsyncBackendHost` と `AotComponentBackend` の統合可否、ADR-0014 と ADR-0022 の境界監査、および生成セッション命名の整理を実施しています。

## 1. 計測環境と対象

計測は基準コミット `5370574` 上で実施しました。Android ビルドには AGP `9.5.3`、Kotlin `2.5.0`、`minSdk 26`、および R8 最適化有効の設定を使用しています。DEX 解析には Android SDK Build-Tools `36.1.0` の `dexdump` と各ビルドの `mapping.txt` を用いました。

対象アプリは次の 5 構成です。

* `samples/android`
* `samples/android-wasi-fs`
* `async-pipeline-all`
* `async-pipeline-one`
* `wasi-03`

`samples/android` は同期コンポーネントである `roundtrip.wasm` と `counter.wasm` を同梱した既存サンプルです。`samples/android-wasi-fs` は Compose と `wasi-fs-probe.wasm` および `wasi03Imports` を組み合わせた既存サンプルです。`async-pipeline-all`、`async-pipeline-one`、および `wasi-03` は ADR-0025 基準値との比較用に `.tmp/adr-0025-measure/` に一時構築した最小アプリです。`async-pipeline-all` は全 3 エクスポートを呼び出します。`async-pipeline-one` は `produceNumbers` の 1 エクスポートのみを呼び出し、未使用エクスポート残存量の確認に用いました。`wasi-03` は `wasi03Imports` 経由で `runSummary` を呼び出します。

## 2. Release APK と DEX の実測結果

各構成の Release APK サイズ、非圧縮 DEX サイズ、DEX ヘッダの `class_defs_size`、`method_ids_size`、定義済みメソッド総数、および Dalvik 命令バイト総数を次の表に示します。

| 構成 | APK バイト数 | 非圧縮 DEX | 定義クラス数 | DEX メソッド ID 数 | 定義メソッド数 | Dalvik 命令バイト数 |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: |
| `samples/android` | `69,705` | `93,492` | `105` | `838` | `407` | `34,980` |
| `async-pipeline-all` | `196,789` | `351,692` | `387` | `1,928` | `1,496` | `215,738` |
| `async-pipeline-one` | `186,125` | `330,080` | `358` | `1,819` | `1,397` | `202,168` |
| `wasi-03` | `254,454` | `472,140` | `547` | `2,685` | `2,119` | `281,816` |
| `samples/android-wasi-fs` | `1,784,276` | `2,245,912` | `2,474` | `14,136` | `11,417` | `1,336,690` |

`samples/android` では残存するワイヤ系クラスは `0` 件です。`DirectCanonicalAbi` が利用する `StringEncoding` の 1 クラス・`102` バイトのみが残っています。

非同期構成および WASI 0.3 構成における層別比率を次の表に示します。`ADR-0025 狭義ワイヤ層` は `WitWriter`、`WitReader`、`ComponentBackend`、`Linker`、`CanonicalAbi`、`Lowerer`、`Lifter`、`WitType`、および `FuncType` に限定した集計です。`広義ワイヤ層` はこれに `WitStreamChunk`、`HostFunction`、`AsyncHostFunction`、`StringEncoding`、および `AbiContext` を加えた集計です。なお AGP `9.5.3` の R8 はクラス水平統合を行うため、一部の `kotlin-stdlib` および `kotlinx.coroutines` の命令が相互または `_COROUTINE` 配下へ統合されています。

| 層 | `async-pipeline-all` | `async-pipeline-one` | `wasi-03` | `samples/android-wasi-fs` |
| :--- | ---: | ---: | ---: | ---: |
| `androidx` と `android` | `0` B | `0` B | `0` B | `887,760` B、66.41% |
| `kotlinx.coroutines` | `31,924` B、14.80% | `85,690` B、42.39% | `89,420` B、31.73% | `92,272` B、6.90% |
| `kotlin-stdlib` | `99,122` B、45.95% | `43,904` B、21.72% | `24,766` B、8.79% | `131,584` B、9.84% |
| `_COROUTINE` | `154` B、0.07% | `154` B、0.08% | `36,426` B、12.93% | `8,248` B、0.62% |
| `AsyncAbi` と `Concurrency` | `36,324` B、16.84% | `29,394` B、14.54% | `41,564` B、14.75% | `42,178` B、3.16% |
| `runtime-wasi` 全体 | `0` B | `0` B | `28,926` B、10.26% | `27,516` B、2.06% |
| `AotComponentBackend` 群 | `9,412` B、4.36% | `8,456` B、4.18% | `11,668` B、4.14% | `8,218` B、0.61% |
| 広義ワイヤ層 | `7,812` B、3.62% | `6,086` B、3.01% | `9,106` B、3.23% | `8,670` B、0.65% |
| 狭義ワイヤ層 | `7,662` B、3.55% | `5,948` B、2.94% | `8,946` B、3.17% | `8,510` B、0.64% |
| 広義ワイヤ層と `AotComponentBackend` 群の合算上限 | `17,224` B、7.98% | `14,542` B、7.19% | `20,774` B、7.37% | `16,888` B、1.26% |
| 生成 `Core0` クラス群 | `9,196` B、4.26% | `9,196` B、4.55% | `10,482` B、3.72% | `15,558` B、1.16% |

`async-pipeline-all` では `kotlinx.coroutines`、`kotlin-stdlib`、`_COROUTINE`、および `AsyncAbi`・`Concurrency` の合計が `167,524` バイト、すなわち全体の `77.65%` を占めます。ADR-0025 策定時の `78.84%` とほぼ同水準です。純ローカル最小アプリでも狭義ワイヤ層は `3.55%`、広義ワイヤ層と `AotComponentBackend` 群の合算上限でも `7.98%` にとどまります。`wasi-03` では狭義ワイヤ層が `3.17%`、合算上限が `7.37%` です。Compose を含む実用構成の `samples/android-wasi-fs` では狭義ワイヤ層が `0.64%`、合算上限でも `1.26%` です。

## 3. ADR-0025 の判断維持と未使用エクスポート残存

実測結果に基づき、ADR-0025 の決定は変更せず維持します。`:runtime-chicory` の廃止によって二重バックエンド保守の理由は解消されましたが、非同期実行における支配的コストは依然としてコルーチン、`kotlin-stdlib`、および `AsyncAbi`・`Concurrency` にあります。狭義ワイヤ層の命令比は最小構成でも `2.94%` から `3.55%` であり、ADR-0025 が再検討目安として掲げた `20%` を大きく下回ります。`stream` や `future` の型特化転送コーデックを新設し、異常系やロールバックと毒化境界を `AsyncAbi` 内で二重実装する保守費用に見合いません。

あわせて `async-pipeline-all` と `async-pipeline-one` を比較し、`AotComponentBackend.setExports` 配列による未使用エクスポート残存を確認しました。両アプリの生成 `Core0` クラス群はともに `3` クラス・`7` メソッド・`9,196` バイトで同一です。内訳の `Core0Instance` も `2,480` バイト、`36` バイト、および `4,748` バイトの計 `7,264` バイトで一致しています。これは `AotComponentBackend.setExports` が全 `AotExportDesc` を配列で参照しているため、未使用エクスポートのコア関数を R8 が除去できていないことを示します。ただし本件は数 MB 級の巨大非同期コンポーネントが問題になった際に個別の最適化課題として扱う方針を維持し、今回の Phase 5 では変更しません。

## 4. `AsyncBackendHost` と `AotComponentBackend` の統合評価

`:runtime-canonical` の `AsyncBackendHost` を廃止して `AotComponentBackend` へ統合する案を評価しました。本番コード上の実装は `AotComponentBackend.AotAsyncHost` の 1 箇所のみです。

しかし、この分離には 2 つの実益があります。第 1 に、`:runtime-canonical` の単体テスト群である `AsyncAbiRegressionTest`、`ErrorContextRollbackTest`、および `HandleBearingStreamFutureTest` が `AsyncBackendHost` の偽実装を用いて `AsyncAbi` を独立検証しています。統合すると `:runtime-aot` への依存またはコア Wasm モック構築が必須となり、テストの分離度が下がります。第 2 に、`AotComponentBackend` が `AsyncBackendHost` を直接実装せず内部クラス `AotAsyncHost` に閉じ込めているため、20 件以上の `@InternalWasm2KtApi` 補助メソッドを `AotComponentBackend` の公開面へ露出させずに済んでいます。さらに統合によっても R8 後の DEX サイズや実行時性能に有意な改善はありません。以上から `AsyncBackendHost` と `AotAsyncHost` の分離構造は維持し、古い Chicory 併記コメントの整理のみを実施しました。

## 5. ADR-0014 および ADR-0022 境界の監査

[ADR-0014](../adr/0014-interface-mappings.md) の外部ライブラリ対応付けを担う `AotMappedImportBridge.kt` を監査しました。Chicory や Wasmtime への残存参照や不要な依存は見つかりませんでした。同期コンポーネントが `with` マッピングを持たない場合に `WitWriter`、`WitReader`、`Linker`、および `CanonicalAbi` を R8 が除去する構造は `samples/android` の実測でも維持されています。

[ADR-0022](../adr/0022-wasi03-scope-and-host-configuration.md) の `:runtime-wasi` と `gradle-plugin` の `addWasiDependency` 境界も監査しました。`WasiCli.kt` の `runWasiCommand` KDoc に残っていた Chicory および Wasmtime ネイティブブリッジの記述を削除しました。あわせて `Wasi03.Builder.build` が `includeFilesystem = false` の場合でも `WasiFilesystemTypes` と `WasiPreopens` を無条件に生成する挙動を改めて確認しました。ただし `Wasi03` の公開プロパティ `filesystemTypes` と `preopens` は非 null 型として定義されており、null 許容化は ADR-0022 の公開 API 破壊を伴います。そのため本 Phase 5 では変更せず、既知の制約として記録するにとどめます。

## 6. 生成セッション命名の整理とドキュメント更新

`generator` 内のバイナリ境界用セッション契約に残っていたレガシー名を AOT 中立の名称へ変更しました。変更内容は次の 3 件です。

* `WasmtimeSession` から `ComponentSession`
* `BackendWasmtimeSession` から `BackendComponentSession`
* `InMemoryWasmtimeSession` から `InMemoryComponentSession`

あわせて例外メッセージ文言、`WitToKotlinPoetConverterTest`、`GeneratorUnitTest`、`ExamplesBuildTest`、`examples/04-algebraic-types-and-mock`、および関連ドキュメントを更新しました。あわせて `runtime-api`、`runtime-canonical`、`runtime-wasi`、および `gradle-plugin` の KDoc に残っていた旧バックエンド記述を整理し、`docs/explanation/architecture.md` と `docs/en/explanation/architecture.md` を AOT 専用アーキテクチャおよびセルフホスト `decomposer` と記録型 `oracle/` に合わせて全面改訂しました。

## 7. 制限事項と今後の課題

本評価の制限事項は次の 2 点です。

* 非同期コンポーネントの未使用エクスポート R8 除去は未実装
* `Wasi03.Builder.includeFilesystem = false` 指定時の `WasiFilesystemTypes` および `WasiPreopens` 無条件生成は未変更

また、ADR-0025 と同じ条件での実行時段階別プロファイル再計測や、実機 ARM64 端末でのサイズおよび速度測定は今回実施していません。巨大非同期コンポーネントで未使用エクスポートの保持が問題となった場合や、将来のメジャー版で ADR-0014 または ADR-0022 の公開 API を刷新する場合には、本記録の基準値をもとに改めて検討します。
