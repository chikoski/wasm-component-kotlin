# 0027. WASI 0.3.x パッチ版互換と `runtime-wasi` 追従方針

* ステータス: 提案
* 日付: 2026-12-23
* 関連: [ADR-0011](0011-qualified-interface-keys.md)、[ADR-0014](0014-interface-mappings.md)、[ADR-0022](0022-wasi03-scope-and-host-configuration.md)、[ADR-0023](0023-custom-wasm-compiler-and-static-jvm-backend.md)、[ADR-0024](0024-default-backend-and-chicory-role.md)、[ADR-0026](0026-map-type-support.md)、Issue #312、Issue #313、Issue #314

## 背景

公式の WASI 0.3 仕様は 2026 年 6 月に `v0.3.0` が公開された後、2 か月ごとのリリーストレインへ移行しました。2026 年 12 月時点では `v0.3.1`、`v0.3.2`、および `v0.3.3` が公開されています。`wasi:random`、`wasi:clocks`、`wasi:filesystem`、および `wasi:cli` の各パッケージは `0.3.0` との後方互換性を保ちながらバージョンを `0.3.1` から `0.3.3` へ更新しています。

現在の `:runtime-wasi` モジュールは `runtime-wasi/wit/` と `runtime-wasi/wit.json` に `0.3.0` 固定の WIT 定義を保持しています。ビルド時の `generateWasiBindings` タスクが `--interfaces-only` で生成する `InterfaceManifest` と `Linker.add` 拡張関数もすべて `@0.3.0` に固定されています。一方、新しい Rust クレートやツールチェーンでビルドされたコンポーネントは、`wasi:cli/environment@0.3.1` や `@0.3.3` のように新しいパッチ版を import します。

現行のコード生成とランタイムには、パッチ版の差異を吸収できない制約が 2 箇所あります。1 つ目は `generator` モジュールの `WitToKotlinPoetConverter.resolveMappings` で、`libraryManifests` と明示的な `interfaceMappings` の双方に完全修飾名の文字列完全一致を要求しています。2 つ目は `runtime-api` モジュールの `Linker` で、`hostFunction`、`asyncHostFunction`、`isDefined`、`requireDefined`、および `call` のすべてがキーの完全一致のみを参照しています。このため、ライブラリ側とコンポーネント側で `0.3.x` のパッチ版が異なると、ビルド時のバージョン不一致エラーまたはセッション開始時の `requireDefined` 失敗が発生します。

実装に先立ち確定すべき設計論点は次の 4 点です。

* `InterfaceManifest` と `resolveMappings` における SemVer 互換の判定規則
* `Linker` における互換バージョンのキー解決と上書き契約
* `:runtime-wasi` の提供バージョンと公式リリーストレインへの追従方針
* 既存の承認済み ADR および隣接課題との境界整理

## 検討した選択肢

### 1. `InterfaceManifest` と `resolveMappings` における SemVer 互換判定

バージョン照合の方式については次の 4 つの選択肢を比較しました。

* バージョン文字列の完全一致を維持する案
* `InterfaceManifest` の形式番号を上げて互換範囲情報をマニフェストへ持たせる案
* 同一 SemVer 互換範囲内でプロバイダー版がコンシューマー版以上であることを要求する案
* 同一の `0.3.x` 範囲内であれば版数の大小を問わず双方向に一致させる案

完全一致を維持する案では既存の実装を変更せずに済みます。しかし、利用するコンポーネントと `:runtime-wasi` のバージョンが少しでも異なると、`useLibraryInterfaces = false` でローカル生成へ切り替えるまでビルドできません。

`InterfaceManifest` の形式番号 `FORMAT` を `2` へ上げて互換範囲情報を追加する案は、ライブラリごとに柔軟な範囲宣言を持てます。一方で、既存形式との後方互換性が失われ、すでに `interfaces` マップのキーが保持しているバージョン情報と重複するスキーマ保守負担が増えます。

プロバイダー版がコンシューマー版以上であることを要求する案では、`0.3.3` を提供するライブラリが `0.3.0`、`0.3.1`、`0.3.2`、および `0.3.3` を import するコンポーネントをすべて満足できます。一方、`0.3.4` を import するコンポーネントに対して古い `0.3.3` ライブラリを当てはめることは許しません。将来のパッチ版で新関数や新型が追加されていた場合に、生成コードのコンパイル失敗や実行時欠落を招くためです。

双方向に一致させる案は、ライブラリ側が古くてもビルドを通せる点が長所です。短所として、将来の新しいパッチ版で追加された関数や型をコンポーネントが使用する場合に、事前照合で防げず Kotlin のコンパイルエラーや不整合が生じます。

### 2. `Linker` における互換バージョンのキー解決

実行時のキー解決については次の 3 つの選択肢を検討しました。

* `Linker` の探索時に完全一致を優先し、未登録時に互換バージョンへフォールバックする案
* `:runtime-wasi` の生成コードや登録処理で過去の全パッチ版キーを重複登録する案
* コード生成やバックエンド側でコンポーネント側のキーをライブラリ側のバージョンへ書き換える案

`Linker` の探索時にフォールバック解決する案は、`runtime-api` の `Linker` に解決規則を集約できます。`AOT` の Phase 1 と Phase 3、`AOT` Phase 2 のマップ済みインポート経路である `AotMappedImportBridge`、`CHICORY`、および `Wasmtime` の汎用・型付きブリッジのいずれも `WitHostImportDispatcher` 経由で `Linker` を参照するため、全バックエンドで同じ解決規則を共有できます。Phase 2 のローカル非マップインポートは静的直接結合を維持するため、純ローカル構成の R8 除去境界にも影響しません。また、完全一致を最優先にするため、既存の登録とテストの挙動を壊しません。

過去の全パッチ版キーを重複登録する案は、探索ロジックを単純に保てます。しかし、セッションごとに登録するエントリ数がバージョン数に比例して増え、後から追加されるライブラリや未知のパッチ版には対応できません。

各バックエンドやコード生成側でキーを書き換える案は、`Linker` の変更を不要にできます。ただし、`ChicoryComponentInstance`、`AotComponentBackend`、`FfmWasmtimeBridge`、および `JniWasmtimeBridge` はコンポーネントのバイナリや `plan.json` から取得した import 名でディスパッチします。このため、バックエンドごとにライブラリ側のバージョンを知る手段が別途必要になります。

### 3. `:runtime-wasi` の提供バージョンと追従方針

`:runtime-wasi` の更新方針については次の 2 つの選択肢を比較しました。

* `:runtime-wasi` を `0.3.0` 固定のまま据え置く案
* `:runtime-wasi` を WASI `0.3.x` の最新パッチ版である `0.3.3` へ更新し、以降も `0.3.x` リリーストレインへ追従する案

`0.3.0` 固定で据え置く案は、WIT 更新作業が不要です。しかし、`provider >= consumer` の SemVer 規則を採用した場合、`0.3.1` 以降のコンポーネントが `:runtime-wasi` を利用できなくなります。

`0.3.3` へ更新して `0.3.x` リリーストレインへ追従する案では、`0.3.0` から `0.3.3` までのすべての WASI 0.3 コンポーネントを単一の `:runtime-wasi` 成果物で支えられます。WIT の追従作業と差分確認は発生しますが、既存のテスト資産と新規コンポーネントの双方を両立できます。

### 4. ADR の位置づけと隣接課題の切り分け

ADR の記録方法については新規 ADR-0027 を起番する案と、ADR-0011、ADR-0014、および ADR-0022 を直接書き換える案を比較しました。本リポジトリの規約では一度承認した ADR 本文を書き換えません。そのため、新規 ADR-0027 として起番し、承認時に `docs/adr/README.md` へ相互参照を追記する案を選びます。

## 決定

全論点について次の仕様を決定します。

### 1. SemVer 互換の判定規則

バージョン付きインタフェースキーの書式は `ns:pkg/iface@version` です。`@version` 部分は SemVer 2.0.0 に沿って解析します。まずビルドメタデータを示す `+` 以降を先に取り除きます。次にプレリリース識別子を示す `-` が残るか、または `major.minor.patch` の 3 要素に分解できないかを調べます。各要素は ASCII 数字のみから成り、`"0"` 以外の先頭ゼロを含まない非負整数に限定します。プレリリース識別子を含む場合または厳密な `major.minor.patch` として解釈できない場合は、その文字列自身のみを単独の互換ファミリとして扱い、文字列の完全一致のみを許可します。

厳密な `major.minor.patch` として解釈できた場合、同一の SemVer 互換ファミリおよび後方互換判定 `isCompatibleProvider` は、プロバイダー版 `provider` とコンシューマー版 `consumer` に対して次の条件で定義します。

* `provider.major == consumer.major` かつ `consumer.major >= 1` のときは `(provider.minor, provider.patch) >= (consumer.minor, consumer.patch)`
* `provider.major == 0` かつ `consumer.major == 0` かつ `consumer.minor >= 1` のときは `provider.minor == consumer.minor` かつ `provider.patch >= consumer.patch`
* `provider.major == 0` かつ `consumer.major == 0` かつ `consumer.minor == 0` のときは `provider.minor == 0` かつ `provider.patch == consumer.patch`

この規則により、`0.3.3` を提供するライブラリやホスト実装は `0.3.0`、`0.3.1`、`0.3.2`、および `0.3.3` を要求するコンポーネントに対して互換となります。一方、`1.3.0` と `0.3.0` のように `major` が異なる組み合わせ、`0.2.x` や `0.4.x` との組み合わせ、およびコンシューマー側がプロバイダー側より新しい `0.3.4` のような組み合わせは非互換として拒否します。

### 2. ADR-0014 の `InterfaceManifest` と `resolveMappings` への適用

`InterfaceManifest` の形式番号 `FORMAT = 1` および JSON スキーマは変更しません。`interfaces` マップの各キーが完全修飾名とバージョン文字列をすでに保持しているため、既存のライブラリマニフェスト形式を保ったまま互換照合を行えます。

`WitToKotlinPoetConverter.resolveMappings` における `libraryManifests` からの自動マッピングでは、まずワールドの import キーと完全一致するエントリを探します。完全一致がない場合は、同じ `ns:pkg/iface` を持ち `isCompatibleProvider` を満たすライブラリエントリを候補として検索します。複数の互換候補が存在する場合、異なる Kotlin パッケージが競合するときは従来どおり明示的マッピングの指定を求める `IllegalArgumentException` を送出します。同一パッケージのみであれば、最も高い互換バージョンの提供元を採用します。

明示的な `interfaceMappings` である `--with` と Gradle の `with` については、まずワールドの import に完全一致するキーを探します。完全一致がない場合は、同じ `ns:pkg/iface` を持ち同一の SemVer 互換ファミリに属する import をワールドから特定します。同一パッケージの異なるバージョン混在を禁止する ADR-0011 の制約により、1 つのワールド内で同一ファミリの候補は高々 1 件に定まります。もし `interfaceMappings` 内に同一ファミリの別パッチ版が複数指定された場合は、後勝ちで黙って上書きせず重複指定として `IllegalArgumentException` を送出します。また、対応先がワールドで export のみされるインターフェースである場合は、別パッチ版での指定であっても従来どおり export のためマップ不可とするエラーを送出します。

続いて `libraryByPackage` との整合検査では、`unversioned(libKey) == unversioned(importedKey)` が成り立つことを前提とします。その上で、`libKey == importedKey` の完全一致に代えて、ライブラリ提供版 `libKey` がワールド要求版 `importedKey` に対して `isCompatibleProvider` を満たすことを検証します。一方、指定先のパッケージに該当する `InterfaceManifest` が `libraryByPackage` に存在しない手書き実装などの場合は、マニフェストによる提供版検証を行えません。そのため、指定キー `mappingKey` 自体がワールド要求版 `importedKey` に対して `isCompatibleProvider` を満たすことを要求します。これにより、マニフェストを持つ `runtime-wasi` 向けの既存の `with` 記述は `runtime-wasi` が `0.3.3` へ更新された後もそのまま動作します。同時に、古い手書きパッケージを新しいワールド要求へ誤適用する経路も防げます。

互換でない別バージョンのみがライブラリに存在する場合の挙動は ADR-0014 を引き継ぎます。自動マッピングを抑止せず、`IllegalArgumentException` により要求版と提供版の違いを報告してライブラリの更新または `useLibraryInterfaces = false` の利用を案内します。また、1 つのワールド内で同じ `ns:pkg` の異なるバージョンを同時に扱わない ADR-0011 の `checkPackageVersions` 制約も維持します。

### 3. `Linker` の互換キー解決と `addAll` 契約

`runtime-api` の `Linker` は `hostFunction`、`asyncHostFunction`、`isDefined`、`requireDefined`、および `call` のすべてで共通のキー解決手順 `resolveHandlerKey` を使用します。

まず要求キー `key` が `handlers` に完全一致で存在するかを調べます。見つかった場合はその完全一致キーを採用します。完全一致しない場合のみ、`key` が `#` より前に `@` を含むバージョン付きインタフェースキー `<ifaceUnversioned>@<consumerVer>#<member>` であるかを判定します。バージョン付きキーであれば、同じ `<ifaceUnversioned>#<member>` で登録されている定義済みキーのうち `isCompatibleProvider` を満たすものを探索し、複数ある場合は最も高い互換バージョンを選択します。無バージョンキー、インラインインタフェースキー、およびワールド直下関数キーに対しては完全一致のみを行います。なお、`Linker.keys` は実際に登録されたキーをそのまま返すため、たとえば `@0.3.3` が登録されている状態では `isDefined` が `@0.3.0` に対して `true` を返しても `keys` の要素自体は `@0.3.3` となります。

非同期ハンドラーを返す `asyncHostFunction` は `resolveHandlerKey` で確定した同一の定義キーに対して `asyncHandlers` を参照します。これにより同期ハンドラーと非同期ハンドラーが異なるバージョンの定義から別々に取得される不整合を防ぎます。この探索は内部インデックスにより完全一致時の追加コストを抑え、`:runtime-api` の JVM 17 と Android API 26 互換要件である `animalsnifferMain`、ならびに `runtime-api` に設定された Pitest 検査を満たす実装とします。

`Linker.addAll` については、既定の非上書きモード `overwrite = false` と `ImportsFactory.plus` の挙動を維持し、キーの完全一致重複のみを衝突として拒否します。衝突発生時は内部インデックスを含めて受信側を変更しない原子性を保ち、単一の `Linker` に複数バージョンを共存させる使い方も妨げません。一方、ADR-0022 の `imports` オーバーロードが利用する `overwrite = true` モードでは、`other === this` の早期復帰を先に行った上で、`other` が定義するバージョン付きキーと同じ `<ifaceUnversioned>#<member>` かつ同一の SemVer 互換ファミリに属する既存キーを受信側の `handlers`、`asyncHandlers`、および内部インデックスからすべて除去してから新しい定義を格納します。これにより、`base` 側が `0.3.0` や複数版でオーバーライド側が `0.3.3` のようにパッチ版が異なっていても、古い完全一致キーが残って上書きを無効化する問題を避けられます。

### 4. ADR-0022 の `:runtime-wasi` 追従方針と WIT 更新

ADR-0022 で確定した P1 の対象 4 パッケージと、P2 へ分離した `wasi:http` および `wasi:sockets` の範囲は維持します。提供バージョンについては `0.3.0` 固定の方針を改め、WASI `0.3.x` の最新リリース版である `0.3.3` へ引き上げます。今後も後方互換性を保つ `0.3.x` のパッチリリースが公開された際には、最新の `0.3.x` へ追従する運用とします。

実装段階では `runtime-wasi/wit/` と `runtime-wasi/wit.json` を公式 `WebAssembly/WASI` の `v0.3.3` 定義へ更新します。ただし `wasi:clocks/timezone` の `@unstable(feature = clocks-timezone)` 扱いおよび `Wasi03` での登録要否は Issue #314 で扱います。#312 の `v0.3.3` 更新時に `timezone` が `runtime-wasi/wit.json` から欠落すると `WasiTimezone` と `Wasi03` がコンパイル不能になるため、`#314` の結論までの間は `--features clocks-timezone` を有効にして `wit.json` を生成するか、または `#314` と連携して段階的に反映します。また、ADR-0022 で単一ソース参照としている `fixtures/src/wasi-03`、`fixtures/src/wasi-cli`、および `samples/android-wasi-fs/guest` については、既存の `@0.3.0` ビルド済み `.wasm` を互換回帰テスト資産として保持します。その上で、`0.3.3` の WIT へ追従したゲスト再ビルド手段と `@0.3.0` 用テストフィクスチャの扱いを実装 PR で整理します。

`runtime-wasi` 内の KDoc やテストに含まれる `@0.3.0` 固定の記述も見直します。`0.3.3` 登録キーの検証に加えて `0.3.0` から `0.3.3` までの互換解決、ならびに `0.3.4` や `0.2.0` に対する拒否を `runtime-api`、`generator`、`runtime-wasi`、および結合テストで検証します。なお、`implements` や `external-id` を含む WASI 0.3.1 必須要件と WASI 0.3.1 以降の準拠範囲全体の判断は Issue #313 で扱い、`map<K, V>` 型については ADR-0026 で対応方針が確定済みです。

## 結果

本決定により、利用者のコンポーネントが `0.3.0`、`0.3.1`、`0.3.2`、および `0.3.3` のいずれを import していても、`:runtime-wasi` を二重登録や ABI 変更なしに共有利用できます。`Linker` への解決規則集約により、`AOT`、`CHICORY`、および `Wasmtime` の全バックエンドで同一のバージョン互換動作が保証されます。

一方で、次のトレードオフと制約が残ります。

* `:runtime-wasi` より新しい `0.3.x` パッチ版への非互換扱い
* 同一 `ns:pkg` の異なるパッチ版が 1 ワールドに混在する場合の拒否
* `Linker` 以外の独自 `WitHostImportDispatcher` 実装における非適用
* `:runtime-wasi` 側の WIT 追従と単一ソースゲストへのメンテナンス負荷

`provider >= consumer` の規則を採るため、仮に `:runtime-wasi` が `0.3.3` の状態で `0.3.4` を import するコンポーネントが出現した場合は、`runtime-wasi` の更新または `useLibraryInterfaces = false` が必要になります。また、ADR-0011 のパッケージ単一バージョン制約を維持するため、コンポーネント合成などにより 1 つのワールド内に `wasi:cli/environment@0.3.0` と `wasi:cli/stdout@0.3.1` のように同一 `ns:pkg` の別パッチ版が混在する場合は、`checkPackageVersions` によりビルド時エラーとなります。

さらに、テストや利用者が `Linker` を使わず独自に `WitHostImportDispatcher` を実装した場合は、その独自実装側がバージョン完全一致を前提とする可能性があります。加えて、WASI 0.3 のリリーストレインに合わせて `runtime-wasi/wit/` と `runtime-wasi/wit.json` を更新し、それを参照するゲストクレート群との整合を保つ運用が求められます。

本 ADR の承認後に Issue #312 の実装 PR を進め、`docs/STATUS.md`、`docs/reference/gradle-plugin.md`、`docs/reference/cli.md`、`docs/reference/feature-support.md`、`docs/reference/compatibility.md`、`docs/guides/troubleshooting.md`、それらの英語版、対応する `samples/android-wasi-fs/README*.md`、`CLAUDE.md`、および [docs/adr/README.md](README.md) の ADR-0011・ADR-0014・ADR-0022 相互参照を確認および更新します。
