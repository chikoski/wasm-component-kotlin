# Changelog

このファイルには、`wasm2kt` の破壊的変更（`!` 付きコミット・PR）と主要な機能変更を記録します。

## Unreleased (`main`)

### 新機能と基盤準備

* Core Wasm 3.0 拡張定数式でのモジュール内定義不変グローバル参照と `decomposer` の `WasmFeatures::EXTENDED_CONST` 有効化
* Core Wasm 2.0 固定長 SIMD128 全 236 命令と Core Wasm 3.0 Relaxed SIMD 全 20 命令の対応
* 自前 Kotlin バイナリパーサー `CoreWasmParser` による `chicory-wasm` 依存の撤去
* Relaxed SIMD 向け Android API 33 隔離モジュール `:runtime-aot-relaxed-simd` とビルド時 `minSdk` 検証の追加

[ADR-0029](docs/adr/0029-core-wasm-simd128-and-relaxed-simd-aot-design.md)、[#326](https://github.com/chikoski/wasm-component-kotlin/issues/326)、[#352](https://github.com/chikoski/wasm-component-kotlin/issues/352)、および [#353](https://github.com/chikoski/wasm-component-kotlin/issues/353) に基づき、Core Wasm 2.0 固定長 SIMD128 の全 236 命令を 2 本の `long` 表現と `:runtime-aot` の静的ヘルパー群で実装しました。基盤ランタイムの Android API 26 互換と R8 ツリーシェイクを維持したまま、公式 WebAssembly 2.0 `simd/*.wast` 58 ファイルがスキップなしで全件通過します。

[ADR-0028](docs/adr/0028-relaxed-simd-android-api-33-requirement.md) および [#345](https://github.com/chikoski/wasm-component-kotlin/issues/345) に基づき、Core Wasm 3.0 Relaxed SIMD の全 20 命令を実装しました。14 命令は固定長 SIMD128 実装を共有し、整数内積 2 命令は `:runtime-aot` に配置してこれら 16 命令で決定論プロファイルに適合させています。単一丸め `java.lang.Math.fma` を用いる FMA 4 命令は Full Profile 適合の実装として `:runtime-aot-relaxed-simd` へ隔離しました。公式 WebAssembly 3.0 `relaxed-simd/*.wast` 7 ファイルが `either` アサーションを含めてスキップなしで全件通過します。`Wasm2KtCheckTask` とバリアント別専用検証タスク `wasm2ktVerifyAndroidApi<Cap><Variant>` により、Relaxed SIMD コンポーネントが `minSdk` 33 未満の Android バリアントへ含まれた場合のみビルドキャッシュを汚染せずにハードエラーで停止します。

[ADR-0030](docs/adr/0030-self-contained-core-wasm-binary-parser.md) および [#328](https://github.com/chikoski/wasm-component-kotlin/issues/328) に基づき、ビルド時パーサーを自前 Kotlin 実装 `CoreWasmParser` へ置き換え、リポジトリ全体から `chicory-wasm` 依存を撤去しました。

[#339](https://github.com/chikoski/wasm-component-kotlin/issues/339) に基づき、`CoreWasmParser` でグローバル初期化式、要素セグメント、およびデータセグメントの定数式から同一モジュール内の先行定義不変グローバルを `global.get` で参照できるよう拡張しました。あわせて `decomposer/src/lib.rs` で `WasmFeatures::EXTENDED_CONST` を有効化し、`decomposer/dist/core0.wasm` を再現可能に再ビルドしました。なお、`decomposer` が利用する `wasmparser` 0.254 ではモジュール内定義グローバルへの `global.get` 検証が `WasmFeatures::GC` に結び付いているため、コンポーネント分解段階での対応範囲は `i32` および `i64` の加算・減算・乗算の拡張定数式までとなります。

### 破壊的変更

* `wasi:clocks/timezone` の不安定機能扱いへの統一と既定登録の廃止

[#314](https://github.com/chikoski/wasm-component-kotlin/issues/314) および [ADR-0034](docs/adr/0034-wasi-clocks-timezone-unstable-and-wit-sync.md) に基づき、`runtime-wasi/wit/deps/clocks.wit` と `runtime-wasi/wit/cli.wit` の `wasi:clocks/timezone@0.3.0` を公式仕様どおり `@unstable(feature = clocks-timezone)` へ改めました。あわせて `Wasi03`、`Linker.addWasi03`、`wasi03Imports`、および既定引数の `Linker.addWasiClocks` は `wasi:clocks/timezone` を既定で登録しない仕様へ変更しています。`wasi:clocks/timezone` を利用する場合は、`Wasi03.Builder.includeUnstableTimezone = true` の指定、`Linker.addWasiClocks` への `timezone` 引数指定、または新設した `Linker.addWasiTimezone` を使用してください。また、`includeClocks = false` で `includeUnstableTimezone = true` を指定した場合、および `includeClocks` または `includeUnstableTimezone` が `false` の状態で `zoneSupplier` を代入した場合は `IllegalArgumentException` を送出します。

* `plan.json` のバージョンを v6 へ更新

[#71](https://github.com/chikoski/wasm-component-kotlin/issues/71) および [ADR-0026](docs/adr/0026-map-type-support.md) に伴い、`plan.json` に `{"k": "map", "key": ..., "value": ...}` 型記述子を追加し、プランのバージョンを `5` から `6` へ引き上げました。古い `plan.json` を直接読み込む場合はコンポーネントを再分解する必要があります。

* バージョンの `0.2.0-SNAPSHOT` への更新
* Gradle プラグイン `io.github.wasm2kt` の既定バックエンド変更
* `ComponentBuild.run` の既定バックエンド変更
* 同期 `AOT` コンポーネントの生成エントリーポイント分離
* 未対応 Core Wasm 機能検出時の `AOT` ビルド停止

[ADR-0024](docs/adr/0024-default-backend-and-chicory-role.md) と [#208](https://github.com/chikoski/wasm-component-kotlin/issues/208) に基づき、バージョンを `0.1.0-SNAPSHOT` から `0.2.0-SNAPSHOT` へ更新しました。この変更に伴い、`io.github.wasm2kt` Gradle プラグインおよび `ComponentBuild.run` の既定バックエンドは同期コンポーネントと非同期コンポーネントの双方で `AOT` へ切り替わりました。従来の Chicory バックエンドは `Wasm2KtBackend.CHICORY` または `BuildBackend.CHICORY` による明示的オプトアウトとして維持しています。

同期コンポーネントの既定が `AOT` となったため、`openSession`、`withSession`、および `withSessionBlocking` は `ComponentBackendFactory` ではなく `AotComponentFactory` を受け取るシグネチャに変わりました。`ComponentBackendFactory` を渡していた呼び出し元や、テストで `ChicoryComponent.fromDirectory` を直接渡していたコードでは、対象コンポーネントに `Wasm2KtBackend.CHICORY` を明示するか、生成 `Session` の呼び出しへ移行する必要があります。なお、`with` 指定による外部ライブラリ境界には引き続き `AotMappedImportBridge` を使用し、非同期コンポーネントおよび WASI 0.3 コンポーネントのエントリーポイントも引き続き `ComponentBackendFactory` を実装しています。

既定の `AOT` バックエンドでサポート外の Core Wasm 機能が検出された場合は、`UnsupportedWasmFeatureException` によりビルドが停止します。エラーメッセージには `wasm2kt` ブロックまたは対象コンポーネント設定へ `backend.set(Wasm2KtBackend.CHICORY)` を指定する回避策が表示されます。また、`addRuntimeDependency.set(false)` を指定して依存関係を手動管理する場合は、`runtime-chicory` の代わりに `runtime-aot` を指定する必要があります。

* `gradle-plugin` 内部ヘルパー型の非公開化

[#208](https://github.com/chikoski/wasm-component-kotlin/issues/208) に伴い、`wasm2kt.gradle.ComponentTasks` を `internal` へ変更しました。プラグイン内部の配線補助型であり、通常のビルドスクリプト DSL には影響しません。

* `runtime-api`、`runtime-chicory`、`runtime-wasi` のターゲット JVM を 17 へ引き上げ

[#172](https://github.com/chikoski/wasm-component-kotlin/pull/172) に伴い、ランタイムモジュール群の JVM バイトコードターゲットを 11 から 17 へ引き上げました。Android 向けの利用プロジェクトでも `compileOptions` と `jvmTarget` に Java 17 以上を指定する必要があります。なお、`animalsniffer` による Android API 26 シグネチャ検査は引き続き維持しています。

* `WitType` と `ComponentPlan` 内部構文木型の `internal` 化

[#132](https://github.com/chikoski/wasm-component-kotlin/issues/132) により、`runtime-chicory` の `WitType` と `ComponentPlan` の内部構文木型、`fromJson` を `internal` へ変更しました。`ComponentPlan` の公開メンバーは `parse`、`usesAsync`、および `SUPPORTED_VERSION` に絞られます。`WitType` や解析済みプランの内部構文木を直接参照していたコードはコンパイルできなくなります。コンポーネントの呼び出しには生成コードまたは `ComponentBackend` を使用してください。

* `WitResult` の共通契約化と `runWasiCommand` の契約統一

[#124](https://github.com/chikoski/wasm-component-kotlin/issues/124) により、生成される `WitResult` インタフェースは `wasm2kt.runtime.WitResultValue` を実装する形へ変更しました。これに伴い `isOk`、`isErr`、`getOrNull`、`errorOrNull`、`getOrThrow` はパッケージトップレベルの拡張宣言からメンバー宣言へ移動しています。通常のメンバー呼び出し構文はそのまま記述できます。ただし、この変更にはバイナリ互換性がありません。バインディングを再生成してください。あわせて既存の呼び出し側コードも再コンパイルが必要です。パッケージ直下の拡張宣言を明示的に `import` していた箇所は削除してください。また、`runWasiCommand` は `Boolean` ではなく `WitResultValue` を返すラムダを受け取る単一の署名へ統一しました。

* **Component Model の async に対応し、`plan.json` を v5 へ更新** ([#16](https://github.com/chikoski/wasm-component-kotlin/issues/16), [ADR-0018](docs/adr/0018-async-abi-on-chicory.md))
  * Chicory バックエンドで、async lift（callback 形式と stackful 形式）、`task.return`、waitable set、subtask、`stream` / `future` / `error-context`、協調スレッドの組み込み関数、合成コンポーネントの async の呼び出しを実行できるようにしました
  * 生成コードでは、export の `async func` を `suspend fun`、`future<T>` を `Deferred<T>`、`stream<T>` を `Flow<T>`（`stream<u8>` は `Flow<ByteArray>`）にしました（ADR-0006）。これらを使う world の生成コードは `kotlinx-coroutines-core` に依存します
  * 子コンポーネントの間で resource を受け渡す合成コンポーネントも動くようになりました（#70 の一部）
  * 古い `plan.json`（v4 以前）は読み込めません。再分解が必要です。`ComponentBackend` には stream / future のメソッドが加わりました（既定の実装は `UnsupportedOperationException`）
* **async の境界をコルーチンに** ([ADR-0019](docs/adr/0019-suspending-async-boundary.md))
  * export の `async func` は、呼び出し元のスレッドをブロックせずに中断する `suspend fun` になりました。同じセッションへの呼び出しを並行に進められ、コルーチンを取り消すとコンポーネントの task が取り消されます
  * ホストが実装する import の `async func` は `suspend fun` になりました（ホストの実装の変更が必要です）
  * `runtime-api` が `kotlinx-coroutines-core` に依存するようになりました。`ComponentBackend` に `invokeSuspending` などの suspending なメソッド、`WitHostImportDispatcher` に `asyncHostFunction`、`Linker` に `defineAsync` が加わりました

* **値の境界を JSON からバイナリ形式（`WitWriter` / `WitReader`）へ変更** ([#62](https://github.com/chikoski/wasm-component-kotlin/pull/62), [ADR-0015](docs/adr/0015-binary-value-boundary.md))
  * 生成コードとバックエンド（`runtime-chicory` / `runtime-wasmtime`）の間の値の受け渡しを、`kotlinx.serialization` の `JsonElement` から型に沿ったバイナリ形式に置き換えました
  * `runtime-api` から `FfmJsonCodec` と `kotlinx-serialization-json` への依存を削除しました。古いバージョンの生成コードやネイティブブリッジとは互換性がありません
* **world の API をパッケージのトップレベルに生成し、export された interface はマーカーを context に取る形に変更** ([#52](https://github.com/chikoski/wasm-component-kotlin/pull/52), [ADR-0012](docs/adr/0012-world-at-package-top-level.md))
  * `<WorldName>World` シングルトン `object` を廃止し、`Session`、`withSession`、`openSession`、`imports(...)`、および world 直下の関数・型を指定パッケージのトップレベルに生成するようにしました
  * 1 回の生成で扱う world を 1 つにしました
  * export された interface の関数は `object` のメンバーではなく、マーカー interface（`<Iface>Exports`）を context に取るトップレベル関数になりました
* **interface を完全修飾名で識別し、WIT のパッケージ階層を Kotlin パッケージに対応付け** ([#51](https://github.com/chikoski/wasm-component-kotlin/pull/51), [#32](https://github.com/chikoski/wasm-component-kotlin/issues/32), [ADR-0011](docs/adr/0011-qualified-interface-keys.md))
  * import した interface は `<base>.<ns>.<pkg>.<iface>`、export した interface は `<base>.exports.<ns>.<pkg>.<iface>` に生成されるようになりました
  * ホスト import の受け渡しを、すべての必須 import をラムダで受け取る `imports(...)` 関数と `Linker.add(impl)` に変更しました
* **`decomposer` と `rust-bridge` を Wasmtime 48 LTS（`=48.0.8`）に統一し、`plan.json` を v3（のち #53 で v4）へ更新** ([#49](https://github.com/chikoski/wasm-component-kotlin/pull/49), [#34](https://github.com/chikoski/wasm-component-kotlin/issues/34), [ADR-0010](docs/adr/0010-wasmtime-lts.md))
  * 古い `plan.json`（v1 / v2 / v3）は `runtime-chicory` で読み込めません。再分解が必要です
* **事前コンパイル済み `.cwasm` の読み込みを専用エントリポイントに分離** ([#41](https://github.com/chikoski/wasm-component-kotlin/pull/41), [#33](https://github.com/chikoski/wasm-component-kotlin/issues/33))
  * `openSession` / `withSession` は `.wasm` コンポーネントのみを受け付け、`.cwasm` を渡すとエラーになります。`.cwasm` の読み込みには `openPrecompiledSession` / `withPrecompiledSession` を使用します
* **ホスト定義 `resource` の表現を `WitHostResource` とホスト用 interface に変更** ([#29](https://github.com/chikoski/wasm-component-kotlin/pull/29), [#14](https://github.com/chikoski/wasm-component-kotlin/issues/14), [ADR-0008](docs/adr/0008-host-defined-resources.md))
  * world 直下または import した interface の `resource` は、ハンドルクラスではなくホストが実装する `interface`（`WitHostResource`）として生成されます
* **WIT → Kotlin の型マッピングを改訂** ([#27](https://github.com/chikoski/wasm-component-kotlin/pull/27), [#17](https://github.com/chikoski/wasm-component-kotlin/issues/17), [ADR-0006](docs/adr/0006-type-mapping.md))
  * `option<T>` を `T?`（ネスト時のみ `WitOption<T>`）、`list<u8>` を `ByteArray`、`char` を `CodePoint` に変更しました

### 主な追加・改善

* [#71](https://github.com/chikoski/wasm-component-kotlin/issues/71) と [ADR-0026](docs/adr/0026-map-type-support.md) に伴う Component Model `map<K, V>` 型のエンドツーエンド対応
* [#236](https://github.com/chikoski/wasm-component-kotlin/issues/236) に伴う Binaryen `wasm-opt` 適用比較と ART・Host JVM・R8 実測の記録
* [#233](https://github.com/chikoski/wasm-component-kotlin/issues/233) に伴う Rust ゲスト側ビルド最適化の比較構成追加とガイド整備
* [#217](https://github.com/chikoski/wasm-component-kotlin/issues/217) に伴う `cabi_realloc` 直接静的呼び出し化、単一 `guardGuest` 統合、および `canLeave` に応じた `withoutLeaving` 省略
* [#215](https://github.com/chikoski/wasm-component-kotlin/issues/215) に伴う `ComponentGuard` 状態フラグ統合、非同期呼び出し追跡省略、および `guardGuest` コールドパス分離
* [#216](https://github.com/chikoski/wasm-component-kotlin/issues/216) に伴う Canonical ABI 境界の直接文字列・バイト列読み書きと純粋ループ向け配列参照巻き上げ
* [#225](https://github.com/chikoski/wasm-component-kotlin/issues/225) に伴う `LinearMemory` の 32 ビット境界検査、オフセット 0 専用経路、幾何級数的拡張、および固定サイズメモリ特化
* [#208](https://github.com/chikoski/wasm-component-kotlin/issues/208) に伴う CI・サンプル・ドキュメントの既定 `AOT` バックエンド追従
* 自作 AOT バックエンドの Component Model Async および WASI 0.3 対応
* World DSL と自作 AOT バックエンドの静的 Canonical ABI 直結
* Gradle プラグインの AOT バックエンド切替と R8・ART 比較の追加
* `plan.json` からの静的コンポーネント配線生成と `ComponentBackend` 互換層の実装
* Core Wasm の JVM バイトコード直接生成と適合テストの追加
* Core Wasm の型付き IR と Chicory パーサーアダプタの実装
* 共通 Canonical ABI 層と AOT 実行時基盤モジュールの追加
* AGP 9 と Gradle 9 の動作確認と Android 向け機能テストの追加
* ツール群と仕様適合テストの境界検査および Android サンプルの録画後始末の修正
* コード生成の名前解決と Rust ブリッジの資源所有権修正
* ランタイムと WASI 0.3 の安定性と境界制御の改善
* 合成コンポーネントの共有テーブルと借用貸与追跡
* ART における文字列と境界呼び出しの最適化
* 大規模メソッド分割後の制約と回避策の文書化
* プルリクエストテンプレートの整備

[#188](https://github.com/chikoski/wasm-component-kotlin/issues/188) の Phase 3 実装に対応し、[ADR-0023](docs/adr/0023-custom-wasm-compiler-and-static-jvm-backend.md) に基づく自作 `AOT` バックエンドで Component Model Async と WASI 0.3 を実行できるようにしました。`AsyncAbi` と `Concurrency` は Chicory 非依存の `AsyncBackendHost` インタフェースを介して `:runtime-canonical` へ統合し、`:runtime-chicory` と `:runtime-aot` の双方から共通利用しています。非同期コンポーネントの `<Name>Component` は `ComponentBackend` 互換配線と `RawCallableCoreModule` 経由で `AsyncAbi` へ接続され、WASI 0.3 も追加設定や警告なしで動作します。同期コンポーネントに対する Phase 2 の静的直接結合と R8 による `WitWriter`・`AsyncAbi`・`StackSwitching` の除去経路はそのまま維持しました。

[#187](https://github.com/chikoski/wasm-component-kotlin/issues/187) に対応し、[ADR-0023](docs/adr/0023-custom-wasm-compiler-and-static-jvm-backend.md) の Phase 2 として、生成される World DSL と静的コンパイル済み AOT バックエンドを直接結ぶ静的 Canonical ABI 配線を実装しました。`:runtime-canonical` にはワイヤ層へ依存しない `DirectCanonicalAbi` を分離し、`@InternalWasm2KtApi` の内部トップレベル関数群である `trap`、`unsigned`、`checkRange`、`Utf8` を `CanonicalAbiKt` から `DirectCanonicalAbiKt` へ移しました。`:runtime-aot` には `AotComponentFactory`、`AotComponentRuntime`、および `with` 指定済み外部ライブラリ向けの隔離ブリッジ `AotMappedImportBridge` を追加しています。`:generator` と `DirectAotComponentEmitter` により、生成済み `Session` の内部メソッドから `CoreNInstance` の関数と `LinearMemory` を直接呼び出すコードを生成し、`WitWriter`、`WitReader`、および `ComponentBackend.invoke` の往復を省きました。あわせて `openSession`、`withSession`、および `withSessionBlocking` が `AotComponentFactory` のみを受け取る署名となり、Android Release ビルド時に R8 で未使用エクスポートとワイヤ層クラス群を除去できます。非同期コンポーネントの対応は後続の `#188` へ残しています。

[#186](https://github.com/chikoski/wasm-component-kotlin/issues/186) に対応し、`io.github.wasm2kt` プラグインへ `Wasm2KtBackend.CHICORY` を既定としたまま `Wasm2KtBackend.AOT` を選択できる切替機構を追加しました。未対応機能の検証を `Wasm2KtCheckTask` へ分離したため、`CHICORY` と `AOT` の切り替え後も `Wasm2KtDecomposeTask` のキャッシュを共有できます。全コンポーネントが `AOT` の場合は `runtime-chicory` を `implementation` に追加せず、`addWasiDependency` 指定時の互換警告および非同期コンポーネントのビルド時拒否を行います。あわせてベンチマークと Android サンプルへ `AOT` 経路を組み込み、R8 APK サイズ、`dex2oat64`、初回起動、ARM64 NaN 保存、および実行時間の計測結果を [performance.md](docs/explanation/performance.md) にまとめました。

[#185](https://github.com/chikoski/wasm-component-kotlin/issues/185) に対応し、[ADR-0023](docs/adr/0023-custom-wasm-compiler-and-static-jvm-backend.md) の Phase 1 として `plan.json` から静的なコンポーネント配線コードを生成する仕組みと `ComponentBackend` 互換層を実装しました。`:tooling` にはビルド時パーサー `BuildPlan`、コンパイラ駆動 `AotComponentCompiler`、配線生成器 `AotComponentCodegen`、および一括パイプライン `AotComponentBuild` を追加しています。あわせて `AotModuleClassEmitter` のネスト型に対する `InnerClasses` 属性出力と、`:runtime-aot` の `AotComponentBackend` も実装しました。これにより生成されるコンポーネントは実行時の `plan.json`、`.meta`、`kotlinx.serialization`、Chicory、およびリフレクションへ依存せずに動作します。非同期コンポーネントはビルド時に拒否する設計を維持しており、非同期の対応は後続の `#188` で進めます。Wasmtime との差分テスト、Canonical ABI の境界テスト、ワールド DSL テスト、および公式適合テストの同期範囲 `values/` と `resources/` の検証を通過しています。

[#184](https://github.com/chikoski/wasm-component-kotlin/issues/184) に対応し、`:tooling` に型付き IR から ASM ベースで JVM バイトコードを直接生成する `AotCoreCompiler`、`WasmBytecodeEmitter`、`AotModuleClassEmitter`、および `IrMethodSplitter` を実装しました。出力されるメソッドのコードサイズ上限を守るため、構造化 CFG 上で事前分割を行い、ローカル変数が 64 個を超える関数では型別のフレーム配列に切り替えます。`:runtime-aot` では `AotSpillFrame` や数値変換補助などを整備し、JVM 17 と `animalsnifferMain` による Android API 26 互換検査を維持しました。あわせて Core Wasm 2.0 公式テストスイート 90 ファイルから `simd/` を除いて取り込み、`CoreWasmConformanceTest` で全 28,018 コマンドを検証しました。テキスト形式の `assert_malformed` 581 件はバイナリコンパイラの対象外としてスキップし、`multi-memory` 対応方針と競合する `skip.txt` の 13 件を除いた 27,424 件のバイナリおよび実行時テストが通過しています。

[#183](https://github.com/chikoski/wasm-component-kotlin/issues/183) に対応し、`:tooling` の `wasm2kt.tooling.ir` にパーサー非依存の Core Wasm 型付き IR と `ChicoryWasmAdapter`、および構造化テキストダンプ `WasmIrDump` を追加しました。対応範囲は MVP、sign-extension、non-trapping float-to-int、bulk-memory、reference-types、multi-value、multi-memory、extended-const、および mutable-globals です。SIMD128、exception-handling、tail-call、Wasm GC、threads、memory64 などの非対応機能はビルド時に `UnsupportedWasmFeatureException` で診断します。すべての型と制御ブロックおよび分岐ターゲットを解決済み IR として出力し、`com.dylibso.chicory` への依存をアダプタ層に隔離しました。`heavy.wasm` を含む全フィクスチャ、`runtime-chicory` のコアモジュール群、および各仕様と異常系テストを通過しています。

[#182](https://github.com/chikoski/wasm-component-kotlin/issues/182) に対応し、Chicory に依存しない `:runtime-canonical` と `:runtime-aot` モジュールを新設しました。`CanonicalAbi`、`Transcoder`、`WitType`、`HandleTable`、`BorrowScope`、および `ComponentGuard` は `:runtime-canonical` へ移し、`@InternalWasm2KtApi` で境界を区切っています。`SYNC_ADAPTER_KINDS` と `usesAsync` の分類規則も `:runtime-canonical` へ単一定義化しました。`:runtime-aot` には `LinearMemory`、`FuncRef` と共有 `WasmTable`、`WasmNumerics`、および `AotTrapSupport` を実装し、JVM 17 と Android API 26 互換検査を通過させています。

[#20](https://github.com/chikoski/wasm-component-kotlin/issues/20) と [#150](https://github.com/chikoski/wasm-component-kotlin/pull/150) に対応し、Gradle 9.9.1 と Kotlin 2.4.21 および AGP 9.5.1 の検証と機能テストの整備を完了しました。テスト環境向けに `gradle-plugin` をローカルのテストリポジトリへ公開する構成へ改めています。さらに `Wasm2KtPluginFunctionalTest` へ Android ライブラリプロジェクトの検証ケースを追加しました。これにより `com.android.library` 構成でのコンポーネント生成、ホスト JVM 単体テストの実行、設定キャッシュの再利用、および `runtime-wasi` インタフェースの再利用を検証します。

[#136](https://github.com/chikoski/wasm-component-kotlin/issues/136) に対応し、`JvmMethodSplitter`、`PlanCheck`、`decomposer`、および `ConformanceTest` の境界処理を修正しました。`inferLocalTypes` では非静的メソッドのスロット 0 にオーナー型を設定し、2 スロット変数の重複検査と定数プッシュ時の `LdcInsnNode` 分岐を追加しています。`PlanCheck` では `streamTables`、`futureTables`、および `task-return` の `results` も検査対象に加えました。`decomposer` では `task.return` の結果型に含まれる `borrow` を検証段階で拒否するようにし、`conformance/skip.txt` から該当 2 件を削除しています。`ConformanceTest` では実行終了時とタイムアウト時にスレッド中断およびインスタンスのクローズを実行します。

[#138](https://github.com/chikoski/wasm-component-kotlin/issues/138) に対応し、`samples/android-glitch-camera` の録画停止時の無限ループ、`GlitchEngine.close` の競合、および一時ファイルの削除漏れを修正しました。`Mp4VideoRecorder` では 0 フレーム時の `signalEndOfInputStream` 回避、EOS 待機の上限設定、初期化失敗時の解放、および未確定ファイルの削除を実装しています。`GlitchEngine` では `closed` フラグとバックグラウンド解放によりメインスレッドの停止と再生成を防ぎました。`MediaStoreHelper` と `GlitchViewModel` では失敗時の保留レコードと一時ファイルを確実に削除します。

[#134](https://github.com/chikoski/wasm-component-kotlin/issues/134) に対応し、`generator` と `TypedBridge` の名前解決と契約生成を修正しました。リソースハンドルへの型エイリアスを再帰的に辿り、`handleFor`、`markMoved`、および `WitBorrowed` の生成が欠落しないようにしています。生成コード内の補助変数と `equals` や `hashCode` のフィールド参照も衝突しない形へ改めました。`variant` と `flags` のメンバー名衝突を回避する規則も加えています。さらにワールド直下の `use` や推移的依存で導入されるホストリソースを、両生成器で漏れなくインポート契約へ登録します。

[#135](https://github.com/chikoski/wasm-component-kotlin/issues/135) に対応し、`rust-bridge` のリソース所有権管理と `flags` 読み取りを修正しました。引数のデコード完了後に `moved_handles` を確定し、ゲスト関数呼び出し中のトラップで消費済み `ResourceAny` がテーブルへ戻らないようにしています。同じ仕様を型付きブリッジのエクスポート生成側にも反映しました。`wire.rs` の `Type::Flags` 読み取りは `u64` 固定を廃し、ワード配列ベースで 65 ビット以上のフラグに対応します。同一呼び出し内での重複ハンドル検出エラーも Chicory バックエンドの文言へ揃えました。

[#130](https://github.com/chikoski/wasm-component-kotlin/issues/130) と [#131](https://github.com/chikoski/wasm-component-kotlin/issues/131) に対応し、資源管理と非同期境界のロールバックを修正しました。`HostResourceTable` では貸出スコープをテーブル単位と参照同一性で管理します。これにより異なるテーブルや並行呼び出しの間で貸出状態が混ざりません。`witFuture` 取り消し時の読み取り側解除との競合と、`WitWriter` の明示的な初期容量の保持も修正しました。`runtime-chicory` では非同期引数の変換失敗時にロールバックとエラー隔離を行います。このロールバックは `stream` と `future` に加えて `error-context` のハンドルも含みます。

[#133](https://github.com/chikoski/wasm-component-kotlin/issues/133) に対応し、`runtime-wasi` とストリーム終了時の後処理を修正しました。`WasiStdin.readViaStream` の完了 `Deferred` は、ストリームの読み切りまたはクローズ時に完了します。`WasiStdin` は下流の出力先で起きた `IOException` を捕捉せず出力側へ伝播します。遅延起動の `writeViaStream` と `newStream` は、開始前の取り消しや早期終了時にも `AutoCloseable` な `Flow` を閉じます。さらに `WasiFilesystem` では末尾スラッシュの扱いとキャンセル時のチャネル解放を改めました。`readlinkAt`、`unlinkFileAt`、および `renameAt` で境界外やルート自身を対象とした場合は `ErrorCode.NotPermitted` を返します。

[#70](https://github.com/chikoski/wasm-component-kotlin/issues/70) では、`ChicoryComponent` に共有テーブルビューとアダプターモジュールを追加し、異なる型インデックスを持つモジュール間の間接呼び出しとデストラクター呼び出しを修正しました。あわせて `AsyncAbi` と `Task` に借用中の貸与追跡を追加し、同期トラップ時の `StackSwitching` 後始末も実装しています。これにより Component Model 公式テストの `resources/` は全 36 件が通過します。

[#58](https://github.com/chikoski/wasm-component-kotlin/issues/58) では、Android ART 上のメソッドトレース解析を基に `runtime-chicory` の境界処理を最適化しました。`WitType` と `FuncType` のレイアウトキャッシュ、`Lowerer` と `Lifter` の一時確保の削減、`ChicoryComponentInstance` でのエクスポート解決結果の保持、および `Context` コレクションの遅延初期化を実装しています。あわせて `WitType` を `sealed interface` から `sealed class` へ変更し、その後の [#132](https://github.com/chikoski/wasm-component-kotlin/issues/132) で `WitType` と `ComponentPlan` の内部構文木型を `internal` に制限しました。また `Transcoder` から `CharsetDecoder` と中間 `String` の確保を取り除きました。Android 16 ARM64 エミュレーター上で `echoName5_aot_dsl` の最小値は 8,309 ns から 770.71 ns へ短縮し、詳細な計測値は [performance.md](docs/explanation/performance.md) に記録しています。

[#57](https://github.com/chikoski/wasm-component-kotlin/issues/57) では、`JvmMethodSplitter` の分割後に残る制約と回避策を [architecture.md](docs/explanation/architecture.md) と [gradle-plugin.md](docs/reference/gradle-plugin.md) へ明文化しました。

[#95](https://github.com/chikoski/wasm-component-kotlin/issues/95) では、`.github/pull_request_template.md` を追加し、`CONTRIBUTING.md` へ案内を記載しました。

* WASI 0.3 ホスト設定 API、Gradle 連携、および結合フィクスチャの追加 [#13](https://github.com/chikoski/wasm-component-kotlin/issues/13) [#98](https://github.com/chikoski/wasm-component-kotlin/issues/98) [#99](https://github.com/chikoski/wasm-component-kotlin/issues/99) [#100](https://github.com/chikoski/wasm-component-kotlin/issues/100) [#101](https://github.com/chikoski/wasm-component-kotlin/issues/101) [#102](https://github.com/chikoski/wasm-component-kotlin/issues/102) [#124](https://github.com/chikoski/wasm-component-kotlin/issues/124) [#125](https://github.com/chikoski/wasm-component-kotlin/issues/125) [#126](https://github.com/chikoski/wasm-component-kotlin/issues/126) [#127](https://github.com/chikoski/wasm-component-kotlin/issues/127) [#128](https://github.com/chikoski/wasm-component-kotlin/issues/128) [ADR-0020](docs/adr/0020-wasi03-filesystem-sandboxing-and-mounts.md) [ADR-0022](docs/adr/0022-wasi03-scope-and-host-configuration.md)

`runtime-wasi` に `wasi03Imports`、パッケージ群ごとの有効化フラグ、セッション単位の入出力ストリームプロバイダ、文字列ベースの `stdin` オーバーロード、`runWasiCommand` を追加しました。`runtime-api` には `WitResultValue`、`ComponentExitException`、`Linker.addAll`、`ImportsFactory.plus` を導入しました。生成コードには `withSessionBlocking` とマッピング済み interface 向けの `imports` `base` オーバーロードを追加しています。`ComponentBuild.run` もライブラリ参照によるマッピング指定を受け付けます。Gradle プラグインには `addWasiDependency` プロパティを追加しました。結合テストに加えて非同期ストリームの `examples/06-async-streams` と WASI 0.3 CLI の `examples/07-wasi-cli` も整備しています。あわせて Chicory での終了後再利用診断を改善しました。また、`wasi-cli` ゲストフィクスチャのパス解決検証や終了系 E2E テストの拡充も行いました。さらに共有 WIT 定義を統合し、事前分解コンポーネントのドリフト検証を追加しています。`wasi:http` は [#117](https://github.com/chikoski/wasm-component-kotlin/issues/117) へ、`wasi:sockets` は [#118](https://github.com/chikoski/wasm-component-kotlin/issues/118) の P2 課題へ分離しました。

* **Wasmtime の型付きブリッジ (`wasm2kt bridge`) とクラスパスからの読み込み** ([#64](https://github.com/chikoski/wasm-component-kotlin/pull/64), [#67](https://github.com/chikoski/wasm-component-kotlin/pull/67), [ADR-0016](docs/adr/0016-typed-bridge-from-wit-json.md))
* **既存のパッケージへの interface 対応付け（`with` / `--interfaces-only` / マニフェスト自動検出）** ([#55](https://github.com/chikoski/wasm-component-kotlin/pull/55), [#54](https://github.com/chikoski/wasm-component-kotlin/issues/54), [ADR-0014](docs/adr/0014-interface-mappings.md))
* **メモリを持つ子コンポーネント同士の合成（multi-memory アダプターと文字列 transcoder）** ([#53](https://github.com/chikoski/wasm-component-kotlin/pull/53), [#47](https://github.com/chikoski/wasm-component-kotlin/issues/47), [ADR-0013](docs/adr/0013-multi-memory-adapters.md))
* **Component Model 公式テストスイートの取り込み** ([#72](https://github.com/chikoski/wasm-component-kotlin/pull/72), [#30](https://github.com/chikoski/wasm-component-kotlin/issues/30), [ADR-0017](docs/adr/0017-component-model-conformance-suite.md))
* **ゲスト `resource` 引数のハンドル所属検査と、呼び出し成功後の `own` 消費** ([#83](https://github.com/chikoski/wasm-component-kotlin/pull/83), [#76](https://github.com/chikoski/wasm-component-kotlin/issues/76))
* **複数スレッドからの同一セッション利用時の `HostResourceTable` 束縛の直列化** ([#82](https://github.com/chikoski/wasm-component-kotlin/pull/82), [#75](https://github.com/chikoski/wasm-component-kotlin/issues/75))
* **Chicory 未対応機能のビルド時検査と、キャッシュヒット時の警告再表示** ([#46](https://github.com/chikoski/wasm-component-kotlin/pull/46), [#86](https://github.com/chikoski/wasm-component-kotlin/pull/86), [#39](https://github.com/chikoski/wasm-component-kotlin/issues/39), [#78](https://github.com/chikoski/wasm-component-kotlin/issues/78))
* **Chicory バックエンドと Gradle プラグイン（`io.github.wasm2kt`）の追加** ([#4](https://github.com/chikoski/wasm-component-kotlin/pull/4), [#21](https://github.com/chikoski/wasm-component-kotlin/pull/21), [ADR-0001](docs/adr/0001-chicory-backend-for-android.md))
