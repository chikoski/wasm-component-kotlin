# 0026. Component Model の `map<K, V>` 型サポート設計

* ステータス: 提案
* 日付: 2026-12-22
* 関連: [ADR-0006](0006-type-mapping.md)、[ADR-0007](0007-canonical-abi-validation.md)、[ADR-0010](0010-wasmtime-lts.md)、[ADR-0014](0014-interface-mappings.md)、[ADR-0015](0015-binary-value-boundary.md)、[ADR-0016](0016-typed-bridge-from-wit-json.md)、[ADR-0017](0017-component-model-conformance-suite.md)、[ADR-0018](0018-async-abi-on-chicory.md)、[ADR-0019](0019-suspending-async-boundary.md)、[ADR-0023](0023-custom-wasm-compiler-and-static-jvm-backend.md)、[ADR-0024](0024-default-backend-and-chicory-role.md)、[ADR-0025](0025-async-aot-wire-layer-r8-stripping.md)、Issue #30、Issue #71、Issue #313

## 背景

公式テストスイート取り込み課題 #30 の中で、`conformance/component-model/test/values/concat.wast` の 463 行目に `map<K, V>` 型を使うコンポーネントが見つかりました。起票当初は `decomposer` で `wasmparser` の map 機能が無効であったため分解に失敗していました。現在は `decomposer/src/main.rs` の `async_features` で `WasmFeatures::CM_MAP` が有効化済みです。しかし `Ctx::ty` が `InterfaceType::Map` を未処理のまま `{"k": "unsupported"}` として出力しているため、ホスト境界で `map<K, V>` 型を直接扱うコンポーネントはビルド時に警告され、実行時に未対応エラーとなります。

さらに、公式 `WebAssembly/WASI` の `docs/ComponentModelFeatures.md` および `specifications/wasi-0.3.1/Overview.md` で、`map<K, V>` 型は WASI 0.3.1 以降の必須 Component Model 機能として採択されました。WASI の各 API が直接使うかどうかにかかわらず、WASI 0.3.1 以降に準拠するランタイムおよびツールチェーンには対応が求められます。WASI 0.3.1 以降の他必須機能である `implements` および `external-id` は #313 へ分離し、本 ADR では `map<K, V>` 型単体のエンドツーエンド対応に向けた設計判断を定めます。

ADR-0010 で固定している現行ツールチェーンの各バージョンを確認したところ、次の構成要素はいずれも `map<K, V>` 型に対応済みです。

* `wasmtime-environ` `=48.0.12`
* `wit-parser` `=0.254.2` および `wit-component` `=0.254.2`
* `wasmtime` `=48.0.12`
* `wasm-tools` `1.258.0`

`wasmtime-environ` `=48.0.12` は `InterfaceType::Map`、`TypeMap`、`entry_abi`、および `value_offset32` を備えています。`wit-parser` `=0.254.2` と `wit-component` `=0.254.2` は `TypeDefKind::Map` の解析、エンコード、デコード、および JSON 出力に対応しています。`wasm-tools` `1.258.0` の `wasm-tools component wit --json` も `{"map": [keyTypeRef, valueTypeRef]}` を出力します。`wasmtime` `=48.0.12` も `Config::wasm_component_model_map`、`Type::Map`、`Val::Map`、および `std::collections::HashMap<K, V>` に対する `ComponentType`・`Lift`・`Lower` 実装を持っています。ただし `WasmFeatures::CM_MAP` は Wasmtime 48 では既定で無効であるため、`rust-bridge/core/src/lib.rs` で明示的に有効化する必要があります。したがって Wasmtime LTS のバージョン引き上げや ADR-0010 の変更は不要です。

一方で、実装に着手する前に確定すべき設計論点が 6 点あります。

* ADR の起番と既存 ADR 注記の方針
* Kotlin 公開 API の型マッピング
* 値型に `ByteArray` を含むマップの `equals` と `hashCode` の扱い
* Wasmtime 型付きブリッジにおける `map<K, V>` の扱い
* `wasmparser` 0.254.2 で未強制のキー型および値型ハンドル制約の検証方針
* 未対応型の番兵として使われている既存 `fixtures/map-type.wasm` テストの移行方針

## 検討した選択肢

### 1. ADR の起番と既存 ADR 注記の方針

* 新規 ADR-0026 の起番
* 既存の承認済み ADR-0006、ADR-0015、および ADR-0016 の直接書き換え

第 1 の選択肢は新規 ADR-0026 を起番して `map<K, V>` 型に関する型マッピング、ワイヤ形式、`plan.json` スキーマ、検証規則、および番兵テスト移行を一元記録する案です。[docs/adr/README.md](README.md) の「一度確定した ADR は書き換えない」という規約に沿い、既存の承認履歴を保ったまま拡張点を追跡できます。承認時には ADR-0023 や ADR-0024 の前例にならい、[docs/adr/README.md](README.md) の ADR-0006、ADR-0015、および ADR-0016 のステータス欄へ `→ ADR-0026` の相互参照を追記します。

第 2 の選択肢は既存の ADR-0006、ADR-0015、および ADR-0016 を直接書き換えて追記する案です。参照先を集約できる利点はありますが、確定済み ADR を変更しない規約に反します。さらに変更点が 3 ファイルへ分散してレビューの見通しが悪くなります。

### 2. Kotlin 公開 API の型マッピング

* 標準の `kotlin.collections.Map<K, V>` への写像
* `List<Pair<K, V>>` または `List<Tuple2<K, V>>` への写像
* 専用のラッパー型 `WitMap<K, V>` の新設

Component Model 仕様の Canonical ABI は `map<K, V>` を `list<tuple<K, V>>` として表現し、重複キーと出現順をそのまま運びます。一方で、仕様はホスト言語のバインディング生成器が重複キーの排除および並べ替えを行うことを許可しており、意味論は後勝ちと定めています。

第 1 の選択肢は `map<K, V>` を Kotlin 標準の `kotlin.collections.Map<K, V>` へ写像し、リフト時の実体型に `LinkedHashMap<K, V>` を使う案です。ADR-0006 のイディオマティックな Kotlin API を提供する方針と一致し、呼び出し側で通常のマップ操作がそのまま使えます。短所として、ゲストから重複キーを含むエントリ列を受け取った場合は `LinkedHashMap.put` により初回出現位置を保ったまま値のみ後勝ちで畳み込まれ、ホストから重複キーを送ることはできません。

第 2 の選択肢は `List<Pair<K, V>>` または `List<Tuple2<K, V>>` へ写像する案です。Canonical ABI のエントリ列と重複キーを非可逆な畳み込みなしでそのまま保持できます。しかし WIT が明示的に `map<K, V>` と `list<tuple<K, V>>` を区別している意図に反し、Kotlin 側でキー検索や構築のたびに変換が必要になります。

第 3 の選択肢は専用の不変ラッパー型を新設する案です。独自の等値比較や重複キー保持などの振る舞いを実装できますが、ADR-0006 で `WitOption` の利用を最小限に抑えた方針と逆行し、呼び出し側へ標準型との相互変換コストを課します。

### 3. 値型に `ByteArray` を含むマップの同値性

* 現行 `addContentEqualityIfNeeded` 方針の維持と既知制約の明記
* `Map`、`List`、および `TupleN` を含む再帰的な内容比較メソッドの生成

第 1 の選択肢は現行の `WitToKotlinPoetConverter.addContentEqualityIfNeeded` と同じく、直接 `ByteArray` または `ByteArray?` のフィールドを持つ `record` と `variant` にのみ `contentEquals`、`contentHashCode`、および `contentToString` を生成する案です。`map<K, list<u8>>` をフィールドに持つ `record` や `variant` では `Map` 内の `ByteArray` が参照比較となる既知制約が残ります。一方で、既存の `List<ByteArray>` および ADR-0006 の `TupleN` と挙動が一貫し、生成コードの複雑化と R8 適用後のメソッド数増大を抑えられます。

第 2 の選択肢は `Map`、`List`、および `TupleN` の入れ子を再帰的に検査して内容比較の `equals`、`hashCode`、および `toString` を生成する案です。`record` 内の `Map<String, ByteArray>` をそのまま `==` で比較できる利点があります。しかしネストの深さに応じた補助コード生成とテスト範囲が大きく広がり、`map<K, V>` 導入のスコープを超えます。

### 4. Wasmtime 型付きブリッジにおける `map<K, V>` の扱い

* `std::collections::HashMap<K, V>` への写像
* `map<K, V>` を含む関数の汎用 `Val::Map` 経路へのフォールバック

`wasmtime` 48.0.12 の型付き API は `HashMap<K, V>` と `TryHashMap<K, V>` にのみ `ComponentType`、`Lift`、および `Lower` を実装しています。`BTreeMap` など決定的な順序を持つ型への実装はなく、トレイト内部は非公開かつ `unsafe` です。

第 1 の選択肢は `TypedBridge.kt` で `WitTypeDefKind.MapType` を `std::collections::HashMap<K, V>` へ写像する案です。ADR-0015 および ADR-0016 の目的どおり、動的 `Val` 変換を避けた型付き呼び出しを同期型全体へ揃えられます。既存の `TypedBridgeDifferentialTest` が強制している汎用フォールバック 0 件の検査とも整合します。短所として、Rust 標準の `HashMap` は `RandomState` を用いるため、Guest から Host への戻り値だけでなく Host から Guest への引数でもエントリ順序が非決定的になります。したがって `concat.wast` のようにマップを引数に取りエントリ順に処理して文字列などを返すゲスト関数では、戻り値がマップでなくても型付きブリッジだけ他バックエンドと出力が一致しません。さらにホストインポート引数に重複キーがある場合も、型付きブリッジでは Rust 側で先に重複が排除されます。

第 2 の選択肢は ADR-0016 の「型付きで表せない関数は関数単位で汎用経路へフォールバックする」仕組みを用い、`map<K, V>` を引数または戻り値に含む関数を汎用 `Val::Map` 経路へ委譲する案です。汎用ブリッジは `Val::Map` の `Vec<(Val, Val)>` により順序と重複キーをそのまま保持するため、順序依存のゲスト関数を含めて `AOT`、`CHICORY`、および Wasmtime 汎用ブリッジと挙動が一致します。短所として、`map<K, V>` を含む関数では動的 `Val` の変換コストが残り、`TypedBridgeDifferentialTest` でも `map` を含む関数を意図的フォールバックとして扱う調整が必要になります。

### 5. `wasmparser` 0.254.2 におけるキー型と値型ハンドルの未検証ギャップ

* `decomposer` へのバイナリ検証パス追加と下流の防御的検査の併用
* 下流の防御的検査のみによる運用とバイナリ検証の先送り

ピン留め版の `wasmparser` 0.254.2 はバイナリ検証時に `CM_MAP` フラグしか検査しておらず、Component Model 仕様のキー型 11 プリミティブ制限も値型 `V` へのハンドル含有禁止も拒否しません。`wit-parser` 0.254.2 も WIT 構文解析時にキー型のみを検査し、値型へのハンドル含有禁止は未検査です。

第 1 の選択肢は `decomposer/src/main.rs` へ仕様準拠のバイナリ検証パスを追加して不正な `map<K, V>` を分解時に拒否し、あわせて下流の `AsyncAbi`、`WitToKotlinPoetConverter`、`DirectAotComponentEmitter`、および `TypedBridge` でも防御的検査を維持する案です。仕様の `conformance/component-model/test/validation/map.wast` に沿った検証を分解段階で満たせます。不正キー型が `TypedBridge` の Rust コンパイル失敗へ流れ込む事故も防げます。`decomposer` のバイナリサイズはごくわずかに増えますが、既存の `validate_task_return` と同じ方針で保守できます。

第 2 の選択肢は `decomposer` 側では検証を追加せず、ランタイムやコード生成側の防御的検査だけで対処する案です。`decomposer` の変更は小さくなりますが、仕様違反のコンポーネントが分解を通過してしまいます。結果としてバックエンドごとにエラーの発生箇所とメッセージが食い違います。

### 6. 既存 `fixtures/map-type.wasm` 番兵テストの移行方針

* `WasmFeatures::CM_FIXED_LENGTH_LISTS` 有効化と `fixtures/fixed-length-list.wasm` への移行
* 合成 `plan.json` のみによる未対応型検証への縮小

現在 `fixtures/map-type.wasm` は、未対応型がビルド時警告および実行時遅延エラーになることを検証する番兵として次の 3 ファイル、計 4 テストケースで使われています。

* `tooling/src/test/kotlin/wasm2kt/tooling/ComponentBuildTest.kt`
* `tooling/src/test/kotlin/wasm2kt/tooling/aot/AotComponentBuildTest.kt`
* `gradle-plugin/src/functionalTest/kotlin/wasm2kt/gradle/Wasm2KtPluginFunctionalTest.kt`

`ComponentBuildTest.kt` には 2 件、`AotComponentBuildTest.kt` と `Wasm2KtPluginFunctionalTest.kt` には各 1 件のテストがあります。

第 1 の選択肢は `decomposer/src/main.rs` で `WasmFeatures::CM_FIXED_LENGTH_LISTS` を有効化し、`wasmtime-environ` 48.0.12 の `InterfaceType` で唯一残る未対応バリアント `FixedLengthList` を使う新規番兵フィクスチャ `fixtures/fixed-length-list.wasm` へ 4 テストケースを移行する案です。`wasm-tools` 1.258.0 が `(list u32 2)` のパースおよび `--features=cm-fixed-length-lists` での検証に対応していることは確認済みです。Gradle プラグインの `.wasm` 分解から `wasm2ktCheck` までのキャッシュ動作と `failOnUnsupportedFeatures` を実バイナリでそのまま検証し続けられます。

第 2 の選択肢は合成 `plan.json` を使うユニットテストだけを残し、Gradle プラグインの実コンポーネント検証を廃止または別機能へ差し替える案です。`decomposer` に未対応機能のフラグを増やさずに済みますが、`wasm2ktDecompose` から `wasm2ktCheck` までを通した未対応型警告の回帰検証が失われます。

## 決定

全 6 論点について第 1 の選択肢を採用し、次の仕様で `map<K, V>` 型をエンドツーエンドにサポートします。

### 1. ADR の位置づけとバックエンド対象範囲

本仕様は新規 ADR-0026 として記録し、既存の承認済み ADR 本文は書き換えません。本 ADR の承認時に [docs/adr/README.md](README.md) の ADR-0006、ADR-0015、および ADR-0016 のステータス欄へ `→ ADR-0026` を追記します。ADR-0010 の Wasmtime 48 LTS および `wasm-tools` 1.258.0 の固定方針は据え置きます。対象バックエンドは ADR-0023 および ADR-0024 の構成に従い、既定の `AOT` バックエンドの Phase 1 互換層と Phase 2 静的直接結合、オプトアウトおよび検証用の `CHICORY` バックエンド、ならびに同期参照実装の `Wasmtime` 汎用ブリッジおよび型付きブリッジのすべてとします。

### 2. Kotlin 公開 API 型マッピングと `ByteArray` および JVM 互換性

Kotlin の生成コードでは `map<K, V>` を標準の `kotlin.collections.Map<K, V>` へ写像します。リフト時の実体型には挿入順を保持する `LinkedHashMap<K, V>` を使用します。重複キーに対して `LinkedHashMap.put` を行うと、初回出現位置を保持したまま値のみが後勝ちで更新されます。値型が `option<V>` である `map<K, option<V>>` は `Map<K, V?>` となり、`LinkedHashMap` が `null` 値をそのまま保持します。KDoc の型表記は `map<K, V>` とします。

`:runtime-api`、`:runtime-canonical`、`:runtime-aot`、`:runtime-chicory`、`:runtime-wasi`、および生成コードは JVM 17 と Android API 26 互換を維持します。そのため JDK 19 で追加された `LinkedHashMap.newLinkedHashMap` は使わず、JVM 17 互換の `LinkedHashMap` コンストラクタを使用して `animalsnifferMain` の通過を保ちます。

`map<K, list<u8>>` のように値型に `ByteArray` を含む場合、`record` や `variant` の生成クラスでは現行の `addContentEqualityIfNeeded` の対象を広げず、`Map` 内の `ByteArray` が参照比較となることを ADR-0006 の `TupleN` と同様の既知制約として維持します。

### 3. Canonical ABI・エラー境界・バイナリワイヤ形式・`plan.json` v6

Component Model 仕様の despecialize 規則に従い、`map<K, V>` の Canonical ABI 表現は `list<tuple<K, V>>` と同一とします。アラインメントは `4`、サイズは `8`、フラット表現は `i32` が 2 個です。要素のレイアウト、空マップ時のアラインメント検査、境界検査、長さ上限検査、および `cabi_realloc` 呼び出しは `list<tuple<K, V>>` と同一の規則で揃えます。

異常系の例外種別と poison 規則は ADR-0007 に厳密に従います。ゲスト起因の違反である空マップを含むポインタのアラインメント違反、範囲外ポインタ、長さ上限超過、エントリ内の不正 UTF-8・UTF-16・`char`・判別子、および不正な `cabi_realloc` 戻り値は `ComponentTrapException` とし、インスタンスを poison します。ホスト起因の違反であるエントリ数と要素サイズの積の上限超過、孤立サロゲートを含む文字列キー、および不正な `CodePoint` キーは `IllegalArgumentException` とし、インスタンスを poison しません。ワイヤ形式の破損や残バイト不足は `IllegalStateException` とします。

ADR-0015 のタグなしバイナリワイヤ形式では、`map<K, V>` を `u32` のエントリ数に続けて各エントリのキーと値を順に書き出す形式とします。`list<tuple<K, V>>` と同じバイト列です。ネストした `list<map<K, V>>` や `map<K1, map<K2, V>>` における上限検証のため、`map<K, V>` 自体の最小エンコード長は `4` バイトとします。マップ内の各エントリを読み取る際の最小要素サイズはキーと値の最小エンコード長の飽和加算値を用います。有効なキー型は常に 1 バイト以上であるため、ゼロサイズ値型である `map<u8, record{}>` や `map<bool, tuple<>>` でも最小要素サイズは 1 バイト以上になります。

`plan.json` には型記述子 `{"k": "map", "key": <T>, "value": <T>}` を追加します。スキーマ変更に伴い、`decomposer/src/main.rs` の `PLAN_VERSION`、`ComponentPlan.SUPPORTED_VERSION`、および `BuildPlan.SUPPORTED_VERSION` を同時に `5` から `6` へ引き上げます。同梱 `decomposer/dist/wasm2kt-decompose.wasm`、`runtime-chicory/src/test/resources/components/` の分解済みフィクスチャ、および `"version": 5` をハードコードしている `ComponentBuildTest.kt` と `AotCoreCompilerTest.kt` も同じ PR で更新します。

### 4. 同期 AOT Phase 2・非同期 ABI・ADR-0014 `with` 境界

同期 `AOT` バックエンドの Phase 2 静的直接結合では、`DirectAotComponentEmitter` が `WitWriter`、`WitReader`、`WitType`、`Lowerer`、および `Lifter` を参照せず、`DirectCanonicalAbi` と `LinearMemory` へ直接展開します。これにより ADR-0023、ADR-0024、および ADR-0025 で定めた同期経路の R8 ワイヤ層除去境界を維持します。`DirectAotComponentEmitter` では `isFixedPod` で `WitType.MapOf` を `false` とし、文字列キーや非 POD 値型を lower するループで `cabi_realloc` や `memory.grow` を跨いで `mem.backingArray()` をキャッシュしない不変条件を守ります。あわせて `AotPlanSupport` の `FuncTypePool` および `AotBindingModel` の `AotTypeInfo` に `MapOf` と `MapInfo` を追加します。

ADR-0014 の `with` による外部ライブラリ対応付けを保ち、`WitToKotlinPoetConverter` と `TypedBridge` の `interfaceDependencies` 走査へ `MapType` を追加します。同期 AOT で `with` 対応付けされたホストインポートが `map<K, V>` を扱う場合は、現行の `AotMappedImportBridge` を通じて Phase 1 共通のワイヤ境界および `Lowerer`・`Lifter` で処理します。

非同期経路では `AsyncAbi.kt` の `containsHandles`、`containsBorrow`、`sameWitType`、`fixedWireSize`、`HostWritableBuffer.rewriteToHost`、`HostReadableBuffer.skip`、`HostReadableBuffer.validate`、および `HostReadableBuffer.rewriteFromHost` に `WitType.MapOf` を明示追加します。特に `skip` と `validate` は末尾が `else -> r.int()` のフォールバックになっているため、明示分岐でエントリ数上限と残バイト数検査を実装し、`stream<map<K, V>>`、`future<map<K, V>>`、およびハンドルとマップが同居する複合型を安全に扱います。

### 5. Wasmtime 汎用ブリッジと型付きブリッジの扱い

`rust-bridge/core/src/lib.rs` の `get_shared_engine` で `config.wasm_component_model_map(true)` を有効化します。汎用ブリッジの `wire.rs` では `min_encoded_size` に `Type::Map(_) => 4` を追加し、`read_val` と `write_val` で `Val::Map` の `Vec<(Val, Val)>` 順序を保ったままワイヤ形式と相互変換します。

型付きブリッジの `TypedBridge.kt` では `WitTypeDefKind.MapType` を `std::collections::HashMap<K, V>` へ写像します。`HashMap` の `RandomState` による反復順序非決定性を踏まえ、差分テストでは順序に依存しないマップ処理の検証およびマップ内容の順序非依存比較を行います。エントリ順序および重複キー保持の厳密検証は `AOT`、`CHICORY`、および Wasmtime 汎用ブリッジで実施します。なお、本 ADR の承認判断において参照実装間の順序の一致を優先する結論となった場合は、第 2 の選択肢である `map<K, V>` を含む関数の汎用 `Val::Map` フォールバックへ切り替え可能です。

### 6. `wasmparser` 0.254.2 未検証ギャップへの対応

`decomposer/src/main.rs` へ `map<K, V>` 専用のバイナリ検証パスを追加し、次の 2 条件を分解時に強制します。

* キー型の 11 プリミティブ制限
* 値型へのハンドル含有禁止

キー型 `K` は浮動小数点数と `error-context` を除くプリミティブ 11 種、すなわち `bool`、`s8`、`u8`、`s16`、`u16`、`s32`、`u32`、`s64`、`u64`、`char`、`string` のみ許可します。`ComponentValType::Type(idx)` を経由したプリミティブエイリアスも `ValidatedDefinedType::Primitive` まで解決して判定します。値型 `V` は `own`、`borrow`、`stream`、`future`、および `error-context` を推移的に含まないことを検査します。特に `wasmparser` 0.254.2 では `error-context` が `PrimitiveValType::ErrorContext` として表されるため、プリミティブ分岐で見落とさないよう明示拒否します。検証対象は `Payload::ComponentTypeSection`、ネストした `Payload::ComponentSection`、および `ComponentType::Instance` と `ComponentType::Component` 内のローカル型宣言まで走査します。

あわせて下流の `AsyncAbi`、`WitToKotlinPoetConverter`、`DirectAotComponentEmitter`、および `TypedBridge` でも防御的検査を維持します。`TypedBridge` では不正キー型またはハンドル含有値型を検出した場合、汎用経路へフォールバックせず `IllegalArgumentException` で生成を拒否します。なお、`rust-bridge` の Wasmtime 汎用ブリッジは `decomposer` を経由せず直接 `wasmtime` 48.0.12 で `.wasm` を読み込むため、汎用ブリッジ単体では不正キーやハンドル値型を拒否しない非対称が残ります。

### 7. 既存番兵テスト 4 件の移行と検証用フィクスチャ整備

`decomposer/src/main.rs` で `WasmFeatures::CM_FIXED_LENGTH_LISTS` を有効化し、`InterfaceType::FixedLengthList` は引き続き `{"k": "unsupported"}` として出力します。`fixtures/fixed-length-list.wasm` を新設し、`ComponentBuildTest` 2 件、`AotComponentBuildTest` 1 件、および `Wasm2KtPluginFunctionalTest` 1 件の計 4 テストケースを `fixtures/map-type.wasm` から移行します。

既存の `fixtures/map-type.wasm` は `realloc` が常に `1024` を返し `size` が件数のみを返すスタブ実装であり、非空マップで文字列キーなどを渡すと線形メモリ領域を上書きします。そのため、エントリ内容の往復、複数キー型、空マップ、ネストしたマップ、ゼロサイズ値型、重複キー、ホストインポート経由の往復、および `stream<map>` の検証には、バンプアロケーターを備えたフィクスチャへの拡充または新規フィクスチャの追加を行います。あわせてテスト基盤の `JsonWire.kt` と `WastValues.kt` では非文字列キーと重複キーをそのまま表現できるエントリペア配列 `[[k, v], ...]` 形式で `JsonWitType.MapOf` に対応します。

## 結果

本決定により、ADR-0010 の Wasmtime 48 LTS 固定を維持したまま、WASI 0.3.1 以降の必須機能である `map<K, V>` 型を全バックエンドおよびコード生成へ一貫導入できます。同期 `AOT` Phase 2 の R8 ワイヤ層除去境界と JVM 17・Android API 26 互換性を維持しつつ、`decomposer` のバイナリ検証によって仕様の `validation/map.wast` 相当の制約を分解段階で強制できます。

一方で、次のトレードオフと制約が残ります。

* `plan.json` バージョン引き上げに伴う成果物の再生成
* `Map` 内の `ByteArray` に対する参照比較の制約
* Wasmtime 型付きブリッジにおけるエントリ順序の非決定性と重複キー早期排除
* Wasmtime 汎用ブリッジ単体における未検証入力の非対称性
* `WasmFeatures::CM_FIXED_LENGTH_LISTS` 有効化に伴う副作用と将来の番兵再見直し

`plan.json` のバージョンが `5` から `6` へ上がるため、既存の分解済みアーティファクト、`decomposer` 同梱 wasm、およびバージョン `5` を固定しているテストの一斉更新が必要になります。`map<K, list<u8>>` をフィールドに含む `record` や `variant` では、`Map` 内の `ByteArray` が参照比較となる既知制約が残ります。

Wasmtime 型付きブリッジは `std::collections::HashMap<K, V>` を用いるため、ゲストへ渡す引数およびゲストから受け取る戻り値の双方でエントリ順序が非決定的になります。またホストインポート引数に重複キーがある場合は Rust 側で先に畳み込まれます。加えて、`rust-bridge` は `decomposer` を通さず `wasmtime` 48.0.12 を直接呼ぶため、`wasmparser` 0.254.2 が未検証の不正 `map` 型を汎用ブリッジ単体では拒否できない非対称が残ります。

`decomposer` で `WasmFeatures::CM_FIXED_LENGTH_LISTS` を有効化すると、`fixed-length-list` を含むコンポーネントは既定の `failOnUnsupportedFeatures = false` で `wasm2ktCheck` を警告通過した後に `wasm2ktGenerate` の `WitAst.kt` で `SerializationException` となります。これは従来の `map-type.wasm` と同じ挙動です。また将来 `conformance/component-model/test/validation/` を取り込む際には機能フラグ既定オフを前提とする検証ケースとの調整が必要になり、将来 `fixed-length-list` に対応する際には番兵フィクスチャを再度見直す必要があります。

本 ADR の承認後に Issue #71 の実装 PR を進め、`docs/STATUS.md`、日英の `docs/reference/type-mapping.md`、`docs/type-mapping-and-dsl.md`、日英の `feature-support.md` と `troubleshooting.md`、`fixtures/README.md`、および `CHANGELOG.md` をあわせて更新します。
