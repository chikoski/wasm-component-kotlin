# Issue 313 implements と external-id 対応方針の検討メモ

本ドキュメントは [#313](https://github.com/chikoski/wasm-component-kotlin/issues/313) のうち、`implements` と `external-id` の対応方針に関する設計議論と仕様検証の記録です。WASI 0.3.1 の必須要件に含まれる `map<K, V>` 型については [ADR-0026](../adr/0026-map-type-support.md) および PR #321 で対応が完了しているため、本メモでは扱いません。[ADR-0027](../adr/0027-aot-only-recorded-oracle-and-self-hosted-decomposer.md) による AOT 専用アーキテクチャへの一本化、記録型 Wasmtime オラクルの導入、および `decomposer` のセルフホスト化を前提としています。そのうえで、現時点の検討方針、仕様検証で判明した事実、および ADR 策定に向けて詰めるべき不明点を整理しています。

## 1. 背景とツールチェーンの現状

公式 `WebAssembly/WASI` の仕様では WASI 0.3.1 以降に準拠するランタイムとツールチェーンに対し、`implements` と `external-id` への対応を必須としています。`implements` は素の名前を持つインスタンスの import と export に付ける属性です。`external-id` は素の名前や完全修飾インターフェース名を含む各 import および export 項目に付ける属性です。一方で、現行の [ADR-0011](../adr/0011-qualified-interface-keys.md) と [ADR-0012](../adr/0012-world-at-package-top-level.md) は、パッケージ定義インターフェースとその完全修飾名および Kotlin パッケージの 1 対 1 対応を前提としています。そのため、同一の WIT インターフェースを異なるラベルで複数個 import または export する構成を想定していません。

現在のリポジトリ構成は [ADR-0027](../adr/0027-aot-only-recorded-oracle-and-self-hosted-decomposer.md) により `rust-bridge`、`:runtime-wasmtime`、および `:runtime-chicory` を廃止し、AOT バックエンドへ一本化されています。固定している依存ツールチェーンを確認したところ、対象機能の基礎的な解析と変換の機能はすでに備わっています。`decomposer/` が `wasmtime-environ` 48.0.12 経由で利用する `wasmparser` 0.254.2 と `wasmtime-environ` 48.0.12 本体は、`implements` と `external-id` を含むバイナリの検証と変換に対応しています。同じ `decomposer/` 内の `wit-parser` 0.254.2 はインメモリ `.wit` パースと WIT JSON 出力で、`wit-component` 0.254.2 は `.wasm` からの WIT JSON デコードで、それぞれこれらの構文と属性に対応しています。テストと開発用途で用いる `wasm-tools` 1.258.0 も同様に対応しています。記録型オラクルである `oracle/` の `wasmtime` 48.0.12 にも設定フラグ `Config::wasm_component_model_implements` が存在します。これらの解析、変換、および設定フラグが揃っているため、Wasmtime LTS を維持したまま設計へ着手できます。ただし、Wasmtime 側のドキュメントには同機能が開発途上である旨が明記されています。そのため、オラクルでの実機検証を前提に進める必要があります。

## 2. implements の設計方針

`implements` による名前付きインターフェースのエクスポートについては、以下の 5 点を軸に方針を整理しました。本節で用いる `a.R`、`b.R`、`b.f` といった記述は名前空間の対応を示す擬似表記です。実際の Kotlin パッケージ階層や ADR-0011 の import と export の分離構造との対応は、第 5 節の未決定事項で扱います。

* 左辺の名前空間化とディスパッチキー
* パッケージ ID と WIT インターフェース名によるデータ型の共有
* インターフェース内で直接定義されたリソースの表現
* 別インターフェースから use されたリソースの表現
* 複合型や非同期型を経由するリソース受け渡しへの実行時検査

1 点目として、`implements` の左辺にある素の名前を、エクスポートされるシンボルの名前空間と実行時ディスパッチキーの基準として利用します。たとえばインターフェース `a` を `b` と `c` の 2 つの名前でエクスポートする場合、`a` に定義された関数 `f` は `b.f` と `c.f` として区別されます。Component Model の適合テスト `conformance/component-model/test/validation/attributes.wast` でも確認できるとおり、コンポーネントのリンクやエクスポートで使われる実体名は左辺の素の名前です。左辺を名前空間とディスパッチキーの基準とする設計はバイナリ仕様とも一致します。

2 点目として、インターフェース `a` の内部で定義および参照されているデータ型は、パッケージ ID と WIT インターフェース名から決まる名前空間 `a` に集約します。`record`、`variant`、`enum`、および `flags` といったデータ型は `a` に 1 つだけ定義します。`b` や `c` の名前空間にはデータ型の実装クラスを重複生成しません。これにより複数実装間でデータ型をそのまま共有でき、生成コード量や Android の DEX サイズの増加も抑えられます。また、Kotlin の `sealed interface` は同一パッケージ内でしか直接のサブタイプを定義できない制約があります。`variant` を `a` に 1 つだけ置く形であれば、この言語制約にも反しません。

3 点目として、インターフェース `a` の内部で直接定義された `resource R` は `a.R` を Kotlin のインターフェースとして定義します。そのうえで、`b.R` と `c.R` を `a.R` の実装クラスとしてそれぞれの名前空間へ生成します。`a.R` は `AutoCloseable` を継承し、インスタンスメソッドを定義します。コンストラクタ、静的関数、および各ラベル固有のメソッド呼び出しと破棄処理は `b.R` と `c.R` に実装します。`a` に定義された `record S` が `R` に依存する場合も、インターフェース `a.R` をメンバーとする単一の Kotlin クラス `a.S` として定義できます。この構成により、`b` と `c` に置く型定義はリソースの具象クラスのみになります。

このリソース分離は手元の `wasm-tools` 1.258.0 を用いた検証結果とも整合しています。`a` の内部で直接定義された `resource R` を `export b: a` と `export c: a` で出力した場合、コンポーネントバイナリでは `b` と `c` のそれぞれに独立した `(export "r" (type (sub resource)))` が生成されます。Component Model ではリソース型は生成的であり、インスタンスごとに別のリソース型 ID とハンドルテーブルが割り当てられます。したがって、`c` で作られた `R` のハンドルを `b` の関数へ渡すことは仕様上も実行時も成立しません。渡した場合は記録型オラクルに用いる Wasmtime および本プロジェクトの AOT ランタイムのいずれでも型不一致エラーまたはトラップになります。なお、`b` と `c` で同一のリソース型を共有するコンポーネントを手書きで作成して `wasm-tools component wit` へ通したところ、デコーダが前提違反で失敗することも確認しました。

4 点目として、`resource R` が別の共有インターフェース `types` で定義され、`a` が `use` によって参照している場合は単一の具象型として扱います。同じ手順で `wasm-tools component wit` の出力を確認したところ、`types` 側だけに `(type (sub resource))` が 1 つ生成されました。`b` と `c` はどちらもその型へのエイリアス `(type (eq ...))` を参照しています。この場合はリソース型 ID もハンドルテーブルも共通です。`types` の名前空間に単一のクラス `types.R` を生成すれば、`b` と `c` の間で同じリソースを相互に渡せます。

5 点目として、`a.S` がインターフェース `a.R` をメンバーに持つ構成では、`c` から得た `c.R` を `a.S` に入れて `b` の関数へ渡す記述がコンパイルを通過します。同様の現象は `variant`、`tuple`、`list`、`option`、`result`、および PR #319 で対応済みのハンドルを含む `stream` と `future` でも起こります。そのため、`b` 側の lower 処理では受け取った `a.R` が実際に `b.R` のインスタンスであるかをコンポーネント呼び出し前に検査する必要があります。不一致であれば、ホスト側の値誤りに関する ADR-0007 の規約に従い、インスタンスを poison させずに `IllegalArgumentException` または `IllegalStateException` として拒否します。

現行の `WitToKotlinPoetConverter.kt` では関数引数として直接渡すリソースに対して `handleFor` でセッション一致を検査しています。一方、`record` などの複合型 `writeTo` は現状セッションを受け取らずクローズ済み確認のみを行っています。同期 AOT コンポーネントでは `with` を併用する場合でも export 側とローカル複合型は AOT 直接結合経路を通るため、各エクスポート関数で直接 `b.R` の生成と型検査を出力できます。対照的に、非同期コンポーネントおよび CLI 単独生成で使う `ComponentSession` 系のバイナリ境界経路では、複合型の読み書き時にリソース生成と型検査のコールバックを引き渡す拡張が必要です。

## 3. external-id の検討案と仕様上の論点

`external-id` については、以下の 3 点を軸に現時点のたたき台案と仕様上の論点を整理しました。

* エクスポートするインターフェース名の置換案
* 同一の external-id が重複した場合の扱い
* Kotlin シンボル制約とランタイム層・生成層の分離

Component Model 仕様における `external-id` は実行時のリンク名やディスパッチ名に影響しない任意の外部識別子メタデータです。そのうえで、本プロジェクトの Kotlin バインディング生成側では、アノテーション対象のエクスポート用インターフェース名を `external-id` の値で置き換えるたたき台案を検討しています。ここでの置換対象は Kotlin 側のシンボル名と名前空間であり、実行時ディスパッチキーはバイナリ上の実体名を維持します。たたき台案では異なる実装に同じ `external-id` が付いている場合をビルドエラーとします。Kotlin のシンボルとして使えない文字が `external-id` に含まれる場合も同様にビルドエラーとします。

エッジケースとして、同じ実装に同じ `external-id` が付いた export 文が 2 つ以上ある場合に、1 つの実装のエクスポートとみなす案が挙がりました。しかし、`.wit` ファイルや `wit.json` はワールドの型シグネチャのみを保持するため、2 つの export がコンポーネント内部で同一の実装を指しているか別の実装を指しているかを判別できません。コンポーネント `.wasm` を分解した `plan.json` を参照すればコア関数の一致から推定する余地はあります。ただし、合成コンポーネントでアダプタが介在すると判定が不安定になります。`.wit` 単体生成と `.wasm` 生成の挙動を揃える観点では、同一ワールド内での重複を一律ビルドエラーとする案も比較対象になります。

また、Component Model の仕様および `attributes.wast` では `external-id` に対して URL、記号、絵文字、空文字列を含む任意の Unicode 文字列が許可されています。同一の `external-id` を複数項目へ重複指定することも正当です。付与対象もエクスポートインターフェースに限らず、インポートインターフェース、ワールド直下の関数、インターフェース内の関数、型、およびリソースにまで及びます。これらをランタイム段階から拒否すると、Component Model の適合テストや WASI 0.3.1 準拠の検証を通せなくなります。そのため、`decomposer`、`runtime-canonical`、`runtime-aot`、および `oracle` の各層では仕様どおり任意の文字列と重複を受理します。Kotlin 識別子制約はコード生成層である `generator` に限定する層分離が有効です。

## 4. 既存モジュールへの影響範囲

ADR-0027 適用後の現行構成において把握している主要モジュールの変更対象は次の 4 か所です。

* `decomposer`
* `ast`
* `generator` と `tooling`
* `oracle` と適合テスト

`decomposer` では `decomposer/src/lib.rs` の `async_features` へ `WasmFeatures::CM_IMPLEMENTS` を追加します。これにより、`implements` と `external-id` を含むコンポーネントの検証と分解が通るようになります。変更後は `decomposer/build-wasm.sh` を実行し、`decomposer/dist/` 配下の `plan.json`、`wit.json`、`core0.wasm`、および `THIRD_PARTY_LICENSES.txt` を再現可能に再生成します。`:tooling` のビルド時には `:aot-compiler` と `AotComponentCodegen` を用いて、これらを JVM バイトコードと直接結合 Kotlin バインディングへコンパイルして同梱します。`plan.json` へ属性メタデータを追加する場合は、`decomposer/src/lib.rs` の `PLAN_VERSION` と `PlanSchema.SUPPORTED_VERSION` を同時に現在値の `6` から引き上げます。あわせて `:aot-compiler` の `BuildPlan.kt` や `test-support` の `PlanTypes.kt` へ追従させ、`decomposer/build-wasm.sh` と `decomposer/regenerate-fixtures.sh` を実行して `fixtures/decomposed/` も再生成します。

`ast` では `WitAst.kt` の `WitWorldItem.InterfaceRef`、`WitFunction`、および `WitTypeDef` に `externalId` フィールドを追加します。特に `WitWorldItemSerializer` は現在 JSON の `"interface"` オブジェクトから `id` のみを抽出しているため、スネークケースの `"external_id"` を読み取る対応が必要です。あわせて、ワールドのキーが通常のインターフェース参照であるか、`implements` を伴う素の名前であるかを区別できる表現へ拡張します。なお、`wit-parser` 0.254.2 の JSON 出力では、通常のインターフェース参照が `"interface-<id>"` として直列化されるため、素のラベル名と衝突する境界条件への配慮も要ります。

`generator` と `tooling` では `WitToKotlinPoetConverter.kt` の管理単位をインターフェース ID の集合から、ワールド上のキーとインターフェース ID の組へ改めます。現行の実装はインターフェース ID 単位で管理しているため、同じインターフェースを異なるラベルで複数指定すると 1 つに統合されてしまいます。あわせて、`generator/src/main/kotlin/wasm2kt/generator/AotBindingModel.kt` の `AotWorldModel` や `AotTypeCatalog` と、`tooling/src/codegen/kotlin/wasm2kt/tooling/aot/` 配下の `DirectAotComponentEmitter.kt` や `AotComponentCodegen.kt` も複数ラベルを識別できるよう拡張します。なお、第 5 節の `with` マッピングや生成オプションの方針次第で、`InterfaceManifest`、`cli`、および `gradle-plugin` にも波及します。

`oracle` では `oracle/src/runner.rs` の `create_engine` で `Config::wasm_component_model_implements` を有効化します。そのうえで `oracle/scenarios/` へ検証シナリオを追加し、オラクル再実行で生成した `oracle/golden/` と `RecordedWasmtimeOracleTest` の比較によって Wasmtime 48.0.12 と AOT の挙動を照合します。`implements` 付き import を検証する場合は、`oracle/src/scenario.rs` と `oracle/src/runner.rs` のホストモック仕様および `RecordedWasmtimeOracleTest.kt` への追従も必要です。なお、`oracle/golden/` の手編集は禁止されており、CI の `oracle` ジョブによる再現検証で整合性を確認します。また、現行の `AotConformanceTest` は `values/`、`resources/`、`async/` のみを対象としており `validation/` は未接続であるため、`validation/attributes.wast` 相当の検査を `AotConformanceTest` へ追加するか `decomposer` のユニットテストで補うかも合わせて整理します。

## 5. 不明点と未決定事項

今後の ADR 作成および実装へ進む前に、以下の 12 点について方針を確定させる必要があります。

* `implements` の `import` 側における設計方針
* `implements` 左辺と `external-id` の適用関係および優先順位
* エクスポートインターフェース以外の対象に付いた `external-id` の扱い
* 同一 `external-id` 重複時の判定規則
* 非識別子文字を含む `external-id` に対する代替手段の要否
* 名前衝突および Kotlin ハードキーワードの扱い
* 関数が直接リソースを受け取る場合の引数型と例外型
* 通常の単独エクスポートにおけるリソース型の後方互換性
* ADR-0012 のトップレベル関数配置と名前空間の表現形式
* ADR-0014 の `with` マッピングと複数ラベルの共存方法
* WASI 0.3 の目標準拠バージョンの確定
* 開発途上実装である Wasmtime 48.0.12 の記録型オラクル検証

1 点目は `implements` の `import` 側における設計です。たとえば `import primary: store` と `import secondary: store` のように同一インターフェースを複数ラベルでインポートする場合、ホストが実装する Kotlin インターフェース自体は `store` 側で 1 つに共有できます。一方で、`imports` ファクトリーの引数名と実行時の登録キーは左辺ごとに分ける必要があります。同期 AOT コンポーネントでは未マッピングのローカル import が `Linker` ではなく `AotImports` のプロパティ経由で直接呼び出されます。一方、同期 AOT で `with` 併用時のマップ済み import は主オーバーロードと `base` オーバーロードの双方で `AotMappedImportBridge` 経由の `ImportsFactory` と `Linker.add` を使い、非同期コンポーネントおよび CLI 単独生成でも `ImportsFactory` と `Linker.add` を使います。現行の `Linker.add` は型ごとに 1 つの固定キーを前提としているため、ラベル指定での登録 API をどう設計するかが未定です。加えて、`store` 内で直接定義されたホスト定義リソースではラベル別に `[resource-drop]` キーが生じる点も合わせて設計する必要があります。

2 点目は `implements` の左辺と `external-id` の適用関係です。既定では左辺の素の名前を名前空間として使い、`@external-id` が指定されたときだけその名前を置き換える整理でよいかを確認する必要があります。完全修飾名でエクスポートされた `export ns:pkg/a` に `@external-id` が付いた場合にも同じ置き換えを行うかも未定です。

3 点目はエクスポートインターフェース以外の項目に付いた `external-id` の扱いです。WIT および `wit-parser` ではインポートインターフェース、ワールド直下の関数、インターフェース内の関数、型、およびリソースにも `@external-id` を付与できます。これらを `generator` で無視してメタデータとして保持するのか、エラーにするのか、あるいは識別子置換の対象に含めるのかが決まっていません。

4 点目は同一の `external-id` が複数の export 文に付いた場合の判定規則です。同じ実装を指す場合を許容するなら、`.wit` 単体生成時に実装の同一性を確認できない問題への対処が必要です。合成コンポーネントでアダプタが挟まる場合の判定基準も定義しなければなりません。一律ビルドエラーとするか、`.wasm` 入力時のみ同一性判定を行うかの選択が残っています。

5 点目は URL や記号など Kotlin シンボルとして使えない文字を含む `external-id` への対応方針です。生成時エラーとする方針を採った場合、WASI 0.3.1 仕様書の代表例である URL 形式の `@external-id` を持つ外部コンポーネントからバインディングを生成できなくなります。明示的なビルドエラーとして扱うか、生成オプションでのマッピング上書きやメタデータ保持のみのモードを用意するかは未検討です。

6 点目は名前衝突および Kotlin ハードキーワードの扱いです。`@external-id` で置き換えた名前が別のエクスポートの左辺ラベルやインラインインターフェース名、あるいは既存パッケージ名と衝突するケースの検証規約を決める必要があります。左辺ラベルや `external-id` に `is`、`in`、`object` などの Kotlin ハードキーワードが現れた場合、ADR-0011 と同じく末尾に `_` を付けるかどうかも未定です。また、`wit.json` のキー形式において、素のラベル `"interface-0"` が通常のインターフェース参照キーと区別できなくなる問題への対処も検討対象です。

7 点目は関数が複合型を介さず直接リソースを受け取る場合の引数型と、型不一致時に送出する例外型です。`b` 側の関数が直接 `R` を受け取るシグネチャを具象型 `b.R` にしてコンパイル時に取り違えを防ぐか、インターフェース `a.R` に統一して実行時検査へ寄せるかを決める必要があります。また、複合型経由で別ラベルのリソースが渡された際に `IllegalArgumentException` と `IllegalStateException` のどちらを投げるかを、`DirectAotComponentEmitter`、`BackendComponentSession`、および `InMemoryComponentSession` で揃える方針も確認が要ります。

8 点目は既存の単独エクスポートにおけるリソース型の後方互換性です。`implements` を使わない通常の `export ns:pkg/a` の場合でも、`a.R` をインターフェース化して実装クラスを別に設けるのか、それとも `implements` で名前付きエクスポートされる場合のみインターフェース化するのかを決めておく必要があります。

9 点目は ADR-0012 のトップレベル関数配置および ADR-0011 のパッケージ構造との整合です。現行の ADR-0012 ではエクスポート関数を `<base>.exports.<ns>.<pkg>.<iface>` パッケージのトップレベル関数とし、`Session` がマーカーインターフェースを実装する形式を採っています。しかし、`Session` が `BExports` と `CExports` の両マーカーを実装する場合、両パッケージのトップレベル関数 `f` を同時にインポートすると呼び出しが曖昧になります。`b.f` と `c.f` の名前空間を `<base>.exports.b` のようなパッケージで表現するのか、`object` やプロパティ経由の呼び出し形式を導入するのかが未定です。あわせて、同一インターフェースが import と export の双方で使われる際に、データ型の名前空間 `a` を ADR-0011 の import 側と export 側で分離し続けるかも確認が要ります。

10 点目は ADR-0014 の `with` マッピングと複数ラベルの共存です。`import primary: wasi:keyvalue/store` のように `implements` 付きでインポートされたインターフェースへ、既存ライブラリのマニフェストや `--with` 指定をどう適用するかが未整理です。既存の `--interfaces-only` ライブラリが生成する `Linker.add` は完全修飾キーを固定で登録しているため、キー接頭辞を受け取るオーバーロードの追加が必要です。あわせて、同期 AOT の `imports` 関数の `base` 引数およびマニフェスト形式との互換確認も必要になります。

11 点目は Issue #313 の実施項目に含まれる WASI 0.3 の目標準拠バージョンの確定です。WASI 0.3.0 準拠にとどめるか、0.3.1 以降および 0.3.3 準拠へ引き上げるかの最終判断が残っています。

12 点目は開発途上と明記されている Wasmtime 48.0.12 の記録型オラクルでの実機検証です。`oracle/src/runner.rs` で `Config::wasm_component_model_implements` を有効化した状態で、`implements` と `external-id` を含む実コンポーネントのインスタンス化、ホストリンク、およびエクスポート呼び出しが意図どおり動作するかを検証する必要があります。
