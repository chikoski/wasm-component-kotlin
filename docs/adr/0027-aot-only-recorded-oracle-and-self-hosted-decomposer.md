# 0027. AOT 専用アーキテクチャへの一本化、記録型 Wasmtime オラクル、および decomposer のセルフホスト化

* ステータス: 提案
* 日付: 2026-12-24
* 関連: [ADR-0001](0001-chicory-backend-for-android.md)、[ADR-0002](0002-wasmtime-environ-decomposer.md)、[ADR-0004](0004-isolated-tooling-classloader.md)、[ADR-0005](0005-async-and-wasi03-chicory-only.md)、[ADR-0007](0007-canonical-abi-validation.md)、[ADR-0008](0008-host-defined-resources.md)、[ADR-0010](0010-wasmtime-lts.md)、[ADR-0011](0011-qualified-interface-keys.md)、[ADR-0014](0014-interface-mappings.md)、[ADR-0015](0015-binary-value-boundary.md)、[ADR-0016](0016-typed-bridge-from-wit-json.md)、[ADR-0017](0017-component-model-conformance-suite.md)、[ADR-0018](0018-async-abi-on-chicory.md)、[ADR-0019](0019-suspending-async-boundary.md)、[ADR-0021](0021-split-large-chicory-methods.md)、[ADR-0023](0023-custom-wasm-compiler-and-static-jvm-backend.md)、[ADR-0024](0024-default-backend-and-chicory-role.md)、[ADR-0025](0025-async-aot-wire-layer-r8-stripping.md)、[ADR-0026](0026-map-type-support.md)、Issue #325、Issue #326、Issue #327、Issue #328

## 背景

現在の `wasm-component-kotlin` は AOT、Chicory、および Wasmtime の 3 つの実行バックエンドを維持しています。`rust-bridge` は `.rs` ファイル合計で 2,566 行であり、テストコードを含みます。`:runtime-wasmtime` は本番コード 827 行とテストコード 137 行の計 964 行です。`:runtime-chicory` は本番コード 1,694 行とテストコード 3,212 行の計 4,906 行であり、テストコードのうち 9 本・2,791 行は AOT 側への移植対象です。さらに `tooling` 内の `CoreModuleCompiler.kt`、`JvmMethodSplitter.kt`、`TypedBridge.kt`、`cli` の `bridge` サブコマンドと `--no-wasmtime` や `--bridge-id`、`generator` の FFM と JNI セッション生成コードも保守対象に含まれます。

複数バックエンドの維持は機能追加のたびに多層的な追従コストを生んでいます。直近の `map<K, V>` 対応であるコミット `ecd0984` でも、`rust-bridge/core/src/wire.rs`、`TypedBridge.kt`、および `runtime-chicory` 本体の更新が必要でした。あわせて `PLAN_VERSION` の `5` から `6` への更新により、`runtime-chicory/src/test/resources/components/` 配下の既存 15 フィクスチャで `plan.json` のバージョン番号 2 行差分が更新され、`map-type` が新規追加されました。なお `plan.json` を用いる限り、フィクスチャを共有領域へ移設しても `PLAN_VERSION` 更新時の再生成は継続します。[ci.yml](../../.github/workflows/ci.yml) の `native` ジョブでも、毎 PR の Rust ビルドと `typedBridgeTest`、条件起動および週次定期実行の `chicorySyncTest` を維持しています。

既定の AOT バックエンドの成熟度は高まっています。Component Model 公式適合テストのスキップ一覧である [skip.txt](../../conformance/skip.txt) と [skip-aot.txt](../../conformance/skip-aot.txt) は、ヘッダーコメントを除き同一の 30 件のみです。これらはすべて `wasmtime-environ` 48 の再入仕様に起因します。Core Wasm 2.0 適合テスト `CoreWasmConformanceTest` は 27,424 件を通過しています。初回公開前の実験的段階である現在であれば、外部利用者への影響を抑えながら製品スコープを単純化できます。あわせて [ADR-0025](0025-async-aot-wire-layer-r8-stripping.md) で定めた再検討トリガー第 1 項である `:runtime-chicory` の廃止にも到達します。

[ADR-0024](0024-default-backend-and-chicory-role.md) が `:runtime-chicory` の縮小・削除前に定めた撤退条件は 5 項目です。第 1 項の Issue #205 調査は完了済みです。第 2 項の AOT 既定リリース後 1 マイナーバージョン運用における重大回帰ゼロ確認は、初回公開前の実験的段階であるため待たない判断を提案します。第 3 項の `ChicoryComponent.fromDirectory` 相当の動的ロード要件は非対象として確定します。第 4 項の非同期仕様検証は、`AsyncAbi` が `:runtime-canonical` の単一実装であり Chicory との二重実行による差異検知の意義が薄れたため、`AotConformanceTest` の `async/` スイート単体へ集約します。第 5 項のビルド時 Chicory 依存は `Decomposer` をセルフホスト化し、`ChicoryWasmAdapter` のみ Issue #328 へ分離します。

ビルド時分解ツールにも Chicory 依存が残っています。[Decomposer.kt](../../tooling/src/main/kotlin/wasm2kt/tooling/Decomposer.kt) は、1,862,348 バイトの [wasm2kt-decompose.wasm](../../decomposer/dist/wasm2kt-decompose.wasm) を Chicory の `MachineFactoryCompiler` と `WasiPreview1` で実行しています。このバイナリは 3,935 関数、テーブル要素 1,310 件、データセグメント 2 件・138,893 バイトを持ち、17 個の `wasi_snapshot_preview1` 関数をインポートします。`wasm-tools validate` による検査で、SIMD、exception-handling、tail-call、および Wasm GC を使用しない Core Wasm 2.0 の範囲内であることを確認しました。

その他のビルド時ツールと CLI にも外部依存が残っています。[tooling/build.gradle.kts](../../tooling/build.gradle.kts) には Chicory 1.7.5 起因の ASM バージョン厳格固定制約があり、`rust-bridge/core/`、`Cargo.toml`、`Cargo.lock` の同梱処理も残っています。また、[Main.kt](../../cli/src/main/kotlin/wasm2kt/cli/Main.kt) は `.wit` ファイルまたは WIT ディレクトリの入力時に外部 `wasm-tools` CLI を起動しています。

本 ADR では次の 7 つの論点について設計判断を提案します。

* プロダクトスコープと AOT 単一バックエンド化
* 記録型 Wasmtime オラクル方式による差分テスト
* オラクル出力ファイルの変更統制ルール
* `decomposer` の WIT コンポーネント化と自前 AOT セルフホスト
* セルフホスト済み `decomposer` バイトコードの組み込み方式
* Core Wasm バイナリパーサー `chicory-wasm` の扱い
* 既存テスト資産と段階的移行計画

## 検討した選択肢

### 1. プロダクトスコープと AOT 単一バックエンド化

* 3 バックエンドの維持
* Chicory を副次維持したまま Wasmtime も維持する構成
* Wasmtime および Chicory 実行時バックエンドの廃止と AOT 専用化

第 1 と第 2 の選択肢は未対応命令のフォールバック経路、実行時動的ロード、およびデスクトップ JVM 向けネイティブ実行経路を残せる点が利点です。しかし、変更時の多層追従コストと CI の二重検証負荷は解消されません。第 3 の選択肢はインタープリター実行と動的ロードを廃止して Wasm から Kotlin への AOT コンパイル専用ツールへ一本化します。フォールバック手段と動的ロード機能は失われますが、製品の輪郭と保守範囲を明確に縮小できます。

### 2. 記録型 Wasmtime オラクル方式による差分テスト

* `rust-bridge` によるライブ FFM および JNI 比較の維持
* Wasmtime との比較テストの完全廃止
* 公式テスト外の境界ケースのみを Rust のテストとして実行する案
* 独立 Rust オラクルプログラムの出力ファイル保存と AOT 比較

ライブ比較を維持する案は常に最新の実行結果を照合できますが、`rust-bridge` の FFI・JNI・`wire.rs` を維持し続ける必要があります。加えて、「Wasmtime 自体の挙動」と「自前ブリッジ層の変換不具合」が混在します。完全廃止案は保守負荷が最小になりますが、[ADR-0007](0007-canonical-abi-validation.md) で記録された仕様差異や公式テスト外の境界ケースを外部実装と照合する手段を失います。Rust のテストのみで実行する案は Kotlin 側の比較ファイルを省けますが、AOT 実装自体の結果と直接突き合わせることができません。

第 4 の選択肢は、独立した Rust プログラムが Wasmtime の `Val` API を直接呼び出して決定的な出力ファイルを保存し、Kotlin テスト側がその出力ファイルと AOT の実行結果を比較します。日常の Kotlin 開発や PR のテスト実行でネイティブ共有ライブラリ、FFM preview フラグ、および `cargo build` が不要になり、オラクル側の自前変換層も薄くなります。一方で、入力シナリオ、フィクスチャ、および Wasmtime LTS を更新する際だけ Rust ツールチェーンが必要です。

### 3. オラクル出力ファイルの変更統制ルール

* 出力ファイルを通常のテストリソースとして扱う運用
* 出力ファイル変更をテストケース変更とみなし手編集禁止と CI 検証を設ける運用

通常リソース扱いの案は手順が単純ですが、実装側の不具合で差分が出た際に出力ファイルを上書きして通過させる危険があります。第 2 の選択肢は出力ファイルの変更をテストケースの変更と定義し、手編集禁止と CI での再現検証を組み合わせます。更新手順に一手間増えますが、期待値の信頼性を機械的に担保できます。

### 4. `decomposer` の WIT コンポーネント化と自前 AOT セルフホスト

* Chicory による `wasm2kt-decompose.wasm` 実行の維持
* 現行 `wasm32-wasip1` バイナリのまま WASI Preview 1 シムを自前実装する案
* インポートを持たない純 Core Wasm ライブラリとしてコンパイルする案
* 分解機能と `.wit` パース機能を別々の WIT コンポーネントにする案
* 分解機能と `.wit` パース機能を同一の WIT コンポーネントに統合し自前 AOT でセルフホストする案

Chicory 実行維持案は変更不要ですが、ビルド時に `chicory-compiler`、`chicory-build-time-compiler`、および `chicory-wasi` と ASM 固定制約が残ります。WASI Preview 1 シムの自前実装案は Rust 側を変更せずに済む一方、ファイルディスクリプタ表や仮想ディレクトリの実装と保守が増えます。純 Core Wasm ライブラリ化案は分解手順を挟まない利点がありますが、線形メモリ上のバッファ確保と構造化データの受け渡し規約を自前で保守する必要があります。2 つの機能を別コンポーネントに分ける案は `wit-parser` や `serde_json` を二重に持つため、バイナリと生成 `.class` の合計サイズが増えます。

第 5 の選択肢はファイル入出力を行わない `wasm32-unknown-unknown` ベースの単一 WIT コンポーネントとして `decomposer` を再構成し、自前の AOT パイプラインでコンパイルします。17 個の `wasi_snapshot_preview1` インポート、`Decomposer.kt` の一時ディレクトリ操作、および `@Synchronized` 制約を取り除けます。さらに依存クレートを共有でき、1.8 MB 級の Rust コンポーネントを自身の AOT で日常的に検証する構成になります。

### 5. セルフホスト済み `decomposer` バイトコードの組み込み方式

* 事前生成した `.class` または `.jar` をリポジトリにコミットする案
* コア AOT コンパイラを独立モジュール化し Gradle ビルド時に AOT コンパイルして `:tooling` JAR へ同梱する案

事前生成物のコミット案は Gradle ビルド工程が増えませんが、大量のバイナリ差分が Git 履歴に入り、ランタイムやコンパイラの内部 ABI を変更した際に不整合が起きやすくなります。第 2 の選択肢はリポジトリには分解済みの中間成果物のみを置き、`:tooling` のビルド工程で最新の AOT コンパイラを用いて JVM バイトコードへ変換し JAR へ同梱します。ビルド時間は増えますが、バイナリ肥大化と ABI 不整合を構造的に防げます。プラグイン利用者のビルド時には Chicory 実行も動的コンパイル待ちも発生しません。

### 6. Core Wasm バイナリパーサー `chicory-wasm` の扱い

* 本 ADR のスコープで `chicory-wasm` も同時に置き換える案
* 当面はバイナリパーサー用途の `chicory-wasm` のみ維持し別 Issue へ切り出す案

同時置き換え案は一気に脱 Chicory を達成できますが、移行作業の範囲が膨らみリスクが重なります。第 2 の選択肢は実行機能を持たないバイナリパーサーである `chicory-wasm` のみを [ChicoryWasmAdapter.kt](../../tooling/src/main/kotlin/wasm2kt/tooling/ir/ChicoryWasmAdapter.kt) に残し、将来の置き換えを別 Issue で扱います。ただしこの段階では `:runtime-chicory` の不在と `chicory-wasm` 依存の不在を区別して扱います。

## 決定

### AOT 専用アーキテクチャへの一本化

Wasmtime および Chicory の実行時バックエンド、インタープリター実行機能、ならびに `ChicoryComponent.fromDirectory` に代表される実行時動的ロードを廃止します。本プロジェクトは Wasm から Kotlin への AOT コンパイル専用ツールとして再定義します。

廃止に伴い、次のモジュールおよび構成要素を削除対象とします。

* `rust-bridge` ワークスペース
* `:runtime-wasmtime` モジュール
* `:runtime-chicory` モジュール
* `tooling` の `CoreModuleCompiler.kt`、`JvmMethodSplitter.kt`、`TypedBridge.kt`
* `tooling/build.gradle.kts` の `bridgeCore` と `bridgeCoreFileList` の同梱設定
* `cli` の `bridge` サブコマンドと `--no-wasmtime`、`--bridge-id`
* `generator` の FFM および JNI セッション生成コード

`tooling/src/main/kotlin/wasm2kt/tooling/aot/` 配下の 4 ファイルは削除対象クラスを参照しています。`AotCoreCompiler.kt` は `JvmMethodSplitter` の定数 `HOTSPOT_HUGE_METHOD_LIMIT_BYTES` と `ART_OVERSIZED_BYTECODE_THRESHOLD_BYTES` を参照しています。`AotComponentCodegen.kt` は `ComponentCodegen.componentObjectName`、`ComponentBuild.internalPackage`、および `Decomposer.witJson` を参照しています。`DirectAotComponentEmitter.kt` は `ComponentCodegen.componentObjectName` を参照しています。`AotComponentBuild.kt` は `ComponentBuild.Output`、`ComponentBuild.internalPackage`、および `Decomposer.decompose` を参照しています。テストでも `AotConformanceTest`、`AotPhase2ConformanceTest`、`AotCanonicalAbiStrictnessTest`、および `HandleBearingAsyncE2ETest` が `ComponentCodegen.componentObjectName` を参照しています。したがって Phase 3 の前提として、これらの定数と補助関数を共通の AOT 側ユーティリティへ移管します。

`generator` 内の `WasmtimeSession`、`BackendWasmtimeSession`、および `InMemoryWasmtimeSession` の整理方針は Phase 3 と Phase 5 で確定します。`gradle-plugin` の公開 API である `Wasm2KtBackend`、`extension.backend`、`component.backend`、および `failOnUnsupportedFeatures` の KDoc についても Phase 3 で `CHICORY` 削除と `AOT` 単独前提へ整理します。

AOT バックエンドで未対応の Core Wasm 機能と制限は、本移行の対象外として後続 Issue で管理します。SIMD128 は Issue #326 へ記録しました。exception-handling と関連拡張である `tail-call`、Wasm GC、および 32,767 ページ超の線形メモリは Issue #327 へ記録しました。実行時の動的ロードは非対象として確定します。

### 記録型 Wasmtime オラクル方式

`rust-bridge` によるライブ差分テストを廃止し、独立した Rust オラクルプログラムを新設します。使用する `wasmtime` クレートの版数は [ADR-0010](0010-wasmtime-lts.md) を継承し、[decomposer/Cargo.toml](../../decomposer/Cargo.toml) の `wasmtime-environ` と同じ 48 LTS に固定します。[ADR-0010](0010-wasmtime-lts.md) に記されたホスト `borrow` の回避策である一時的な所有ハンドル代用も、オラクル側に継承します。

入力と期待出力の二重管理を避けるため、宣言的な入力シナリオ定義ファイルを用意します。オラクルプログラムはこの入力シナリオ定義と `wasmtime` 自身の型情報のみを用いて実行し、`plan.json` には依存しません。生成された出力ファイルはリポジトリにコミットします。Kotlin 側の統合テストは同じ入力シナリオ定義を AOT で実行し、コミット済みの出力ファイルと照合します。

オラクルの出力スキーマと正規化規則では、次の 6 点を規定します。

* 対話シナリオのトレース記録
* 結果種別の分類
* 大容量ペイロードのダイジェスト正規化
* `map<K, V>` の決定性と重複キーの扱い
* 整数・浮動小数点表現と既知仕様差の切り分け
* 既存差分テストからの廃止と移管

対話シナリオのトレース記録では戻り値だけでなく、1 セッション内の呼び出し列ごとの結果種別、ホストインポートへの引数記録、および `host-res` などのホスト定義リソースにおける生成・借用・破棄イベント列を順序付きで保存します。状態を持つホストリソースについては最小限の共通モックプロトコルを Rust オラクル側と Kotlin テスト側の双方に用意します。

結果種別の分類では正常値、ゲストトラップ、ホスト引数エラー、ホスト import 例外、同一呼び出し内での `borrow` と `own` 重複による `IllegalStateException`、および引数個数不一致を区別します。ゲストトラップ、ホスト引数エラー、および引数個数不一致について Wasmtime 固有のエラーメッセージ文言は比較対象から外します。ホスト import 例外では元の例外型保持と poison の有無を、重複ハンドル拒否では poison しない点を記録します。

大容量ペイロードでは生データの JSON 配列出力による肥大化と差分可読性の低下を防ぎます。対象となる既存ケースは `echo-bytes` および `reverse-bytes` の 262,144 バイト、`compact` および `echo-optional-list` の 10,000 要素、ならびに `merge-new` の生バイト列 120,000 バイトです。なお `merge-new` の JSON 応答長は約 450 KB です。閾値の基準はバイト列が生バイト数、一般リストが要素数と定め、具体的な閾値、先頭と末尾のサンプル長、および SHA-256 ダイジェストの対象とする正規化バイト形式は Phase 1 で確定します。

`map<K, V>` について、Wasmtime の汎用 `Val::Map` は `Vec<(Val, Val)>` で順序と重複キーを保持するため、オラクル自体に `HashMap` 由来の非決定性はありません。キーソートで正規化する場合は、`toString` の衝突や順序揺れを避ける型タグ付き正規キー表現を定義します。重複キーの後勝ち規則をオラクル比較の正規化に含めるか、AOT 単体テストで検証するかも Phase 1 で明記します。

値表現では 64 ビット符号なし整数を精度欠落防止のため文字列表現とします。`f32` および `f64` における `-0.0` と `+0.0` の区別、および NaN を Canonical NaN へ丸めるか生ビット列で比較するかの規則は Phase 1 で確定します。[ADR-0007](0007-canonical-abi-validation.md) の既知仕様差である「lift 中のトラップ後の poison」については、そのトラップ発生後の同一インスタンスにおける後続呼び出しのみを比較対象外とし、トラップ発生時点までは比較対象に残します。

バックエンド廃止に伴い、`typedBridge`、`compareWithGenericBridge`、および `ChicoryDifferentialJniTest` の JNI 経路比較は削除します。100,000 文字超のホスト例外メッセージ完全性検証は、AOT 側の単体テストまたは E2E テストへ移管します。役割分担として、Canonical ABI と値の正確性は `AotConformanceTest`、`AotPhase2ConformanceTest`、`CoreWasmConformanceTest` および記録型 Wasmtime オラクル比較で担保します。Kotlin 型マッピング、ゲストリソースの `close()` 冪等性、およびスレッド直列化などの公開 API 契約は AOT 生成コード E2E テストと厳密境界テストで担保します。

### オラクル出力ファイルの変更統制

記録されたオラクル出力ファイルの変更は、テストケースの変更とみなします。[AGENTS.md](../../AGENTS.md) のマルチエージェントレビュー必須対象およびアサーション緩和禁止対象へ組み込みます。

出力ファイルの手編集を禁止し、更新は必ず Rust オラクルプログラムの再実行によってのみ行います。既存ケースの出力差分が許容される変更理由は、次の 3 種に限定します。

* 入力シナリオの拡張
* フィクスチャの仕様変更
* Wasmtime LTS バージョンの更新

機械的な検証として、オラクル用 Rust コード、入力シナリオ定義、フィクスチャ、および出力ファイルのいずれかが変更された PR、ならびに定期実行において、CI 上でオラクルを再実行し `git diff` が空であることを確認します。これにより、普段の Kotlin 側 PR の CI を重くせずに改ざんや再生成漏れを検知できます。

### `decomposer` の WIT コンポーネント化と外部 `wasm-tools` 排除

`decomposer` を、共通 Rust ライブラリ、ネイティブ CLI、および `wasm32-unknown-unknown` 向け WIT コンポーネントの 3 構成へ再編します。これにより 17 個の `wasi_snapshot_preview1` インポート、`Decomposer.kt` の一時ディレクトリ操作、および `@Synchronized` 制約を撤廃します。なお `@Synchronized` を撤廃するには、呼び出しごとに `LinearMemory` とインスタンス状態を新規確保し、可変な静的共有状態を持たない構成を前提とします。

`wasm32-unknown-unknown` 化に際しては、現行インポートに含まれる `random_get`、`environ_get`、`environ_sizes_get`、および `proc_exit` の依存を解消する必要があります。特に `decomposer/Cargo.lock` の `foldhash` が `HashMap` の乱数シードで `random_get` に依存する可能性があるため、コンパイル可否と出力 `plan.json`・`wit.json` の決定性を検証します。

WIT インタフェースには次の 2 つの機能を同一コンポーネント内で公開します。

* バイト列入力からのコンポーネント分解機能
* インメモリ WIT ソースからの `wit.json` 生成機能

コンポーネント分解機能はコンポーネントのバイト列を受け取り、`plan.json`、`wit.json` または `wit-error`、および `core*.wasm` の一覧を返します。`wit.json` 生成機能は単体 `.wit` ファイルまたは `deps/` を含む WIT ディレクトリ構造を、ファイルパスと本文の配列などとしてインメモリで受け取ります。内部では `wit-parser` 0.254.2 の `SourceMap::push_str`、`SourceMap::parse`、`Resolve::push_group`、および `Resolve::push_groups` を用います。`SourceMap::parse` が失敗時に返す `Err((self, ParseError))` の `SourceMap` を保持し、エラー位置情報を整形します。ディレクトリ入力では `Resolve::push_dir` 相当の規則として、非再帰 `deps/` 内のディレクトリパッケージ・単体 `.wit`・`.wat` や `.wasm` エンコード済みパッケージ、ファイル名ソート順、非対象ファイル無視、シンボリックリンク、および不正 UTF-8 の扱いを定めます。

CLI オプションのうち、`runtime-wasi/build.gradle.kts` が使用している `--from-json` は維持します。`--wasm-tools-path` は廃止またはエラー化の扱いを Phase 4 で確定します。`integration-tests` 内の `GenerateCommand.extractWitJsonViaWasmTools` 直接呼び出し 3 箇所である `WitToKotlinPoetConverterTest`、`InterfaceMappingE2ETest`、および `InterfaceNamingTest` も移行対象に含めます。これにより外部 `wasm-tools` CLI の利用範囲は適合テストの `json-from-wast` 変換およびフィクスチャ作成時の開発用途のみに限定されます。

ブートストラップの循環依存は [build-wasm.sh](../../decomposer/build-wasm.sh) によるセルフ分解で回避します。`decomposer` を更新した際は先にネイティブ版 `decomposer` をビルドして自身の WIT コンポーネントを分解します。その分解済み成果物である `plan.json`、`wit.json`、および `core*.wasm` を `decomposer/dist/` に再現可能に出力してコミットします。WIT コンポーネント化に Rust 内の `wit_component::ComponentEncoder` を使うか `wasm-tools component new` を使うかは、Phase 0 または Phase 4 で決定します。後者を採る場合は CI の `decomposer` ジョブへの `wasm-tools` 導入が必要です。また、セルフ分解で得る `plan.json`、`wit.json`、および `core*.wasm` が macOS と Linux 間でバイト一致することを CI で確認します。あわせて `decomposer/generate-licenses.sh` の `--target wasm32-wasip1` 固定、`decomposer/about.hbs`、および `ThirdPartyLicensesPackagingTest.kt` の `wasi-libc` アサーションも更新します。

### ビルド時セルフホスト同梱と `chicory-wasm` の一時維持

`Decomposer`、`:ast`、および `:generator` に依存しないコア AOT コンパイル層である `AotCoreCompiler`、`AotComponentCompiler`、`AotModel`、`AotPlanSupport`、`BuildPlan`、`AotModuleClassEmitter`、`WasmBytecodeEmitter`、`IrMethodSplitter`、および `tooling.ir` 群を独立した Gradle モジュールへ分離します。`DirectAotComponentEmitter` は `:ast` と `:generator` に依存するため、`AotComponentCodegen` および `AotComponentBuild` とともに `:tooling` 側に残すか依存方向を整理します。`:tooling` のビルドタスクで `decomposer/dist/` の分解済み成果物を最新の AOT コンパイラで JVM `.class` と Kotlin バインディングへコンパイルし、`:tooling` JAR へ同梱します。

新モジュールの導入に伴い、`settings.gradle.kts`、`gradle-plugin/build.gradle.kts` の `publishAllPublicationsToTestRepository`、および `maven-publish` の公開対象を更新します。[ADR-0004](0004-isolated-tooling-classloader.md) の独立クラスローダーでのロードとメタスペース消費量の影響も確認します。セルフホスト済み `decomposer` は `:runtime-aot` の `@InternalWasm2KtApi` を利用するため、`:tooling` と `:runtime-aot` の同一バージョン整合を前提とします。

この構成により、Git リポジトリへの生成 `.class` バイナリ混入とコンパイラ ABI のずれを防げます。プラグイン利用者環境では Chicory 実行と起動時コンパイル待ちが発生しません。あわせて [tooling/build.gradle.kts](../../tooling/build.gradle.kts) から `chicory-compiler`、`chicory-build-time-compiler`、`chicory-wasi`、および Chicory 1.7.5 起因の ASM バージョン厳格固定制約を撤去できます。

一方、[ChicoryWasmAdapter.kt](../../tooling/src/main/kotlin/wasm2kt/tooling/ir/ChicoryWasmAdapter.kt) が使用する `chicory-wasm` は実行機能を持たないバイナリパーサーのみであるため、当面維持します。完全な脱 Chicory に向けた置き換え検討は Issue #328 で後続管理します。

### 既存テスト資産・公開 API・既存 ADR への波及

`:runtime-chicory/src/test/kotlin/wasm2kt/runtime/chicory/` 配下の全 12 本のうち、`:runtime-canonical` 系テスト 9 本・2,791 行を `:runtime-chicory` の削除前に AOT 基盤または `AsyncBackendHost` テストハーネスへ移植します。対象は `AsyncAbiTest`、`AsyncConcurrencyModelTest`、`AsyncHandleStateMachineTest`、`CanonicalAbiStrictnessTest`、`ComposedComponentTest`、`HandleBearingAsyncTest`、`ResourceOwnershipTest`、`SuspendingCallsTest`、および `VariantAndCachingTest` です。このうち `ResourceOwnershipTest` を除く 8 本は `ChicoryComponent`、`ComponentPlan`、`ByteArrayMemory`、および `ChicoryMemory` を直接参照しているため、ハーネスの書き換えを伴います。残り 3 本のうち `ChicoryComponentTest` と `TestComponents` は削除し、`ChicoryRegressionTest` は共通契約の検査項目を選別して移植します。

事前分解フィクスチャである `runtime-chicory/src/test/resources/components/` の 16 フィクスチャは、パス文字列で 20 ファイルから参照されています。内訳はテストコード 17 ファイルと、非テストの `CLAUDE.md`、`decomposer/regenerate-fixtures.sh`、および [ADR-0026](0026-map-type-support.md) です。加えて `TestComponents.kt` がクラスパス経由で参照しています。さらに `test-support/build.gradle.kts` のコメント、および `ComponentPlan.SUPPORTED_VERSION` を参照する `AotComponentBuildTest.kt`、`CLAUDE.md`、`CONTRIBUTING.md`、`CONTRIBUTING.ja.md` も更新対象に含めます。

その他の影響範囲として、`examples/`、`benchmarks/`、`samples/android/benchmark/`、`gradle-plugin`、[AGENTS.md](../../AGENTS.md)、[CLAUDE.md](../../CLAUDE.md)、[ci.yml](../../.github/workflows/ci.yml)、[bench.yml](../../.github/workflows/bench.yml)、[dependabot.yml](../../.github/dependabot.yml)、および `docs/` を含みます。`tooling/src/test/kotlin/wasm2kt/tooling/ExamplesBuildTest.kt` については、`examples/04-algebraic-types-and-mock` を含むモックテストの存続方針も Phase 3 で整理します。`samples/android/benchmark/` では `Wasm2KtBackend.CHICORY`、`collectBenchAssets`、`ChicoryComponent`、および `Core0.meta` や `Core0Machine` の参照が対象になります。

確定済みの既存 ADR の本文は書き換えません。本 ADR の承認および各フェーズの完了に合わせて、[docs/adr/README.md](README.md) のステータス欄を更新します。`置き換え済み` へ遷移する候補は [ADR-0001](0001-chicory-backend-for-android.md)、[ADR-0002](0002-wasmtime-environ-decomposer.md)、[ADR-0005](0005-async-and-wasi03-chicory-only.md)、[ADR-0016](0016-typed-bridge-from-wit-json.md)、[ADR-0021](0021-split-large-chicory-methods.md)、および [ADR-0024](0024-default-backend-and-chicory-role.md) です。補足注記にとどめる候補は [ADR-0010](0010-wasmtime-lts.md)、[ADR-0015](0015-binary-value-boundary.md)、および [ADR-0025](0025-async-aot-wire-layer-r8-stripping.md) です。

### 段階的移行計画

本移行は次の 6 フェーズで段階的に実施します。

* Phase 0 の技術確認 PoC
* Phase 1 の記録型 Wasmtime オラクル導入
* Phase 2 の既存テストとフィクスチャ参照の移植
* Phase 3 の旧バックエンド削除と CI 更新
* Phase 4 の `decomposer` セルフホスト化と `cli` 統合
* Phase 5 の ADR-0025 再検討と実行時構造の整理

Phase 0 では現行 `wasm2kt-decompose.wasm` および最小の WIT コンポーネント試作を `AotCoreCompiler` でコンパイルします。現行 `wasm2kt-decompose.wasm` を試作対象とする際は、17 個の WASI インポートに対する PoC 用スタブを用意します。実測対象は `verifyAll` 通過、コンスタントプール 65,535 未満、実行時線形メモリ消費量、JVM スタック深さ、現行 Chicory 比の分解速度倍率、および `:tooling` JAR サイズ増分です。各指標の定量的な合否基準は Phase 0 着手時に確定します。上限超過や解消困難な速度低下が見つかった場合は、Phase 4 のセルフホスト方針を見直して本 ADR を改訂します。

Phase 1 では独立 Rust オラクル、入力シナリオ定義、ゴールデン出力ファイル、AOT 比較テスト、および CI の鮮度・改ざん検証を既存バックエンドと並走する形で導入します。あわせて、大容量ペイロード閾値、正規化キー表現、重複キーの扱い、および NaN 表現規則を確定します。

Phase 2 では `:runtime-chicory` に同居する 9 本のテスト群の移植、`ChicoryRegressionTest` からの共通契約選別、E2E テスト群の書き換え、および 16 フィクスチャ参照の移行を完了させます。

Phase 3 では削除対象クラスを参照する AOT 側ユーティリティ移管を先に済ませた上で、`rust-bridge`、`:runtime-wasmtime`、`:runtime-chicory`、Chicory コンパイル経路、Wasmtime 生成経路、`bridgeCore` リソース同梱、および `cli` の `bridge` サブコマンドを削除します。同時に `gradle-plugin`、`examples/`、`samples/android/benchmark/`、`bench.yml`、`ci.yml`、およびドキュメントを更新します。

Phase 4 ではコア AOT コンパイラモジュールの分離、`decomposer` の WIT コンポーネント化と `.wit` パース統合、ライセンス生成と検証の更新、ビルド時セルフホスト同梱、Chicory 実行系依存と ASM 固定制約の撤去、および `cli` からの外部 `wasm-tools` 排除を完了させます。

Phase 5 では [ADR-0025](0025-async-aot-wire-layer-r8-stripping.md) の再検討項目である `AsyncBackendHost` と `AotComponentBackend` の統合、未使用エクスポートの R8 除去、ADR-0014 および ADR-0022 のライブラリ境界見直し、ならびに生成セッション命名の整理を個別に評価します。

## 結果とトレードオフ

本決定により、実行基盤とビルド時分解ツールの双方が AOT 前提へ統一されます。`rust-bridge`、`:runtime-wasmtime`、`:runtime-chicory`、および `bridge` 関連コードの保守負荷が消え、機能追加時の追従対象が単純化されます。普段の Kotlin 開発と PR テスト実行からネイティブビルドと FFM preview 前提が外れ、`cli` の利用者環境からも外部 `wasm-tools` 依存を取り除けます。

一方で、次の機能と運用上の利便性はトレードオフとして失われます。

* SIMD128 や exception-handling 等の未対応命令に対する実行時フォールバック手段
* `ChicoryComponent.fromDirectory` 相当の実行時動的ロード機能
* デスクトップ JVM 向け Wasmtime ネイティブ実行経路
* `:tooling` ビルド時の `decomposer` コンパイル時間と JAR サイズ増加

Phase 0 では `:tooling` JAR サイズ増加量と分解処理の実行速度を定量的に検証します。また、オラクル更新時のみ Rust ツールチェーンを要する運用、および `PLAN_VERSION` 更新時のフィクスチャ再生成は継続します。

既存不変条件のうち、JVM 17 と Android API 26 互換、`PLAN_VERSION` の整合、および [ADR-0004](0004-isolated-tooling-classloader.md) の Gradle ワーカークラスローダー分離は引き続き維持します。同様に、[ADR-0007](0007-canonical-abi-validation.md) のトラップと poison 分離、[ADR-0008](0008-host-defined-resources.md) のリソース契約、[ADR-0011](0011-qualified-interface-keys.md) の修飾キー規則、[ADR-0014](0014-interface-mappings.md) の `with` 契約、[ADR-0019](0019-suspending-async-boundary.md) の `SessionLoop` 不変条件、および [ADR-0023](0023-custom-wasm-compiler-and-static-jvm-backend.md) から [ADR-0026](0026-map-type-support.md) の設計原則も維持します。
