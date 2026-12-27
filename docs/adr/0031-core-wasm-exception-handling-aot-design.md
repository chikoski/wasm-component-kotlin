# 0031. Core Wasm 3.0 例外処理の AOT コンパイラとランタイム設計

* ステータス: 提案
* 日付: 2026-12-27
* 関連: [ADR-0007](0007-canonical-abi-validation.md)、[ADR-0023](0023-custom-wasm-compiler-and-static-jvm-backend.md)、[ADR-0027](0027-aot-only-recorded-oracle-and-self-hosted-decomposer.md)、[ADR-0029](0029-core-wasm-simd128-and-relaxed-simd-aot-design.md)、[ADR-0030](0030-self-contained-core-wasm-binary-parser.md)、Issue #327、Issue #341、Issue #346

## 背景

WebAssembly 3.0 では、タグセクション、タグのインポートおよびエクスポート、`exn` と `noexn` の抽象ヒープ型、`exnref` と `nullexnref` の参照型、ならびに `try_table`、`throw`、および `throw_ref` の制御命令からなる例外処理が標準化されました。[ADR-0030](0030-self-contained-core-wasm-binary-parser.md) によってバイナリパーサーは自前の `CoreWasmParser` へ置き換えられましたが、現在の `main` ブランチではタグ定義、タグのインポートおよびエクスポート、`exnref`、ならびに例外命令をすべて `UnsupportedWasmFeatureException` で拒否しています。また、`0x74` の `noexn` と `nullexnref` はパーサーに未登録のまま不正バイト扱いとなっています。

`decomposer/src/lib.rs` でも、`decompose_features()` が `WasmFeatures::EXCEPTIONS` を明示的に除外しています。`wasmtime-environ` 48.0.12 は `WasmFeatures::EXCEPTIONS` を有効にすると、合成コンポーネントの同期アダプター関数を `try_table` と `catch_all 0` の例外バリアで自動ラップして出力します。そのため、AOT コンパイラとランタイム側で `try_table` を含む例外処理基盤を実装しない限り、`decomposer` 側でも例外機能を有効化できません。

本リポジトリのランタイム層である `:runtime-api`、`:runtime-canonical`、`:runtime-aot`、および `:runtime-wasi` と生成バイトコードは、JVM 17 と Android API 26 の互換性を維持する制約があります。さらに、`java.lang.foreign`、`invokedynamic`、`condy`、およびリフレクションを使わず、R8 縮小後の DEX サイズ増分を抑える必要があります。例外処理の導入にあたっては、通常実行経路の性能劣化を避けつつ、JVM 検証器の例外ハンドラ制約、`IrMethodSplitter` による大規模メソッド分割、コンポーネント境界でのトラップ変換とインスタンスの poison、および公式 WebAssembly 3.0 適合テストの他提案依存との切り分けを実装前に確定させる必要があります。

本 ADR では次の 6 つの論点について設計判断を提案します。

* 実行時例外表現と送出・捕捉メカニズム
* タグ同一性管理と例外ペイロードのデータレイアウト
* 対象仕様範囲と型システムおよび `exnref`・`nullexnref` の扱い
* JVM バイトコード生成と `IrMethodSplitter` の分割メソッド対応
* `decomposer` での機能有効化とコンポーネント間タグ配線および境界トラップ化
* 公式適合テストスイート `conformance/core-wasm/` の組み込みと検証方針

## 検討した選択肢

### 1. 実行時例外表現と送出・捕捉メカニズム

* スタックトレース生成を抑止した専用 `RuntimeException` サブクラスと JVM の `TryCatchBlockNode` を使う案
* 全関数に戻り値状態コードとスピルバッファを導入して異常終了を明示伝播させる案
* 既存の `ComponentTrapException` を継承または兼用する案

第 1 の選択肢はスタックトレース採取を無効化した専用の非検査例外クラスを導入し、`throw` と `throw_ref` を JVM の `ATHROW`、`try_table` を JVM 例外テーブルの `TryCatchBlockNode` へ写像する案です。例外を送出しない通常経路に追加の分岐命令や戻り値変換が入らないため、既存の同期直接結合や `v128` 返却の呼び出し規約をそのまま維持できます。また、例外インスタンス自体をそのまま `exnref` の実行時値として共用できるため、`catch_ref` や `throw_ref` で追加のラッパー生成が不要です。短所として、例外を実際に送出する経路では JVM および Android ART の例外テーブル探索とスタックアンワインドのコストが発生し、`throw` ごとに例外オブジェクトのヒープ確保が必要になります。また、JVM 例外ハンドラ突入時にオペランドスタックが消去されるため、生存スタック値の退避と復元をコンパイラで制御する必要があります。

第 2 の選択肢はすべてのコア関数に例外発生フラグや戻り値状態コードを持たせ、各 `call` および `call_indirect` の直後に分岐検査を挿入して例外を伝播させる案です。ART の例外ディスパッチ機構を使わずに済む点が長所です。しかし、すべての単一値返却関数の JVM シグネチャと戻り値規約が崩れ、呼び出しのたびに条件分岐が増えて通常経路の速度とバイトコードサイズが悪化します。さらに、`IrMethodSplitter` によるメソッド分割頻度が増え、R8 縮小後の DEX サイズも膨らみます。

第 3 の選択肢は既存の `ComponentTrapException` を継承または兼用する案です。新たな例外階層を増やさずに済みます。しかし、WebAssembly 3.0 仕様では `unreachable`、ゼロ除算、範囲外メモリアクセス、スタック枯渇などのトラップは `try_table` の `catch_all` で捕捉してはなりません。また、`AsyncAbi` は `IllegalStateException` のサブクラス判定でホスト値エラーとトラップを振り分けています。`ComponentTrapException` は `IllegalStateException` を継承しているため、Wasm 例外を同一階層に置くと捕捉境界とエラー分類が混線します。

### 2. 例外ペイロードのデータレイアウト

* 数値と `v128` 用の `LongArray?` と参照型用の `Array<Any?>?` の 2 配列で保持する案
* 単一の `Array<Any?>` にすべてのペイロード値をボックス化して保持する案
* タグの型シグネチャごとに専用の例外サブクラスをバイトコード生成する案

第 1 の選択肢は例外インスタンスに `WasmTag` 参照に加えて、数値および `v128` 用の `LongArray?` と参照型用の `Array<Any?>?` を保持させる案です。ペイロードを持たないタグでは両配列を `null` として追加の配列確保をゼロにできます。`i32`、`i64`、`f32`、`f64`、および `v128` はプリミティブのビット列のまま `LongArray` に格納するため、`Integer`、`Long`、および `V128Result` のボックス化が発生しません。さらに、`Float.floatToRawIntBits` と `Double.doubleToRawLongBits` を用いることで、シグナリング NaN のペイロードビットまで劣化なく保存できます。クラス数も単一の `WasmException` のみで完結し、クロスモジュールでタグを共有する場合も追加のブリッジ型が不要です。短所として、1 個以上のペイロードを持つ例外では最大 2 本の小配列が確保されます。

第 2 の選択肢は単一の `Array<Any?>` に全ペイロードを格納する案です。実装は単純ですが、数値ペイロードや `v128` の送出ごとにボックス化オブジェクトの確保が増え、浮動小数点の生 NaN ビット保存でも追加の配慮が必要になります。

第 3 の選択肢はタグ型ごとに専用の `WasmException` サブクラスを生成する案です。配列確保を避けられますが、クラス数と DEX メソッド数が増え、複数モジュール間で同じタグをインポート・エクスポートする際の型共有設計が複雑になります。

### 3. `try_table` と `IrMethodSplitter` の整合方式

* `try_table` を含む関数が分割対象になった場合に `LocalFrameLayout` を強制有効化して例外経由の書き込みもフレーム配列へ割り当て、外側向き catch 分岐を既存の `ExternalExitSpec` へ統合する案
* `try_table` を含む関数を `IrMethodSplitter` の分割対象から除外する案
* 非フレームモードのままアウトライン化ヘルパー全体を `try-finally` で囲んでスピルへ書き戻す案

第 1 の選択肢は関数内に 1 つでも `TryTable` 命令を含む関数が分割対象になったとき、ローカル変数数にかかわらず既存の `LocalFrameLayout` を強制有効化する案です。現行の `IrMethodSplitter` はローカル変数が 64 個以下の場合に JVM ローカルスロットへコピーして正常終了時にスピルへ書き戻します。また、`LocalFrameLayout.build` も境界をまたぐ `liveIn` と `liveOut` の集合に含まれる変数のみをフレーム配列化します。この状態では、`try_table` 内部のアウトライン化ヘルパーで `local.set` 後に例外が送出されると、書き戻し前にアンワインドが起きてローカル変数の更新が失われます。`LocalFrameLayout` を強制した上で、囲み `try_table` の catch ターゲットで生存する書き込みを `liveOut` と `crossBoundary` へ含めれば、境界をまたぐ変数がフレーム配列上でインプレース更新され、任意の深さからの例外アンワインドでも更新値が保たれます。さらに、ヘルパー内部の `try_table` から外側ブロックへ向かう catch 遷移も、既存の `ExternalExitSpec` と `exitCode` 伝播プロトコルへ統合できます。短所として、巨大かつ `try_table` を含む関数に限りローカル数 64 個以下でもフレーム配列の確保が発生します。

第 2 の選択肢は `try_table` を含む関数を分割対象から除外する案です。実装は簡単ですが、LLVM や Emscripten が出力する大きな関数に `try_table` が含まれると HotSpot の 8,000 バイト制限や ART の 16,383 DEX コードユニット上限を超過して検証または実行に失敗します。

第 3 の選択肢は非フレームモードのまま全ヘルパーに `try-finally` を生成し、例外送出時にも `AotSpillFrame` へ書き戻す案です。例外ハンドラ数とバイトコードサイズが増大し、呼び出し元でも例外ごとに `AotSpillFrame` から全変数を復元する複雑な経路が必要になります。

### 4. コンポーネント境界における未捕捉 Wasm 例外の扱い

* `:runtime-canonical` に軽量な抽象基底 `WasmCoreException` を配置し、`ComponentGuard.mapBuiltinTrap` で一元的に `ComponentTrapException` へ変換して poison する案
* `:runtime-aot` の各呼び出し入口に個別の `mapExternalTrap` コールバックを渡し続ける案
* 未捕捉の `WasmException` をそのままホスト Kotlin 呼び出し元へ送出する案

第 1 の選択肢は `:runtime-canonical` に `RuntimeException` を直接継承する軽量な抽象基底クラス `WasmCoreException` を置き、`:runtime-aot` の `WasmException` がこれを継承する案です。`:runtime-canonical` は `:runtime-aot` へ依存していないため、この階層分離によりモジュール依存方向を維持したまま、`ComponentGuard.mapBuiltinTrap` の 1 箇所で未捕捉 Wasm 例外を `ComponentTrapException` へ変換できます。これにより、Phase 2 同期直接結合の `AotComponentRuntime`、Phase 1 の `AotComponentBackend`、`AotTrapSupport`、`AotMappedImportBridge`、および非同期実行の `AsyncAbi` の全経路で漏れなくトラップ化とインスタンス poison が成立します。

第 2 の選択肢は `AotComponentRuntime`、`AotComponentBackend`、`AotTrapSupport`、および `AotAsyncHost` の各呼び出し元で個別に `mapExternalTrap` を渡す案です。呼び出し経路が増えるたびに変換漏れのリスクが残ります。

第 3 の選択肢は未捕捉 `WasmException` をホストへそのまま漏洩させる案です。WebAssembly Component Model 仕様ではコンポーネント境界を越える未捕捉コア例外はトラップ扱いであり、[ADR-0007](0007-canonical-abi-validation.md) のトラップ契約にも反するため採用しません。

## 決定

全 6 論点について次のとおり決定します。

### 1. 実行時例外階層と送出・捕捉の設計

`:runtime-canonical` に `@InternalWasm2KtApi abstract class WasmCoreException : RuntimeException(null, null, false, false)` を追加し、`override fun fillInStackTrace(): Throwable = this` を実装します。`RuntimeException` の 4 引数コンストラクタと `Throwable.fillInStackTrace` は Android API 26 の `animalsniffer` シグネチャに含まれているため、JVM 17 と Android API 26 互換の制約を満たしつつ、スタックトレース採取と配列確保のコストを抑止します。

`:runtime-aot` に `@InternalWasm2KtApi class WasmException` を定義し、`WasmCoreException` を継承させます。`WasmException` は `IllegalStateException` を継承しないため、`ComponentTrapException`、`ArithmeticException`、`StackOverflowError`、`AbandonedThreadError`、および `HostImportException` と JVM 型階層上で分離されます。これにより、`try_table` の `TryCatchBlockNode` が `WasmException` のみを捕捉し、Wasm トラップや非同期ランタイムの制御エラーを誤って捕捉しない仕様を構造的に保証します。あわせて、`AsyncAbi` が行う `IllegalStateException` 系のホスト値エラー分類にも誤って巻き込まれません。

`WasmException` は生成後に内容を変更しない不変オブジェクトとして扱い、そのまま `exnref` の実行時値として共用します。`throw` 命令は毎回新しい `WasmException` インスタンスを生成して `ATHROW` で送出します。`throw_ref` 命令はオペランドが `null` の場合に `AotTrapSupport.trap` で `ComponentTrapException` を送出し、非 `null` の場合はその `WasmException` インスタンスをそのまま `ATHROW` で再送出します。`WasmException` は不変でありスタックトレースも書き換えないため、同一の `exnref` を複数回 `throw_ref` で再送出する仕様ケースも安全に動作します。

### 2. タグ同一性管理とペイロードレイアウト

`:runtime-aot` に `@InternalWasm2KtApi class WasmTag(@JvmField val signature: String)` を追加します。`WasmTag` は `equals` と `hashCode` をオーバーライドせず、JVM オブジェクト参照同一性によってタグの同一性を判定します。これにより、WebAssembly 3.0 仕様が求めるタグの生成的一意性を満たします。同じモジュールを 2 回インスタンス化すると各 `CoreNInstance` のコンストラクタで別個の `WasmTag` インスタンスが生成されるため、一方のインスタンスが送出した例外を他方の独自タグでは捕捉しません。逆に、モジュール間でインポート・エクスポートまたはエイリアスされたタグは同一の `WasmTag` 参照を共有するため、`IF_ACMPNE` の 1 命令で同一タグとして一致します。

`WasmTag.signature` にはタグの関数型から得られる `IrFuncType.compactSignature` を格納します。タグの関数型は仕様どおり戻り値リストが空であることをパーサーで検証します。`CoreWasmConformanceTest` のような動的リンク経路では、`importedTag.signature == expectedSignature` によってタグ型の不一致を検出し、不一致時は `LinkageException` を送出して `assert_unlinkable` 契約を満たします。なお、Issue #344 で扱う Wasm GC の再帰型グループ `rec` やサブタイプ宣言 `sub` に基づくタグ型同値性は、GC 型正規化基盤の導入時に `WasmTag` の型識別子を拡張して対応します。

`WasmException` は次の 3 つの `@JvmField` を持ちます。

* `val tag: WasmTag`
* `val nums: LongArray?`
* `val refs: Array<Any?>?`

ペイロードの格納位置はタグのパラメータ型リストからコンパイル時に静的に決定します。`i32` は符号拡張または下位 32 ビットの `Long` として 1 要素、`i64` はそのまま 1 要素、`f32` は `Float.floatToRawIntBits` 経由の 1 要素、`f64` は `Double.doubleToRawLongBits` 経由の 1 要素、`v128` は下位 `lo` と上位 `hi` の連続 2 要素を `nums` へ格納します。`funcref`、`externref`、`exnref`、および `nullexnref` はそのまま `refs` へ格納します。数値要素数が 0 の場合は `nums` を `null`、参照要素数が 0 の場合は `refs` を `null` とし、空ペイロードのタグでは配列を一切確保しません。捕捉側では同じタグ型から静的に定まるインデックスで逆変換し、`f32` は `Float.intBitsToFloat`、`f64` は `Double.longBitsToDouble` で復元するため、シグナリング NaN の生ビット列もそのまま保存されます。

### 3. 対象仕様範囲と型システムおよび `exnref`・`nullexnref` の拡張

本 ADR の実装対象は WebAssembly 3.0 標準の例外処理仕様とします。

* タグセクション `id = 13` およびタグのインポート・エクスポート種別 `0x04`
* `name` カスタムセクションのタグ名サブセクション `11`
* 抽象ヒープ型 `exn` である `0x69` と `noexn` である `0x74`
* 参照型 `exnref` である `0x69` および `0x63 0x69` と `nullexnref` である `0x74` および `0x63 0x74`
* 制御命令 `try_table` である `0x1F`、`throw` である `0x08`、および `throw_ref` である `0x0A`

一方、非標準の旧例外処理提案の 5 命令である `try` `0x06`、`catch` `0x07`、`rethrow` `0x09`、`delegate` `0x18`、および `catch_all` `0x19` は WebAssembly 3.0 の対象外とし、`CoreWasmParser` で引き続き `UnsupportedWasmFeatureException` により明示拒否します。非 null 参照型 `0x64` である `(ref exn)` と `(ref noexn)` は Issue #343 の非 null 参照型とローカル初期化解析の範囲、また `ref.test`、`ref.cast`、および `rec`・`sub` は Issue #344 の Wasm GC の範囲として境界を明確に分離します。

`CoreWasmParser` では、タグセクションの復号と検証、タグ属性バイト `0x00` 以外の拒否、タグ関数型の非空戻り値拒否、およびタグインデックス空間の管理を実装します。重複エクスポート名の検証は既存の `seenNames` 検査がタグ種別 `0x04` へそのまま適用されます。`0x74` はこれまで不正バイト扱いでしたが、`readValType`、`readHeapType`、および `readRefType` に `noexn`、`nullexnref`、および `exnref` を追加します。さらに、`CoreWasmParser` の型適合検査へサブタイピング判定 `isAssignableTo(actual, expected)` を導入し、`NULLEXNREF` が `EXNREF` へ適合する仕様規則を次の各検査箇所へ一貫適用します。

* オペランドポップ、関数返却、分岐、および定数式の型検査
* `parseElementSection` の要素型、`table.init`、および `table.copy` のテーブル要素型照合
* `else` なし `if` における `params` と `results` の要素ごと照合
* `try_table` の各 catch 節が積む値型からターゲットラベル型への要素ごと照合

`ref.is_null` は `EXNREF` と `NULLEXNREF` を許可し、無型 `select` である `0x1B` は他の参照型と同様に両型を拒否し、型付き `select` である `0x1C` で許可します。

`IrValType` と `WasmValKind` には `EXNREF` と `NULLEXNREF` を追加します。型識別コードは既存コード `'I'`・`'J'`・`'F'`・`'D'`・`'X'`・`'R'`・`'E'`・`'V'` や大小文字非依存ファイルシステム上のクラス名衝突を避けるため、`EXNREF` に `'N'`、`NULLEXNREF` に `'Z'` を割り当てます。JVM 上の実行時型記述子は双方とも `Lwasm2kt/runtime/aot/WasmException;` とし、`null` で `ref.null exn` および `ref.null noexn` を表現します。

コンパイラおよびランタイム全体で参照型の安全規約と JVM 型検査を一貫させるため、`AotNames.isRef` に `EXNREF` と `NULLEXNREF` を含めた上で、既存の型分岐箇所を次のとおり更新します。

* 参照型を含む多値返却タプル `Result_*` の再利用キャッシュ無効化と `AotModuleClassEmitter.SpillCounts` の参照スロット集計
* `WasmBytecodeEmitter` の `emitSpillLoadToStack` と `emitBatchSpillLoadsToLocals` での `EXNREF`・`NULLEXNREF` 分岐、`CHECKCAST`、およびロード後の `null` クリア
* `Object[]` から取り出す全経路における `CHECKCAST wasm2kt/runtime/aot/WasmException`
* `AotModuleClassEmitter.emitInvokeRaw` の対象フィルタからの `EXNREF`・`NULLEXNREF` 除外

`EXNREF` と `NULLEXNREF` の JVM 型記述子は `Ljava/lang/Object;` ではなく `Lwasm2kt/runtime/aot/WasmException;` です。そのため、`Object[]` から値を取り出す `WasmBytecodeEmitter` のフレーム配列 `LocalGet` と `WasmException.refs` からのペイロード展開、`AotModuleClassEmitter` の `emitUnboxFromObject` と `emitLoadSpillForBoxing`、および `AotPlanSupport` のスピル復元では必ず `CHECKCAST wasm2kt/runtime/aot/WasmException` を出力します。また、`AotModuleClassEmitter.emitInvokeRaw` は現状 `V128` のみを除外しているため、`EXNREF` と `NULLEXNREF` を含む関数も同様に除外します。

テーブルは既存の `WasmTable` を共用して `typealias ExnTable = WasmTable<WasmException>` と `AotOps.tableGetExnRef` を追加し、`WasmBytecodeEmitter` の `table.get` に `EXNREF` と `NULLEXNREF` 向けの分岐を加えます。共有可変グローバルには `WasmGlobals.kt` へ `ExnRefGlobal(@JvmField var value: WasmException?)` と `AotOps.setExnRefGlobal` を追加します。クロスモジュール `call_indirect` の `Object[]` 境界である `CoreModuleInstance.invokeIndirect` と `AotDispatchSupport` では `WasmException?` をそのまま受け渡し、`LongArray` 境界である `AotDispatchSupport` の `LongArray` 経路と `AotComponentBackend.invokeCoreViaIndirect` では `'N'` と `'Z'` を認識した上で未対応エラーとして明示拒否します。

### 4. JVM バイトコード生成と `IrMethodSplitter` の対応

`WasmIr` と `WasmOp` には `IrBlockKind.TRY_TABLE`、`IrTag`、`IrImport.Tag`、`IrExportKind.TAG`、`IrCatchClause`、および `WasmOp.TryTable`・`WasmOp.Throw`・`WasmOp.ThrowRef` を追加し、`WasmIrDump` の網羅分岐も追従させます。`IrCatchClause` は仕様の 4 種別である `Catch`、`CatchRef`、`CatchAll`、および `CatchAllRef` と、対象タグインデックスおよび解決済み分岐ターゲット `IrBranchTarget` を保持します。WebAssembly 3.0 仕様に従い、`try_table` の catch 節におけるラベル深さ `0` は `try_table` 自身ではなく直外側のブロックを指す一方、本体内部の `br 0` は `try_table` 自身の末尾を指すように、パーサー段階でフレームスタック解決を区別します。

`WasmBytecodeEmitter` における `TryTableNode` のコード生成では JVM 検証器の例外ハンドラ制約および `ClassWriter.COMPUTE_FRAMES` と整合する次の展開手順を採ります。

* ハンドラ生成要否の共通判定
* 突入前の生存スタックプレフィックス退避と再ロード
* 本体出力と内側優先の `TryCatchBlockNode` 登録
* 共有ディスパッチハンドラでの宣言順照合、ターゲット到達性更新、およびスタック復元
* 補助解析パスの追従

第 1 に、`IrMethodSplitter` と `WasmBytecodeEmitter` で「例外ハンドラを生成するか否か」の判定条件を共通化します。catch 節が 0 件の場合、または `try_table` 本体に実 JVM 命令が存在しない空ボディの場合は、スプリッタとエミッタの双方で catch 遷移が発生しないものとして扱います。この場合、エミッタは `TryCatchBlockNode` だけでなく `handlerLabel` とハンドラ本体も一切出力しません。`emitLineNumbers = true` の場合に挿入される `LabelNode` や `LineNumberNode` で誤判定しないよう、エミッタ側の最終確認でも `insn.opcode >= 0` の実命令有無で空範囲を判定します。これにより、到達不能なデッドハンドラによる `COMPUTE_FRAMES` および `CheckClassAdapter.verify` 失敗を防ぎます。

第 2 に、ハンドラを生成する `TryTableNode` では内部ターゲットのうち最大の `unwindHeight` である `maxCatchUnwind` を求めます。分割ヘルパー内では外部ターゲットは `externalExitLabels` へ catch 値のみを積んで遷移しプレフィックスを復元しないため、`maxCatchUnwind` は内部ターゲットのみから算出し、ヘルパー基底高さ `helperEntryHeight` 以上にクランプします。保存範囲 `[helperEntryHeight, maxCatchUnwind)` が空であれば追加命令を出力しません。保存対象が存在する場合、JVM バイトコードにはスタック深部の読み取り命令がありません。そのため、`try_table` 突入前に上層 `[maxCatchUnwind, stackBefore.size)` を一時スクラッチローカルへポップし、続けて下層 `[helperEntryHeight, maxCatchUnwind)` を `withScratchScope` で `try_table` 終了まで予約した `prefixSlots` へストアします。最後に下層と上層を順にスタックへ再ロードしてから `tryStart` を開始します。

第 3 に、開始ラベル `tryStart` と本体終了ラベル `tryEnd` で本体を囲み、通常終了時は `GOTO endLabel` で catch ハンドラ群を飛び越します。本体内部に入れ子の `try_table` がある場合は本体の再帰出力が先に完了するため、その後に外側の `TryCatchBlockNode(tryStart, tryEnd, handlerLabel, "wasm2kt/runtime/aot/WasmException")` を `MethodNode.tryCatchBlocks` へ追加することで、JVM 例外テーブル上で常に内側のハンドラが外側より優先されます。

第 4 に、`handlerLabel` ではスタック頂上の `WasmException` を一時ローカルスロットへ退避した上で、catch 節を宣言順に評価します。`Catch` と `CatchRef` では `exn.tag` と `inst.tag_N` を `IF_ACMPNE` で比較します。一致した場合は、内部ターゲットであれば `[helperEntryHeight, target.unwindHeight)` の保存済みプレフィックスを `prefixSlots` から再ロードし、`exn.nums` と `exn.refs` からパラメータ型順にペイロードを展開します。`CatchRef` では続けて退避済み `WasmException` を積み、対象ラベルへ分岐します。`CatchAll` と `CatchAllRef` では無条件に内部ターゲットのプレフィックスを再ロードし、`CatchAllRef` なら `WasmException` を積んで対象ラベルへ分岐します。`CatchAll` または `CatchAllRef` に到達した以降の catch 節は到達不能として出力を打ち切ります。すべての catch 節に一致しなかった場合は、退避済み `WasmException` を再ロードして `ATHROW` で再送出します。分岐先が関数ブロック `0` であれば `emitMethodReturnFromTop`、`LOOP` であれば `entryLabel`、通常ブロックであれば `targetState.endReachable = true` を設定した上で `endLabel`、分割ヘルパー外であれば `externalExitLabels` へそれぞれ遷移します。

第 5 に、`WasmBytecodeEmitter.findHoistableMemories` の走査対象に `TryTableNode` を追加し、`try_table` 内部での `call` や `memory.grow` を見落とさないようにします。

`IrMethodSplitter` では、分割境界と `try_table` の相互作用に対して次の 5 点を実装します。

* `TryTable` を 1 つでも含む関数が分割対象になった場合の `LocalFrameLayout` 強制有効化
* 例外送出し得るスライスにおける囲み catch ターゲット経由の `liveOut` 合流と `crossBoundary` 拡張
* ヘルパー内部の `TryTableNode` が持つ外側向き catch ターゲットの `ExternalExitSpec` 登録
* `computeReachability` と `computeLiveness` への `try_table` 終端および暗黙の例外制御辺の反映
* `TryTable`、`Throw`、および `ThrowRef` のバイトコード見積もりサイズ追加

`IrMethodSplitter` の現行 `LocalFrameLayout.build` は `crossBoundary` に含まれるローカル変数のみをフレーム配列化します。また、`evaluateSlice` の現行 `liveOut` 計算は通常終了先と明示的 `externalTargetsByBlock` のみを参照します。そのため、`try_table` 内部のアウトライン化ヘルパーで `local.set` の直後に `throw` や例外送出し得る呼び出しを実行すると、通常終了が到達不能である場合や catch 側のみで生存する変数が `liveOut` と `crossBoundary` から漏れ、例外アンワインド時に更新が消失します。これを防ぐため、`evaluateSlice` へ囲んでいるアクティブな `TryTableNode` の catch ターゲット集合を引き回し、スライスが例外送出し得る命令を含む場合は各 catch ターゲットの `ctx.liveTargets[targetId] ∩ accWrites` を `liveOut` へ合流させます。あわせて、`TryTable` を含む分割関数では `LocalFrameLayout` を強制有効化した上で、全ヘルパーの `liveInSet`・`liveOutSet` に加えて `writes` を `crossBoundary` へ含めることで、`OutlinedCallNode.writes` の伝播とフレーム配列化の双方から取りこぼしを防ぎます。

ヘルパー内部の `try_table` から外側ブロックへ抜ける catch 節は、スタック下層を消費せずに catch 値を生成して抜ける `BranchRef` として `externalBranches` へ登録し、既存の `exitCode` と `AotSpillFrame` 伝播経路を共用します。`computeReachability` ではハンドラを生成する到達可能な `TryTableNode` の非ループ catch ターゲットを `targetedBlocks` に加え、`Throw` と `ThrowRef` の後続を到達不能とします。分割前の `computeLiveness` では `try_table` 自身の末尾ブロックへの `br` に備えて `targetLive[tryTableBlockId]` を記録した上で、`try_table` 内部の `Throw`、`ThrowRef`、`Call`、および `CallIndirect` の `liveBefore` に対し、囲んでいるすべてのアクティブな `TryTableNode` の catch ターゲットの生存変数集合を合流させます。

### 5. `decomposer` 有効化、コンポーネント間タグ配線、および境界トラップ化

`decomposer/src/lib.rs` の調査により、`entity_kind` はすでに `EntityType::Tag(_) => "tag"` を出力し、`core_export` も `EntityIndex::Tag` を既存の `export` 参照としてシリアライズできることを確認しています。したがって、`plan.json` のスキーマ変更および `PLAN_VERSION = 6` の引き上げは不要です。

一方、`wasmtime-environ` 48.0.12 は `WasmFeatures::EXCEPTIONS` が有効になると、sync-to-sync の融合アダプター関数に対して `try_table` と `catch_all 0` および `Trap::UncaughtException` を呼ぶ例外バリアを自動挿入します。そのため、実装ではまず `:runtime-canonical`、`:runtime-aot`、`:aot-compiler`、および `:tooling` で例外処理とタグ配線を完成させ、その後に `decomposer/src/lib.rs` の `core_wasm_features()` へ `WasmFeatures::EXCEPTIONS` を追加し、`decompose_features()` の `.difference(WasmFeatures::EXCEPTIONS)` を解除します。有効化と同時に `wasm3_feature_flags_match_implemented_subset` と `unimplemented_wasm3_features_are_rejected_by_decomposer` を更新し、`decomposer/build-wasm.sh` と `decomposer/regenerate-fixtures.sh` を実行して `decomposer/dist/` と `fixtures/decomposed/` を再生成します。

コンポーネント内の複数コアモジュール間でのタグ共有に対応するため、`CompiledExport.Tag` を `AotModel.kt` へ追加し、`AotModuleClassEmitter` の `CoreNInstance` へ `public final WasmTag tag_N` フィールドとコンストラクタ引数・初期化コードを生成します。`AotPlanSupport.kt` では `ModuleExportIndex.tags` と `tagExport` を追加し、`emitInstantiateCore` の引数生成順序を `AotModuleClassEmitter.emitConstructors` と一致させて `kind == "tag"` のインポートを接続します。`AotComponentCodegen` と `DirectAotComponentEmitter` はコアインスタンス化を `AotPlanSupport` へ委譲しているため、Phase 1、Phase 2、および Async のすべてのコンポーネント配線が一括で追従します。なお、Component Model の WIT インターフェース境界にはタグ型や `exnref` 型が存在しないため、公開 Kotlin DSL API や `WitToKotlinPoetConverter` に変更は発生しません。

未捕捉 Wasm 例外のコンポーネント境界処理として、`ComponentGuard.mapBuiltinTrap` に `is WasmCoreException -> ComponentTrapException("wasm trap: uncaught exception", e)` を追加します。これにより、同期の `DirectCanonicalAbi` 経路、`AotComponentBackend` 経路、および非同期の `AsyncAbi` 経路のすべてで、コンポーネント境界へ抜けた未捕捉 Wasm 例外が `ComponentTrapException` へ変換され、コンポーネントインスタンスが poison されます。

### 6. 公式適合テストスイートの組み込みと検証計画

公式 WebAssembly 3.0 テストスイート `conformance/core-wasm/` の `skip.txt` には、現在 Issue #341 に関連するエントリが単独項目 20 件と他提案との複合項目 4 件の計 24 件あります。これらのテスト実体を精査した結果を踏まえ、次のように組み込みと帰属整理を行います。

* `exceptions/throw.wast` の全件通過とスキップ解除
* `exceptions/throw_ref.wast` の全件通過とスキップ解除
* `imports.wast` のタグ関連 17 行および `linking.wast:686` のスキップ解除
* `exceptions/try_table.wast` と `exceptions/tag.wast` のディレクトリ一括スキップ廃止と他提案依存箇所の行単位スキップ化
* `exceptions/try_table.wast` 第 2 モジュールから `return_call` 2 関数を除いた純粋例外処理 42 ケースの独自 `.wast` 追加
* `exceptions/cast.wast`、および既存複合エントリの残存要因の `#343`・`#344` への帰属明確化

`exceptions/try_table.wast` では、先頭モジュール `"test"` に続く第 2 モジュールである行 10 から 363 の内部に Issue #340 の `return_call` と `return_call_indirect` が含まれ、後半の行 511 から 586 のモジュールに Issue #343 の型付き参照 `(ref $t)` と非 null 参照 `(ref exn)` が含まれます。現行の `CoreWasmConformanceTest` は第 2 モジュールが未対応命令で失敗すると後続の行 365 から 431 の 44 件のアサーションをまとめてスキップするため、Issue #340 完了前はこの第 2 モジュールと 44 件が公式ファイル上はスキップとなります。そこで、`extended_const_defined_globals.wast` の前例に倣い、第 2 モジュールから `return_call` 系 2 関数のみを除いた純粋例外処理 42 ケースを独自 `.wast` テストとして `integration-tests` へ追加し、Issue #341 完了時点で全件実行して通過させます。公式ファイル側の `exceptions/try_table.wast` はディレクトリ一括の `exceptions/` スキップを廃止し、第 2 モジュール以降の純粋モジュール群を通過させつつ、`#340` 依存の行 10 と行 365 から 431 および `#343` 依存の行 511 から 586 のみを行単位スキップへ縮小します。

`exceptions/tag.wast` は前半が純粋なタグ宣言とインポート・エクスポート検証である一方、後半が Issue #344 の `rec` と `sub` を使用するため、後半のみを `#344` の行単位スキップへ縮小します。`exceptions/cast.wast` は `ref.test` と `ref.cast` に依存するため Issue #344 の範囲とします。また、`instance.wast`、`linking.wast` の行 632・642・656、および `ref_null.wast` は型付きテーブル初期化子や GC 抽象ヒープ型を同時に含むため、残存要因を `#343` と `#344` として維持します。なお、`linking.wast:686` は先行する行 632・642・656 が `#343` でスキップ継続となるため、未登録モジュール由来の `LinkageException` による通過となります。タグ型不一致のリンク検証の実効性は `imports.wast` と独自単体テストで担保します。

あわせて、`CoreWasmConformanceTest.kt` に次の 3 機能を追加します。

* `assert_exception` コマンドの実行と `WasmException` 厳密照合
* `exnref` と `nullexnref` の値パース、結果照合、およびスピル梱包・展開
* `ExportedItem.Tag` のエクスポート登録と `resolveImportedTags` による型一致リンク検証

既存の `assert_uninstantiable` は `start` 関数のトラップ検証用途であるため、`WasmException` を無条件に許容して検査を緩めることは行いません。`start` 関数が未捕捉 `WasmException` を送出するケースは独自テストで明示的に検証します。

さらに、公式 `spec/exceptions/` には含まれていない境界ケースを補うため、次の独自単体・統合テストを追加します。

* `v128` ペイロードとシグナリング NaN を含む `throw`・`catch`・`catch_ref` の往復検証
* `ref.null exn` および `ref.null noexn` に対する `throw_ref` のトラップ送出と `catch_all` 非捕捉
* `start` 関数からの未捕捉 `WasmException` 送出および `imports.wast` 以外のタグ型不一致リンク検証
* `try_table` 開始時にスタック下層へ `i32`、`i64`、`f32`、`f64`、`v128`、`funcref`、`exnref` が積まれた状態での捕捉とスタック復元
* `IrMethodSplitter` で強制分割した関数における `LocalFrameLayout` 強制、例外送出前 `local.set` の保持、およびヘルパー内 `try_table` から外側ブロックへの catch 分岐
* 同期 Phase 2、同期 Phase 1、および非同期コンポーネント境界での未捕捉 Wasm 例外の `ComponentTrapException` 変換と poison、ならびに合成コンポーネント融合アダプターの `try_table` バリア動作
* `animalsnifferMain` による Android API 26 互換検査および Android Release ビルドにおける融合アダプターを含まない非例外コンポーネントからの `WasmTag`・`WasmException` R8 除去確認

なお、記録型オラクルである `oracle/` では、Wasmtime 48 の `Config::wasm_exceptions` が `gc` Cargo feature の配下に置かれており、現在の `oracle/Cargo.toml` では未有効です。本課題の適合性検証は公式 WebAssembly 3.0 テストスイートと統合テストで完結させ、`oracle/` への例外シナリオ追加が必要になった段階で `oracle/Cargo.toml` の feature 構成を別途検討します。

## 結果

### 得られるもの

WebAssembly 3.0 標準の例外処理であるタグセクション、タグのインポート・エクスポート、`exnref` と `nullexnref`、および `try_table`・`throw`・`throw_ref` が純 JVM 17 と Android API 26 互換の範囲で動作します。例外を送出しない通常経路への分岐命令や戻り値変換を追加せず、既存の同期直接結合や `v128` 返却規約を維持できます。スタックトレース採取の抑止と `LongArray?`・`Array<Any?>?` レイアウトにより、Android ART 上での例外生成コストとプリミティブのボックス化を抑えつつ、浮動小数点 NaN ビット保存と `throw_ref` の再送出安全性を確保できます。さらに、`decomposer` で `WasmFeatures::EXCEPTIONS` を有効化しても `plan.json` のバージョン互換性を維持でき、合成コンポーネントの融合アダプターが出力する `try_table` 例外バリアもそのままコンパイル・実行可能になります。融合アダプターを含まない非例外コンポーネントでは、R8 が `WasmTag` と `WasmException` を DEX から除去できます。

### 失うもの・制約

例外を実際に送出する経路では、JVM および Android ART の例外ディスパッチとスタックアンワインドのコスト、ならびに `throw` ごとの `WasmException` オブジェクト確保が発生します。そのため、例外を通常のループ制御や高頻度分岐に用いるワークロードでは、状態コード方式に比べて性能上の不利が生じます。`try_table` を含む巨大な関数が `IrMethodSplitter` で分割される場合は、ローカル変数が 64 個以下であっても `LocalFrameLayout` が強制有効化されるため、分割関数の呼び出し冒頭でフレーム配列確保のコストが加わります。

また、`decomposer` で `WasmFeatures::EXCEPTIONS` を有効化した後は、sync-to-sync 融合アダプターを含む合成コンポーネントに対して `wasmtime-environ` が `try_table` 例外バリアを自動挿入するため、その種の合成コンポーネントでは `WasmException` への参照が DEX に残ります。公式 `conformance/core-wasm/` では、`exceptions/try_table.wast` の第 2 モジュールと 44 件のアサーションが Issue #340 の `return_call` に、同ファイル後半が Issue #343 の非 null 参照型に、`exceptions/tag.wast` 後半と `exceptions/cast.wast` が Issue #344 の Wasm GC に依存しています。第 2 モジュールの純粋例外処理 42 ケースは独自 `.wast` で補完検証しますが、公式ファイル上での全件通過は各後続 Issue の完了を待つ必要があります。非標準の旧例外命令 5 種は仕様対象外として引き続きビルド時エラーになります。

### 今後必要になること

本 ADR の承認後、Issue #341 の実装を次の順序で進めます。

* `:runtime-canonical` への `WasmCoreException` 追加と `ComponentGuard.mapBuiltinTrap` 更新、および `:runtime-aot` への `WasmTag`・`WasmException`・`ExnTable`・`ExnRefGlobal`・`AotOps`・`AotDispatchSupport`・`AotComponentBackend` 更新
* `:aot-compiler` の `WasmIr`・`WasmOp`・`WasmIrDump`・`CoreWasmParser` へのタグセクション、`exnref`・`nullexnref`、サブタイピング検査、および `try_table`・`throw`・`throw_ref` 追加
* `AotModel`・`AotModuleClassEmitter`・`WasmBytecodeEmitter`・`IrMethodSplitter`・`AotPlanSupport` へのコード生成、分割、およびタグ配線対応
* `CoreWasmConformanceTest` の拡張、`conformance/core-wasm/skip.txt` の整理、および補完 `.wast`・独自境界テスト追加
* `decomposer/src/lib.rs` での `WasmFeatures::EXCEPTIONS` 有効化と `decomposer/dist/`・`fixtures/decomposed/` 再生成、および CI 全 6 ジョブ検証
