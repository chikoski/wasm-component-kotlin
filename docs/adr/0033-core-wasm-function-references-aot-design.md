# 0033. Core Wasm 3.0 型付き関数参照と一般化参照型 function-references の AOT コンパイラとランタイム設計

* ステータス: 承認
* 日付: 2026-12-27
* 関連: [ADR-0023](0023-custom-wasm-compiler-and-static-jvm-backend.md)、[ADR-0027](0027-aot-only-recorded-oracle-and-self-hosted-decomposer.md)、[ADR-0030](0030-self-contained-core-wasm-binary-parser.md)、[ADR-0031](0031-core-wasm-exception-handling-aot-design.md)、[ADR-0032](0032-core-wasm-tail-call-aot-design.md)、Issue #327、Issue #328、Issue #340、Issue #343、Issue #344、Issue #346

## 背景

WebAssembly 3.0 では従来の `funcref` と `externref` を拡張する型付き関数参照および一般化参照型 `function-references` が標準化されました。この機能群には null 許容性とヒープ型を持つ参照型 `(ref ht)` および `(ref null ht)`、具象関数型インデックスを指すヒープ型、参照型の基本的な部分型関係、および `ref.func` の精密型付けが含まれます。あわせて、非 null 保証命令 `ref.as_non_null`、null 分岐命令 `br_on_null` および `br_on_non_null`、型付き関数参照の呼び出し命令 `call_ref` と末尾呼び出し命令 `return_call_ref`、非デフォルト参照型ローカル変数の初期化状態追跡、ならびに初期化式付きテーブル定義も導入されています。

現在の `main` ブランチでは `aot-compiler` の `IrValType` が 9 種の `enum class` 値に固定されています。`CoreWasmParser` は `0x63` と `0x64` の非 null 抽象参照型および具象インデックス付きヒープ型、テーブル初期化構文 `0x40`、ならびに `call_ref`・`return_call_ref`・`ref.as_non_null`・`br_on_null`・`br_on_non_null` の 5 命令を `UnsupportedWasmFeatureException` で拒否しています。`decomposer/src/lib.rs` の `core_wasm_features()` でも `WasmFeatures::FUNCTION_REFERENCES` はまだ有効化していません。

公式の Core Wasm 3.0 適合テストスイート `conformance/core-wasm/` の `skip.txt` には、Issue #343 に単独帰属する 73 エントリが残っています。内訳は `call_ref.wast`・`return_call_ref.wast`・`br_on_null.wast`・`br_on_non_null.wast`・`ref_as_non_null.wast`・`local_init.wast`・`ref.wast`・`instance.wast` の 8 ファイル一括スキップと、`return_call.wast:3`・`return_call_indirect.wast:3`・`exceptions/try_table.wast:511`・`linking.wast`・`table.wast`・`elem.wast` など 65 件の行単位スキップです。さらに、`function-references` は後続の Issue #344 である WebAssembly 3.0 ガベージコレクション型システムの直接の前提になります。

本リポジトリのランタイム層と生成バイトコードは、JVM 17 と Android API 26 の互換性を維持し、`java.lang.foreign`、`invokedynamic`、`condy`、およびリフレクションを使用しない制約があります。設計にあたっては、既存の `call_indirect` におけるゼロボックス化ディスパッチ経路と R8 縮小後の DEX サイズへ悪影響を出さないことが重要です。加えて、モジュール間で `typeidx` が異なる構造的同値型の照合、DAG 型グラフにおけるシグネチャ長の爆発防止、非デフォルト型ローカルの JVM 検証器対応、ADR-0032 のトランポリン基盤と `return_call_ref` の統合、およびテーブル初期化式に伴うコンストラクタ初期化順序の整合性を実装前に確定させる必要があります。

本 ADR では次の 6 つの論点について設計判断を提案します。

* `IrValType` の一般化参照型モデルと Merkle 構造ダイジェストによる正規化構造シグネチャ
* 基本的な部分型関係・精密型付け・ローカル初期化状態追跡
* 型付き関数参照の実行時表現および `call_ref`・`return_call_ref` のディスパッチ方式
* `ref.as_non_null`・`br_on_null`・`br_on_non_null` のバイトコード生成と `IrMethodSplitter` 整合
* 初期化式付きテーブル定義の検証とコンストラクタ初期化順序
* `decomposer` での機能有効化と公式適合テストスイートの組み込み方針

## 検討した選択肢

### 1. `IrValType` の表現と具象関数型の構造的同値性管理

* `IrValType` を `sealed interface` へ拡張し、具象参照はモジュールローカルの `TypeIndex` を保持した上で、Merkle 構造ダイジェストに基づく正規化構造シグネチャで同値性と部分型を判定する案
* `IrValType` の具象参照を文字列で再帰的にインライン展開した正規化構造シグネチャで比較する案
* `IrValType` の具象参照フィールドに `IrFuncType` オブジェクト自体を直接入れ子で埋め込む案
* 参照型を IR 段階で抽象型 `FUNCREF`・`EXTERNREF`・`EXNREF` へ消去し、パーサー内部だけで具象型を検査する案

第 1 の選択肢は `IrValType` を `sealed interface` へ変更し、既存の数値・ベクトル型はシングルトン `data object`、参照型は `nullable` と `IrHeapType` を持つ `data class Ref` で表す案です。具象ヒープ型は `IrHeapType.TypeIndex` で型インデックスを保持し、モジュール内の型セクションを先頭から昇順に走査して各型の固定長 Merkle 構造ダイジェストを線形時間で計算します。非 `rec` 型の単一定義では自身以前のインデックスしか参照できないため、既定義型 `j < idx` には確定済みの固定長ダイジェストを、直接自己参照 `j == idx` には固定トークン `@0` を供給してハッシュ化することで、有限かつモジュール非依存の iso-recursive 同値キーを得られます。入れ子括弧や文字列長の指数的肥大化が構造的に発生せず、将来の Issue #344 で `rec` グループや `struct`・`array` が加わっても、`IrHeapType` のサブタイプとダイジェスト入力規則を拡張するだけで接続できます。短所として、`IrValType` を `enum class` 前提で網羅分岐している `:aot-compiler` および `:tooling` 内コードの書き換えと、型比較時の型コンテキスト引き回しが必要になります。

第 2 の選択肢は既定義型 `type[j]` の正規化文字列を `?<キー>;` や `!<キー>;` としてそのまま再帰的にインライン展開する案です。人間の目視デバッグは容易ですが、正当な DAG 型グラフである `(type $t0 (func))`、`(type $t1 (func (param (ref $t0) (ref $t0))))` のような連鎖定義に対して文字列長が指数的に増大します。15 段程度で JVMS の `CONSTANT_Utf8` 上限 65,535 バイトを超過して `LdcInsnNode` 出力や ASM クラス生成が失敗し、さらに深い連鎖では `OutOfMemoryError` を招きます。また、入れ子括弧と入れ子終端記号により実行時の `AotDispatchSupport.parseSignature` も複雑化します。

第 3 の選択肢は `Ref` の内部に `IrFuncType` を直接保持して値ベースで比較する案です。型コンテキストの引き回しは不要になりますが、WebAssembly 3.0 の単一型定義で合法な直接自己参照型 `(type $f (func (param (ref null $f))))` を表現できず、構築時や `equals`・`hashCode` 呼び出し時に無限再帰と `StackOverflowError` を引き起こします。

第 4 の選択肢はパーサー通過後に `IrValType` から具象型インデックスと null 許容性を落として `FUNCREF` 等へ消去する案です。既存のバックエンド変更量は小さく抑えられますが、`IrModule` や `CompiledExport` から元の型情報が失われます。その結果、`CoreWasmConformanceTest` でのクロスモジュールリンキング検査や `WasmIrDump` の型出力が破綻し、将来の Wasm GC 実装で IR 全体を再び作り直す必要が生じます。

### 2. `call_ref` の実行時表現とディスパッチ方式

* 既存の `FuncRef` 実行時表現を維持し、`Dispatch_*` クラスのシグネチャ別ディスパッチ基盤を `call_ref` へ共用する案
* 関数シグネチャごとに SAM インターフェースを生成し、各関数を個別の実装クラスとして `invokeinterface` で呼び出す案
* `call_ref` を常に `AotDispatchSupport.invokeExternal` の `Object[]` ボックス化経路で実行する案

第 1 の選択肢は型付き関数参照の実行時表現として既存の `FuncRef` である `FuncRef.Core` と `FuncRef.Host`、および `ref.null` を表す JVM の `null` をそのまま使い、`call_ref` のディスパッチに `AotModuleClassEmitter` の `Dispatch_*` 生成基盤を共用する案です。`call_ref` 対象の正規化シグネチャごとに静的メソッド `callRef_<sigIdx>` を生成し、先頭で `null` 検査のみを行った後に、`ref is FuncRef.Core && ref.owner === inst` なら同一モジュール内のゼロボックス化 `tableswitch`・`lookupswitch` またはチャンク分割ルーターへ直結させます。同じシグネチャで `call_indirect` も出現するモジュールでは、ローカル分岐本体と外部フォールバック本体を共有してメソッド重複を抑えます。他モジュール参照や `FuncRef.Host` は既存の外部フォールバック経路へ流します。長所は既存 `call_indirect` のホットパスと非使用モジュールでの R8 DEX サイズへ一切影響しない点と、同一モジュール内の `call_ref` でボックス化を避けられる点です。短所はクロスモジュール `call_ref` の非純数値シグネチャで `CoreModuleInstance.invokeIndirect` の `Object[]` ボックス化が発生する点です。

第 2 の選択肢は関数シグネチャごとに JVM インターフェースを生成し、参照可能な各関数を個別クラスで包んで `invokeinterface` する案です。クロスモジュール呼び出しでもボックス化を避けられますが、関数数とシグネチャ数に比例してクラス数と DEX メソッド数が増大します。さらに、独立してコンパイルされる複数コアモジュール間で同一インターフェース型を共有できないため、動的なモジュールリンクを扱うテストハーネスと整合しません。

第 3 の選択肢は `call_ref` をすべて `AotDispatchSupport.invokeExternal` 経由にする案です。コード生成は単純になりますが、同一モジュール内の `call_ref` 再帰やコールバックでも呼び出しごとに `Object[]` 配列確保とプリミティブのボックス化が生じ、`call_indirect` に比べて性能が大きく低下します。

### 3. 非デフォルト参照型ローカル変数の JVM 初期化方式

* `CoreWasmParser` で仕様どおりのローカル初期化状態を静的検証し、JVM バイトコードでは従来どおり `ACONST_NULL` でゼロ初期化する案
* 非デフォルト参照型ローカル用のダミーセンチネルオブジェクトを `:runtime-aot` に導入して初期化する案
* `CoreWasmParser` の初期化解析結果を用いて、未定義パスでのみ条件付き初期化命令を挿入する案

第 1 の選択肢は WebAssembly 3.0 仕様の構文スコープに基づくローカル初期化追跡を `CoreWasmParser` へ厳密に実装し、JVM バイトコード側では非パラメータの非 null 参照型ローカルも `ACONST_NULL` および配列の `null` 要素で初期化する案です。JVM の参照型 `FuncRef`・`WasmException`・`Object` はすべて `null` と代入互換であるため、`CheckClassAdapter.verify` と Android ART の検証器を確実に通過します。仕様の静的検証により、到達可能なすべての実行経路で `local.get` より前に必ず `local.set` または `local.tee` が実行されるため、実行時に未初期化の `null` が読み出されることはありません。既存の `LocalFrameLayout`、非フレーム分割ヘルパー、および自己再帰ループの再初期化ともそのまま両立します。短所は、仮にパーサー検証に欠陥があった場合に実行時の `null` 混入を初期化値自体では検知できない点ですが、これは `local_init.wast` と独自境界テストで担保します。

第 2 の選択肢はダミーのセンチネルインスタンスで初期化する案です。`FuncRef` や `WasmException` など型ごとのダミー定数をランタイムへ常駐させる必要があり、`externref` 以外の型で不要なクラスや R8 残存参照が増える割に、正常なモジュールでは一度も読まれません。

第 3 の選択肢は経路解析によって必要な箇所だけ初期化する案です。分岐やループが合流する箇所ごとに JVM 検証器のスタックマップフレーム計算と整合させる複雑さが増すだけで、関数冒頭での `ACONST_NULL` 1 命令を省く利益はほとんどありません。

## 決定

全 6 論点について次のとおり決定します。

### 1. `IrValType` の一般化参照型モデルと Merkle 構造ダイジェストによる正規化構造シグネチャ

`aot-compiler` の `IrValType` を `enum class` から `sealed interface IrValType` へ変更します。数値・ベクトル型は既存の参照箇所とソース互換なシングルトン `data object` とし、参照型は `data class Ref` として表現します。あわせてヒープ型を表す `sealed interface IrHeapType` を導入します。

* `IrValType.I32`、`I64`、`F32`、`F64`、`V128`
* `IrValType.Ref` の `nullable: Boolean` と `heapType: IrHeapType`
* `IrHeapType.Func`、`Extern`、`Exn`、`NoExn`、`TypeIndex`
* `IrValType` コンパニオン上の互換定数 `FUNCREF`、`EXTERNREF`、`EXNREF`、`NULLEXNREF`

本 ADR の範囲で `CoreWasmParser` が受理する抽象ヒープ型は、既存の例外処理を含む `func` の `0x70`、`extern` の `0x6F`、`exn` の `0x69`、`noexn` の `0x74`、および `s33` 非負整数で表される具象型インデックス `TypeIndex` です。これらに対する `0x63` の null 許容参照と `0x64` の非 null 参照の双方を受理します。`readHeapType` で具象型インデックスを読む際は、`decodeBlockType` と同じく `sleb < 0L` に加えて `sleb > Int.MAX_VALUE.toLong()` を範囲外として `IllegalArgumentException` で拒否します。一方、GC 抽象ヒープ型である `any`・`eq`・`i31`・`struct`・`array`・`none`・`noextern`・`nofunc` の `0x6A`〜`0x6E` および `0x71`〜`0x73`、ならびに `0x4E`・`0x4F`・`0x50`・`0x5E`・`0x5F` の `rec`・`sub`・`struct`・`array` 型定義は、Issue #344 の範囲として引き続き `UnsupportedWasmFeatureException` で `feature = "wasm-gc"` として拒否します。

型セクションのデコードでは `type[idx]` のパラメータおよび戻り値に含まれる具象 `TypeIndex(refIdx)` について `refIdx in 0..idx` を検証します。WebAssembly 3.0 では非 `rec` な単一型定義がサイズ 1 の暗黙 `rec` グループとなるため、前方定義済み型と直接自己参照 `idx` は許可し、`idx` より大きい前方参照は不正モジュールとして `IllegalArgumentException` で拒否します。型セクション以外のすべての位置では `refIdx in 0 until irTypes.size` を検証し、範囲外を `IllegalArgumentException` で拒否します。

モジュール間およびモジュール内の構造的同値性を表現するため、各 `IrValType` と `IrFuncType` に対して次の 2 種類の表現を明確に分離します。

* JVM 消去用の単一文字値種別 `erasedCode`
* 実行時ディスパッチおよびリンキング照合用の正規化構造シグネチャ `canonicalSignature`

JVM 消去用の `erasedCode` は `I`、`J`、`F`、`D`、`X`、`R`、`E`、`N` の 8 種のみを返し、すべての `Func` および `TypeIndex` 参照を `R`、`Extern` 参照を `E`、`Exn` および `NoExn` 参照を `N` へ写像します。`AotNames.multiValueKey` と `$Result_*` クラス名および `mv_*` フィールド名は `erasedCode` のみを使用します。これにより、入れ子の型付き関数参照を複数返す関数でも JVM クラス名に記号や過大な長さが混入せず、JVM 上のフィールド型が同一な `$Result_*` クラスを共有できます。同様に、`AotNames.jvmDesc`、`jvmType`、`boxedGlobalInternalName`、`globalSetHelperName`、`loadOpcode`、`storeOpcode`、`returnOpcode`、`LocalFrameLayout.kindOf`、`AotOps.tableGet*`、および `:tooling` の `AotPlanSupport.kt` における値型分岐も、ヒープ型の 3 階層 `Func`/`TypeIndex`・`Extern`・`Exn`/`NoExn` に基づいてそれぞれ `FuncRef`、`Object`、`WasmException` へ一貫して写像します。

正規化構造シグネチャ `canonicalSignature` は型セクションを `0` から昇順に走査する `IrTypeCanonicalizer` によってモジュール単位で一度だけ計算します。各 `type[idx]` に対し、まず `"(<paramTokens>)<resultTokens>"` 形式の `canonicalSignature` 文字列を組み立てます。戻り値が 0 個のときの `<resultTokens>` は `V` とします。この完成した `canonicalSignature` 文字列の UTF-8 バイト列から SHA-256 を計算し、パディングなし Base64URL 符号化した固定長 43 文字を `type[idx]` の Merkle 構造ダイジェスト `digest[idx]` として記録します。`canonicalSignature` のトークン文法は次のとおりとします。

* 数値・ベクトルおよび従来の null 許容抽象参照は 1 文字 `I`、`J`、`F`、`D`、`X`、`R`、`E`、`N`、`Z`
* 非 null 抽象参照は終端記号なしの 2 文字 `!R`、`!E`、`!N`、`!Z`
* 既定義の具象関数参照 `TypeIndex(j)` は `#` サブタグを付けた `?#<digest[j]>;` または `!#<digest[j]>;`
* 直接自己参照 `TypeIndex(idx)` は `@` サブタグを付けた `?@0;` または `!@0;`

既存の値型と null 許容抽象参照 `funcref`・`externref`・`exnref`・`nullexnref` のみを含む関数型では、`canonicalSignature` の出力が現行の `compactSignature` と完全に一致します。具象関数参照に `#` サブタグを付与することで、Base64URL ダイジェストの先頭文字が `R`・`E`・`N`・`Z` であっても非 null 抽象参照 `!R`・`!E`・`!N`・`!Z` とのプレフィックス衝突が構造的に起きず、1 文字先読みの `LL(1)` 文法で一意に解析できます。また、`<digest>` は英数字と `-`・`_` のみで構成され `(`・`)`・`;`・`@` を一切含まないため、入れ子括弧は発生せず、シグネチャ長は DAG 型グラフであってもパラメータ数と戻り値数に対して線形に収まります。`IrFuncType` は構築時に確定済みの `canonicalSignature` を保持し、既存テストが参照する `IrFuncType.compactSignature` は `canonicalSignature` への互換プロパティとして維持します。また、`IrModule` は型インデックスごとの確定済みダイジェスト表を保持し、任意の `IrValType` をモジュール非依存の正規化トークンへ変換できるようにします。

`:runtime-aot` の `AotDispatchSupport.parseSignature` は `sig.indexOf(')')` 依存を廃止し、先頭 `(` からトークン単位で解析してトップレベルの `)` を見つけます。トークン解析器は 1 文字トークンをそのまま読み、`!` の直後が `R`・`E`・`N`・`Z` なら 2 文字の非 null 抽象参照、`?` または `!` の直後が `#` または `@` なら `;` までスキップする具象関数参照として一意に復号します。復号後の 1 バイト実行時マーシャリング種別には既存の null 許容参照コード `'R'`・`'E'`・`'N'`・`'Z'` に加えて、非 null 参照を区別する `'r'`・`'e'`・`'n'` の 3 種を導入します。ここで非 null 抽象参照 `!R` と非 null 具象関数参照 `!#...;`・`!@0;` は `'r'`、`!E` は `'e'`、`!N` と `!Z` は `'n'` へ写像します。`TailCallTrampoline.invokeNonTailCore` と `storeBoxedResults` は全参照コード `'R'`・`'r'`・`'E'`・`'e'`・`'N'`・`'n'`・`'Z'` を `refBuf`・`resRef` で扱い、一方で `LongArray` 境界である `AotDispatchSupport.invokeHost`・`invokeCoreViaIndirect`、および `TailCallTrampoline.invokeHostTarget`・`storeRawResults` は非 null 参照コード `'r'`・`'e'`・`'n'` に対して `0L` と `null` の相互変換を行わず明示エラーで拒否します。同様に、`AotModuleClassEmitter.emitInvokeRaw` の対象関数抽出でも、既存の `V128`・`Exn`・`NoExn` に加えてすべての非 null 参照型を `LongArray` 経路から除外します。

### 2. 基本的な部分型関係・精密型付け・ローカル初期化状態追跡

`CoreWasmParser` の型検証器に、確定済み構造ダイジェストを参照する部分型判定 `isSubtypeOf(actual, expected)` を導入します。数値・ベクトル型は完全一致のみを許可し、参照型 `Ref(nullA, heapA) <: Ref(nullB, heapB)` は次の 2 条件を同時に満たすときに成立します。

* null 許容性の条件 `!nullA || nullB`
* ヒープ型の部分型条件

ヒープ型の部分型条件は同一抽象ヒープ型、構造ダイジェストが一致する `TypeIndex` 同士、任意の `TypeIndex` から `IrHeapType.Func` への拡大変換、および `IrHeapType.NoExn` から `IrHeapType.Exn` への拡大変換のいずれかです。

この部分型関係とあわせて、WebAssembly 3.0 仕様に従って次の 6 箇所の型付け規則を精密化します。

* `ref.func $f` の結果型
* 要素セグメント flags `0..3` の要素型
* `try_table` の `catch_ref` と `catch_all_ref` の例外参照型
* `call_indirect` と `return_call_indirect` のテーブル要素型検査
* `ref.as_non_null`・`br_on_null`・`br_on_non_null` のスタック検証
* `call_ref` と `return_call_ref` のスタックおよび戻り値検証

`ModuleBinaryParser` は全インポート関数および定義関数の型インデックスを保持する `allFuncTypeIndices: IntArray` を持ち、`ref.func $f` は関数本体と定数式の双方で従来の `FUNCREF` ではなく非 null 具象関数参照 `Ref(false, TypeIndex(allFuncTypeIndices[f]))` を積みます。関数インデックス列で表される要素セグメント flags `0`・`1`・`2`・`3` の要素型は非 null の `Ref(false, Func)` とし、式形式で暗黙型を用いる flags `4` のみ `Ref(true, Func)` を維持します。`try_table` の `catch_ref` と `catch_all_ref` がターゲットへ渡す例外参照は非 null の `Ref(false, Exn)` へ精密化します。`call_indirect` と `return_call_indirect` のテーブル要素型検査は厳密一致 `== FUNCREF` から部分型検査 `isSubtypeOf(tableType.elementType, FUNCREF)` へ緩和し、`(ref func)` や `(ref null $t)` のテーブルでも間接呼び出しを許可します。

`ref.as_non_null` はスタック頂上から参照型または多相 `Unknown` をポップし、非参照の `Concrete` 型なら検証エラーで拒否します。`Unknown` なら `Unknown`、具象参照型 `Ref(_, ht)` なら `Ref(false, ht)` を積みます。`br_on_null` はスタック頂上から参照型または `Unknown` をポップし、非参照の `Concrete` 型を拒否した後に `popTypes(target.labelTypes)` を行い、ターゲット宣言どおりの `pushVals(target.labelTypes)` と非 null 化した参照型または `Unknown` を積みます。`br_on_non_null` は `target.labelTypes` が空でないことおよび末尾要素が参照型であることを検証し、空または非参照型なら検証エラーで拒否します。その上で末尾参照型の nullable 版でスタック頂上を `popExpected` し、`prefix = target.labelTypes.dropLast(1)` を `popTypes` した後にターゲット宣言どおりの `pushVals(prefix)` を積みます。`br_on_null` と `br_on_non_null` の双方でポップ前の実スタック型ではなくターゲット宣言型を積み直すことで、WebAssembly GC Issue #516 のサブタイピング回帰ケースに準拠します。`call_ref $x` と `return_call_ref $x` は `requireFuncType(x)` を検証し、スタック頂上から `Ref(true, TypeIndex(x))` を `popExpected` した後に `popTypes(calleeType.params)` で引数型をポップします。`call_ref` は続けて `pushVals(calleeType.results)` を行い、`return_call_ref` は既存の `requireReturnCallResults` で戻り値リストの部分型関係を検証した上で `setUnreachable()` により無条件終端します。

非デフォルト参照型ローカル変数の初期化状態追跡は、`FunctionBodyLowerer` に `localInit: BooleanArray` と、各 `ControlFrame` にそのフレーム内で `false` から `true` へ変化したローカル番号を記録するリスト `newlyInitializedLocals` を追加して実装します。パラメータ `0 until params.size` とデフォルト値を持つローカルは初期状態 `true` とし、非パラメータの非 null 参照型ローカルのみ初期状態 `false` とします。`local.get` は到達不能領域を含め `localInit[idx]` が `false` なら検証エラーで拒否します。`local.set` と `local.tee` は `localInit[idx]` が `false` の場合に `true` へ更新して現在フレームの `newlyInitializedLocals` に追加します。`else` および `end` では現在フレームの `newlyInitializedLocals` に記録された全ローカルを `false` へ戻してクリアします。これにより、ブロックや `if` の分岐内での初期化が外へ漏れない WebAssembly 3.0 仕様の構文スコープ規則を線形時間で検証できます。

JVM バイトコード側では `WasmBytecodeEmitter.emitZeroInitLocal`、`emitFrameNonParamZeroInit`、および非フレーム分割ヘルパーの未初期化ローカル初期化において、非 null 参照型ローカルも他の参照型と同じく `ACONST_NULL` または `null` 配列要素で初期化します。自己再帰ループ化時の再初期化もそのまま適用します。

### 3. 型付き関数参照の実行時表現および `call_ref`・`return_call_ref` のディスパッチ方式

型付き関数参照の実行時表現は既存の `FuncRef` である `FuncRef.Core` および `FuncRef.Host` とし、`ref.null` は JVM の `null` で表します。`:runtime-aot` の `AotOps` には null 時に `"null function reference"` でトラップする次の静的ヘルパー 1 メソッドのみを追加します。

* `AotOps.requireNonNullFuncRef(ref: FuncRef?): FuncRef`

`call_ref` は `AotModuleClassEmitter` の既存 `Dispatch_*` 生成基盤を共用します。モジュール内の全定義関数から `WasmOp.CallIndirect` のシグネチャ集合と `WasmOp.CallRef` のシグネチャ集合を `canonicalSignature` をキーに収集します。`call_ref` が使用するシグネチャには引数 `directParams..., FuncRef, CoreNInstance` を受け取る静的メソッド `callRef_<sigIdx>` を生成し、`ModuleEmitContext` に `callRefDispatcher(funcType)` を追加します。あわせて `AotCoreCompiler.measureEmittedBytes` の `probeCtx` にも `callRefDispatcher` を実装し、適応的メソッド分割のサイズ計測と整合させます。

オーバーフロー引数を持つ `call_ref` を正しく扱うため、`AotModuleClassEmitter` の `maxSpill` 集計には `indirectSignatures` に加えて `callRefSignatures` の全オーバーフロー引数も含めます。これにより、同一モジュール内に同シグネチャの定義関数や `call_indirect` が存在せず、外部由来 `FuncRef` を 240 スロット超の引数で `call_ref` する場合でも `inst.spill` が確実に確保されます。また、`WasmBytecodeEmitter.emitCallRef` でオーバーフロー引数を `inst.spill` へ退避する際は、`emitIndirectCall` の `I32` テーブル添字と異なりスタック頂上が `FuncRef?` 参照であるため、`ASTORE` と `ALOAD` で `FuncRef` スクラッチスロットへ退避・復元します。

`callRef_<sigIdx>` は先頭で `AotOps.requireNonNullFuncRef` を呼んで `null` トラップを判定し、静的型検査により型一致が保証されているためシグネチャ文字列の比較は行いません。続いて `ref is FuncRef.Core && ref.owner === inst` を検査し、一致すれば同一モジュール内の候補関数群に対するゼロボックス化 `tableswitch`・`lookupswitch` またはチャンク分割ルーターへ直結させます。同一シグネチャで `call_indirect` と `call_ref` の双方が使われる場合は、`callIndirect_<sigIdx>` が `AotOps.callIndirectLookup` で `FuncRef` を取得した後に `callRef_<sigIdx>` の非 null 確定済みディスパッチ本体へ委譲する構成とし、ルーターコードと外部フォールバックの重複を避けます。`call_ref` を使わないモジュールには `callRef_*` メソッドを生成しないため、既存 `call_indirect` のホットパスと R8 DEX サイズへの影響はありません。

なお、本 ADR の時点では `sub` による具象関数型間の明示的部分型が存在しないため、`call_ref $t` の候補関数集合は `canonicalSignature` が `$t` と一致する `indirectlyCallableFuncs` で完全に網羅されます。将来の Issue #344 で具象関数型間の部分型を導入する際は、この候補抽出条件を「`$t` の部分型である関数」へ拡張するだけで同一ディスパッチャ構造を維持できます。他モジュール所有の `FuncRef.Core` および `FuncRef.Host` に対しては既存の `emitExternalDispatchFallback` を共用します。

`return_call_ref` は ADR-0032 の 3 カテゴリ分類におけるカテゴリ 2 のトランポリン対応関数へ組み込みます。`WasmBytecodeEmitter.emitReturnCallRef` では、まずスタック頂上の `FuncRef?` へ `AotOps.requireNonNullFuncRef` を適用して `TailCallFrame` を書き換える前に null トラップを確定させます。得られた非 null の `FuncRef` をスクラッチスロットへ退避した上で、`emitStoreValuesToTailFrameBuffers` で引数を `TailCallFrame` へ格納し、既存の `TailCallFrame.setTargetFromFuncRef` を呼び出します。その後、ルート本体では `RETURN`、分割ヘルパー内では余剰スタック要素を `helperEntryHeight` まで破棄して `TAIL_CALL_BLOCK_ID` 出口スタブへ分岐します。`return_call_ref` のみで使われるシグネチャに対しては `Dispatch_*` メソッドを生成しません。また、`TailCallFrame.setTargetFromFuncRef` はすでに `unwrapCoreImportChain` を内蔵しているため、再エクスポート鎖を含むクロスモジュール相互末尾再帰も定数スタック空間で動作します。

### 4. `ref.as_non_null`・`br_on_null`・`br_on_non_null` のバイトコード生成と `IrMethodSplitter` 整合

`WasmOp` に次の 5 命令を追加し、`WasmIrDump` の出力分岐を追従させます。

* `WasmOp.CallRef`
* `WasmOp.ReturnCallRef`
* `WasmOp.RefAsNonNull`
* `WasmOp.BrOnNull`
* `WasmOp.BrOnNonNull`

`WasmBytecodeEmitter` における非 null 保証および null 分岐のバイトコード生成は次のとおりとします。

`ref.as_non_null` は `WasmBytecodeEmitter.emitThrowRef` の既存 null トラップ出力に倣い、`DUP`、`IFNONNULL okLbl`、`POP`、`LDC "null reference"`、`INVOKESTATIC AotTrapSupport.trap`、`POP`、`ACONST_NULL`、`ATHROW`、`okLbl:` のインライン命令列を出力します。ヘルパーメソッド経由で `Object` へアップキャストしないため、スタック上の静的 JVM 型 `FuncRef`・`WasmException`・`Object` が失われず `CHECKCAST` が不要になります。

`br_on_null` は入口スタック頂上の参照に対して `DUP` と `IFNONNULL fallthroughLbl` を出力します。非 null 時はそのまま参照を 1 個残してフォールスルーします。null 時は直後の分岐側で `POP` して複製元の `null` を捨てた上で、`stackBefore.dropLast(1)` を渡して既存の `emitBranchFromStack` を呼び出します。

`br_on_non_null` は入口スタック頂上の参照に対して `DUP` と `IFNULL fallthroughNullLbl` を出力します。非 null 時はそのまま `stackBefore` 全体を渡して既存の `emitBranchFromStack` を呼び出し、末尾参照を含む `target.labelTypes` をターゲットまたは外部出口へ渡します。null 時は `fallthroughNullLbl:` で `POP` して末尾の `null` を捨て、プレフィックスのみを残して継続します。参照型の部分型同士は同一ヒープ階層内で同じ JVM 型へ写像されるため、分岐先合流点で JVM 型の不一致は生じません。

`IrMethodSplitter` および `WasmBytecodeEmitter` の解析パスでは新設 5 命令を次の規則で統合します。

* `computeReachability` で `BrOnNull`・`BrOnNonNull` を `BrIf` 相当の条件分岐、`ReturnCallRef` を無条件終端として扱う
* `computeLiveness` で `CallRef` を `Call`・`CallIndirect` と同じく `liveAfter` と全 `enclosingCatchTargets` 生存集合の和集合、`BrOnNull`・`BrOnNonNull` を `liveAfter` とターゲット生存集合の和集合、`ReturnCallRef` を空集合 `BitSet()` とする
* `nodeMayThrow` で `CallRef` を `true`、`ReturnCallRef`・`RefAsNonNull`・`BrOnNull`・`BrOnNonNull` を `false` とする
* `summarizeNode` で `popCount`・`BranchRef.popArity`・`minTouchHeight`・`estimateInsnBytes` を命令別の正確な消費アリティで設定する
* `scanRootTailCalls` で `ReturnCallRef` を非自己末尾呼び出しとしてカテゴリ 2 へ昇格させる
* `findHoistableMemories` で `CallRef` と `ReturnCallRef` を検出した際にメモリ配列巻き上げを中止する

`summarizeNode` における各命令の消費アリティと見積もりバイト数は次のとおり規定します。`BrOnNull` は `[target.labelTypes..., ref]` を消費するため、`popCount` と `BranchRef.popArity` をいずれも `1 + target.labelTypes.size` とします。`BrOnNonNull` は `target.labelTypes` の末尾自体が参照型であるため、`popCount` と `BranchRef.popArity` をいずれも `target.labelTypes.size` とします。`CallRef` と `ReturnCallRef` の `popCount` は `params.size + 1`、`RefAsNonNull` の `popCount` は `1` とします。`ReturnCallRef` の外部脱出は `TAIL_CALL_BLOCK_ID` を登録し、`estimateInsnBytes` は既存の `ReturnCallIndirect` と整合させて余剰スタック破棄項を含む `32 + params.size * 12 + (stackBefore.size - params.size - 1).coerceAtLeast(0) * 2` とします。

なお、`CoreWasmFeatureScanner` と `WasmBinaryReader` はすでに `0x63`・`0x64` の参照型即値、`0x14`・`0x15`・`0xD4`・`0xD5`・`0xD6` の命令即値スキップを実装済みです。実装時には型付き参照ローカル宣言およびこれら 5 命令の後続に `0xFD` SIMD 命令が続くバイナリの検出回帰テストを追加します。

### 5. 初期化式付きテーブル定義の検証とコンストラクタ初期化順序

`IrTable` に省略可能な初期化式フィールド `val initExpr: IrConstExpr? = null` を追加し、`WasmIrDump.dumpTables` に反映します。`CoreWasmParser.parseTableSection` では先頭バイトが `0x40` の場合に初期化式付きテーブル構文としてデコードします。

初期化式付きテーブルでは、後続の予約バイトが `0x00` であることを検証し、`reftype`、`limits`、および定数式 `init_expr` を順に読み込みます。`init_expr` の検証で参照可能なグローバルは WebAssembly 3.0 仕様どおりインポートされた不変グローバル `importedGlobalTypes` のみとします。一方、先頭バイトが `0x40` でない従来形式のテーブル定義では、要素型が null 許容であることを検証し、非 null 参照型のテーブルに初期化式が欠落している場合はサイズ `0` を含め `IllegalArgumentException` で拒否します。

さらに、`CoreWasmParser.collectDeclaredFuncs`、`AotModuleClassEmitter.collectIndirectlyCallableFuncs`、および `anyFunctionUsesRefFunc` の 3 箇所へ、定義テーブルの `initExpr` に含まれる `IrConstOp.RefFunc` を追加します。これにより、テーブル初期化式で参照された関数が宣言済み集合および `funcRefs` 配列へ確実に登録されます。

`AotModuleClassEmitter.emitMainConstructor` では、初期化式付きテーブルがインポート不変グローバルや `funcRefs` を参照できるよう、定義テーブルの生成位置をステップ 6 の `importedFuncRefs`・`funcRefs` 初期化の直後かつステップ 8 の要素セグメント適用の直前へ移動します。インポートテーブルのフィールド格納は従来どおりステップ 2 に残します。定義テーブルのフィールド `tab_i` は `ACC_PUBLIC or ACC_FINAL` を維持するため、JVM の `final` フィールド代入制約に従い、コンストラクタ `<init>` 本体で `WasmTable` を生成して `PUTFIELD` します。初期値式 `initExpr` が存在する場合は `emitConstExpr` で評価した値を既存の `WasmTable(initialSize, maxSize, initValue)` コンストラクタへ直接渡し、存在しない場合は従来どおり `ACONST_NULL` を渡します。定義テーブル数が極端に多いモジュールのコンストラクタ肥大化を防ぐ必要がある場合は、初期値評価のみをプライベートヘルパーへ逃がして `<init>` から `PUTFIELD` する方式で対応できます。

### 6. `decomposer` での機能有効化と公式適合テストスイートの組み込み方針

`:runtime-aot`、`:aot-compiler`、`:tooling`、およびテストハーネスでのコンパイルと実行を完成させた後、`decomposer/src/lib.rs` の `core_wasm_features()` へ `WasmFeatures::FUNCTION_REFERENCES` を追加します。`plan.json` のスキーマ変更は不要であり、`PLAN_VERSION = 6` を維持します。Component Model の WIT インターフェース境界には Core Wasm の型付き関数参照が露出しないため、公開 Kotlin DSL API、`:runtime-api`、および `:runtime-canonical` には変更を加えません。有効化と同時に `wasm3_feature_flags_match_implemented_subset` と `unimplemented_wasm3_features_are_rejected_by_decomposer` の 2 テストを更新し、型付き関数参照、`call_ref`、および初期化式付きテーブルを持つコンポーネントの分解テストを追加した上で、`decomposer/build-wasm.sh` と `decomposer/regenerate-fixtures.sh` を実行して成果物と事前分解フィクスチャの整合を確認します。

`CoreWasmConformanceTest` のテストハーネスではクロスモジュールリンキング検査である `resolveImportedTables`・`resolveImportedGlobals`・`resolveImportedFuncs`・`resolveImportedTags` を、モジュールローカルの `IrValType` 比較から各モジュールの正規化型表現に基づく比較へ更新します。具体的には、テーブル要素型と可変グローバルは正規化表現の完全一致、不変グローバルは正規化表現上の部分型判定、関数とタグは正規化構造シグネチャの完全一致で検証します。また、`assert_return` における参照値の期待値照合が `(ref null)`・`(ref.func)`・`(ref.extern)` を正しく扱うことを確認します。

`conformance/core-wasm/skip.txt` の整理方針は次のとおりとします。

* Issue #343 単独帰属の全 73 エントリのスキップ解除
* `ref_null.wast` の帰属コメントの Issue #344 単独化と継続スキップ
* 暫定補完テスト `_custom/return_call_core.wast` と `_custom/return_call_indirect_core.wast` の重複部撤去および公式未収録 2 ケースの移管

8 件のファイル一括スキップである `return_call_ref.wast`、`instance.wast`、`br_on_non_null.wast`、`br_on_null.wast`、`call_ref.wast`、`local_init.wast`、`ref.wast`、`ref_as_non_null.wast`、および 65 件の行単位スキップをすべて解除し、公式ファイル上で全件通過させます。`return_call.wast:3` と `return_call_indirect.wast:3` が公式ファイル上で通過するようになるため、ADR-0032 で暫定追加した `_custom/return_call_core.wast` と `_custom/return_call_indirect_core.wast` のうち公式ファイルと重複するケースを撤去します。ただし、両ファイルに含まれる公式未収録の独自境界ケースである `nullexnref-to-exnref` と、共有テーブル経由のクロスモジュール `return_call_indirect` 100,000 回相互再帰および非末尾モジュール多値返却終端の 2 件は、テストカバレッジを後退させないよう `AotTailCallTest.kt` または専用の境界テストへ移管します。`ref_null.wast` は `anyref`・`nullref`・`nullfuncref`・`nullexternref` などの GC 抽象ヒープ型を含むため、帰属コメントを `#344` のみへ整理して継続スキップとします。

さらに、公式テストに含まれない境界条件、分割整合、非同期連携、および性能を検証するため、次の項目を実装 PR で確認します。

* 異なる `typeidx` を持つ複数モジュール間での `call_ref`、`return_call_ref`、再エクスポート鎖、およびホスト関数参照の呼び出しと 256 KiB 小スタック上での深い相互再帰
* 直接自己参照関数型 `(type $f (func (param (ref null $f))))` と 20 段以上の深い DAG 型グラフにおける Merkle 構造ダイジェストの同値性および `CONSTANT_Utf8` 上限余裕、高階関数参照の多値返却 `$Result_*`、ならびに 240 スロット超オーバーフロー引数を持つ `call_ref`・`return_call_ref`
* `IrMethodSplitter` 強制分割下での `call_ref`、`return_call_ref`、`ref.as_non_null`、`br_on_null`、`br_on_non_null`、非デフォルト参照型ローカル変数、および `try_table` 内で `call_ref` 前に書き込んだローカルを catch 側で読む生存解析境界
* `LongArray` 境界と `emitInvokeRaw` における非 null 参照型の拒否動作
* `CoreWasmFeatureScanner` における型付き参照ローカルおよび `0x14`・`0x15`・`0xD4`・`0xD5`・`0xD6` 後続の `0xFD` SIMD 命令検出回帰テストと `animalsnifferMain` による Android API 26 互換検査
* 既存 `call_indirect` ベンチマークおよび Android Release R8 ビルドにおける通常コンポーネントへのサイズ・性能影響がないことの確認

## 結果

### 得られるもの

WebAssembly 3.0 標準の型付き関数参照と一般化参照型 `function-references` が、純 JVM 17 および Android API 26 互換の AOT バックエンドで動作します。`call_ref`、`return_call_ref`、`ref.as_non_null`、`br_on_null`、`br_on_non_null`、非デフォルト参照型ローカル変数、および初期化式付きテーブル定義が一貫して実行可能になり、`conformance/core-wasm/skip.txt` から Issue #343 単独帰属の全 73 エントリを解消できます。Merkle 構造ダイジェストの導入により、深い DAG 型グラフでも正規化シグネチャが線形長に収まり、入れ子括弧のない単純な実行時トークン解析を維持できます。既存の `call_indirect` 経路および `call_ref` を使わないモジュールには追加メソッドが入らないため、既存のゼロボックス化高速パスと R8 縮小後 DEX サイズを維持できます。さらに、`sealed interface IrValType` と `IrHeapType` および正規化構造シグネチャの基盤が整うことで、後続の Issue #344 である Wasm GC 型システムへの拡張経路が明確になります。

### 失うもの・制約

`IrValType` を `enum class` から `sealed interface` へ変更するため、`:aot-compiler` および `:tooling` 内の全 `when` 分岐と値型ヘルパーの更新が発生します。また、`call_ref` を使用するシグネチャごとに `Dispatch_*` 上へ `callRef_*` メソッドが追加され、クロスモジュール `call_ref` の非純数値シグネチャでは既存の `call_indirect` 外部フォールバックと同じく `CoreModuleInstance.invokeIndirect` による `Object[]` ボックス化が発生します。

`return_call_ref` は動的な関数参照先を呼ぶ命令であるため、同一関数を繰り返し呼ぶ場合であっても ADR-0032 の純粋自己再帰ループ化ではなくカテゴリ 2 のトランポリン経由で実行されます。また、`CallRef` または `ReturnCallRef` を含む関数とループでは、`findHoistableMemories` による非固定サイズメモリの配列巻き上げが無効化されます。非 null 参照型をパラメータまたは戻り値に持つ関数は `LongArray` 境界である `RawCallableCoreModule.invokeRaw` および `HostTrampoline` の対象外となります。

`rec` グループによる相互再帰型定義、`sub` による具象型間の明示的部分型、`any`・`eq`・`i31`・`struct`・`array`・`none`・`noextern`・`nofunc` の GC 抽象ヒープ型、および `ref.test`・`ref.cast`・`ref.eq` 命令は本 ADR の対象外であり、Issue #344 完了まで `UnsupportedWasmFeatureException` で拒否されます。

### 今後必要になること

本 ADR の承認後、Issue #343 の実装を次の順序で進めます。

* `:runtime-aot` への `AotOps.requireNonNullFuncRef` 追加、`AotDispatchSupport.parseSignature` のトークン解析および非 null 参照コード `'r'`・`'e'`・`'n'` 対応、`LongArray` 境界での非 null 参照拒否、ならびに単体テスト作成
* `:aot-compiler` の `IrValType`・`IrHeapType`・`IrTable`・`IrTypeCanonicalizer`・`WasmOp`・`WasmIrDump` 拡張と `CoreWasmParser` の一般化参照型・部分型・ローカル初期化追跡・初期化式付きテーブル・5 命令実装
* `AotModel`、`AotCoreCompiler` の `measureEmittedBytes`、`IrMethodSplitter`、`WasmBytecodeEmitter`、`AotModuleClassEmitter`、および `:tooling` の `AotPlanSupport.kt` への追従実装
* `CoreWasmConformanceTest` の正規化型ベースリンキング検査更新、`conformance/core-wasm/skip.txt` の 73 エントリ解除、暫定 `_custom` 2 ファイルの重複部撤去と公式未収録 2 ケースの移管、および独自境界・分割・スキャナテストの追加
* `decomposer/src/lib.rs` での `WasmFeatures::FUNCTION_REFERENCES` 有効化と 2 テスト更新、`decomposer/build-wasm.sh` と `decomposer/regenerate-fixtures.sh` 実行、通常パスと R8 サイズ確認、`docs/STATUS.md` 更新、および CI 全 6 ジョブ検証
