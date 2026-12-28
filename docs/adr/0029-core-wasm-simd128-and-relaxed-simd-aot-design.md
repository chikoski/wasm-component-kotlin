# 0029. Core Wasm SIMD128 および Relaxed SIMD の AOT コンパイラとランタイム設計

* ステータス: 承認
* 日付: 2026-12-26
* 関連: [ADR-0023](0023-custom-wasm-compiler-and-static-jvm-backend.md)、[ADR-0027](0027-aot-only-recorded-oracle-and-self-hosted-decomposer.md)、[ADR-0028](0028-relaxed-simd-android-api-33-requirement.md)、[ADR-0030](0030-self-contained-core-wasm-binary-parser.md)、Issue #326、Issue #345、Issue #346、Issue #352、Issue #353

## 背景

[ADR-0027](0027-aot-only-recorded-oracle-and-self-hosted-decomposer.md) によってインタープリタ実行と Chicory 実行時バックエンドを廃止した結果、AOT バックエンドの未対応命令に対するフォールバック経路はなくなりました。現在の `main` ブランチでは `0xFD 0x00` から `0xFF` の範囲に定義された固定長 SIMD128 の 236 命令、および WebAssembly 3.0 の Relaxed SIMD である `0xFD 0x100` から `0x113` の 20 命令を含むコンポーネントは、ビルド時に `UnsupportedWasmFeatureException` で失敗します。外部ツールチェーンが `+simd128` や `+relaxed-simd` を有効にして出力したコンポーネントを JVM および Android 上で動作させるには、AOT コンパイラとランタイム層での網羅的な対応が必要です。

本リポジトリのランタイム層である `:runtime-api`、`:runtime-canonical`、`:runtime-aot`、および `:runtime-wasi` と生成バイトコードは、JVM 17 と Android API 26 の互換性を維持する制約があります。さらに、`java.lang.foreign`、ネイティブ共有ライブラリ、`invokedynamic`、`condy`、およびリフレクションを使わず、R8 縮小後の DEX サイズ増分を抑える必要があります。なお、Relaxed SIMD の融合積和 4 命令に限って Android API 33 以降を要求し、`java.lang.Math.fma` を独立モジュール `:runtime-aot-relaxed-simd` へ隔離する方針は、[ADR-0028](0028-relaxed-simd-android-api-33-requirement.md) で承認済みです。また、`com.dylibso.chicory:wasm` 1.7.5 が `0xFD 0x100` 以降のサブオペコードを解析できない問題とパーサー置換の方針は、[ADR-0030](0030-self-contained-core-wasm-binary-parser.md) で独立して扱います。

既存の AOT コンパイラと静的 Kotlin 配線層は、`i32`、`i64`、`f32`、`f64`、`funcref`、`externref` の 6 つの値型がいずれも 1 つの JVM 型記述子に対応することを前提にしています。128 ビット幅の `v128` 値を導入するには、ヒープ確保を避けつつ、JVM オペランドスタック、ローカル変数、メソッド引数上限、複数値戻り値、静的 Kotlin 配線、再入呼び出し、非同期実行、線形メモリ読み書き、浮動小数点 NaN 規則、および R8 ツリーシェイクのすべてに整合する設計を実装前に確定させる必要があります。

本 ADR では次の 5 つの論点について設計判断を提案します。

* `v128` 値の JVM 表現とスタック・ローカル・グローバル・スピルの統一規約
* SIMD 演算ヘルパーと `v128` 戻り値関数のゼロアロケーション受け渡し規約
* 128 ビット線形メモリ操作とインライン展開・独立ヘルパーの分離方針
* 浮動小数点 NaN 規則と Relaxed SIMD 全 20 命令の決定論的写像
* 公式適合テストスイートの組み込みとオラクルおよび性能計測の方針

## 検討した選択肢

### 1. `v128` 値の JVM 表現

* 2 本の 64 ビット `long` の対として値展開する案
* 不変クラスや `ByteArray` や `LongArray` で 1 オブジェクトに包む案
* `jdk.incubator.vector` の Vector API を用いる案
* JNI 経由のネイティブ SIMD ライブラリを用いる案

第 1 の選択肢は 1 つの `v128` 値を下位 64 ビットの `lo` と上位 64 ビットの `hi` という 2 本の `long` の対として扱う案です。スタック上、ローカル変数上、引数上、および非共有グローバル上でヒープ確保が一切発生せず、Android ART 上での GC 負荷を避けられます。JVM 17 と Android API 26 の範囲内で完結し、64 ビット演算やビット演算は JVM 命令へそのまま対応づけられます。短所として、1 つの `v128` が JVM スロットを 4 つ消費するため、`WasmBytecodeEmitter`、`IrMethodSplitter`、`AotModuleClassEmitter`、および `AotPlanSupport` が 1 値型あたり 2 本の `long` を扱う必要があります。

第 2 の選択肢は `V128` クラスや `LongArray` を用いて 1 つの参照型として扱う案です。コンパイラの 1 値型 1 JVM スロットという既存前提を崩さずに済みます。しかし、算術演算やシャッフルのたびに新規オブジェクトを確保することになり、ART 上でのアロケーション負荷とエスケープ解析失敗時の GC 圧迫が避けられません。

第 3 の選択肢は `jdk.incubator.vector` を用いる案です。サーバー JVM 上ではハードウェア SIMD への写像が期待できます。しかし、Java 17 では依然インキュベーターモジュールであり、Android ART では利用できません。

第 4 の選択肢は JNI とネイティブ共有ライブラリを用いる案です。ハードウェア SIMD 性能は引き出せます。しかし、純 JVM・Android 配布という本プロジェクトの基本原則から外れ、ABI ごとの `.so` 同梱と JNI 呼び出し境界の保守負荷が生じます。

### 2. SIMD 演算ヘルパーと `v128` 戻り値関数の受け渡し規約

* SIMD 演算ヘルパーを 64 ビット半ベクトル単位の純粋 `long` 返却関数とし、Wasm 関数戻り値のみインスタンス再利用ホルダ `V128Result` を使う案
* すべての SIMD 演算ヘルパーと関数戻り値で再利用 `LongArray` 引数または `ThreadLocal` バッファを使う案
* 関数戻り値で `lo` を直接返し `hi` を `CoreNInstance` のフィールドへ書く案

第 1 の選択肢は SIMD 演算ヘルパーの粒度を 64 ビット半ベクトルに分割し、各ヘルパーが単一の `long` またはスカラー値を直接返す案です。固定長 SIMD128 全 236 命令と Relaxed SIMD 全 20 命令を精査すると、レーン単位演算、飽和演算、比較、シフト、浮動小数点演算、`dot`、および `extadd_pairwise` は下位 64 ビットと上位 64 ビットを独立に計算できます。`i8x16.swizzle`、`i8x16.shuffle`、`narrow`、`extend`、および `extmul` のような半ベクトル横断演算も、結果の下位 64 ビットと上位 64 ビットをそれぞれ 1 本の `long` として返す純粋静的関数 2 回の呼び出しに分解できます。演算ヘルパー側に状態やバッファ引数が一切不要になり、R8 のインライン化とツリーシェイクも妨げません。Wasm 関数が単一の `v128` を返す境界に限り、`:runtime-aot` の `V128Result` を `CoreNInstance` 上で再利用してゼロアロケーション返却を行います。

第 2 の選択肢はすべての演算ヘルパーに `LongArray` などの出力先バッファを渡すか、`ThreadLocal` の作業領域を使う案です。出力先配列を引数に引き回すと生成バイトコードが増大し、メソッド引数の圧迫とメモリアクセスの増加を招きます。`ThreadLocal` 参照は命令ごとのオーバーヘッドが大きく、Android ART 上での性能劣化につながります。

第 3 の選択肢は単一 `v128` を返す Wasm 関数で `lo` を JVM 戻り値 `J` として返し、`hi` を `CoreNInstance` の `v128RetHi` フィールドへ格納する案です。同一モジュール内の直接呼び出しでは簡潔です。しかし、`CoreNInstance$Imports` を経由する別モジュール間の関数インポートでは、呼び出し先の `CoreBInstance` が呼び出し元の `CoreAInstance` へ `hi` を書き戻す経路がなくなり、ブリッジ層が複雑化します。`V128Result` であれば `CoreBInstance` が自身の再利用ホルダをそのまま返し、`CoreAInstance` が直後に `lo` と `hi` を読み出すだけでモジュール境界を越えられます。

### 3. 命令の展開方式と R8 ツリーシェイク設計

* 単純なビット演算・64 ビット演算・軽量 SWAR をインライン展開し、複雑なレーン演算を命令単位の独立静的ヘルパーとして `:runtime-aot` へ配置する案
* 全 236 命令を `WasmBytecodeEmitter` でインライン展開する案
* 全 236 命令を単一の巨大なディスパッチ表または単一メソッド経由で実行する案

第 1 の選択肢は JVM 命令列が短い演算をバイトコードへ直接展開し、複雑なレーン演算を命令単位の独立静的ヘルパーとして `:runtime-aot` に配置する案です。直接展開の対象にはビット演算、64 ビットレーン演算、符号反転と絶対値、定数、および一部のレーン操作を含めます。独立静的ヘルパーの対象には複雑なレーン算術、飽和演算、`swizzle`、シャッフル、および浮動小数点演算を含めます。生成メソッドのサイズ膨張を抑えて HotSpot の 8,000 バイト上限や ART の 16,383 DEX コードユニット上限への到達を防ぎつつ、未使用の SIMD 命令ヘルパーを R8 が確実に削除できます。

第 2 の選択肢は全命令をインライン展開する案です。`i8x16.swizzle` や浮動小数点の丸め・比較を毎回インライン展開するとバイトコードサイズが数倍に膨れ、`IrMethodSplitter` による過剰な分割と DEX サイズ増大を招きます。

第 3 の選択肢はオペコード番号で分岐する単一ディスパッチャへ集約する案です。実装量は抑えられますが、1 つでも SIMD 命令を使うと全 236 命令の実装が到達可能とみなされ、R8 による未使用命令の除去が機能しなくなります。

### 4. 浮動小数点 NaN 規則と Relaxed SIMD の決定論的定義

* 固定長 SIMD128 は WebAssembly 2.0 仕様どおりの NaN 規則を満たし、Relaxed SIMD 20 命令のうち 14 命令を固定長実装へ委譲し残り 6 命令を新規実装する案
* 固定長 SIMD128 でも Java 標準浮動小数点の挙動で妥協し NaN テストをスキップする案
* Relaxed SIMD 全 20 命令を個別の新規ヘルパーとして重複実装する案

第 1 の選択肢は固定長 SIMD128 の浮動小数点演算でビット保存命令と算術正規化命令を仕様どおり区別し、Relaxed SIMD のうち固定長実装が仕様上の許容結果かつ Deterministic Profile の選択に一致する 14 命令をそのまま流用する案です。公式 `simd/` と `relaxed-simd/` の双方をスキップなしで通過でき、保守対象のコード量も最小限に抑えられます。

第 2 の選択肢は NaN 境界の厳密な処理を省く案です。公式適合テストのスキップ増加と仕様違反を招くため採用しません。

第 3 の選択肢は Relaxed SIMD の全 20 命令を固定長とは別に実装する案です。純 JVM 実装では固定長側と異なるハードウェア近似命令を使う理由がなく、コード重複と DEX サイズ増大のみが生じるため採用しません。

### 5. 公式適合テストおよび記録型オラクルの方針

* `conformance/core-wasm/` に公式の `simd/` と `relaxed-simd/` テストを組み込んで直接検証し、オラクルでは 1 回丸めと 2 回丸めの境界を意識してシナリオを設計する案
* 手書きの単体テストのみで検証し公式 `simd/`・`relaxed-simd/` テストは取り込まない案

第 1 の選択肢は Issue #346 と連携して `conformance/core-wasm/update.sh` を WebAssembly 3.0 仕様へ対応させ、`CoreWasmConformanceTest` にサブディレクトリ走査、`v128` 値表現、および `either` アサーション照合を追加して公式 `simd/` と `relaxed-simd/` を全件実行する案です。236 命令と 20 命令の境界条件を網羅的に検証できます。第 2 の選択肢は飽和境界、符号付きゼロ、NaN ペイロード、および未定義レーン境界の見落としリスクが高いため採用しません。

## 決定

全 5 論点について次のとおり決定します。

### 1. `v128` 値の表現とコンパイラ・ランタイム全体のデータレイアウト

`v128` 値はリトルエンディアンのバイト順に従い、下位 8 バイトであるバイト 0 から 7 を保持する `lo: Long` と、上位 8 バイトであるバイト 8 から 15 を保持する `hi: Long` の 2 本の `long` の対として表現します。これにより、`i8x16` のレーン 0 から 7、`i16x8` のレーン 0 から 3、`i32x4` と `f32x4` のレーン 0 と 1、および `i64x2` と `f64x2` のレーン 0 は常に `lo` に入り、残りの上位レーンは常に `hi` に入ります。

JVM オペランドスタック上では先に `lo` を積み、その上に `hi` を積む順序に統一します。ローカル変数スロットでは 1 つの `v128` に対して連続する 4 スロットを割り当て、`slot` に `lo`、`slot + 2` に `hi` を保持します。これに伴い、各基盤型とデータ構造を次のとおり拡張します。

* `IrValType.V128` と `WasmValKind.V128` の型識別コード
* `AotNames` の記述子関数の分離とメソッド引数オーバーフロー境界
* `AotSpillFrame` と `LocalFrameLayout` の退避配列
* `CoreNInstance` のグローバルと定数式初期化および静的 Kotlin 配線
* `WasmBytecodeEmitter` のスタックおよびローカル変数命令

型識別コードには `'X'` を採用します。既存の `WasmTypeSignatures` および `IrFuncType.compactSignature` では `'V'` が空の戻り値リストである void を表すため、`'V'` を `v128` に割り当てると `() -> ()` と `() -> v128` の署名が衝突します。`'X'` を用いることで、構造的型署名および多値返却ホルダ名 `Result_*` の一意性を保ちます。あわせて `AotDispatchSupport.isSupportedCode` にも `'X'` を登録し、署名パーサー上で正当な型識別コードとして認識しつつ、`LongArray` マーシャリング境界では未対応エラーとして明示拒否します。

メソッド引数では 1 つの `v128` パラメータを JVM 記述子上の 2 つの `J` 引数である `lo` と `hi` へ展開します。`AotNames.slotSize(IrValType.V128)` は `4` を返します。現在 `AotNames.jvmDesc` は引数・フィールド・単一戻り値の記述子を兼ねていますが、`v128` は引数で `"JJ"`、単一戻り値で `"Lwasm2kt/runtime/aot/V128Result;"` と異なります。そのため、引数記述子生成と単一戻り値記述子生成を明示的に分離します。既存の直接引数上限である `MAX_DIRECT_JVM_PARAM_SLOTS = 240` をそのまま適用し、直接渡せる `v128` 引数を最大 60 個とし、超過分は `AotSpillFrame` 経由で渡します。

`AotSpillFrame` には 6 番目のフィールドとして `@JvmField val v128: LongArray` を追加し、容量 `v128Capacity * 2` で `lo` を `2 * idx`、`hi` を `2 * idx + 1` にインターリーブ格納します。既存の 5 引数コンストラクタ互換性を JVM バイトコード上でも維持するため、`@JvmOverloads` または明示的な 5 引数セカンダリコンストラクタを設け、生成コードの `AotModuleClassEmitter` からは 6 引数コンストラクタを呼び出します。`IrMethodSplitter` の `LocalFrameLayout` にも種別 5 の `LongArray` を追加し、`frameArraySlots` をサイズ 6 へ拡張した上で、`emitFrameAllocations` では `fl.counts[5] * 2` 要素を確保して 1 変数あたり 2 要素で退避します。

グローバル変数については、非共有または不変の `v128` グローバルを `CoreNInstance` 上に `glob_N_lo: Long` と `glob_N_hi: Long` の 2 本のプリミティブフィールドとして展開し、ボックス化を避けます。インポートまたはエクスポートされる可変の共有 `v128` グローバルのみ、`WasmGlobals.kt` へ追加する `@InternalWasm2KtApi class V128Global(@JvmField var lo: Long, @JvmField var hi: Long)` で共有します。不変のインポート `v128` グローバルは `CoreNInstance` コンストラクタで 2 本の `long` 引数として受け取ります。定数式には `IrConstOp.V128Const(val lo: Long, val hi: Long)` を追加します。`AotModuleClassEmitter` の `initGlobals_*` では非共有 `v128` 初期化用のスクラッチローカルスロットを確保し、`IrConstOp.GlobalGet` が共有 `V128Global` および非共有 2 フィールドの双方から `lo` と `hi` を読み出せるようにします。静的 Kotlin 配線層である `AotPlanSupport` と `CompiledExport.Global` でも、不変 `v128` グローバルの 2 フィールド参照およびコンストラクタ 2 引数展開、ならびに Core モジュール間の `v128` 引数展開と `SpillSlotCounter` の 6 種別化を統一して対応します。

スタックとローカル変数の基本命令では、`drop` に対して `POP2` を 2 回出力します。`local.get` は `LLOAD slot` と `LLOAD slot + 2`、`local.set` はスタック上位から `LSTORE slot + 2` と `LSTORE slot` を出力します。JVM には 4 スロット複製命令が存在しないため、`local.tee` はローカル変数スロットの場合に `LSTORE slot + 2`、`LSTORE slot`、`LLOAD slot`、`LLOAD slot + 2` の順で出力し、フレーム配列退避時は一時スクラッチ 4 スロット経由で保存と再積み込みを行います。`select` と分岐アンワインドでも一時スクラッチ 4 スロットを用いて `hi` と `lo` の対を退避・復元します。

### 2. 半ベクトル純粋ヘルパーと `V128Result` によるゼロアロケーション返却

`:runtime-aot` および `:runtime-aot-relaxed-simd` に配置するすべての SIMD 演算ヘルパーは、出力を 64 ビット半ベクトル単位の `long` 1 本、またはスカラー値 1 つとして返すステートレスな静的関数として設計します。これにより、236 命令および 20 命令のどの演算ヘルパーでも、出力バッファ引数、`ThreadLocal`、および一時配列の確保を一切行いません。`i8x16.swizzle`、`i8x16.shuffle`、`narrow`、`extend`、および `extmul` のような半ベクトルをまたぐ命令も、結果の下位 64 ビットを求める呼び出しと上位 64 ビットを求める呼び出しの 2 回に分割します。`i8x16.shuffle` の 16 バイト定数レーンインデックスは下位 8 レーンと上位 8 レーンをそれぞれ 1 本の `long` 定数へパックして渡します。

Wasm 関数が単一の `v128` を返す場合、および `IrMethodSplitter` の事前分割ヘルパーが単一の `v128` を直接返す場合の戻り値型として、`:runtime-aot` に `@InternalWasm2KtApi class V128Result(@JvmField var lo: Long = 0L, @JvmField var hi: Long = 0L)` を定義します。単一 `v128` を返す関数または分割ヘルパーを 1 つでも持つモジュールの `CoreNInstance` に限り、再利用フィールド `@JvmField val v128Ret: V128Result` を 1 つ生成します。呼び出し先関数は `ARETURN` の直前に `inst.v128Ret.lo` と `inst.v128Ret.hi` へ書き込んで `inst.v128Ret` を返し、呼び出し元は `INVOKESTATIC` または `INVOKEINTERFACE` の直後に直ちに `res.lo` と `res.hi` をオペランドスタックへ展開します。

この受け渡しは再帰呼び出し、ホストからの再入呼び出し、および `SessionLoop` による非同期実行に対しても安全です。書き込みから呼び出し元による読み出しまでの間に別の Wasm 関数呼び出しやホスト中断点が一切挟まらないため、同一インスタンス上の再利用フィールドが上書きされる経路が存在しないからです。別モジュールからのインポート関数が `v128` を返す場合も、呼び出し先モジュールが自身の `v128Ret` を `V128Result` として返し、静的 Kotlin 配線である `AotPlanSupport` を通じて呼び出し元が即座に `lo` と `hi` を取り出せるため、追加の変換や確保は発生しません。なお、テストハーネスなど外部から静的関数を直接呼び出す場合は、既存の再利用 `mv_*` タプルホルダと同じ契約に従い、次の関数呼び出しを行う前に戻り値の `lo` と `hi` を読み出して複製します。

複数の戻り値に `v128` を含む場合は、既存の `CoreNInstance$Result_*` タプルクラスを拡張し、各 `v128` 要素に対して `vK_lo: Long` と `vK_hi: Long` の 2 フィールドを持たせます。参照型を含まない多値タプルは既存どおり `CoreNInstance.mv_*` を再利用し、参照型を含む多値タプルは新規インスタンスを生成します。`AotPlanSupport` が別モジュール間で多値タプルを転記する際も、`v128` 要素は `vK_lo` と `vK_hi` の 2 フィールドを転記します。

クロスモジュール `call_indirect` のフォールバック経路である `CoreModuleInstance.invokeIndirect` と `emitExternalDispatchFallback` の `Object[]` 境界では、`v128` の引数と戻り値の双方を `V128Result` で受け渡します。引数では呼び出し元の `lo` と `hi` を `V128Result` へボックス化して渡し、受け手側でアンボックス化します。戻り値では配列が呼び出し後も保持され得るため、`v128Ret` をそのまま格納せず `V128Result(lo, hi)` の新規コピーを格納してエイリアシングを防ぎます。一方、Component Model の非同期組み込み関数向け経路である `RawCallableCoreModule.invokeRaw` と `HostTrampoline` は WIT に `v128` 型が存在しないため、`v128` を引数または戻り値に含む関数は `isPureNumeric` 判定および `emitInvokeRaw` の生成対象から除外し、`LongArray` 境界の既存契約を変更しません。

### 3. 128 ビット線形メモリ操作と展開・R8 ツリーシェイク方針

線形メモリへの SIMD ロード・ストア全 22 命令は、既存のスカラー読み書きと同じ 32 ビット符号なし実効アドレス計算と境界検査を適用します。対象は `0x00` から `0x0B` の 12 命令、`0x54` から `0x5B` の 8 命令、および `0x5C` と `0x5D` の 2 命令です。`v128.load` と `v128.store` は 16 バイト幅の境界検査を 1 回だけ先に行い、範囲外であれば下位 8 バイトすら読み書きせずに `ComponentTrapException` を送出します。これにより、メモリ末尾をまたぐ `v128.store` で部分書き込みが起きない仕様を保証します。`v128.load` は検査済み実効アドレスを用いて下位 8 バイトと上位 8 バイトを連続して読み込み、ヒープ確保なしで 2 本の `long` をスタックへ積みます。`load8x8`、`load16x4`、`load32x2`、スプラットロード、ゼロ拡張ロード、およびレーンロードストアは、対応する 1・2・4・8 バイトの境界検査と読み書きを既存プリミティブと共有します。また、`AotModuleClassEmitter` の固定長メモリ `ByteArray` 高速経路と `WasmBytecodeEmitter.findHoistableMemories` のループホイスト対象に SIMD メモリ命令を含めます。すべてのバイト組み立ては Android API 26 互換のシフトとマスク演算で実装し、`VarHandle` は使用しません。

命令の展開方式は生成バイトコードサイズと R8 縮小効果の均衡を取るため 2 層に分けます。

* バイトコード直接展開の対象
* `:runtime-aot` の独立静的ヘルパーの対象

バイトコードへ直接展開する対象は、`v128.const`、ビット演算 7 命令、`i64x2` のスプラット・抽出・置換・加減乗・符号反転・シフト、`f64x2` のスプラット・抽出・置換、`f32x4` と `f64x2` の `abs` と `neg`、および短い命令列で表現できる `i32x4` のスプラット・抽出・置換と単純 SWAR 演算とします。

`:runtime-aot` の独立静的ヘルパーへ配置する対象は、8・16・32 ビットの飽和演算、比較、シフト、最小最大、平均、縮小・拡張、`extmul`、`extadd_pairwise`、`dot`、`q15mulr_sat_s`、`all_true`、`bitmask`、`popcnt`、`i8x16.swizzle`、`i8x16.shuffle`、`f32x4` と `f64x2` の算術・比較・丸め・`min`・`max`・`pmin`・`pmax`・飽和変換・型変換、ならびに Relaxed SIMD の整数内積 2 命令とします。ヘルパー群は `WasmRelaxedSimdFmaOps.kt` と同様に `@file:JvmName` を付けたトップレベル静的メソッドクラスである `WasmSimdIntOps`、`WasmSimdFloatOps`、`WasmSimdShuffleOps`、および `WasmSimdMemOps` として責務別に配置します。`object` による `INSTANCE` フィールドや `<clinit>`、定数テーブル初期化、および中央の `when` 分岐ディスパッチャを一切置かない規約とします。これにより、R8 はコンポーネントが実際に参照する命令メソッドのみを DEX に残し、SIMD を使わないアプリでは SIMD 関連コードをすべて除去できます。

あわせて、`IrMethodSplitter` の命令サイズ見積もりに SIMD 命令ごとの見積もりバイト数を組み込みます。これにより、SIMD 演算が密集する関数でも HotSpot の 8,000 バイト閾値および ART の 16,383 DEX コードユニット上限を超える前に事前分割が機能します。

### 4. 浮動小数点 NaN 規則と Relaxed SIMD 全 20 命令の写像

固定長 SIMD128 の浮動小数点レーン演算では、WebAssembly 2.0 仕様に従って生ビット保存と NaN 正規化を厳密に使い分けます。`v128` 値が常に `long` 対として保持されるため、ロード・ストア・`v128.const`・スプラット・抽出・置換・シャッフル・`swizzle`・`bitselect`・ビット演算では、シグナリング NaN のペイロードや符号ビットを含めた全 128 ビットが JVM の浮動小数点レジスタ変換を受けずにそのまま保存されます。`f32x4.abs`、`f32x4.neg`、`f64x2.abs`、`f64x2.neg` も符号ビットへのビットマスク演算のみで実装し、NaN ペイロードを保存します。`f32x4.pmin`、`f32x4.pmax`、`f64x2.pmin`、`f64x2.pmax` は仕様どおりの比較式で選択した側の元ビット列をそのまま返します。一方、四則演算、`sqrt`、`ceil`、`floor`、`trunc`、`nearest`、`min`、`max`、`promote_low`、`demote_zero` では、結果が NaN となる場合に既存の `WasmNumerics` と同じ規約で正規 NaN または算術 NaN のビット条件を満たすようにします。

WebAssembly 3.0 の Relaxed SIMD 全 20 命令は、純 JVM 上で単一の決定論的実装を与えます。ただし、プロファイル適合の位置づけは融合積和 4 命令とそれ以外の 16 命令で区別します。

次の 14 命令は固定長 SIMD128 の対応する実装へそのまま委譲します。これにより、WebAssembly 3.0 の Full Profile と Deterministic Profile の双方に適合します。

* `i8x16.relaxed_swizzle`
* `i32x4.relaxed_trunc_f32x4_s` と `i32x4.relaxed_trunc_f32x4_u`
* `i32x4.relaxed_trunc_f64x2_s_zero` と `i32x4.relaxed_trunc_f64x2_u_zero`
* `i8x16`・`i16x8`・`i32x4`・`i64x2` の `relaxed_laneselect`
* `f32x4` と `f64x2` の `relaxed_min` と `relaxed_max`
* `i16x8.relaxed_q15mulr_s`

具体的な委譲先は `i8x16.relaxed_swizzle` を `i8x16.swizzle`、4 つの `relaxed_trunc_*` を対応する `trunc_sat_*`、4 つの `relaxed_laneselect` を `v128.bitselect` とします。4 つの `relaxed_min` と `relaxed_max` は `pmin` や `pmax` ではなく IEEE 規則の `f32x4.min`・`f32x4.max`・`f64x2.min`・`f64x2.max` へ委譲し、`i16x8.relaxed_q15mulr_s` は `i16x8.q15mulr_sat_s` へ委譲します。

新規に実装する整数内積 2 命令である `i16x8.relaxed_dot_i8x16_i7x16_s` と `i32x4.relaxed_dot_i8x16_i7x16_add_s` は、`:runtime-aot` の Android API 26 互換ヘルパーとして実装します。仕様上の第 2 オペランドはビット 7 が `1` の入力で符号付き解釈と符号なし解釈が許容されますが、本実装では第 2 オペランドを符号付き 8 ビット整数として扱います。`i16x8.relaxed_dot_i8x16_i7x16_s` は隣接ペア積の 16 ビットラップ加算とし、`i32x4.relaxed_dot_i8x16_i7x16_add_s` は中間 16 ビット飽和を行わない 32 ビット符号付きラップ積和とします。この定義は公式 `relaxed_dot_product.wast` の `either` 許容範囲と WebAssembly 3.0 Deterministic Profile の双方に適合します。

残る融合積和 4 命令である `f32x4.relaxed_madd`、`f32x4.relaxed_nmadd`、`f64x2.relaxed_madd`、および `f64x2.relaxed_nmadd` は、[ADR-0028](0028-relaxed-simd-android-api-33-requirement.md) に従い `:runtime-aot-relaxed-simd` の `WasmRelaxedSimdFmaOps` で `java.lang.Math.fma` を用いた 1 回丸めで実装します。既存のスカラ関数に加えて 64 ビット半ベクトルを受け取る静的メソッドを追加し、`WasmBytecodeEmitter` から直接呼び出します。WebAssembly 3.0 Deterministic Profile は融合積和 4 命令を 2 回丸めに固定しているため、この 4 命令は Deterministic Profile ではなく WebAssembly 3.0 Full Profile 適合かつ全 JVM・Android API 33 端末間で一貫した 1 回丸め実装という位置づけとします。

### 5. 公式適合テスト・オラクル・性能計測と段階的実施順序

適合検証は `conformance/core-wasm/` に集約します。`conformance/core-wasm/update.sh` の WebAssembly 3.0 仕様コミットへの全面移行と未実装提案の `skip.txt` 管理は Issue #346 で整備しつつ、本設計の実装では `simd/` および `relaxed-simd/` の公式 `.wast` ファイルを段階的に取り込みます。Issue #346 の先行有無にかかわらず、未実装の GC、例外処理、tail-call、memory64、および型付き関数参照のテストが誤って失敗を招かないよう、取り込み対象のディレクトリまたは機能単位の `skip.txt` で境界を明確に管理します。

`wasm-tools 1.258.0` の `json-from-wast` はすでに `v128` 値オブジェクトと `either` アサーションオブジェクトの出力に対応しています。`CoreWasmConformanceTest` では、`Files.list` を再帰走査へ改めて `simd/` と `relaxed-simd/` のサブディレクトリを拾えるようにし、`v128` のレーン型別パーサーと照合ロジック、`either` の複数候補照合、不変 `v128` グローバルのコンストラクタ 2 引数展開、`v128` を含む関数の JVM パラメータ数解決、および再利用 `V128Result` の即時複製を追加します。`simd/` と `relaxed-simd/` の全件がスキップなしで通過することをそれぞれの完了条件とします。

記録型オラクルである `oracle/` で Relaxed SIMD を含むコンポーネントシナリオを扱う場合は、Wasmtime の `Config::relaxed_simd_deterministic(true)` が融合積和 4 命令を FMA 搭載ホストでも 2 回丸めへ固定する点に留意します。したがって、コンポーネントレベルのオラクルシナリオでは 1 回丸めと 2 回丸めの結果が一致する入力を選定し、融合積和の 1 回丸め特有の境界検証は公式 `relaxed-simd/` の `either` テストと単体テストに委ねます。

実装は [ADR-0030](0030-self-contained-core-wasm-binary-parser.md) によるバイナリパーサー置換である Issue #328 を先行させた上で、Issue #352 の Phase 1 基盤実装、Issue #353 の固定長 SIMD128 全 236 命令と公式 `simd/` 適合テストおよび R8・ART の実測、Issue #345 の Relaxed SIMD 20 命令と公式 `relaxed-simd/` 適合テストの順に進めます。Phase 2 完了時に、R8 縮小後の DEX サイズ増分と Host JVM・Android ART 上でのスカラー版との実行時間比較を `docs/explanation/performance.md` へ記録します。

## 結果

### 得られるもの

外部でビルドされた `+simd128` および `+relaxed-simd` コンポーネントがネイティブ共有ライブラリや `jdk.incubator.vector` を導入せずに JVM 17 および Android 上で動作します。固定長 SIMD128 までは Android API 26 互換を維持でき、Relaxed SIMD を使う場合に限って [ADR-0028](0028-relaxed-simd-android-api-33-requirement.md) の Android API 33 要件が働きます。`v128` 値の 2 本 `long` 表現と半ベクトル純粋ヘルパー、および `V128Result` の再利用により、ホットパスにおけるヒープ確保をゼロに抑えられます。また、`@file:JvmName` による独立静的メソッド群の構造により、非 SIMD コンポーネントでは R8 が SIMD 関連コードをすべて除去できます。

### 失うもの・制約

純 JVM によるソフトウェア実装であるため、Android 上や JVM 上でのハードウェア SIMD レジスタによる自動ベクトル化加速は保証されません。本設計の主目的は互換性確保であり、SIMD 多用カーネルではスカラー版 Wasm に対してオーバーヘッドが生じる可能性があります。1 つの `v128` が JVM スロットを 4 つ消費するため、`v128` を大量に使う関数ではローカル変数数とバイトコードサイズが増えやすく、`IrMethodSplitter` による分割頻度が高まります。また、固定長 SIMD128 の 236 命令と Relaxed SIMD の 20 命令に対応するヘルパー群が `:runtime-aot` の非縮小 JAR サイズを増加させます。さらに、融合積和 4 命令は 1 回丸めの `Math.fma` を採用するため、2 回丸めを要求する WebAssembly 3.0 Deterministic Profile とは一致しません。

### 今後必要になること

本 ADR と [ADR-0030](0030-self-contained-core-wasm-binary-parser.md) の承認後、次の順で実装を進めます。

* Issue #328 による自前 Kotlin Core Wasm バイナリパーサーへの置換
* Issue #352 による `v128` 基盤と最小命令群の実装
* Issue #353 による固定長 SIMD128 全 236 命令と公式 `simd/` 適合テストおよび R8・ART 計測
* Issue #345 による Relaxed SIMD 全 20 命令の配線と公式 `relaxed-simd/` 適合テストの通過
