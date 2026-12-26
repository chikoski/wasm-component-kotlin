# 0030. chicory-wasm を置き換える自前 Kotlin Core Wasm バイナリパーサーの設計

* ステータス: 承認
* 日付: 2026-12-26
* 関連: [ADR-0023](0023-custom-wasm-compiler-and-static-jvm-backend.md)、[ADR-0027](0027-aot-only-recorded-oracle-and-self-hosted-decomposer.md)、[ADR-0028](0028-relaxed-simd-android-api-33-requirement.md)、[ADR-0029](0029-core-wasm-simd128-and-relaxed-simd-aot-design.md)、Issue #328、Issue #345、Issue #352、Issue #353

## 背景

[ADR-0027](0027-aot-only-recorded-oracle-and-self-hosted-decomposer.md) により、実行時の Chicory バックエンドおよび `decomposer` 実行用の Chicory 関連依存はすべて撤去されました。現在の `main` ブランチに残っている Chicory 依存は、ビルド時の Core Wasm バイナリ解析のみを担う `com.dylibso.chicory:wasm:1.7.5` のみです。本番コード上の参照箇所はすでに `aot-compiler/src/main/kotlin/wasm2kt/tooling/ir/ChicoryWasmAdapter.kt` の 1 ファイルに隔離されており、ほかには `benchmarks/src/prepare/` 配下で関数数を数える 2 行の呼び出しがあるだけです。

Issue #328 ではこの残存する `chicory-wasm` を置き換えて完全な脱 Chicory を完了する課題を管理しています。当初は将来課題の位置づけでしたが、Issue #345 の Relaxed SIMD 準備検証において具体的な技術的ブロッカーが判明しました。`com.dylibso.chicory:wasm:1.7.5` の `OpCode` は固定長 SIMD128 の 236 命令を定義しているものの、WebAssembly 3.0 の Relaxed SIMD 命令である `0xFD 0x100` から `0x113` までの 2 バイト ULEB128 サブオペコードを一切定義していません。実際に `f32x4.relaxed_madd` を含むバイナリを `ChicoryWasmAdapter` へ入力すると、`com.dylibso.chicory.wasm.MalformedException` が送出されて解析が失敗します。

一方で、現行の `ChicoryWasmAdapter.kt` の実態を確認すると、`Parser.builder().withValidation(false)` を使って Chicory の検証機能を無効化した上で、制御ブロック構造の解決、多値ブロック型、多態スタック追跡、定数式の型検証、および未対応機能の診断をすべて Kotlin 側で自前実装しています。さらに、同ファイル内の `RawWasmInspector` と、[ADR-0028](0028-relaxed-simd-android-api-33-requirement.md) の実装で追加した `CoreWasmFeatureScanner.kt` は、すでに LEB128 復号、セクション分割、および `0xFD` 命令の即値読み飛ばしを行う自前のバイナリ走査器を備えています。つまり、現在 `chicory-wasm` が担っている責務は各セクションと命令列の生バイト復号および `memarg` アライメント検査などの基本構造復号のみに縮小しています。

さらに、固定長 SIMD128 の全 236 命令を先に `ChicoryWasmAdapter` 経由で実装してしまうと、Chicory 固有の `OpCode` 列挙値から `WasmOp` への巨大な変換テーブルを書いた直後に、Relaxed SIMD 対応または Issue #328 で丸ごと書き直す二重作業が発生します。

本 ADR では次の 4 つの論点について設計判断を提案します。

* `chicory-wasm` の置き換え方式の選択
* 自前バイナリパーサーと既存型検証・機能スキャナーの統合構造
* 既存コードからの `chicory-wasm` 撤去範囲と SIMD 実装に対する着手順序
* 不正バイナリおよび未対応機能検出の適合性検証方針

## 検討した選択肢

### 1. `chicory-wasm` の置き換え方式

* `:aot-compiler` 内に Kotlin 製の自前 Core Wasm バイナリパーサーを実装する案
* `decomposer` 内蔵の Rust 製 `wasmparser` クレートから IR をシリアライズして受け渡す案
* `chicory-wasm` のバージョンアップまたはフォークで Relaxed SIMD を追加する案
* 固定長 SIMD128 のみ `chicory-wasm` 1.7.5 で先行実装し Relaxed SIMD 時に対処する案

第 1 の選択肢は `:aot-compiler` の `wasm2kt.tooling.ir` パッケージ内に Kotlin による自前 Core Wasm バイナリパーサーを実装し、`chicory-wasm` を完全に置き換える案です。外部ツールチェーンや Rust 側との新たなシリアライズ契約を増やさず、`:aot-compiler` 単体で完結します。既存の `ChicoryWasmAdapter` がすでに実装している型検証と IR 生成ロジックをそのまま活かし、生バイト復号層だけを差し替えられます。`0xFD 0x100` から `0x113` の Relaxed SIMD はもちろん、将来予定している WebAssembly 3.0 の各提案である tail-call、extended-const、exception-handling、memory64、function-references、および wasm-gc の新オペコードも外部ライブラリのリリースを待たずに追加できます。短所として、Core Wasm バイナリ形式の全セクション復号と不正バイナリ検査の保守責任を本リポジトリで負うことになります。

第 2 の選択肢は `decomposer` がすでに依存している `wasmparser` クレートを使い、分解時に Core Wasm の命令列ごとシリアライズして Kotlin 側へ渡す案です。検証済みの Rust 製パーサーを再利用できる点が長所です。しかし、全 Core Wasm モジュールの全命令を運ぶ独自の IR シリアライズ形式を設計・バージョン管理する必要が生じ、`decomposer/dist/core0.wasm` のバイナリサイズと実行時メモリ使用量が増加します。また、`CoreWasmConformanceTest` や `AotCoreCompilerTest` のようにコンポーネント分解を経由せず生の `.wasm` バイト列を直接コンパイルするテスト経路を別途維持できなくなります。

第 3 の選択肢は `chicory-wasm` の上流更新を待つか自前フォークを保守する案です。上流の対応時期は制御できず、フォーク保守は外部依存の縮小という Issue #328 の目的に反します。

第 4 の選択肢は固定長 SIMD128 の 236 命令をまず `chicory-wasm` 1.7.5 の `OpCode` 経由で実装し、Relaxed SIMD の段階でパーサーを置き換える案です。短期的には着手がわずかに早まりますが、236 命令分の Chicory 依存変換コードを実装直後に捨てることになり、総工数と不具合混入リスクの両方が増えます。

### 2. バイナリデコーダーと既存検査層の統合構造

* 共通のバイナリリーダー基盤の上で厳密パーサーとベストエフォートの軽量機能スキャナーを構成する案
* `CoreWasmFeatureScanner` と `CoreWasmParser` を完全に別実装のまま並存させる案

第 1 の選択肢は LEB128 復号、境界検査付きカーソル、セクションヘッダー解析、および `memarg` や `0xFD` 命令即値の復号を共通の内部ユーティリティへ集約し、その上に厳密検証を行う `CoreWasmParser` と `Wasm2KtCheckTask` 用のベストエフォート軽量スキャナー `CoreWasmFeatureScanner` を構築する案です。二重実装による不整合を防ぎ、新提案追加時にスキャナーとパーサーの命令即値表を同期させやすくなります。

第 2 の選択肢は別実装のまま維持する案です。`decomposer` で新しい提案を有効化した際に、パーサー側とスキャナー側のどちらかで即値スキップ漏れが起きるリスクが残ります。

### 3. 実装の着手順序

* Issue #328 のパーサー置換を Issue #352・#353・#345 の前に実施する案
* Issue #352・#353 完了後、Issue #345 の直前に Issue #328 を実施する案

第 1 の選択肢は固定長 SIMD128 の命令追加に入る前に Issue #328 を先に完了させる案です。現行の Core Wasm 2.0 機能セットの状態でパーサーだけを単独置換するため、既存の `CoreWasmConformanceTest` と `WasmIrTest` の全件通過によって置換前後の完全な等価性を安全に検証できます。その上で Issue #352・#353・#345 では WebAssembly 仕様の数値オペコードから直接 `WasmOp` へ復号するコードを一度だけ書けば済みます。第 2 の選択肢は前述のとおり 236 命令分の使い捨て変換コードを生みます。

## 決定

全 4 論点について次のとおり決定します。

### 1. `:aot-compiler` 内での自前 Kotlin Core Wasm バイナリパーサーの採用

`com.dylibso.chicory:wasm` を廃止し、`:aot-compiler` の `wasm2kt.tooling.ir` パッケージ内に自前の Kotlin Core Wasm バイナリパーサー `CoreWasmParser` を実装します。`CoreWasmParser.parse(wasmBytes: ByteArray, moduleIndex: Int = 0): IrModule` を唯一の Core Wasm バイナリ入力口とし、パーサー非依存の既存型付き IR である `IrModule` と `WasmOp` へ直接変換します。

復号対象は WebAssembly バイナリ仕様の全標準セクションおよび `name` カスタムセクションとします。

* マジックナンバーとバージョンヘッダー
* `type`・`import`・`function`・`table`・`memory`・`global`・`export`・`start`・`element`・`datacount`・`code`・`data` の各標準セクション
* `tag` セクションの検出と未対応機能診断
* `name` カスタムセクションの 6 サブセクション

`name` カスタムセクションについては現行 `ChicoryWasmAdapter` が読み出しているモジュール名、関数名、ローカル名、テーブル名、メモリ名、およびグローバル名のサブセクション 0・1・2・5・6・7 をすべて引き継ぎます。カスタムセクション名自体の UTF-8 検証は WebAssembly 仕様どおり厳密に行い、`name` セクション本体が破損している場合は仕様に従い非致命として無視します。

また、`chicory-wasm` から引き継ぐべきバイナリ復号と検証の要件を漏れなく実装します。具体的には、セクションの出現順序と重複禁止、`datacount` と `data` の整合、UTF-8 文字列の厳密検証、LEB128 の過長エンコーディングおよび余剰ビットの拒否、制限値フラグの検査、ローカル変数総数の 32 ビット符号なし整数オーバーフロー検査、セクションと関数本体末尾の余剰バイト厳密検査、および命令列終端の `0x0B` 検査を実装します。さらに、要素セグメントのフラグ 0 から 7 の全 8 形式、データセグメントのフラグ 0 から 2 の全 3 形式、拡張定数式の `i32` と `i64` の加減乗、ならびに `memarg` のマルチメモリ用ビット 6 フラグ復号とビット 7 以上の拒否および自然アライメント超過の拒否を厳密に行います。命令のバイト位置である `IrTypedInsn.wasmOffset` は既存のゴールデンテストおよび行番号対応との互換を保つため、必ずモジュール先頭からの絶対バイトオフセットを記録します。既存の `ChicoryWasmAdapter` が担っていた構造化制御フレーム検証、多態スタック型検査、定数式検証、および `UnsupportedWasmFeatureException` による未対応機能診断はそのまま `CoreWasmParser` の IR 構築層へ引き継ぎます。

### 2. 共通バイナリ復号基盤への統合と `0xFD` 全空間の受理

`RawWasmInspector`、`CoreWasmFeatureScanner`、および新規の `CoreWasmParser` で重複するバイトカーソル、ULEB128 と SLEB128 の復号、セクションヘッダー解析、および `memarg` と `0xFD` 即値復号を共通の内部基盤へ統合します。ただし、エラー処理の厳密性境界は明確に分離します。`CoreWasmParser` は不正エンコーディングや未知オペコードを厳密に拒否するのに対し、`CoreWasmFeatureScanner` は `Wasm2KtCheckTask` から呼ばれる軽量スキャナーとして、完全な型検証を行わず未知拡張を安全にスキップするベストエフォート設計を維持しつつ、命令即値表のみ共通基盤と同期させます。

`0xFD` プレフィックス命令のサブオペコードは 32 ビット符号なし LEB128 として復号し、`0x00` から `0xFF` の範囲に定義された固定長 SIMD128 の 236 命令と、`0x100` から `0x113` の Relaxed SIMD の 20 命令を統一的に扱える構造にします。`0xFD 0x00` から `0xFF` の範囲内にある未割り当ての 20 サブオペコードは不正バイナリとして明示的に拒否します。Issue #328 単独の完了時点では現行挙動との完全等価性を保つため、正当な `0xFD` 命令と `v128` 型は引き続き `UnsupportedWasmFeatureException` を送出し、後続の Issue #352・#353・#345 で段階的に有効化します。将来の WebAssembly 3.0 機能である `0xFB` の GC 空間や `0xFE` のスレッド空間、および未対応の型エンコーディングについても、不正バイナリと未対応機能を区別して `UnsupportedWasmFeatureException` で明示診断します。

### 3. `chicory-wasm` 依存の完全撤去と先行実装順序

Issue #328 の範囲でリポジトリ全体から Chicory 関連依存を完全に撤去します。

* `gradle/libs.versions.toml` からの `chicory` バージョンと `chicory-wasm` 定義の削除
* `aot-compiler/build.gradle.kts` からの `libs.chicory.wasm` 依存削除と `ChicoryWasmAdapter.kt` の撤去
* `benchmarks/build.gradle.kts` と `benchmarks/src/prepare/` からの `chicory-wasm` 参照削除
* `WasmIrTest` の隔離検査をリポジトリ全体での Chicory 依存ゼロ検査へ更新

`benchmarks/src/prepare/kotlin/wasm2kt/bench/` 配下の `Prepare.kt` と `PrepareAsync.kt` では、`chicory-wasm` の `Parser.parse` を呼んでいた箇所の直後にすでに `AotComponentCompiler.compile` を実行しています。そのため、`compiled.modules.values.sumOf { it.stats.definedFunctions }` を参照するように変更することで、追加依存も `core*.wasm` の二重パースも発生させずに関数数を取得できます。また、`WasmIrTest` の Chicory 残存検査は過去の移植経緯コメントや `CHANGELOG.md` や既存 ADR へ誤検知しないよう、対象を本番ソースコード、Gradle ビルドスクリプト、および `gradle/libs.versions.toml` 内の `com.dylibso.chicory` 参照に限定して検証します。

作業順序は Issue #328 を [ADR-0029](0029-core-wasm-simd128-and-relaxed-simd-aot-design.md) の Issue #352・#353・#345 より先に完了させる順序を採ります。これにより、SIMD128 の 236 命令と Relaxed SIMD の 20 命令を Chicory 固有型を経由せず仕様のバイナリオペコードから直接実装できます。

### 4. 適合性検証とテスト基準

自前パーサーの正確性と堅牢性は、既存のテスト基盤をそのまま用いて検証します。`CoreWasmConformanceTest` に含まれる WebAssembly 2.0 仕様のすべてのバイナリ `assert_malformed` テスト、バイナリ `assert_invalid` テスト、および全実行テストが、現行の `ChicoryWasmAdapter` 時代と同等以上の結果でスキップ増加なく通過することを必須条件とします。加えて、`WasmIrTest` にある全未対応機能診断テスト、絶対オフセットを含むゴールデンテスト、不正バイナリ耐性テスト、`CoreWasmFeatureScanner` との整合テスト、および CI 全 6 ジョブの通過を完了条件とします。

## 結果

### 得られるもの

リポジトリ全体から `com.dylibso.chicory` への依存がビルド時を含めて完全に消滅し、Issue #328 が完了します。`chicory-wasm` 1.7.5 が対応していない Relaxed SIMD の `0xFD 0x100` から `0x113` を含む任意の Core Wasm 3.0 命令空間を自前で直接復号できるようになり、Issue #345 のブロッカーが解消します。さらに、SIMD128 の 236 命令実装時に Chicory 向けの使い捨て変換コードを書く必要がなくなり、`RawWasmInspector` と `CoreWasmFeatureScanner` の重複ロジックも整理されます。

### 失うもの・制約

Core Wasm バイナリ形式の厳密な復号と不正バイナリ検査を本リポジトリ自身で保守する責任が生じます。LEB128 の境界、UTF-8 検証、自然アライメント検査、セクション長超過、および要素・データセグメントの多様なエンコーディング形式にバグがあると、不正バイナリの見逃しや正当バイナリの誤拒否につながる可能性があります。これらのリスクは公式適合テストの `assert_malformed` と `assert_invalid` 群、および境界ケース単体テストの維持によって継続的に抑止します。

### 今後必要になること

本 ADR と [ADR-0029](0029-core-wasm-simd128-and-relaxed-simd-aot-design.md) の承認後、最初に Issue #328 として `CoreWasmParser` の実装と `chicory-wasm` の完全撤去を行います。その後、同じパーサー基盤の上で [ADR-0029](0029-core-wasm-simd128-and-relaxed-simd-aot-design.md) に従い Issue #352、Issue #353、および Issue #345 を順に実装します。
