# 0034. `wasi:clocks/timezone` の不安定機能扱いと `runtime-wasi/wit` の同期検証方針

* ステータス: 承認
* 日付: 2026-12-29
* 関連: [ADR-0011](0011-qualified-interface-keys.md)、[ADR-0014](0014-interface-mappings.md)、[ADR-0017](0017-component-model-conformance-suite.md)、[ADR-0020](0020-wasi03-filesystem-sandboxing-and-mounts.md)、[ADR-0022](0022-wasi03-scope-and-host-configuration.md)、[ADR-0023](0023-custom-wasm-compiler-and-static-jvm-backend.md)、[ADR-0025](0025-async-aot-wire-layer-r8-stripping.md)、[ADR-0027](0027-aot-only-recorded-oracle-and-self-hosted-decomposer.md)、Issue #312、Issue #314

## 背景

公式の `WebAssembly/WASI` リポジトリでは `v0.3.0` から `v0.3.3` のいずれのリリースでも `wasi:clocks/timezone` が不安定機能として定義されています。具体的には `proposals/clocks/wit/timezone.wit` と `proposals/clocks/wit/world.wit` において、`interface timezone`、型参照、全関数、および `world imports` 内のインポート宣言に `@unstable(feature = clocks-timezone)` が付与されています。`proposals/cli/wit/imports.wit` も `wasi:clocks/imports` をそのまま取り込んでいます。そのため、`clocks-timezone` 機能を有効化しない限り `timezone` は安定版ワールドへ含まれません。また、`clocks`、`filesystem`、`random`、および `cli` の P1 対象 4 パッケージにおいて、`@unstable` 注釈を持つ項目は `wasi:clocks/timezone` のみです。

一方で、本リポジトリの `runtime-wasi/wit/` には公式仕様との食い違いがあります。`runtime-wasi/wit/deps/clocks.wit` では `interface timezone` と各メンバーが `@since(version = 0.3.0)` と記述されています。`runtime-wasi/wit/cli.wit` の `world imports` でも `wasi:clocks/timezone@0.3.0` が `@since(version = 0.3.0)` として無条件に取り込まれています。さらに、[ADR-0022](0022-wasi03-scope-and-host-configuration.md) で定めた `Wasi03` の設定では `includeClocks` の既定値が `true` であり、`timezone` が不安定機能である点が区別されず常時登録されます。

あわせて、`runtime-wasi/wit/` は公式の複数 WIT ファイルを結合した構成であり、元にした公式タグの記録や差分検証の手段が存在しません。`:runtime-wasi` の通常ビルドはコミット済みの `runtime-wasi/wit.json` を `--from-json` で読むため外部 `wasm-tools` を要しません。一方で、`integration-tests` の `WitJsonFixturesTest` は `runtime-wasi/wit` と `runtime-wasi/wit.json` の整合性を `wasm-tools component wit` の `--features` 指定なしで検査しています。そのため、`clocks.wit` と `cli.wit` へ `@unstable(feature = clocks-timezone)` を正しく反映しただけでは `wit.json` から `timezone` が欠落し、`WasiTimezone` や `Wasi03` の生成型がコンパイルできなくなります。

なお、Issue #314 の起票時に挙げられていた `WasiCli.kt` の `runWasiCommand` KDoc に残る Chicory バックエンド限定の旧記述は、[ADR-0027](0027-aot-only-recorded-oracle-and-self-hosted-decomposer.md) Phase 3 および Phase 5 で AOT 専用アーキテクチャへ一本化した際にすでに解消済みです。`WitRuntime.kt` の `ComponentTrapException` と `ComponentExitException` の KDoc も現行の AOT バックエンド前提へ更新済みです。したがって、実装 PR で更新が必要な KDoc は `WasiClocks.kt` の `WasiTimezone`、`addWasiClocks`、および新設する `addWasiTimezone`、ならびに `WasiCli.kt` の `Wasi03` 周辺へ絞られます。WASI `0.3.x` パッチ版互換と `v0.3.3` 追従全体は Issue #312 の範囲であり、本 ADR では Issue #312 側の設計とは独立して Issue #314 の境界判断を定めます。

実装に先立ち確定すべき設計論点は次の 4 点です。

* `runtime-wasi/wit` の `@unstable` 注釈と `wit.json` 生成時の機能フラグ扱い
* `Wasi03` および `addWasiClocks` における `wasi:clocks/timezone` の登録方針
* 公式 `WebAssembly/WASI` タグとの同期確認手順と CI の境界
* 既存利用者とテストへの移行影響

## 検討した選択肢

### 1. `runtime-wasi/wit` の `@unstable` 注釈と `wit.json` 生成時の機能フラグ扱い

`clocks.wit` と `cli.wit` へ `@unstable(feature = clocks-timezone)` を反映した後の `runtime-wasi/wit.json` 生成方針については次の 3 つの選択肢を比較しました。

* `--features clocks-timezone` を明示して `wit.json` と `WasiTimezone` を維持する案
* `--all-features` を指定して `wit.json` を生成する案
* 機能フラグを指定せず `wit.json` と生成物から `timezone` を除外する案

第 1 の選択肢は `runtime-wasi/wit/deps/clocks.wit` と `runtime-wasi/wit/cli.wit` を公式仕様どおり `@unstable(feature = clocks-timezone)` へ直した上で、`wasm-tools component wit` の実行時に `--features clocks-timezone` を明示して `runtime-wasi/wit.json` を生成する案です。`WitJsonFixturesTest` では同じ `--features clocks-timezone` 付きコマンドで `wit.json` との一致を検証します。あわせて、同じテスト内で `--features` なしの `wasm-tools component wit` がエラーなく完了することも確認します。なお `clocks.wit` の doc コメントには `timezone` を含む URL が載っており生の文字列検索では誤検知するため、非含有の確認は JSON パース後の構造検査で行います。具体的には `packages` の `wasi:clocks` に `timezone` インターフェースが存在しないこと、`interfaces` に `name` が `timezone` の項目が存在しないこと、および `worlds` の `imports` が `timezone` を参照しないことを検査します。

この方法では `:runtime-wasi` に既存の `WasiTimezone` 実装と `InterfaceManifest` 内の `wasi:clocks/timezone` 定義を保持できます。そのため、不安定機能を有効化したゲストコンポーネントでも `useLibraryInterfaces` による型共有を利用できます。また、ゲスト側で `clocks-timezone` を有効にしてビルドした `.wasm` コンポーネントには解決済みインターフェース型が埋め込まれます。そのため、セルフホスト版 `Decomposer` の `.wasm` 分解経路と Gradle プラグインは機能フラグ指定なしでそのまま処理でき、`decomposer` および `cli` への `--features` 追加は本 ADR の対象外とします。一方で、`runtime-wasi/wit` を直接参照する `fixtures/src/wasi-03`、`fixtures/src/wasi-cli`、および `samples/android-wasi-fs/guest` などのゲストクレートが `features` を指定しない場合は、`wit-bindgen` が `@unstable` を安定版として扱わないため意図しない不安定インターフェースの混入を防げます。

第 2 の選択肢は `--all-features` を渡して `wit.json` を生成する案です。現時点では結果が第 1 案と同じになります。しかし、将来の WASI タグ更新で別の `@unstable` 機能が追加された際に、意図せず実装未定のインターフェースまで `wit.json` と `InterfaceManifest` へ取り込むおそれがあります。

第 3 の選択肢は機能フラグを指定せずに `runtime-wasi/wit.json` を生成し、`:runtime-wasi` から `WasiTimezone` と `timezone` バインディング自体を削除する案です。`:runtime-wasi` の生成対象を厳密な安定版のみへ絞れる点は単純です。しかし、すでに実装および単体テスト済みの `WasiTimezone` と、不安定機能を利用したいホスト側の選択肢を失います。

### 2. `Wasi03` および `addWasiClocks` における `wasi:clocks/timezone` の登録方針

`Wasi03` と `addWasiClocks` で不安定な `timezone` をいつ `Linker` へ登録するかについては次の 3 つの選択肢を比較しました。

* 明示的オプトインを要求し既定では登録しない案
* 後方互換を優先し既定で登録しつつオプトアウト可能とする案
* 現状どおり `includeClocks = true` で無条件登録する案

第 1 の選択肢は `Wasi03.Builder` と `Wasi03` に既定値 `false` の `includeUnstableTimezone` フラグを追加する案です。あわせて `Linker.addWasiClocks` の `timezone` 引数を `Timezone?` 型かつ既定値 `null` へ変更し、個別登録用の `Linker.addWasiTimezone` 拡張関数を設けます。将来の拡張に備えて汎用的な機能名集合を設ける案もありますが、現行 P1 の 4 パッケージで `@unstable` が `clocks-timezone` のみである点と、既存の `includeRandom`、`includeClocks`、`includeCli`、`includeFilesystem` という DSL との一貫性を重視し、個別の真偽値プロパティを採ります。

また、設定の矛盾を防ぐ境界検査として、`Wasi03.Builder.build` では 2 つの条件を `IllegalArgumentException` で拒否します。1 つ目は `includeClocks` が `false` の状態で `includeUnstableTimezone` が `true` の場合です。2 つ目は `zoneSupplier` が呼び出し元から明示的に設定されたにもかかわらず、`includeClocks` または `includeUnstableTimezone` が `false` の場合です。`zoneSupplier` の明示代入は `stdout` や `stderr` と同様にカスタムセッターと内部真偽フラグで追跡し、既定値 `ZoneId::systemDefault` の明示再代入も検知します。`includeCli = false` 時の `stdout` 供給関数と異なり例外を送出するのは、移行時の事故を防ぐためです。`includeUnstableTimezone` の既定値が `false` へ変わる移行時に、従来どおり `zoneSupplier` だけを設定した呼び出し元の指定が気づかないうちに無視される事態を避けます。これは [ADR-0022](0022-wasi03-scope-and-host-configuration.md) で `includeFilesystem = false` 時に `mounts` や `preopens` 等の設定を拒否している仕様とも対称です。なお、`includeClocks = false` のまま `timezone` のみを単独で登録したい場合は `Linker.addWasiTimezone` を使用できます。この案は、明示的に許可しない能力はホストへ登録せずセッション開始時の `requireDefined` で拒否するという [ADR-0022](0022-wasi03-scope-and-host-configuration.md) の能力境界の原則と一致します。短所として、既存の `Linker().addWasi03()` や `wasi03Imports()` を無設定で使う場合に `timezone` が既定で登録されなくなるため、後方互換の挙動変化を伴います。

第 2 の選択肢は `includeTimezone` または `includeUnstableTimezone` の既定値を `true` にしておき、不要な場合のみ `false` を指定させる案です。既存の `Wasi03Test` や既定設定のまま `timezone` を使っている呼び出し元の互換性を維持できる点が長所です。しかし、安定版のみを想定するホストでも不安定な `wasi:clocks/timezone` が既定で公開され、意図しない不安定依存を `requireDefined` で検出できなくなります。また、不安定機能に対するオプトインという公式 WIT の設計意図とも逆行します。

第 3 の選択肢は `.wit` ファイルの注釈のみを修正して `Wasi03` と `addWasiClocks` の登録挙動を変えない案です。実装変更を最小限に抑えられます。一方で、ホスト設定 API 上で安定機能と不安定機能を分離できず、Issue #314 の課題である `includeClocks = true` での常時登録が残ります。

### 3. 公式 `WebAssembly/WASI` タグとの同期確認手順と CI の境界

`runtime-wasi/wit/` と公式 `WebAssembly/WASI` の差分を検証する仕組みについては次の 2 つの選択肢を比較しました。

* タグ記録ファイルと手動実行スクリプトを導入し CI はオフライン検証に留める案
* ビルド時または CI 実行時に毎回 GitHub から公式 WIT を取得して比較する案

第 1 の選択肢は `conformance/update.sh` と `conformance/component-model/COMMIT` の前例にならい、`runtime-wasi/wit/UPSTREAM` に基準タグおよびコミットを記録した上で、検証および同期用のスクリプト `runtime-wasi/sync-wit.sh` を設ける案です。`runtime-wasi/wit/UPSTREAM` は非 `.wit` ファイルですが、`wasm-tools`、`wit-bindgen`、および `Decomposer` はいずれも `.wit` 以外のファイルを無視するため既存の解決処理へ影響しません。

`runtime-wasi/wit/` は P2 対象の `wasi:http` と `wasi:sockets` を収録していません。公式 `proposals/cli/wit/imports.wit` から `wasi:sockets/imports` を除いた上で、公式の複数ディレクトリを `cli.wit` と `deps/` へ結合した構成です。公式 `proposals/*/wit` をそのままミラーせず結合レイアウトを維持するのは、`wasi:sockets` の除外に加えて、`fixtures/src/wasi-03`、`fixtures/src/wasi-cli`、および `samples/android-wasi-fs/guest` が単一ディレクトリ `runtime-wasi/wit` を `wit_bindgen::generate!` から直接参照しているためです。さらに、公式では各パッケージが個別の `world imports` や `world command` を持ち `types` を `use` による推移参照で扱うのに対し、`runtime-wasi/wit/` は `cli.wit` の単一 `world imports` に集約しています。公式 `proposals/cli/wit` は `wasi:sockets` なしで解決するとエラーになり、逆に `wasi:sockets` を混ぜると `wit.json` の配列インデックス依存 ID が `runtime-wasi/wit` と一致しません。

この構造差により単純なテキスト一致や生 JSON 比較は成り立たないため、`sync-wit.sh` では公式タグ側の `proposals/{clocks,filesystem,random,cli}/wit` と `runtime-wasi/wit` を `wasm-tools component wit` で解析し、配列インデックス非依存の正規化表現で突き合わせる方式を採ります。具体的には、P1 対象 4 パッケージの各インターフェースについて型・関数・`stability` を比較し、`worlds` については `wasi:sockets` 除外後の `cli/imports` のインポート集合と `stability` を比較します。`stability` を比較対象に含めることで、`@unstable(feature = clocks-timezone)` が `@since` へ戻る回帰も検出できます。`wasm-tools` の探索先は既存の `WASM_TOOLS_BIN`、`~/.cargo/bin`、および `PATH` の規約に従い、CI と同じ固定版 `1.258.0` での利用を前提とします。ネットワーク通信を伴う上流取得はオンデマンドの手動確認または更新作業時に限定し、CI の `WitJsonFixturesTest` は従来どおりオフラインで `runtime-wasi/wit` と `runtime-wasi/wit.json` の整合のみを検査します。これにより、CI の安定性と再現性を損なわずに公式タグとの乖離を検出できます。

第 2 の選択肢は CI のジョブ内で毎回 `WebAssembly/WASI` をネットワーク取得して差分検査を行う案です。更新忘れを自動検出できる利点があります。しかし、GitHub API 制限や一時的な通信障害で CI が不安定になり、オフラインビルド可能性も損なわれます。

## 決定

上記の検討を踏まえ、次の 4 点を決定します。

第 1 に、`runtime-wasi/wit/deps/clocks.wit` と `runtime-wasi/wit/cli.wit` における `wasi:clocks/timezone` の定義、参照、各関数、および `world imports` 内のインポート宣言を、公式仕様どおり `@unstable(feature = clocks-timezone)` へ統一します。その上で、`runtime-wasi/wit.json` は `wasm-tools component wit runtime-wasi/wit --features clocks-timezone --json` で `--features` を明示して生成します。`WitJsonFixturesTest` も `--features clocks-timezone` を渡した一致検査へ更新し、あわせて `--features` なしの実行が成功することと、パース済み JSON の `packages`、`interfaces`、および `worlds` に `wasi:clocks/timezone` が含まれないことを構造検査で検証します。`InterfaceManifest` と `WasiTimezone` 自体は保持し、利用者が不安定機能を有効化したコンポーネントをビルドする際のライブラリ型共有を維持します。なお、`decomposer` および `cli` への `--features` 追加は本 ADR の対象外とします。

第 2 に、`wasi:clocks/timezone` のホスト登録は明示的オプトインへ改めます。`Wasi03` と `Wasi03.Builder` に `includeUnstableTimezone` プロパティを追加し、既定値は `false` とします。`Wasi03` 本体の `val timezone: Timezone` プロパティは既存仕様として維持しつつ、`Wasi03.Builder.build` では 2 つの不正構成に対して `IllegalArgumentException` を送出します。1 つ目は `includeClocks` が `false` の状態で `includeUnstableTimezone` が `true` の場合です。2 つ目は `zoneSupplier` がカスタムセッター経由で明示的に代入された状態で `includeClocks` または `includeUnstableTimezone` が `false` の場合です。`Wasi03.registerOn` は `includeClocks` と `includeUnstableTimezone` の双方が `true` の場合にのみ `timezone` を登録します。あわせて `Linker.addWasiClocks` の `timezone` 引数は `Timezone?` 型かつ既定値 `null` へ変更して非 null 時のみ登録し、単体登録用に既定引数 `WasiTimezone` を持つ `Linker.addWasiTimezone` 拡張関数を新設します。

第 3 に、公式仕様との同期基準を記録するため `runtime-wasi/wit/UPSTREAM` に公式 `WebAssembly/WASI` のタグ名とコミット SHA を記載し、`runtime-wasi/sync-wit.sh` で公式タグとの差分検証および `runtime-wasi/wit.json` の再生成手順を提供します。`sync-wit.sh` は P1 対象 4 パッケージの各インターフェースの型・関数・`stability`、および `wasi:sockets` 除外後の `cli/imports` のインポート集合と `stability` を、配列インデックス非依存の正規化表現で比較します。Issue #314 の実装が Issue #312 の `v0.3.3` 更新より先に統合される場合、`UPSTREAM` の初期記録は `v0.3.0` とし、Issue #312 側で `v0.3.3` へ更新します。逆に Issue #312 が先に統合された場合は、その時点の上流タグを初期記録とします。公式リポジトリを直接取得する差分確認は手動実行の標準手順とし、CI は既存のオフラインな `WitJsonFixturesTest` のまま維持します。

第 4 に、実装 PR の範囲で `WasiClocks.kt` の `WasiTimezone`、`addWasiClocks`、および `addWasiTimezone` の KDoc、ならびに `WasiCli.kt` の `Wasi03` 関連 KDoc を変更後の仕様へ揃えます。なお、`WasiCli.kt` の `runWasiCommand` KDoc は [ADR-0027](0027-aot-only-recorded-oracle-and-self-hosted-decomposer.md) Phase 5 で AOT 専用構成に合わせて更新済みのため、追加変更の対象から外します。本 ADR 承認時には確定済み ADR 本文を変更しない規約に従い、[ADR-0022](0022-wasi03-scope-and-host-configuration.md) の本文は編集せず [docs/adr/README.md](README.md) 内の ADR-0022 のステータス欄へ `wasi:clocks/timezone の不安定機能扱いは → ADR-0034` を追記します。

## 結果

本決定により、`:runtime-wasi` の WIT 定義は公式 `WebAssembly/WASI` の `@unstable(feature = clocks-timezone)` 規定と一致します。既定設定の `Wasi03` および `addWasiClocks` は安定版のインターフェースのみを登録するため、意図せず不安定機能へ依存するコンポーネントはセッション開始時の `requireDefined` で検出できます。一方、`timezone` が必要なホストは `includeUnstableTimezone = true`、`addWasiClocks` への `timezone` 引数指定、または `addWasiTimezone` により引き続き利用でき、`InterfaceManifest` を通じた型生成スキップも維持されます。

一方で、次のトレードオフと移行上の制約が生じます。

* 既定設定での `wasi:clocks/timezone` 登録廃止による後方互換の挙動変更
* `Wasi03` および `addWasiClocks` の公開 API 変更
* R8 除去挙動の非対称性
* 公式 WIT 結合形式の手動管理の継続

これまで `addWasi03` や `wasi03Imports` の既定設定に頼って `wasi:clocks/timezone` を利用していたテストおよび呼び出し元は、`includeUnstableTimezone = true` の明示が必要になります。[ADR-0025](0025-async-aot-wire-layer-r8-stripping.md) および [ADR-0027](0027-aot-only-recorded-oracle-and-self-hosted-decomposer.md) Phase 5 評価で整理した `WasiFilesystemTypes` や `WasiPreopens` と同様に、`Wasi03.Builder.build` が `WasiTimezone` インスタンスを生成して保持する構成のため、`Wasi03` 経由では `includeUnstableTimezone = false` でも R8 が `WasiTimezone` を除去できない場合があります。一方で、`Wasi03` を使わずに `Linker.addWasiClocks` のみを既定引数で呼ぶ構成では `WasiTimezone` を参照しないため、R8 での除去余地を保てます。さらに、`runtime-wasi/wit/` は複数パッケージを結合した独自配置であるため、`sync-wit.sh` による検証でも結合構成と `wasi:sockets` 除外を前提とした比較ロジックの保守が必要になります。

本 ADR の承認後に Issue #314 の実装 PR を進め、次の項目を更新および検証します。

* `runtime-wasi` の単体テストおよび最小の `timezone` インポートコンポーネントを用いた AOT E2E 検証
* `WitJsonFixturesTest` および `animalsnifferMain` による JVM 17 と Android API 26 適合検査
* 既存 Rust ゲストクレートでの `runtime-wasi/wit` 解決確認
* `docs/adr/README.md` のステータス更新
* 日本語版・英語版の `docs/guides/host-imports.md` および `docs/reference/feature-support.md`
* `docs/STATUS.md`、`CHANGELOG.md`、および `CLAUDE.md`

単体テストの `Wasi03Test` では `Wasi03` の既定設定で `timezone` が登録されないことと、`includeUnstableTimezone = true` 指定時に登録されることを検証します。あわせて `Linker.addWasiClocks` の既定引数非登録と `timezone` 引数指定時の登録、ならびに `addWasiTimezone` の単体登録、`addWasiClocks` や `wasi03Imports` との非衝突合成、重複登録時の `IllegalArgumentException` を確認します。境界検査として、`includeClocks = false` かつ `includeUnstableTimezone = true` の拒否と、既定値 `ZoneId::systemDefault` の明示再代入を含む `zoneSupplier` 拒否も検証します。あわせて `integration-tests` に `wasi:clocks/timezone` をインポートする最小テストコンポーネントを置き、AOT バックエンドで `InterfaceManifest` による型生成スキップ、既定時の `requireDefined` 失敗、`includeUnstableTimezone = true` 指定時の正常実行、および `imports` の `base` オーバーロードで `timezone` を差し替える経路を確認します。なお、既存の `.wasm` フィクスチャ群は `timezone` を参照していないため再生成は不要ですが、`.wit` 更新後に既存の Rust ゲストクレートが `wit-bindgen` で問題なく解決できることをあわせて確認します。
