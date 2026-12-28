# ADR-0027 Phase 0 自己ホスト decomposer PoC 検証記録

本ドキュメントは [#325](https://github.com/chikoski/wasm-component-kotlin/issues/325) および [ADR-0027](../adr/0027-aot-only-recorded-oracle-and-self-hosted-decomposer.md) に基づく Phase 0 技術検証の結果記録です。Chicory で実行している `decomposer` を自作 AOT コンパイラで JVM バイトコードへ事前変換し、`:tooling` へ同梱する構成が成立するかを実測しました。検証項目はバイトコード検証、WASI 非依存化、出力一致、メモリとスタック消費、実行速度、および JAR サイズ増加量です。

## 1. 検証環境とベースライン

測定は Apple Silicon 上の macOS `27.2.1`、Darwin `27.2.0` `arm64` で実施しました。Gradle デーモンとテスト実行および別 JVM 起動計測には JDK `21.0.13.0.2` を使用しています。Rust ツールチェーンは `1.97.0` に `wasm32-unknown-unknown` ターゲットを追加しました。コンポーネント化には `wasm-tools` `1.258.0` を用いました。

対象リポジトリの基準コミットは `origin/main` の `b1e30fe` です。PoC 用のクレートと一時 JUnit テストは作業用ワークツリー内の `.tmp/` およびテストソース配下に作成して実行しました。これらは計測完了後に削除しているため本リポジトリには含まれません。

現在の `:tooling` 成果物である `tooling-0.2.0-SNAPSHOT.jar` の総サイズは `1,422,575` バイトです。格納エントリ数は `302` 件です。非圧縮時の合計サイズは `3,904,876` バイトです。そのうち `wasm2kt/tooling/wasm2kt-decompose.wasm` は非圧縮で `1,862,348` バイト、ZIP 圧縮後で `548,030` バイトです。あわせて `wasm2kt/tooling/THIRD_PARTY_LICENSES.txt` は非圧縮で `102,293` バイト、圧縮後で `18,177` バイトです。

## 2. 実験構成

今回の PoC は次の 2 つの実験に分けて実施しました。

* 実験 A 既存 `wasm2kt-decompose.wasm` の AOT 変換とスタブ実行
* 実験 B `wasm32-unknown-unknown` 版 WIT コンポーネントの自己ホスト化

実験 A では既存の WASI 版 `wasm2kt-decompose.wasm` を `ChicoryWasmAdapter` と `AotCoreCompiler` へ入力しました。`verifyAll` の通過とバイトコード規模を確認しています。既存バイナリには `wasi_snapshot_preview1` の import が `17` 件含まれます。このため検証専用の WASI スタブ経由で `arithmetic.wasm` と `heavy.wasm` を分解し、出力一致と処理時間を計測しました。

実験 B では `decomposer/src/main.rs` の本体処理を流用しました。`fn main` を `wit_bindgen::generate!` によるエクスポートへ置き換えた `wasm32-unknown-unknown` 向けクレートを作成しています。WIT インタフェースには `decompose` 関数 1 つを定義しました。入力は `component` の `list<u8>` です。出力は `plan-json`、`wit-json`、`wit-error`、および `modules` を含む `result<decomposed, string>` です。使用したクレートは `wit-bindgen` `0.63.0`、`wit-component` `0.254.2`、`wit-parser` `0.254.2`、および `wasmtime-environ` `48.0.12` です。

生成したコア Wasm バイナリは `1,818,705` バイトです。`wasm-tools objdump` で `imports` セクションが存在しないことを確認しました。`wasi_snapshot_preview1` への依存は `0` 件です。エクスポートは `memory`、`cabi_post_decompose`、`decompose`、`cabi_realloc_wit_bindgen_0_63_0`、および `cabi_realloc` の `5` 件です。これを `wasm-tools component new` でコンポーネント化した `poc-decomposer.wasm` は `1,818,838` バイトでした。ネイティブ版 `decomposer` で分解した結果は、`core0.wasm` が `1,818,378` バイト、`plan.json` が `3,276` バイト、`wit.json` が `2,036` バイトです。

## 3. コンパイル検証とバイトコード規模

両実験とも `AotCoreCompiler.verifyAll` の検証エラーは `0` 件でした。Java 17 のクラスバージョンである major `61`、`invokedynamic` と `condy` の `0` 件、および定数プール上限 `65,535` 未満の条件をすべて満たしています。`interpretedFunctions` は `0` 件でした。JVM の 64 KB メソッド上限を超えるメソッドもありませんでした。

| 指標 | 実験 A 行番号あり | 実験 A 行番号なし | 実験 B 行番号あり | 実験 B 行番号なし |
| :--- | :--- | :--- | :--- | :--- |
| 入力コア Wasm サイズ | `1,862,348` B | `1,862,348` B | `1,818,378` B | `1,818,378` B |
| 定義関数数 | `3,935` | `3,935` | `3,784` | `3,784` |
| 生成クラス数 | `44` | `44` | `42` | `42` |
| 総メソッド数 | `4,456` | `4,456` | `4,265` | `4,265` |
| 分割対象関数数 | `59` | `59` | `58` | `58` |
| 分割ヘルパー数 | `409` | `409` | `409` | `409` |
| 最大メソッドコード長 | `29,187` B | `29,187` B | `29,187` B | `29,187` B |
| 最大定数プール数 | `4,411` | `4,411` | `4,164` | `4,164` |
| HotSpot 超過メソッド数 | `7` | `7` | `7` | `7` |
| ART 超過メソッド数 | `2` | `2` | `2` | `2` |
| `interpretedFunctions` | `0` | `0` | `0` | `0` |
| 生成クラス合計サイズ | `5,850,181` B | `3,210,587` B | `5,778,037` B | `3,204,533` B |
| `.data` リソースサイズ | `138,886` B | `138,886` B | `130,184` B | `130,184` B |
| ZIP 圧縮後合計サイズ | `3,089,328` B | `1,044,747` B | `3,034,453` B | `1,040,484` B |

実験 B の同梱エントリ数は `65` 件でした。内訳はコア Wasm 側の生成クラス `42` 件に加え、コンポーネント配線クラス、生成 Kotlin バインディング、および `.data` リソース等の `23` 件です。行番号テーブルを出力しない `emitLineNumbers = false` の設定では、実験 B の生成クラス合計サイズは `5,778,037` バイトから `3,204,533` バイトへ減りました。ZIP 圧縮後のサイズは `3,034,453` バイトから `1,040,484` バイトへ縮小しています。

現在の同梱 Wasm 圧縮サイズである `548,030` バイトに対する純増分は、行番号ありで `+2,486,423` バイトです。これは 10 進換算で約 `+2.49 MB`、2 進換算で約 `+2.37 MiB` に相当します。行番号なしでは `+492,454` バイトです。10 進換算で約 `+0.49 MB`、2 進換算で約 `+0.47 MiB` です。なお、この値は PoC 生成物の ZIP 圧縮サイズと既存 Wasm 圧縮サイズの差分です。実際の `:tooling` JAR へ組み込んだ際の差分や、`THIRD_PARTY_LICENSES.txt` の増減は含んでいません。

コンパイル時間は最大ヒープ `2g` のテスト実行環境で計測しました。

| 計測区間 | 実験 A | 実験 B 行番号あり | 実験 B 行番号なし |
| :--- | :--- | :--- | :--- |
| IR 変換 | `333.54 ms` | `329.65 ms` | 未別途計測 |
| `AotCoreCompiler.compile` | `1,571.74 ms` | `1,690.21 ms` | `739.50 ms` |
| `verifyAll` | `623.98 ms` | 未別途計測 | 未別途計測 |
| `AotComponentCompiler.compile` | 該当なし | `837.57 ms` | `934.00 ms` |

実験 B で `IR 変換`、`AotCoreCompiler.compile`、および `AotComponentCompiler.compile` を単純合算すると、行番号ありで約 `2.86` 秒、行番号なしで約 `2.00` 秒です。`AotComponentCompiler.compile` が行番号ありで `837.57 ms`、行番号なしで `934.00 ms` となっているのは、同一プロセス内での測定順や JIT の揺らぎによる可能性があります。いずれも基準の `15` 秒を下回りました。

既定の `512 MB` ヒープで実行した際にはメモリ制約を確認しました。実験 A の `AotCoreCompiler.compile` を既定の `emitLineNumbers = true` で実行すると、`WasmBytecodeEmitter$BodyEmitter.recordLine` 内で `OutOfMemoryError` が発生しました。一方、別の `512 MB` ヒープ実行で実験 B のコア Wasm へ `emitLineNumbers = false` を指定したところ、`AotCoreCompiler.compile` と `verifyAll` の合計が `2,211.63 ms` で正常終了しました。ただし、同じ `512 MB` のテスト JVM 内で続けて `AotCoreCompiler.compile` と既定 `emitLineNumbers = true` の `AotComponentCompiler.compile` を呼ぶ別テストを実行した際には再び `OutOfMemoryError` が発生しました。`AotComponentCompiler.compile` 単体へ `emitLineNumbers = false` を指定した場合の `512 MB` ヒープ動作は未計測です。

また、`hotspotOversizedMethods` が `7` 件、`artOversizedMethods` が `2` 件残っています。`decomposer` はホスト JVM 上のビルドツールとしてのみ動作するため、ART の制限は直接の実行阻害要因になりません。最大メソッドコード長は `29,187` バイトです。該当メソッドは実験 A が `Core0FuncGroup_15.func_1440`、実験 B が `Core0FuncGroup_14.func_1364` です。

## 4. 正確性、並行性、メモリ、スタックの検証

実験 A の WASI スタブ経由実行では `arithmetic.wasm` と `heavy.wasm` の双方で `core0.wasm`、`plan.json`、および `wit.json` が Chicory 版 `Decomposer` とバイト単位で一致しました。最終線形メモリページ数は `arithmetic.wasm` が `19` ページ、`heavy.wasm` が `63` ページです。

実験 B では `fixtures/` 配下の全 `33` 件の `.wasm` ファイルと `poc-decomposer.wasm` 自身を加えた計 `34` 件を検証しました。Chicory 版 `Decomposer` との比較で `34` 件すべてがバイト単位で一致し、不一致は `0` 件です。同一プロセス内で同一入力を 2 回実行して出力がバイト単位で一致する決定性も `34` 件すべてで確認しました。別プロセス間および OS 間の決定性や、`wit-error` を返す異常系経路は今回の PoC の検証対象外です。

並行実行の検証では `@Synchronized` による排他制御を設けずに 4 スレッドのプールから合計 `8` タスクを同時に実行しました。入力は `heavy.wasm` と `wasi-03.wasm` の `2` 種です。全タスクが例外なく完了し、出力も期待値とバイト単位で一致しました。ただし、これは基本的な排他不要の確認であり、高負荷下や長時間の安定性を示すものではありません。

線形メモリの最大ページ数は `heavy.wasm` が `63` ページ、`poc-decomposer.wasm` が `79` ページでした。全 `34` 件の中でも `poc-decomposer.wasm` の `79` ページ、約 `4.94 MiB` が最大値です。上限基準の `2,048` ページ、すなわち `128 MiB` を下回っています。

スタック深さの検証は `heavy.wasm` と `poc-decomposer.wasm` を対象に実施しました。既定スタックサイズおよび `512 KiB` スレッドスタックのいずれでも `StackOverflowError` は発生しませんでした。

## 5. 実行速度の比較

実験 A のウォーム中央値は 5 回計測で算出しました。`arithmetic.wasm` は Chicory が `7.65 ms`、AOT が `7.16 ms` で比率は `0.94` です。`heavy.wasm` は Chicory が `22.32 ms`、AOT が `26.76 ms` で比率は `1.20` でした。なお、同一 JVM 内の初回呼び出しは Chicory が `arithmetic.wasm` で `1,141.86 ms`、`heavy.wasm` で `50.50 ms` でした。

実験 B では Chicory と AOT の初回起動を比べるため、JDK `21.0.13.0.2` の別プロセス JVM を各条件で 1 回ずつ新しく起動しました。測定区間は各プロセスの初回 `decompose` 呼び出しから完了までです。Chicory の初回実行には `MachineFactoryCompiler` による初回コンパイルが含まれます。一方、AOT は事前コンパイル済みクラスのロードから実行を始めます。

| 対象 | Chicory 別 JVM 初回 | AOT 別 JVM 初回 | 比率 AOT / Chicory |
| :--- | :--- | :--- | :--- |
| `heavy.wasm` | `1,364.82 ms` | `121.35 ms` | `0.09` |
| `poc-decomposer.wasm` | `1,412.09 ms` | `182.97 ms` | `0.13` |

実験 B のウォーム中央値は、単体対象ではウォームアップ `3` 回と計測 `7` 回で取得しました。全 `34` 件一括ではウォームアップ `2` 回と計測 `5` 回です。

| 対象 | Chicory 中央値 | AOT 中央値 | 比率 AOT / Chicory |
| :--- | :--- | :--- | :--- |
| `arithmetic.wasm` | `4.08 ms` | `2.02 ms` | `0.49` |
| `wasi-03.wasm` | `35.93 ms` | `21.80 ms` | `0.61` |
| `heavy.wasm` | `16.43 ms` | `7.35 ms` | `0.45` |
| `poc-decomposer.wasm` | `35.37 ms` | `14.91 ms` | `0.42` |
| 全 `34` 件一括 | `231.53 ms` | `149.08 ms` | `0.64` |

別 JVM の初回起動時間は両対象とも AOT が Chicory より短縮されました。ウォーム中央値もすべての対象で比率が `0.42` から `0.64` の範囲に収まり、合格基準の `2.0` 倍以下を満たしました。なお、実験 A で `heavy.wasm` の比率が `1.20` だったのは、WASI スタブ経由のオーバーヘッドが要因の 1 つと考えられます。ただし、実験 A と実験 B では入力バイナリの関数数や計測回数、および Chicory 側の計測値自体も異なるため、単一要因とは断定できません。

## 6. 合格基準の判定と Phase 4 への引き継ぎ事項

Phase 0 で設定した `6` 項目の合否判定は次のとおりです。

| 判定項目 | 基準 | 実測結果 | 判定 |
| :--- | :--- | :--- | :--- |
| コンパイルと検証 | `verifyAll` エラー `0`、`interpretedFunctions` `0`、Java 17、`invokedynamic` と `condy` が `0`、定数プール `65,535` 未満、64 KB 超過 `0` | 両実験とも全条件を満たし、最大メソッド長 `29,187` B、最大定数プール `4,411` | 合格 |
| WASI 非依存と正確性 | WASI import `0` 件、有効フィクスチャと自身のバイト一致、2 回決定性、4 スレッド並列安全 | import `0` 件、`34` 件中 `34` 件で一致および決定性確認、4 スレッド並列通過 | 合格 |
| 線形メモリ消費 | `heavy.wasm` と自身で `2,048` ページ以下 | `heavy.wasm` が `63` ページ、`poc-decomposer.wasm` が `79` ページ | 合格 |
| スタック深さ | 既定と `512 KiB` で `StackOverflowError` なし | 両対象とも両条件で正常終了 | 合格 |
| 実行速度 | 初回起動が Chicory より短いこと、ウォーム中央値が `2.0` 倍以下 | 別 JVM 初回比 `0.09` から `0.13`、ウォーム中央値比 `0.42` から `0.64` | 合格 |
| JAR サイズとビルド時間 | 純増 `+5 MB` 以下、コンパイル `15` 秒以下 | 行番号なしで差分 `+492,454` B、実験 B 合算約 `2.00 s` から `2.86 s` | 合格 |

今回の `decompose` 単体 PoC の範囲では全 `6` 項目で合格基準を満たしました。一方で、本 PoC ではまだ検証できていない ADR-0027 の要件が残っています。

第一に、ADR-0027 では同一 WIT コンポーネント内に `.wit` パース機能も同梱する設計です。今回の PoC は `decompose` の `1` 関数のみを実装しています。インメモリ `.wit` ソースから `wit.json` を生成する機能とエラー整形処理を加えた場合のバイトコード規模、JAR サイズ、および正確性は未検証です。

第二に、macOS と Linux 間のバイト単位の決定性は未検証です。今回確認したのは macOS 上の同一プロセス内での 2 回実行までです。また、実行環境は JDK `21.0.13.0.2` のみであり、JDK 17 ランタイムでの実行や ADR-0004 の独立クラスローダーおよびメタスペース消費量も未確認です。`:runtime-aot` の依存追加と `THIRD_PARTY_LICENSES.txt` の更新も Phase 4 で実施する必要があります。

第三に、Phase 4 の本実装では `AotCoreCompiler.compile` と `AotComponentCompiler.compile` の双方へ `AotCompileOptions(emitLineNumbers = false)` を明示的に指定してください。コア Wasm 側では既定 `512 MB` ヒープでのコンパイルと `verifyAll` の成功を確認済みです。また、`emitLineNumbers = false` によって圧縮後サイズも `3,034,453` バイトから `1,040,484` バイトへ減っています。コンポーネント側も含めた `512 MB` ヒープでの実測は Phase 4 で改めて確認します。

第四に、今回の PoC ではコンポーネント化に外部 CLI の `wasm-tools component new` を使用しました。このまま外部 CLI を維持する場合は、CI の `decomposer` ジョブへ `wasm-tools` を導入する必要があります。一方で、`decomposer/Cargo.toml` には既に `wit-component` `0.254.2` が含まれています。外部 CLI 依存を避ける場合は `wit_component::ComponentEncoder` による直接変換を Phase 4 で検証する余地があります。なお、今回の PoC では `wasm-opt` による最適化は未適用です。

第五に、`decomposer` バイナリに対する `hotspotOversizedMethods` `7` 件は残存しています。HotSpot のメソッドサイズ上限を超えたメソッドが性能へ影響する可能性はありますが、今回の実測範囲ではウォーム中央値比 `0.42` から `0.64` に収まりました。将来的に分解速度のさらなる改善が必要になった場合、分割閾値の調整を検討する余地があります。

## 7. 関連資料

本検証の前提となった設計判断と追跡課題は次のリンクを参照してください。

* [ADR-0027](../adr/0027-aot-only-recorded-oracle-and-self-hosted-decomposer.md)
* [#325](https://github.com/chikoski/wasm-component-kotlin/issues/325)
