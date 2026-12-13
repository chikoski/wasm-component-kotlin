# Kotlin モジュール向け Pitest フェーズ 1 検証メモ

本ドキュメントは [#167](https://github.com/chikoski/wasm-component-kotlin/issues/167) におけるフェーズ 1 の作業記録です。`:runtime-api` の純粋な同期クラス群へ Pitest を試験導入し、実行時間と等価変異体の発生状況を実測しました。得られた数値をもとに、フェーズ 2 へ進むための判断材料と制約条件を整理しています。

## 1. 導入構成と互換性への配慮

`gradle/libs.versions.toml` と `runtime-api/build.gradle.kts` に `info.solidsoft.pitest` プラグインのバージョン `1.19.0` を設定しました。コアエンジンには `org.pitest:pitest-command-line` の `1.30.2`、テスト連携には `org.pitest:pitest-junit5-plugin` の `1.2.3` を指定しています。プロジェクト全体の Gradle バージョンは `9.9.3`、テストフレームワークは JUnit `6.1.3` です。

JUnit 6 環境で JUnit 5 用ランチャーが自動注入されて競合するのを防ぐため、`addJUnitPlatformLauncher` には `false` を設定しました。`:runtime-api` 側には `org.junit.platform:junit-platform-launcher` が `testRuntimeOnly` で宣言済みであるため、この設定だけでテスト検出と実行が安定します。また、Gradle 9 の設定キャッシュとの互換性を保つため、`pitest` 拡張のプロパティには遅延 API の `.set` を用い、スレッド数は `4` に固定しました。

対象クラスは課題の指定に従い、`WitWire.kt`、`HostResources.kt`、および `Linker.kt` に含まれる型と無名・内部クラスパターンに限定しました。`ComponentBackend.kt` と `WitRuntime.kt` は対象外です。`avoidCallsTo` には `kotlin.jvm.internal` と `kotlin.ResultKt` を指定して、非 Null 検査などのコンパイラ生成呼び出しを除外しています。

通常のビルド負荷や Android 互換性への影響を避けるため、`pitest` タスクは `:runtime-api:check` に接続していません。`./gradlew :runtime-api:check --dry-run` でも `:runtime-api:pitest` が起動しないことを確認しました。ミューテーションスコアの閾値によるビルド失敗ゲートも設けていません。

## 2. 実測した実行時間

測定は Apple Silicon 上のホスト JVM 環境、JDK 21、Gradle `9.9.3` で実施しました。初回実行とキャッシュ条件別の `--rerun-tasks` 実行時間は次のとおりです。

| 条件 | Gradle 総所要時間 | Pitest 内部時間 | 変異解析時間 |
| :--- | :--- | :--- | :--- |
| テスト補強前・初回実行 | 15.863 秒 | 8 秒 | 7 秒 |
| テスト補強前・ウォーム状態 | 11.371 秒 | 8 秒 | 7 秒 |
| テスト補強前・設定キャッシュ保存 | 11.097 秒 | 8 秒 | 8 秒 |
| テスト補強前・設定キャッシュ再利用 | 10.544 秒 | 8 秒 | 7 秒 |
| テスト補強後・ウォーム状態 | 10.124 秒 | 8 秒 | 7 秒 |

設定キャッシュを有効にした状態でもエラーや警告は発生せず、2 回目以降は設定キャッシュがそのまま再利用されました。1 モジュールかつ 3 ファイル限定であれば 10 秒前後で完了します。一方で、Pitest 内部の 8 秒のうち大半は `HostResourceTable.bindSuspending` に含まれる `suspend` 関数状態機械の変異が `TIMED_OUT` に達するまでの待機時間で占められていました。

## 3. 変異体の検出状況とテスト補強の効果

Pitest の標準出力における Killed 件数には、`mutations.xml` 上で `TIMED_OUT` かつ `detected='true'` として記録される変異体も含まれます。本節では XML レポートの厳密な状態別件数を示し、コンソール合算値は補足として併記します。

テスト補強前のベースラインでは 114 件のテストが検査対象となり、行カバレッジは 323 行中 307 行で 95% でした。生成された 283 個の変異体のうち、`KILLED` が 230 件、`TIMED_OUT` が 1 件、`SURVIVED` が 39 件、`NO_COVERAGE` が 13 件です。標準出力上の合算検出数は 231 件で 82%、テスト強度は 86% でした。

生き残りと未カバーの全 53 件を 1 件ずつソースコードおよびバイトコードと突き合わせた結果、境界値や契約の検証不足による実質的なテスト抜けを多数確認しました。これらを補うため、`WitWireTest.kt` に 7 件、`LinkerTest.kt` に 1 件、`HostResourceTableTest.kt` に 3 件、合計 11 件の自然な単体テストを追加しました。既存テストのアサーション緩和や本番コードの書き換えは行っていません。

| ファイル | 補強前総数 | 補強前 KILLED | 補強前残存 | 補強後総数 | 補強後 KILLED | 補強後残存 |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| `WitWire.kt` | 191 | 159 | 32 | 191 | 185 | 6 |
| `HostResources.kt` | 70 | 52 | 18 | 70 | 58 | 12 |
| `Linker.kt` | 22 | 19 | 3 | 22 | 22 | 0 |
| 合計 | 283 | 230 | 53 | 283 | 265 | 18 |

補強前の `HostResources.kt` には `TIMED_OUT` が 1 件含まれるため、上記の残存欄には `SURVIVED`、`NO_COVERAGE`、および `TIMED_OUT` の合算値を記載しています。クラス別の補強後内訳は次のとおりです。

| クラス | 総数 | KILLED | TIMED_OUT | SURVIVED | NO_COVERAGE |
| :--- | :--- | :--- | :--- | :--- | :--- |
| `WitWriter` | 125 | 121 | 0 | 4 | 0 |
| `WitReader` | 66 | 64 | 0 | 2 | 0 |
| `HostResourceTable` | 61 | 50 | 1 | 7 | 3 |
| `HostResourceTable$Companion` | 5 | 5 | 0 | 0 | 0 |
| `HostResourceTable$Entry` | 2 | 2 | 0 | 0 | 0 |
| `HostResourceTable$LendScope` | 1 | 1 | 0 | 0 | 0 |
| `WitHostResource$DefaultImpls` | 1 | 0 | 0 | 0 | 1 |
| `Linker` | 21 | 21 | 0 | 0 | 0 |
| `ImportsFactory` | 1 | 1 | 0 | 0 | 0 |

テスト補強後は 124 件のテスト単位が検査対象となり、行カバレッジは 323 行中 316 行で 98% に上がりました。283 個の変異体のうち `KILLED` は 265 件、`TIMED_OUT` は 1 件、`SURVIVED` は 13 件、`NO_COVERAGE` は 4 件となり、標準出力上の合算検出数は 266 件で 94%、テスト強度は 95% です。

## 4. 生き残り変異体の分類と等価変異体の分析

テスト補強後に残った 18 件の非 `KILLED` 変異体は、その性質から次の 3 つに分類できます。

* Kotlin と JVM のバイトコード生成に起因する等価変異体やノイズ
* 例外メッセージの文字列のみを変える変異
* 未検証の例外経路およびサロゲート境界条件

バイトコード生成などに起因する等価変異体とノイズは 7 件で、全体の約 2.5% にとどまりました。内訳として、`HostResourceTable.bindSuspending` では `suspend` 関数の状態機械にある `COROUTINE_SUSPENDED` 判定が反転して 1 件の `TIMED_OUT` が発生しています。また `HostResourceTable.lower` と `endLends` では、`Iterable.none` のインライン展開によって生じる `Collection.isEmpty` 高速経路の条件反転 2 件が、後続の反復ループと同じ結果を返すため等価変異体として生き残りました。

コンパニオンオブジェクトの `@JvmStatic` 付与も特有の未カバーノイズを生みます。`HostResourceTable.currentOrNull` は、Kotlin 側のテストが `Companion` 経由で呼ぶため、外側のクラスへ生成された静的転送メソッド 1 件が `NO_COVERAGE` のまま残りました。このほか、空のインタフェース既定実装である `WitHostResource$DefaultImpls.close` の 1 件、および `HostResourceTable.bind` の例外側 `finally` 経路にある `currentScope.remove` 呼び出しの 1 件も外部仕様から観測できない等価変異です。さらに `WitWriter.string` のサロゲートペア計算にある `c - 0xD800` から `c + 0xD800` への加算置換 1 件も、上位ビットが `0xF0` との論理和とバイト切り詰めによって打ち消されるため、すべての妥当なサロゲート対で同一の UTF-8 列を返す数学的な等価変異体でした。

例外メッセージ文字列だけに影響する変異は 3 件でした。具体的には `HostResourceTable.describe` の空文字置換、および `WitReader.need` と `WitReader.requireEnd` の残りバイト数表示文字列に対する加減算置換です。これらと上記の 7 件を合わせた実質的なノイズ総数は 283 件中 10 件、全体の約 3.5% です。

残る 8 件は、テストを増やせば原理的に殺せるものの今回無理に追わなかった細部です。内訳は、`HostResourceTable.bind` でブロックが例外を送出した際に通る複製側 `finally` 経路の 5 件と、`WitWriter.string` のサロゲート上下限値に対する境界条件 3 件です。`bind` の通常復帰経路にある `ThreadLocal` の復元と削除はすべて `KILLED` になっています。

## 5. 発見できたテスト抜けの例

試験導入によって、単体テストで検出しきれていなかった複数の境界欠陥候補を実際に発見できました。

* `WitReader.bool` の `false` 読み込み未検証
* `WitReader.codePoint` の不正値および境界値未検証
* `WitReader.need` の非ゼロ位置での末尾超過検証不足
* `WitWriter.short` のバッファ拡張境界での検証不足
* `WitWriter.raw` の書き込み内容と `size` の検証不足
* `WitWriter.string` の 2 バイト・3 バイト・4 バイト UTF-8 境界と末尾孤立サロゲート未検証
* `Linker.hostFunction` の登録済みハンドラ取得未検証と `Linker.isDefined` の未呼び出し
* `HostResourceTable.bind` の入れ子復帰における外側の借用スコープ復元未検証

これら 35 件の実質的な生き残り・未カバー変異体を自然な契約テストの追加によって解消できたことから、Pitest は等価変異体のノイズに埋もれず有効に機能するといえます。

## 6. フェーズ 2 への判断材料と推奨事項

フェーズ 1 の結果から、条件を限定すれば Kotlin モジュールへの Pitest 適用をフェーズ 2 へ進める判断は妥当と結論づけます。実行時間は約 10 秒と高速であり、Gradle 9 および JUnit 6 環境と設定キャッシュのいずれにも問題なく適合しました。コンパイラ生成に起因する純粋なノイズは約 2.5%、診断メッセージを含めても約 3.5% に抑えられています。

一方で、フェーズ 2 以降を設計する際には 2 点の前提修正が必要です。第一に、[#182](https://github.com/chikoski/wasm-component-kotlin/issues/182) によって `CanonicalAbi.kt` と `Transcoder.kt` は `:runtime-chicory` から新設の `:runtime-canonical` へ移動しました。したがって、フェーズ 2 の対象モジュールは `:runtime-chicory` ではなく `:runtime-canonical` となります。第二に、今回は `suspend` 関数を 1 つ含む `HostResourceTable.bindSuspending` だけでも毎回タイムアウト用のミニオン強制終了が発生しました。`AsyncAbi.kt` や `Concurrency.kt` のようなコルーチン主体のファイルを `targetClasses` へ含めると実行時間が大きく悪化する恐れがあります。

以上を踏まえ、フェーズ 2 では `:runtime-canonical` 内の同期かつ純粋な境界検証クラス、具体的には `CanonicalAbi.kt`、`Transcoder.kt`、`DirectCanonicalAbi.kt`、および `HandleTable.kt` に `targetClasses` を厳密に限定することを推奨します。あわせて `AsyncAbi.kt` や `Concurrency.kt` などの非同期機構、およびテスト実行が重い `:integration-tests` は引き続き対象外とし、CI の通常ゲートには組み込まず差分確認やレビュー補助としてオンデマンド実行する運用が現実的です。
