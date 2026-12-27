# 0032. Core Wasm 3.0 末尾呼び出し命令の AOT コンパイラとランタイム設計

* ステータス: 承認
* 日付: 2026-12-27
* 関連: [ADR-0023](0023-custom-wasm-compiler-and-static-jvm-backend.md)、[ADR-0027](0027-aot-only-recorded-oracle-and-self-hosted-decomposer.md)、[ADR-0029](0029-core-wasm-simd128-and-relaxed-simd-aot-design.md)、[ADR-0030](0030-self-contained-core-wasm-binary-parser.md)、[ADR-0031](0031-core-wasm-exception-handling-aot-design.md)、Issue #327、Issue #340、Issue #343、Issue #346

## 背景

WebAssembly 3.0 では定数スタック空間での関数呼び出しを保証する末尾呼び出し拡張が標準機能として組み込まれました。対象となる命令は `return_call` である `0x12`、`return_call_indirect` である `0x13`、および型付き関数参照と組み合わせて使う `return_call_ref` である `0x15` の 3 つです。[ADR-0030](0030-self-contained-core-wasm-binary-parser.md) によってバイナリパーサーは自前の `CoreWasmParser` へ置き換えられましたが、現在の `main` ブランチではこれら 3 命令をすべて `UnsupportedWasmFeatureException` で拒否しています。`decomposer/src/lib.rs` でも `core_wasm_features()` に `WasmFeatures::TAIL_CALL` を含めていません。

公式の Core Wasm 3.0 適合テストスイート `conformance/core-wasm/` では、`return_call.wast`、`return_call_indirect.wast`、`return_call_ref.wast`、および `exceptions/try_table.wast:10` の 4 件が Issue #340 に紐づくスキップ項目として残っています。特に `exceptions/try_table.wast` の第 2 モジュールは例外処理と末尾呼び出しの組み合わせである `return-call-in-try-catch` と `return-call-indirect-in-try-catch` を含んでおり、末尾呼び出しの実装によって公式テスト上の全 47 件のアサーションをそのまま検証できるようになります。

本リポジトリのランタイム層と生成バイトコードは、JVM 17 と Android API 26 の互換性を維持し、`java.lang.foreign`、`invokedynamic`、`condy`、およびリフレクションを使わない制約があります。さらに、JVM 17 および Android ART のバイトコードにはネイティブな末尾呼び出し命令が存在しません。そのため、深い自己再帰だけでなく、同一モジュール内および複数モジュール間の深い相互再帰でも `StackOverflowError` を起こさずに定数スタック空間で実行する仕組みをコンパイラとランタイムで構築する必要があります。

設計にあたっては、末尾呼び出しを使わない通常呼び出しのホットパスと R8 縮小後の DEX サイズへ影響を出さないことが重要です。加えて、WebAssembly 3.0 の例外処理 `try_table` におけるフレーム破棄後の例外非捕捉規則、`IrMethodSplitter` による大規模メソッド分割、240 JVM スロットを超えるオーバーフロー引数、`v128` と多値返却、および Component Model Async の `StackSwitching` における複数スレッド切り替えとの整合性を実装前に確定させる必要があります。

本 ADR では次の 6 つの論点について設計判断を提案します。

* 対象命令範囲と `CoreWasmParser` の型検証規則
* 自己再帰ループ化と例外不使用トランポリンの二層実行モデル
* `TailCallFrame` のデータレイアウトとクロスモジュール・ホスト呼び出し配線
* `try_table` 例外境界および `IrMethodSplitter` との整合方式
* `decomposer` での機能有効化と非同期 `AsyncAbi` との整合性
* 公式適合テストスイートの組み込みと性能および R8 サイズの検証方針

## 検討した選択肢

### 1. 相互再帰および間接末尾呼び出しの実行メカニズム

* 関数を 3 分類し、純粋自己再帰のループ化と引数伝播型 `TailCallFrame` による例外不使用トランポリンを組み合わせる案
* スタックトレース生成を抑止した専用制御例外を送出してトランポリンへアンワインドする案
* 全関数の JVM シグネチャへ一律にトランポリン引数を追加するか、モジュール全関数を単一の巨大スイッチへ統合する案

第 1 の選択肢は定義関数を末尾呼び出しなし、純粋自己再帰のみ、およびトランポリン対応の 3 種類へ静的に分類する案です。末尾呼び出しを含まないモジュールと関数には追加の命令、メソッド、クラス、フィールドを一切生成しません。純粋自己再帰の関数は単一メソッド内の `GOTO` ループへ変換し、ヒープ確保もトランポリン経由も発生させません。非自己 `return_call` または `return_call_indirect` を含む関数だけを公開エントリー `func_N` とステップ本体 `func_N$tail` に分け、エントリーで確保した `TailCallFrame` を引数として伝播させます。

ステップ本体 `func_N$tail` の戻り値規約には、元の戻り値型 `R` を返して末尾呼び出し時にダミー値を返す方式と、`void` を返して通常返却時に結果を直接 `TailCallFrame` へ書き込む方式の 2 通りがあります。戻り値型 `R` を返す方式では、`invokeTailStep` 側で呼び出し直後に `frame.hasPending` を検査し、偽のときだけ結果を `frame` へ書き直す分岐が必要になります。検査を誤ると、`v128` や多値返却でダミー `null` 参照による `NullPointerException` や次ステップ引数バッファの破壊を招きます。一方、`func_N$tail` を `void` 返却とすれば、通常返却時の結果格納を `emitMethodReturnFromTop` へ一元化でき、ダミー値生成、`invokeTailStep` での `hasPending` 分岐、および `v128Ret` や `$Result_*` の二重パッキングが不要になります。短所として、トランポリン対応関数では公開エントリーとステップ本体の 2 メソッドが生成され、初回突入時に `TailCallFrame` 1 個の確保と、初回で末尾呼び出しせず終了する場合でも `frame` の 1 フィールド読み書きが発生します。

第 2 の選択肢はスタックトレース採取を抑止した専用 `RuntimeException` サブクラスにターゲット情報と引数を載せ、`ATHROW` でエントリーの `try-catch` トランポリンへアンワインドする案です。既存メソッドのシグネチャを変えず、`IrMethodSplitter` の分割ヘルパーからも特別な出口コードなしで脱出できる点が長所です。しかし、末尾呼び出しの反復ごとに例外オブジェクトの確保と JVM および Android ART の例外ディスパッチとスタックアンワインドが発生します。高頻度の相互再帰ループでは反復ごとのオーバーヘッドが大きくなり、末尾呼び出しを状態機械やループ表現に用いるワークロードの性能要件を満たせません。

第 3 の選択肢はモジュール内のすべての関数へトランポリン引数を一律に追加するか、全関数を 1 つの巨大なディスパッチループへ統合する案です。呼び出し境界の切り替えは減りますが、末尾呼び出しを使わない通常呼び出しのホットパスと R8 後の DEX サイズが悪化します。さらに、全関数を統合すると HotSpot の 8,000 バイト制限と ART の 16,383 DEX コードユニット上限に容易に抵触します。

### 2. トランポリン状態の所有方式

* 公開エントリーのローカル変数で `TailCallFrame` を生成し、`$tail` メソッド・該当する分割ヘルパー・`invokeTailStep` へ引数で渡す案
* `CoreNInstance` のインスタンスフィールドへ再利用可能な単一 `TailCallFrame` を保持する案
* `ThreadLocal<TailCallFrame>` にトランポリン状態を保持する案

第 1 の選択肢は公開エントリー `func_N` のローカル変数として `TailCallFrame` を生成し、引数として伝播させる案です。同一スレッド上でトランポリン実行中に通常 `call` 経由で別のトランポリン関数へネスト突入しても、それぞれの呼び出しが独立した `TailCallFrame` を持つため干渉しません。さらに、Component Model Async の `StackSwitching` では 1 つの継続が 1 本の JVM スレッドに対応し、実行途中でブロックして別スレッドへ切り替わりますが、`TailCallFrame` が各スレッドの JVM フレーム上のローカル変数にあるため、複数タスクが同一の `CoreNInstance` を交互に実行しても競合しません。例外や `AbandonedThreadError` で中断しても `try-finally` による後始末が不要です。短所として、トランポリン対応関数の通常呼び出し 1 回につき `TailCallFrame` 1 オブジェクトの確保が生じますが、1,000,000 回の相互再帰でも確保は初回の 1 回にとどまります。

第 2 の選択肢は `CoreNInstance` のフィールドに単一の `TailCallFrame` を置く案です。初回確保を抑えられますが、トランポリン中のネストした通常呼び出しや、`AsyncAbi` でブロック中に別タスクが同じインスタンスへ入る経路で状態が上書きされて破綻します。

第 3 の選択肢は `ThreadLocal<TailCallFrame>` に置く案です。`CoreNInstance` 間の競合は避けられますが、同一スレッド上のネストしたトランポリン呼び出しを守るために退避スタックと全エントリーの `try-finally` 復元が必要になります。さらに Android ART では毎回 `ThreadLocal.get` と例外ハンドラ表のオーバーヘッドが加わります。

### 3. `IrMethodSplitter` による分割ヘルパー内の末尾呼び出し処理

* 分割ヘルパー内に末尾呼び出しが含まれる関数をトランポリン対応へ昇格させ、専用の外部脱出センチネル `TAIL_CALL_BLOCK_ID = -1` と予約終了コード `exitCode = -1` を既存の `ExternalExitSpec` 経路へ統合する案
* 末尾呼び出しを含む関数を `IrMethodSplitter` の分割対象から除外する案
* ヘルパー内の自己再帰だけを専用のルート戻りラベルへ戻す個別経路を追加する案

第 1 の選択肢は分割ヘルパー内に `ReturnCall` または `ReturnCallIndirect` が 1 つでも入った関数を自動的にトランポリン対応とみなし、末尾呼び出しへ到達し得るヘルパーの引数へ `TailCallFrame` を追加する案です。ヘルパーが末尾呼び出しを実行する際は `TailCallFrame` へターゲットと引数を書き込んだ上で、専用終了コード `-1` を返します。呼び出し元の親ヘルパーは `liveOutSlots` を読み込む前に終了コード `-1` を検出して親スタックプレフィックスを破棄し、そのまま終了コード `-1` を連鎖返却します。ルートメソッド `func_N$tail` は終了コード `-1` を受け取ったら即座に `RETURN` して終了します。既存の `ExternalExitSpec` 機構を共用しながら、入れ子ヘルパーや `try_table` を跨ぐ脱出でも一貫した検証可能バイトコードを生成できます。短所として、本来は純粋自己再帰の関数でも、極端に巨大で分割ヘルパー内に自己再帰が入った場合はトランポリン経由になります。

第 2 の選択肢は末尾呼び出しを含む関数を分割対象から外す案です。実装は簡単ですが、LLVM や Emscripten が生成する大規模関数に `return_call` が 1 つ含まれるだけで HotSpot の 8,000 バイト制限や ART の 16,383 DEX ユニット上限を超過します。

第 3 の選択肢はヘルパー内自己再帰のためだけにルート先頭へ戻す専用 `exitCode` と引数受け渡し経路を別立てする案です。巨大関数かつヘルパー内自己再帰という稀なケースのために `IrMethodSplitter` と `WasmBytecodeEmitter` の経路を二重化する費用に見合いません。

## 決定

全 6 論点について次のとおり決定します。

### 1. 対象命令範囲と `CoreWasmParser` の型検証規則

本 ADR の実装対象は WebAssembly 3.0 標準の末尾呼び出し命令のうち、型付き関数参照に依存しない次の 2 命令とします。

* `0x12` の `return_call`
* `0x13` の `return_call_indirect`

一方、`0x15` の `return_call_ref` は型付き関数参照 `(ref $t)` および `call_ref` と一体であるため、Issue #343 の範囲として明確に分離します。`CoreWasmParser` では `0x15` を引き続き `UnsupportedWasmFeatureException` で明示拒否し、`feature = "function-references"` と型付き関数参照依存である旨の診断情報へ整理します。

`WasmOp` には `WasmOp.ReturnCall` と `WasmOp.ReturnCallIndirect` を追加し、`WasmIrDump` の網羅分岐を追従させます。`CoreWasmParser` では両命令に対して WebAssembly 3.0 仕様の型検証規則を厳密に実装します。`0x12` では対象関数インデックスの存在を `requireFunctionType` で検証し、引数型を `popTypes` でポップした上で、呼び出し先関数の戻り値リストが現在の関数の戻り値リストと長さが一致し、かつ各要素で `isAssignableTo` が成り立つことを検証します。`0x13` ではテーブルインデックスの存在と要素型が `IrValType.FUNCREF` であること、型インデックスの存在を検証し、`i32` のテーブルインデックスと引数型をポップした上で、同じ戻り値リストのサブタイピング検査を行います。両命令とも検査の最後に `setUnreachable()` を呼び出し、`return` と同じくスタック多相な無条件終端命令として扱います。これにより、スタック下層に余剰値が残る正当なモジュールを許可しつつ、戻り値の個数や型が不一致の不正モジュールを確実に拒否します。

なお、ビルド時の SIMD 検出を担う `CoreWasmFeatureScanner.kt` はすでに `0x12` の 1 引数、`0x13` の 2 引数、および `0x15` の 1 引数の即値スキップを実装済みです。実装時には `return_call` と `return_call_indirect` の後続に `0xFD` SIMD 命令が続くバイナリに対する検出回帰テストを追加します。

### 2. 関数 3 分類・自己再帰ループ化・例外不使用トランポリンの設計

末尾呼び出し命令を含まないモジュールおよび純粋自己再帰のみを使うモジュールに対してゼロオーバーヘッドと R8 による除去を維持するため、各定義関数を次の 3 カテゴリに分類します。

* カテゴリ 0 の末尾呼び出しなし関数
* カテゴリ 1 の純粋自己再帰関数
* カテゴリ 2 のトランポリン対応関数

カテゴリ 0 は到達可能な `ReturnCall` も `ReturnCallIndirect` も持たない関数であり、従来どおり `func_N` の 1 メソッドのみを生成します。カテゴリ 1 はすべての到達可能な末尾呼び出しがルート本体内の直接 `return_call fn.index` であり、分割ヘルパー内に末尾呼び出しを含まない関数です。カテゴリ 1 も `func_N` の 1 メソッドのみを生成し、トランポリンを使わずにメソッド内の `GOTO selfLoopStart` ループへ変換します。カテゴリ 2 は非自己 `ReturnCall`、`ReturnCallIndirect`、または分割ヘルパー内の末尾呼び出しを 1 つでも含む関数であり、従来のシグネチャを保つ公開エントリー `func_N` と、末尾に `TailCallFrame` 引数を追加して `void` を返すステップ本体 `func_N$tail` の 2 メソッドを生成します。

カテゴリ 2 の関数を 1 つも持たないモジュールは、純粋自己再帰のみのモジュールを含め、`TailCallableCoreModule`、`TailCallFrame`、および `TailCallTrampoline` を一切参照しません。末尾呼び出しを含まないモジュールや純粋自己再帰のみのモジュールが他モジュールから末尾呼び出しされても、呼び出し連鎖の終端となるためトランポリン対応は不要です。

自己再帰ループ化はカテゴリ 1 の全関数、およびカテゴリ 2 のルート本体内にある直接 `return_call fn.index` に適用します。`emitRootMethod` では、直接引数とオーバーフロー引数をローカルスロットまたは `LocalFrameLayout` のフレーム配列へ格納した直後、かつ非パラメータローカルのゼロ初期化の直前に `selfLoopStart` ラベルを配置します。自己再帰の `return_call` 地点ではスタック頂上から逆順に全引数をパラメータスロットまたはフレーム配列へ上書きし、残った余剰スタック要素をすべて `popStackItem` で破棄した上で `GOTO selfLoopStart` へ分岐します。

`LocalFrameLayout` が有効な関数では `emitFrameAllocations` 時の `newarray` および `anewarray` による自動ゼロ初期化に依存しており、現行の `emitZeroInitLocal` ループは非フレーム化ローカルしか初期化しません。しかし `LocalFrameLayout.build` はローカル番号昇順で配列インデックスを割り振るため、各型配列の先頭 `[0, paramCount[k])` がパラメータ、後半 `[paramCount[k], counts[k])` が非パラメータローカルとして連続しています。そこで、`LocalFrameLayout` が有効かつ `selfLoopStart` を持つ関数では `selfLoopStart` の直後に各型配列の後半範囲 `[paramCount[k], counts[k])` を `Arrays.fill` または個別ストアで明示的にゼロおよび `null` クリアします。`v128` 配列では `[paramCount * 2, counts * 2)` を `0L` で埋めます。これにより、フレーム配列を再確保せず、パラメータを上書きせずに非パラメータローカルを確実に再初期化できます。また、自己再帰ループが関数全体にわたるバックエッジを作るため、`WasmBytecodeEmitter.findHoistableMemories` では `ReturnCall` と `ReturnCallIndirect` を検出した時点でメモリ配列巻き上げを中止します。

カテゴリ 2 の公開エントリー `func_N` はローカル変数として `TailCallFrame` を 1 つ生成し、まず `func_N$tail(directArgs..., inst, frame)` を呼び出します。`func_N$tail` の戻り値型は `void` とし、通常返却を行う `emitMethodReturnFromTop` の 1 箇所でスタック頂上の戻り値を直接 `frame` へ格納して `RETURN` します。末尾呼び出し時は次のターゲットと引数を `frame` へ書き込んで `frame.hasPending = true` とし、そのまま `RETURN` します。公開エントリーは `func_N$tail` からの復帰後に `if (frame.hasPending) TailCallTrampoline.run(frame)` を実行し、完了後に `frame` から戻り値型に応じた結果を取り出して返却します。`func_N$tail` の追加引数は `inst` と `frame` の 2 スロットであるため、`MAX_DIRECT_JVM_PARAM_SLOTS = 240` に対して最大でも 242 スロットに収まり、JVM の 255 スロット制限を超過しません。オーバーフロー引数を持つ関数でも、エントリーラッパーは `inst.spill` に触れずにそのまま `func_N$tail` へ引き渡します。

### 3. `TailCallFrame` レイアウトとクロスモジュール・ホスト呼び出し配線

`:runtime-aot` に次の 3 つの内部 API 型を追加します。すべて JVM 17 と Android API 26 互換とし、リフレクション、`invokedynamic`、および `condy` を使用しません。

* `@InternalWasm2KtApi class TailCallFrame`
* `@InternalWasm2KtApi interface TailCallableCoreModule : CoreModuleInstance`
* `@InternalWasm2KtApi object TailCallTrampoline`

`TailCallFrame` は次の `@JvmField` を持ち、引数と最終結果の双方をプリミティブのボックス化なしで運搬します。

* 制御フィールド `hasPending: Boolean`、`targetOwner: Any?`、`targetFuncIndex: Int`、`targetSignature: String?`
* 引数および多値結果共用の型別バッファ `i32Buf: IntArray`、`i64Buf: LongArray`、`f32Buf: FloatArray`、`f64Buf: DoubleArray`、`refBuf: Array<Any?>`、`v128Buf: LongArray`、および `refCount: Int`
* 単一戻り値スカラー `resI32: Int`、`resI64: Long`、`resF32: Float`、`resF64: Double`、`resV128Lo: Long`、`resV128Hi: Long`、`resRef: Any?`

型別バッファの初期値は空の共有定数配列とし、実際に必要になった型だけ容量不足時に `ensure*` メソッドで確保および拡張します。`v128Buf` は `lo` を偶数番地、`hi` を奇数番地へ格納します。参照の不要な保持を防ぐため、`TailCallTrampoline.run` の毎ステップ冒頭で `targetOwner` と `targetSignature` をローカル変数へ移した直後に `null` クリアし、`refBuf[0 until refCount]` は `invokeTailStep` および `TailCallTrampoline` の外部呼び出し経路の双方で引数読み出し直後に `null` クリアします。`resRef` は公開エントリーが読み出してメソッドから返却すればローカル変数 `frame` ごと GC 対象になるため、`TailCallTrampoline.run` の末尾ではクリアしません。`refBuf` および `resRef` から取り出す際は、`IrValType.FUNCREF` に `CHECKCAST wasm2kt/runtime/aot/FuncRef`、`IrValType.EXNREF` と `IrValType.NULLEXNREF` に `CHECKCAST wasm2kt/runtime/aot/WasmException` を必ず出力します。

最終戻り値の格納と復元の規約は次のとおりとします。戻り値が 0 個の関数は何も書き込みません。単一値返却の関数は対応するスカラーフィールドへ直接書き込みます。特に `v128` は `resV128Lo` と `resV128Hi` へ書き出し、公開エントリー側で自モジュールの `inst.v128Ret` へ詰め直して返すことで、クロスモジュール間で再利用キャッシュ `v128Ret` が混線するのを防ぎます。2 値以上の多値返却の関数は最終ステップ完了時点で空になっている型別バッファ `i32Buf`〜`v128Buf` に対して必要な型の `ensure*` を呼んだ上で先頭から型順に書き込みます。公開エントリー側では自モジュールの `$Result_*` タプルクラスへ復元して返します。その際、`AotModuleClassEmitter` の既存規約どおり、参照型を含む多値タプルは毎回 `NEW $Result_*` で新規確保し、参照型を含まない多値タプルのみ再利用フィールド `inst.mv_$key` へ書き込んで返します。この設計により、モジュールごとに別クラスとして生成される `$Result_*` の型差をまたぐクロスモジュール多値末尾呼び出しでも `ClassCastException` やプリミティブのボックス化が起きません。

カテゴリ 2 の関数を 1 つ以上持つモジュールの `CoreNInstance` は `TailCallableCoreModule` を実装します。`emitRawCallDispatch = true` のモジュールでは `RawCallableCoreModule` と `TailCallableCoreModule` の双方を同時に実装します。`invokeTailStep(funcIndex: Int, frame: TailCallFrame)` のディスパッチ候補はモジュール内で直接 `return_call` の対象となる全関数と `collectIndirectlyCallableFuncs` の和集合に限定します。候補が空の場合はトラップ命令と `RETURN` を出力し、候補数が多い場合は `emitDispatchChunkRouter` の返却オペコードを `RETURN` と `ARETURN` でパラメータ化して既存のチャンク分割ルーターを共用します。

`invokeTailStep` の各候補関数の処理は次の 3 経路に分かれます。

* カテゴリ 2 の定義関数
* カテゴリ 0 またはカテゴリ 1 の定義関数
* インポート関数

カテゴリ 2 の定義関数は `func_N$tail` を直接呼び出してそのまま `RETURN` します。`func_N$tail` は `void` 返却であり、通常返却時は自身で結果を `frame` へ書き出し、継続時は `frame.hasPending = true` を設定するため、`invokeTailStep` 側での結果処理と分岐は不要です。カテゴリ 0 またはカテゴリ 1 の定義関数は通常の `func_N` を呼び出し、得られた戻り値を上記規約に従って `frame` へ格納して `RETURN` します。オーバーフロー引数を持つ候補関数を呼び出す際は、`frame` の型別バッファからは全パラメータ `0 until params.size` 通しの型別添字で読み出し、`this.spill` 側へはオーバーフロー区間 `directCount until params.size` の 0 始まり型別添字で書き込んでから呼び出します。

インポート関数の候補、および直接 `return_call` と `return_call_indirect` の解決規則は次の 2 経路で統一します。

* インポート関数への直接 `return_call` と再エクスポート転送経路
* テーブル参照による `return_call_indirect` 経路

直接 `return_call` の対象がインポート関数である場合は、`inst.importedFuncRefs[impIdx]` を参照します。その実体が `FuncRef.Core` かつ所有者が `TailCallableCoreModule` かつ `ref.owner !== inst` であれば、相手インスタンスの `owner` と `funcIndex` を直接 `frame` へ設定します。それ以外のホスト関数や非末尾呼び出しモジュールであれば、自インスタンス `inst` と `impIdx` を `frame` へ設定します。さらに、`AotPlanSupport.kt` が再エクスポートされたインポート関数をアンラップせず `FuncRef.core(inst_A, impIdx, sig)` のまま渡す構成でもクロスモジュール相互再帰が定数スタックになるよう、`invokeTailStep` 内のインポート関数候補の先頭でも `this.importedFuncRefs[impIdx]` を検査します。`ref is FuncRef.Core && ref.owner is TailCallableCoreModule && ref.owner !== this` であれば、引数をアンパックせずに `frame.targetOwner = ref.owner`、`frame.targetFuncIndex = ref.funcIndex`、`frame.targetSignature = ref.signature`、`frame.hasPending = true` を設定して即 `RETURN` します。`ref.owner !== this` の条件により、`emitInitImportedFuncRefs` が `null` フォールバックで設定する自己参照での無限転送を防ぎます。転送対象でないホスト関数や非末尾呼び出し他モジュールであれば、`CoreNInstance.imp_N` をトランポリン上で呼び出して結果を `frame` へ格納し終了します。この経路により、`v128` や非 `null` 参照型を含むホストインポートへの `return_call` も `HostTrampoline` の `LongArray` 制限に阻まれず、`try_table` の外側で実行できます。

`return_call_indirect` では、まず `AotOps.callIndirectLookup` でテーブル範囲外、`null` 要素、および構造的シグネチャ一致を検証し、不正時はその場で `ComponentTrapException` を送出します。検証通過後、`FuncRef.Core` であれば `(ref.owner, ref.funcIndex, ref.signature)`、`FuncRef.Host` であれば `(ref, -1, ref.signature)` を `frame` へ設定してメソッドを終了します。なお、`return_call_indirect` のみで使われるシグネチャに対しては通常の `Dispatch_*` クラスを生成せず、クラス数と DEX サイズの増加を抑えます。

`TailCallTrampoline.run(frame)` は `while (frame.hasPending)` ループを回し、毎反復の冒頭で `frame.hasPending = false` とした上で `owner` と `sig` をローカルへ取り出してフィールドを `null` クリアし、`owner` に応じてディスパッチします。`owner is TailCallableCoreModule` であれば `owner.invokeTailStep(idx, frame)` を呼びます。`owner is CoreModuleInstance` であれば末尾呼び出しを持たない他モジュールの終端関数であるため、`AotDispatchSupport` と共有する `internal` なシグネチャ解析を使って `Object[]` 引数を組み立て、`refBuf` をクリアした上で `owner.invokeIndirect(idx, objArgs)` を呼び、結果を `frame` へ格納して終了します。`owner is FuncRef.Host` であれば、型別バッファから `Object[]` を経由せず直接 `LongArray` を組み立てて `refBuf` をクリアした上で `owner.trampoline.call(packed)` を呼び、返り値を `frame` へ格納して終了します。

### 4. `try_table` 例外境界および `IrMethodSplitter` との整合方式

WebAssembly 3.0 仕様では、`return_call` および `return_call_indirect` は現在の関数フレームとすべての `try_table` ハンドラを破棄してから呼び出し先を実行します。本設計では、カテゴリ 2 の末尾呼び出しは `frame` にターゲットと引数を詰めた直後に JVM の `RETURN` で `func_N$tail` を終了するため、関数内のすべての `TryCatchBlockNode` 範囲から脱出した後にトランポリンがターゲットを実行します。同様に、自己再帰ループ化でも `selfLoopStart` が関数内のすべての `try_table` の外側に置かれているため、`GOTO selfLoopStart` によって旧フレームの `TryCatchBlockNode` から抜けます。結果として、呼び出し先が送出した `WasmException` は呼び出し元の `try_table` では捕捉されず、さらに上位の通常 `call` 側にある `try_table` ではそのまま捕捉されます。

`IrMethodSplitter` と `WasmBytecodeEmitter` の分割境界では次の 7 点を実装します。

* 末尾呼び出し脱出用の専用センチネル `TAIL_CALL_BLOCK_ID = -1` と予約終了コード `exitCode = -1` の導入
* `computeReachability` での `ReturnCall` と `ReturnCallIndirect` の無条件終端扱い
* `computeLiveness` での生存集合 `BitSet()` 化および `nodeMayThrow` での `false` 維持
* `summarizeNode` での `popCount`、引数数比例の見積もりバイト数、および `TAIL_CALL_BLOCK_ID` 外部脱出登録
* `evaluateSlice` と `emitHelperBodyAndExit` における `TAIL_CALL_BLOCK_ID` の空ラベル型および `commonReached` 判定の正確な処理
* `emitOutlinedCallNode` での `liveOutSlots` 読み込み前 `exitCode == -1` 先行判定と親スタックプレフィックス破棄
* `AotCoreCompiler.measureEmittedBytes` での `func_N$tail` 実バイトコード長計測

`ReturnCall` および `ReturnCallIndirect` は現在フレームを破棄するため、直後に現在の関数のローカル変数が読まれることはなく、囲み `try_table` の catch ターゲットへ遷移することもありません。したがって、`computeLiveness` での `liveBefore` は `WasmOp.Return` と同じく空集合 `BitSet()` とし、`nodeMayThrow` でも `false` とします。`popCount` は `ReturnCall` で `params.size`、`ReturnCallIndirect` で `params.size + 1` とします。`estimateInsnBytes` の見積もりは引数数に比例する値、たとえば `24 + params.size * 12` として、命令数が少ない多引数末尾呼び出し関数でも `planWithAdaptiveCheck` のサイズ計測トリガーが適切に働くようにします。

分割ヘルパー内に末尾呼び出しが含まれる場合、`summarizeNode` が `BranchRef(targetBlockId = TAIL_CALL_BLOCK_ID, ...)` を登録します。`evaluateSlice` では `b.targetBlockId == TAIL_CALL_BLOCK_ID` のラベル型を明示的に空リスト `emptyList()` とし、`WasmOp.Return` の戻り値リストと誤認して不要な `ext.spillSlots` を割り当てる不具合を防ぎます。外部脱出に `TAIL_CALL_BLOCK_ID` を持つヘルパーのみ `TailCallFrame` を `inst` の直後の引数へ追加し、通常の外部出口には `1..K` の連続コード、`TAIL_CALL_BLOCK_ID` には専用の `exitCode = -1` を割り当てます。

ヘルパーが末尾呼び出しを実行する際は、引数とターゲットを `frame` へ格納した上で余剰スタック要素を `helperEntryHeight` まで破棄し、`TAIL_CALL_BLOCK_ID` 出口スタブへ分岐します。この出口スタブは `liveOutSlots` を `inst.spill` へ書き戻さず、`ICONST_M1` と `IRETURN` で直接終了します。`emitHelperBodyAndExit` の `commonReached` 判定は `jvmReachable || shape.externalExits.any { it.blockId != TAIL_CALL_BLOCK_ID }` へ変更し、出口が `TAIL_CALL_BLOCK_ID` のみのヘルパーで未初期化の `exitCodeSlot` を読むデッドコードが出力されるのを防ぎます。

呼び出し側の `emitOutlinedCallNode` では `emitBatchSpillLoadsToLocals(shape.liveOutSlots)` を実行する前に `exitCode == -1` を判定します。非フレームモードで `liveOutSlots` に参照型が含まれる場合でも、`inst.spill` の残留参照に対する誤った `CHECKCAST` を回避できます。出口が `TAIL_CALL_BLOCK_ID` のみかつ通常終了が到達不能なヘルパー呼び出しでは条件分岐なしで脱出します。脱出時の呼び出し側が親ヘルパーであれば、`node.entryHeight > helperEntryHeight` の親スタックプレフィックス要素を `popStackItem` で破棄してから `externalExitLabels[TAIL_CALL_BLOCK_ID]` へ分岐し、合流時のスタック高さを一致させます。呼び出し側が `func_N$tail` ルートであれば即座に `RETURN` で終了します。あわせて、`AotCoreCompiler.measureEmittedBytes` は `func_N` と `func_N$tail` の双方のコード長を `rootBytes` として計測し、HotSpot の 8,000 バイト制限および ART の 16,383 DEX ユニット上限内に収まるよう適応的再分割を維持します。

### 5. `decomposer` での機能有効化と非同期 `AsyncAbi` との整合性

実装ではまず `:runtime-aot`、`:aot-compiler`、およびテスト基盤で末尾呼び出しのコンパイルと実行を完成させ、その後に `decomposer/src/lib.rs` の `core_wasm_features()` へ `WasmFeatures::TAIL_CALL` を追加します。`plan.json` のスキーマ変更は不要であり、`PLAN_VERSION = 6` を維持します。有効化と同時に `wasm3_feature_flags_match_implemented_subset` を更新し、標準の末尾呼び出しモジュールを含むコンポーネントの分解成功ユニットテストを追加した上で、`decomposer/build-wasm.sh` と `decomposer/regenerate-fixtures.sh` を実行して成果物と既存フィクスチャの整合性を検証します。

Component Model Async との整合性については、`Concurrency.kt` の `StackSwitching` が 1 継続につき 1 本の JVM スレッドでゲストを実行し、組み込み関数のブロック時に別スレッドへ切り替える構造になっています。本設計では `TailCallFrame` を `CoreNInstance` のフィールドにも `ThreadLocal` にも置かず、公開エントリーのローカル変数とメソッド引数で伝播させます。そのため、ある継続スレッドがトランポリン実行中にホストインポートや非同期組み込み関数でブロックして別タスクへ切り替わっても、各継続のトランポリン状態は互いに独立して保たれます。また、インスタンス終了やトラップによる `AbandonedThreadError` がトランポリン中で送出されても、共有状態の残留や後始末漏れは発生しません。なお、Component Model の WIT インターフェース境界に末尾呼び出し固有の型は存在しないため、公開 Kotlin DSL API、`:runtime-api`、および `:runtime-canonical` には変更を加えません。

### 6. 公式適合テストスイートの組み込みと性能および R8 サイズの検証方針

`conformance/core-wasm/skip.txt` にある Issue #340 関連の 4 エントリについて、実テストファイルを精査した結果を踏まえて次のとおり整理します。

* `exceptions/try_table.wast:10` のスキップ解除
* `return_call.wast` のファイル一括スキップ廃止と行 3 のみの行単位スキップ化
* `return_call_indirect.wast` のファイル一括スキップ廃止と行 3 のみの行単位スキップ化
* `_custom/return_call_core.wast` と `_custom/return_call_indirect_core.wast` による純粋末尾呼び出し全ケースの補完検証
* `return_call_ref.wast` の Issue #343 への帰属明確化

公式の `exceptions/try_table.wast` 第 2 モジュールは `return_call` と `return_call_indirect` 以外の未実装機能を含まないため、行 10 のスキップを削除して全 47 件のアサーションを公式ファイル上で通過させます。

一方、公式の `return_call.wast` 行 3 の第 1 モジュールには行 109 の補助関数 `$f` および行 110 の `type-funcref` に型付き関数参照 `(ref null $t)` が含まれています。同様に、公式の `return_call_indirect.wast` 行 3 の第 1 モジュールにも行 240 の `$f` と行 243 の `type-funcref` に `(ref null $t)` が含まれています。これらは Issue #343 の範囲であるため、Issue #343 完了前は両ファイルの行 3 のみを `#343` 帰属の行単位スキップとして残します。ファイル後半のバイナリ形式 `assert_invalid` と後続モジュール群は公式ファイル上でそのまま通過させます。なお、`return_call_indirect.wast` 行 309〜431 の `assert_malformed` はテキスト形式であるため `CoreWasmConformanceTest` ではスコープ外としてスキップ扱いとなり、`return_call.wast:174`、`return_call_indirect.wast:459`、および `return_call_indirect.wast:603` の `assert_invalid` は未対応型に対する `UnsupportedWasmFeatureException` 許容により通過します。

あわせて、ADR-0031 の `_custom/exceptions_try_table_core.wast` の前例に倣い、両ファイルの第 1 モジュールから `type-funcref` のみを取り除いた純粋末尾呼び出しの全アサーションを `_custom/return_call_core.wast` と `_custom/return_call_indirect_core.wast` として `CoreWasmConformanceTest` に追加し、Issue #340 完了時点で全件通過を確認します。`return_call_ref.wast` は `return_call_ref` 命令と型付き関数参照に全面依存するため、帰属コメントを `#343` へ更新して継続スキップとします。

さらに、公式テストに含まれない境界条件、性能、および R8 縮小を検証するため、次の項目を実装 PR で確認します。

* 256 KiB の小スタック専用スレッド上での 1,000,000 回自己再帰、同一モジュール相互再帰、`return_call_indirect` 相互再帰、3 関数サイクル、および再エクスポートを含むクロスモジュール相互再帰の定数スタック実行
* `v128`、多値返却、参照型付き多値タプル、`funcref`・`externref`・`exnref`、`nullexnref <: exnref` 戻り値サブタイピング、240 スロット超オーバーフロー引数、非パラメータローカルのゼロ再初期化、および余剰スタック要素破棄の往復検証
* 呼び出し元の `try_table` による非捕捉、上位の通常 `call` 側 `try_table` による捕捉、および `try_table` 内自己再帰ループ脱出の検証
* `IrMethodSplitter` 強制分割下でのルートおよび分割ヘルパー内末尾呼び出し、入れ子ヘルパーでの親スタックプレフィックス破棄、非フレームモードでの参照型 `liveOutSlots` 安全性、`LocalFrameLayout` でのフレーム配列ゼロ再初期化、および `func_N$tail` の適応的サイズ再分割
* Component Model の同期 Phase 2、Phase 1、および非同期 `AsyncAbi` での複数並行タスク同時トランポリン実行と境界トラップおよび poison 検証
* `CoreWasmFeatureScanner` で `return_call` と `return_call_indirect` の後続にある `0xFD` SIMD 命令を検出する回帰テストと `animalsnifferMain` による Android API 26 互換検査
* 通常呼び出しベンチマークによる非末尾呼び出しホットパスの前後比較、自己再帰とトランポリン相互再帰のスループット計測、および Android Release ビルドにおける非末尾呼び出しおよび純粋自己再帰コンポーネントからの `TailCallFrame`・`TailCallTrampoline`・`TailCallableCoreModule` R8 除去と末尾呼び出しコンポーネントでの DEX サイズ増分計測

## 結果

### 得られるもの

WebAssembly 3.0 標準の `return_call` と `return_call_indirect` が純 JVM 17 および Android API 26 互換の AOT バックエンドで動作し、深い自己再帰、同一モジュール内相互再帰、および再エクスポートを含むクロスモジュール相互再帰を定数スタック空間で実行できます。末尾呼び出しを含まないモジュールと関数、および純粋自己再帰のみを含むモジュールにはトランポリン基盤への参照が一切入らないため、通常呼び出しのホットパス性能と既存の R8 縮小後 DEX サイズを維持できます。純粋自己再帰はゼロアロケーションのループへ変換され、相互再帰も例外送出を使わない型別バッファ再利用トランポリンにより ART 上でのディスパッチコストとボックス化を抑えます。また、`TailCallFrame` の引数伝播と `void` 返却の `func_N$tail` によって、`try_table` の例外非捕捉規則、ネストした通常呼び出し、`IrMethodSplitter` による分割メソッド、および `AsyncAbi` の複数スレッド切り替えと一貫して両立します。

### 失うもの・制約

カテゴリ 2 のトランポリン対応関数では、公開エントリー `func_N` とステップ本体 `func_N$tail` の 2 メソッドが生成され、モジュールに `invokeTailStep` ディスパッチャが追加されるため、相互再帰や間接末尾呼び出しを利用するモジュールではメソッド数と DEX サイズが増加します。また、カテゴリ 2 の関数を外部または通常 `call` から呼び出すたびに、初回のステップで末尾呼び出しが起きない経路であっても `TailCallFrame` 1 オブジェクトの確保と結果フィールド 1 回の読み書きが発生します。

本来は純粋自己再帰の関数であっても、コードサイズが極端に大きく `IrMethodSplitter` によって自己再帰 `return_call` が分割ヘルパー内へ移された場合は、カテゴリ 2 へ昇格してゼロアロケーションループではなくトランポリン経由になります。また、`ReturnCall` または `ReturnCallIndirect` を含む関数とループでは、`findHoistableMemories` による非固定サイズメモリの配列巻き上げが無効化されます。さらに、`return_call_indirect` が末尾呼び出しを持たない他モジュールで終端する場合、その最終ステップでは `CoreModuleInstance.invokeIndirect` の `Object[]` ボックス化経由の呼び出しが発生します。

`return_call` でホスト関数を呼び出し、そのホスト関数から再びゲスト Wasm 関数を呼び出すようなホストを挟む再帰では、ホスト側の JVM スタックフレームは破棄されないため定数スタック空間にはなりません。これは WebAssembly 仕様上もホスト関数境界の制約として許容される動作です。また、`return_call_ref` 命令および公式 `return_call.wast`・`return_call_indirect.wast` の `type-funcref` は型付き関数参照に依存するため、Issue #343 の完了まで利用できません。公式の 2 ファイルの行 3 は `#343` 帰属の行単位スキップとして残り、純粋な末尾呼び出し実行ケースは `_custom/` の補完テストで担保します。

### 今後必要になること

本 ADR の承認後、Issue #340 の実装を次の順序で進めます。

* `:runtime-aot` への `TailCallFrame`、`TailCallableCoreModule`、`TailCallTrampoline` の追加、`AotDispatchSupport` シグネチャ解析の `internal` 共通化、および単体テスト作成
* `:aot-compiler` の `WasmOp`、`WasmIrDump`、および `CoreWasmParser` への `return_call` と `return_call_indirect` 追加および型検証実装
* `IrMethodSplitter`、`AotCoreCompiler`、`AotModel`、`WasmBytecodeEmitter`、および `AotModuleClassEmitter` への 3 カテゴリ分類、自己再帰ループ化、`LocalFrameLayout` 再初期化、`func_N$tail` と `invokeTailStep`、および分割ヘルパー対応の実装
* `CoreWasmConformanceTest` への `_custom/return_call_core.wast` と `_custom/return_call_indirect_core.wast` 追加、`conformance/core-wasm/skip.txt` の整理、および独自境界・非同期・分割テストの追加
* `decomposer/src/lib.rs` での `WasmFeatures::TAIL_CALL` 有効化と `decomposer/build-wasm.sh`・`decomposer/regenerate-fixtures.sh` 実行、通常パス性能と R8 DEX サイズの計測記録、および CI 全 6 ジョブ検証
