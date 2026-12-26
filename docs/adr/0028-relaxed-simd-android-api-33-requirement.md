# 0028. Relaxed SIMD 利用時に限った Android API 33 要件と Math.fma の隔離設計

* ステータス: 承認
* 日付: 2026-12-26
* 関連: [ADR-0004](0004-isolated-tooling-classloader.md)、[ADR-0022](0022-wasi03-scope-and-host-configuration.md)、[ADR-0023](0023-custom-wasm-compiler-and-static-jvm-backend.md)、[ADR-0025](0025-async-aot-wire-layer-r8-stripping.md)、[ADR-0026](0026-map-type-support.md)、[ADR-0027](0027-aot-only-recorded-oracle-and-self-hosted-decomposer.md)、Issue #80、Issue #326、Issue #345、Issue #352、Issue #353

## 背景

現在の `wasm-component-kotlin` では、ランタイム層である `:runtime-api`、`:runtime-canonical`、`:runtime-aot`、および `:runtime-wasi` と生成コードについて、JVM 17 と Android API 26 の互換性を不変条件として維持しています。静的検査は `gradle/libs.versions.toml` で指定している `net.sf.androidscents.signature:android-api-level-26:8.0.0_r2` を用いて、各ランタイムモジュールの `animalsnifferMain` タスクで実行しています。サンプルアプリである `samples/android` の `:app` と `:benchmark`、`samples/android-wasi-fs` の `:app`、および `gradle-plugin` の機能テストも `minSdk = 26` を指定しており、`samples/android` の `:baselineprofile` は `minSdk = 28` を指定しています。下流アプリである `pixelfray` も `minSdk = 26` を維持する方針です。

一方で、Issue #326、#352、#353、および #345 で計画している Core Wasm SIMD128 と Relaxed SIMD の純 JVM 実装では、API レベル要件に明確な差があります。固定長 SIMD128 の全 236 命令は 2 本の `long` と Android API 26 互換の標準 API のみで実装できます。これに対し、Relaxed SIMD で追加される浮動小数点の融合積和 4 命令である `f32x4.relaxed_madd`、`f32x4.relaxed_nmadd`、`f64x2.relaxed_madd`、および `f64x2.relaxed_nmadd` を 1 回丸めの `java.lang.Math.fma` で実装するには Android API 33 以降が必要です。

`java.lang.Math.fma` は Java 9 で導入されましたが、Android フレームワークでは API 33 以降でのみ提供されます。D8 と R8 の組み込みメソッドバックポートおよび Google の `coreLibraryDesugaring` が提供する `desugar_jdk_libs` のいずれでも、`Math.fma` は API 26 へバックポートされません。

全利用者の最小対応 Android API レベルを一律で API 33 へ引き上げると、Relaxed SIMD を使わない通常の Wasm コンポーネントや固定長 SIMD128 コンポーネントのみを使うアプリまで Android 8 から 12 までの端末サポートを失います。逆に API 26 を絶対条件として `Math.fma` を諦めると、Relaxed SIMD の融合積和 4 命令で 1 回丸めの精度と ARM64 の `fmadd` や x86 の FMA3 命令への写像機会を失います。

本プロジェクトは AOT コンパイラと Gradle プラグインを自前で持つため、コンポーネントが Relaxed SIMD 命令を使用するかどうかをビルド時に静的に判定できます。また、現行の `net.sf.androidscents.signature` は API 32 の `12.1_r2` で更新が止まっており API 33 の署名を提供していないため、API 33 側の静的検査には別の署名アーティファクトが必要です。

なお、現行の `decomposer/src/lib.rs` は `WasmFeatures::WASM2` を用いており、`SIMD` は含みますが `RELAXED_SIMD` は無効です。そのため、Relaxed SIMD コンポーネントの分解とエンドツーエンドの機能テストを成立させるには、Issue #345 の範囲または先行準備において `WasmFeatures::RELAXED_SIMD` の有効化とセルフホスト `decomposer` の再ビルド、ならびにパーサー側の `0xFD 0x100` から `0x113` の受理が前提となります。

本 ADR では次の 5 つの論点について設計判断を提案します。

* Android API 33 要件の適用範囲と `Math.fma` の利用方式
* 条件付き API 33 要件の判定粒度
* `Math.fma` 呼び出しの隔離方式と `animalsnifferMain` 署名管理
* 設定フェーズ非依存の `minSdk` ビルド時検証設計
* JVM 17 ターゲットの維持と既存 ADR の扱い

## 検討した選択肢

### 1. Android API 33 要件の適用範囲と `Math.fma` の利用方式

* 全利用者の最小対応 API レベルを一律で API 33 へ引き上げる案
* Android API 26 を維持して 2 回丸めの通常乗加算のみで実装する案
* Android API 26 を維持して実行時分岐またはビルド時 `minSdk` 出し分けを行う案
* 基盤と固定長 SIMD128 は API 26 を維持し Relaxed SIMD 利用時に限り API 33 を要求する案

第 1 の選択肢は全ランタイム層と生成コードの下限を一律で API 33 へ引き上げる案です。単一の API 署名と単一の互換基準で管理できる点が長所です。しかし、Relaxed SIMD を一切使わないアプリや `pixelfray` のような既存 `minSdk 26` アプリまで Android 8 から 12 までの端末サポート終了を強いられます。

第 2 の選択肢は API 26 互換を維持し、`relaxed_madd` と `relaxed_nmadd` を 2 回丸めの乗加算のみで実装する案です。Relaxed SIMD 仕様上は 2 回丸めも許容されますが、1 回丸めの精度とハードウェア FMA 命令への写像機会を失います。

第 3 の選択肢は `minSdk 26` を維持したまま、実行時に API レベルで分岐するか、ビルド時の `variant.minSdk` に応じて `Math.fma` と 2 回丸めの乗加算を出し分ける案です。実行時分岐では、リフレクションや `MethodHandle` を使うと [ADR-0023](0023-custom-wasm-compiler-and-static-jvm-backend.md) のリフレクション禁止および R8 keep ルール不要の不変条件と衝突します。仮に `compileOnly` の最小スタブ経由で `android.os.Build.VERSION.SDK_INT` を参照しても、純 JVM 環境での `NoClassDefFoundError` 捕捉や端末ごとの丸め挙動分岐と検証の二重化が残ります。ビルド時出し分けも `Wasm2KtCompileTask` のキャッシュキーと出力生成経路が `minSdk` 依存で分岐し、丸め挙動の検証マトリクスが 2 系統へ二重化します。なお、`coreLibraryDesugaring` は `Math.fma` 非対象のため使えず、Multi-Release JAR も Android の D8 と R8 が Android API レベルでの切り替えに対応していないため成立しません。

第 4 の選択肢は基盤 4 モジュールと固定長 SIMD128 について Android API 26 互換を維持したまま、Relaxed SIMD を使うコンポーネントを Android バリアントでビルドする場合に限り `minSdk` 33 以上を要求する案です。非 Relaxed SIMD 利用者へ下位端末の切り捨てを課さず、Relaxed SIMD の融合積和 4 命令では単一の実装として `Math.fma` を直接利用できます。短所として、API 26 と API 33 の 2 系統の Animal Sniffer 署名管理と、ビルド時の使用機能に基づく `minSdk` 検査の配線が必要になります。

### 2. 条件付き API 33 要件の判定粒度

* 固定長 SIMD128 と Relaxed SIMD の双方を API 33 要件とする案
* Relaxed SIMD 命令を含むコンポーネントに限り API 33 要件とする案
* Relaxed SIMD のうち `relaxed_madd` と `relaxed_nmadd` の 4 命令を含む場合のみ API 33 要件とする案

第 1 の選択肢は SIMD 関連機能全体を API 33 要件に揃える案です。しかし固定長 SIMD128 は API 26 の範囲内で完結するため、`+simd128` だけを使うアプリに対して不要な `minSdk` 引き上げを課します。

第 2 の選択肢は WebAssembly 3.0 の Relaxed SIMD 機能である `0xFD 0x100` から `0x113` までの命令を 1 つでも含むコンポーネントに限り、Android バリアントで `minSdk` 33 以上を要求する案です。利用者にとって「固定長 SIMD128 までは API 26 以上、Relaxed SIMD を使う場合は API 33 以上」という機能単位の明確な境界になり、将来の Relaxed SIMD 実装変更でも判定条件がぶれません。短所として、`relaxed_madd` と `relaxed_nmadd` 以外の Relaxed SIMD 命令だけを使うコンポーネントでも `minSdk` 33 が求められます。

第 3 の選択肢は `Math.fma` を実際に呼び出す 4 命令を含む場合のみ API 33 を要求する案です。技術的には最小限の制約になりますが、同じ `+relaxed-simd` ビルドでもコンパイラの最適化結果次第で突然 `minSdk` 要件が変わるため、利用者から見た予測可能性が下がります。

### 3. `Math.fma` 呼び出しの隔離方式と `animalsnifferMain` 署名管理

* 独立モジュール `:runtime-aot-relaxed-simd` を新設して API 33 署名で検査し `:runtime-aot` から `runtimeOnly` で推移提供する案
* 独立モジュール `:runtime-aot-relaxed-simd` を新設し `:runtime-aot` から `api` で推移提供する案
* `:runtime-aot` 単一モジュール内で `@IgnoreJRERequirement` により例外指定する案
* `:runtime-aot-relaxed-simd` を `minSdk = 33` 付き AAR とする案または明示フラグ時のみ依存追加する案

現行の `net.sf.androidscents.signature` は API 32 までしか公開されておらず API 33 署名が存在しないため、API 33 側の検査には Toast が Maven Central で公開している `com.toasttab.android:gummy-bears-api-33` の classifier なし版を利用します。`:coreLib2`、`:coreLib2Minimal`、および `:coreLib2Nio` などの classifier 付き版は全下流アプリへ `coreLibraryDesugaring` の有効化を強制する結果になるため使用しません。

第 1 の選択肢は `Math.fma` を用いる Relaxed SIMD 演算ヘルパーを外部依存のない独立モジュール `:runtime-aot-relaxed-simd` へ隔離して classifier なしの `com.toasttab.android:gummy-bears-api-33` で `animalsnifferMain` 検査を行い、`:runtime-aot` からは `runtimeOnly` 依存で推移提供する案です。`runtimeOnly` を採ることで `:runtime-aot-relaxed-simd` は `:runtime-aot` のコンパイルクラスパスへ入らないため、`:runtime-aot` 本体から誤って API 33 ヘルパーを間接呼び出ししてもコンパイル時に機械的に防げます。生成される Kotlin バインディングは `:runtime-aot-relaxed-simd` を参照せず、ASM が `wasm2kt-<name>.jar` 内へ出力する Core Wasm バイトコードのみが実行時に呼び出します。下流プロジェクトの JVM `runtimeClasspath`、Android の D8 と R8 の入力クラスパス、および Maven POM のランタイムスコープには自動で推移解決されるため、CLI 利用者や手動依存利用者でも依存漏れによる `NoClassDefFoundError` を防げます。`:aot-compiler` および必要なテストモジュールでは `implementation` または `testImplementation` で参照し、バイトコード検証をそのまま維持します。短所として公開アーティファクトが 1 つ増え、`gradle-plugin/build.gradle.kts` のローカルテストリポジトリ公開一覧にも追加が必要です。

第 2 の選択肢は `:runtime-aot` から `api` 依存で公開する案です。`:aot-compiler` 側への明示依存を省けますが、`:runtime-aot` のコンパイルクラスパスに `:runtime-aot-relaxed-simd` が入るため、`:runtime-aot` 本体が誤って `:runtime-aot-relaxed-simd` を呼び出しても `:runtime-aot:animalsnifferMain` が素通りしてしまう抜け穴が生じます。

第 3 の選択肢は単一モジュール `:runtime-aot` 内に `Math.fma` 呼び出しクラスを置き、`@IgnoreJRERequirement` で API 26 検査から除外する案です。モジュール数は増えませんが、除外対象メソッド内に `Math.fma` 以外の Android 非提供 API を誤って混入させても静的に検知できなくなります。

第 4 の選択肢のうち、`:runtime-aot-relaxed-simd` を `minSdk = 33` 付き AAR にする案は、純 JVM 利用者との単一アーティファクト互換性とランタイムビルドの Android SDK 非依存を崩すため採りません。また、Gradle プラグインに `enableRelaxedSimd = true` のような明示オプトインプロパティを設けて依存追加する案も、[ADR-0004](0004-isolated-tooling-classloader.md) により設定フェーズで `.wasm` を読めない以上は手動フラグ管理を利用者へ強いることになり、実益が乏しいため採りません。

### 4. 設定フェーズ非依存の `minSdk` ビルド時検証設計

* `Wasm2KtCheckTask` による軽量命令スキャン結果と `AndroidWiring` のバリアント別専用検証タスクで `variant.minSdk` を突き合わせる案
* `Wasm2KtCompileTask` の出力とバリアント別専用検証タスクで突き合わせる案
* バリアント別 `Wasm2KtGenerateTask` またはバリアント共通 `Wasm2KtCompileTask` へ直接 `minSdk` を入力する案
* ビルド時検証を設けずドキュメント記載のみで案内する案

ランタイムモジュールはいずれも `org.jetbrains.kotlin.jvm` でビルドされる純 JVM JAR であり AAR ではないため、`AndroidManifest.xml` のマージによる `minSdk` ブロックが働きません。また、現行の `Wasm2KtPlugin.kt` と `Wiring.kt` では `Wasm2KtDecomposeTask`、`Wasm2KtCheckTask`、および `Wasm2KtCompileTask` がバリアント共通で 1 つずつ登録され、`Wasm2KtGenerateTask` は `Wasm2KtCheckTask` のみに依存して `Wasm2KtCompileTask` と並列実行できます。さらに、既存の機能テストは兄弟バリアント間で `Wasm2KtGenerateTask` のビルドキャッシュが共有されることを検証しています。なお、現行の `Wasm2KtCheckTask` は `PlanCheck` で `plan.json` のみを解析しており、`core*.wasm` の命令は走査していません。

第 1 の選択肢は `Wasm2KtCheckTask` に `decomposedDir` 配下の `core*.wasm` に対する軽量命令スキャンを追加して使用 Core Wasm 機能メタデータファイルを出力し、`AndroidWiring` が `androidComponents.onVariants` でバリアントごとに超軽量な `@CacheableTask` である専用検証タスク `wasm2ktVerifyAndroidApi<Cap><Variant>` を登録してバリアント別 `Wasm2KtGenerateTask` の `dependsOn` へ接続する案です。この方式では `Decompose`、`Check`、`Compile`、および `Generate` の全 4 タスクのキャッシュキーが `minSdk` で一切汚染されず、`compile` と `generate` の並列実行もそのまま保てます。`Wasm2KtGenerateTask` が `FROM_CACHE` にヒットした場合も `dependsOn` 先の専用検証タスクが実行されるため、`minSdk` 33 未満のバリアントを止められます。設定フェーズで `.wasm` ファイルへ一切触れず [ADR-0004](0004-isolated-tooling-classloader.md) および Configuration Cache と両立し、productFlavor ごとに異なる `minSdk` を持つマルチフレーバー Android プロジェクトでも正確に判定できます。短所として、`Wasm2KtCheckTask` に `core*.wasm` の軽量命令スキャン処理を追加する必要があります。

第 2 の選択肢は `Wasm2KtCompileTask` から機能メタデータを出力し、専用検証タスク経由で `Wasm2KtGenerateTask` に接続する案です。`core*.wasm` の二重走査を避けられる一方で、現在並列実行されている `compile` と `generate` が直列化し、`generate` 単体実行時にも `compile` が走るようになります。

第 3 の選択肢は `Wasm2KtGenerateTask` または `Wasm2KtCompileTask` へ直接 `variant.minSdk` を `@Input` として渡す案です。`Wasm2KtGenerateTask` へ渡すと productFlavor ごとに異なる `minSdk` を持つプロジェクトで同一の生成 Kotlin コードに対するビルドキャッシュが分裂します。`Wasm2KtCompileTask` へ渡すとマルチフレーバーで単一の `minSdk` へ集約できず、`minSdk` の変更だけで重い AOT コンパイルキャッシュが無効化されます。

第 4 の選択肢はビルド時検証を設けずドキュメントのみで案内する案です。下流アプリが `minSdk = 26` のまま Relaxed SIMD コンポーネントを取り込んだ際にビルドが静かに通過し、Android 8 から 12 実機での実行時 `NoSuchMethodError` につながります。

### 5. JVM 17 ターゲットの維持と既存 ADR の扱い

* 新設モジュールを含め JVM 17 ターゲットを維持し新規 ADR-0028 として記録する案
* 同時にランタイム層を JVM 21 へ引き上げ既存 ADR 本文を書き換える案

第 1 の選択肢は `Math.fma` が Java 9 導入である点を踏まえ、`:runtime-aot-relaxed-simd` を含む全ランタイムモジュールと生成クラスファイルのバージョンを JVM 17 のまま維持する案です。基盤 4 モジュールの Android API 26 互換も変わらないため、既存の承認済み ADR の前提を覆さず、[docs/adr/README.md](README.md) の確定済み ADR 不変規約に沿って ADR-0028 を追加できます。第 2 の選択肢は JVM 17 利用者を不要に排除し、ADR 管理規約にも反します。

## 決定

全 5 論点について次のとおり決定します。

### 1. Android 互換基準の二層化と Relaxed SIMD の `Math.fma` 仕様

基盤 4 モジュールである `:runtime-api`、`:runtime-canonical`、`:runtime-aot`、および `:runtime-wasi` と、固定長 SIMD128 を含む非 Relaxed SIMD 生成コードの最小対応 Android API レベルは、引き続き Android API 26 を維持します。

WebAssembly 3.0 の Relaxed SIMD 命令群である `0xFD 0x100` から `0x113` を含むコンポーネントを Android バリアントでビルドする場合に限り、最小対応 Android API レベルを API 33 とします。コンポーネント内の定義関数に 1 つでも `0xFD 0x100` から `0x113` の命令が含まれていれば、エクスポートから到達不能な関数であっても Relaxed SIMD 使用とみなす静的判定基準を採ります。これにより、Issue #345 で実装する融合積和 4 命令では `java.lang.Math.fma` を直接利用します。

融合積和 4 命令の決定論的な実装対象は次の 2 組です。

* `f32x4.relaxed_madd` と `f64x2.relaxed_madd`
* `f32x4.relaxed_nmadd` と `f64x2.relaxed_nmadd`

`relaxed_madd` の 2 命令は `Math.fma(a, b, c)`、`relaxed_nmadd` の 2 命令は `Math.fma(-a, b, c)` で実装します。`relaxed_nmadd` に `-Math.fma(a, b, -c)` ではなく `Math.fma(-a, b, c)` を用いる理由は、符号付きゼロの規則を満たすためです。`a`、`b`、`c` がすべて `+0.0` の場合、`-Math.fma(a, b, -c)` は `-0.0` を返してしまい、正しい `+0.0` と食い違います。`Math.fma(-a, b, c)` であれば、符号付きゼロの全 8 通りの組み合わせと NaN および無限大の扱いが IEEE 754 および Wasm Relaxed SIMD の許容仕様に適合します。また、有限値同士の積が中間でオーバーフローし `c` が無限大または逆符号の有限値となる入力では、1 回丸めの `Math.fma` と 2 回丸めの乗加算で結果が分かれます。そのため、命令レベルの適合検証には公式 `relaxed-simd/` の `either` アサーションを用い、記録型オラクル `oracle/` では FMA 非搭載 CPU 上の Wasmtime と結果が分岐し得る点に留意してシナリオを設計します。

なお、本 ADR は Relaxed SIMD の `Math.fma` 利用に限定した判断であり、基盤ランタイムにおける `LinearMemory` の `VarHandle` 置換や固定長 SIMD128 の API 33 化は対象外とします。

### 2. `:runtime-aot-relaxed-simd` モジュール分離と `runtimeOnly` 依存および 2 系統検査

`Math.fma` を呼び出す Relaxed SIMD の `@JvmStatic` 演算ヘルパーは、独立モジュール `:runtime-aot-relaxed-simd` へ隔離して配置します。`:runtime-aot-relaxed-simd` は `:runtime-api` や `:runtime-canonical` を含む他モジュールや外部ライブラリへ依存しない最小の純粋モジュールとし、`@InternalWasm2KtApi` の境界を保つために必要な場合でも `:runtime-canonical` 以外の依存を持たせません。`:aot-compiler` が出力する生成バイトコードから `Math.fma` を直接呼ばず `:runtime-aot-relaxed-simd` のヘルパー経由に集約することで、API 33 依存箇所をすべて `animalsnifferMain` の検査対象へ乗せます。

`animalsnifferMain` の署名構成は次の 2 系統とします。

* 基盤 4 モジュール向けの `net.sf.androidscents.signature:android-api-level-26:8.0.0_r2`
* `:runtime-aot-relaxed-simd` 向けの classifier なし `com.toasttab.android:gummy-bears-api-33`

`:runtime-aot-relaxed-simd` には `:coreLib2`、`:coreLib2Minimal`、および `:coreLib2Nio` などの classifier 付き署名を使用しません。使用するバージョンは実装 PR の時点で Maven Central から取得可能な安定版を固定し、`gradle/libs.versions.toml` で管理します。

`:runtime-aot` は `:runtime-aot-relaxed-simd` を `runtimeOnly` 依存として宣言します。これにより `:runtime-aot` のコンパイルクラスパスから `:runtime-aot-relaxed-simd` が排除され、`:runtime-aot` 本体からの直接呼び出しおよび間接呼び出しの双方を機械的に防止します。これは [ADR-0023](0023-custom-wasm-compiler-and-static-jvm-backend.md) で定めた `:runtime-aot` の依存境界に対する明示的な拡張として位置づけます。`:aot-compiler` と必要なテストモジュールは `:runtime-aot-relaxed-simd` を直接依存へ追加してコンパイル時検証を行います。また、`:runtime-aot-relaxed-simd` には `maven-publish` を適用し、`gradle-plugin/build.gradle.kts` の `publishAllPublicationsToTestRepository` 依存一覧へ必ず組み込みます。

`:runtime-aot-relaxed-simd` 内では `Math.fma` を呼び出すメソッド群を副作用のある静的初期化子や非 FMA メソッドと混在させず、最小の専用クラスへ閉じ込めます。Relaxed SIMD を使わないアプリでは該当クラスへの参照自体が生成されないため、`isMinifyEnabled = true` の Release ビルドでは R8 によって除去されます。また、Debug ビルドや `samples/android:benchmark` のような `isMinifyEnabled = false` のビルドで DEX に残存した場合でも、該当クラスがロードされない限り Android API 26 から 32 の実機で実行時クラッシュを起こしません。

実装 PR では `:runtime-aot-relaxed-simd` で `Math.fma` が `animalsnifferMain` を通過することに加え、D8 でもバックポートされない非 API 33 API である `java.util.HexFormat` や `java.net.http.HttpClient` 等を一時的に参照した際に検知されることを負例検証で確認します。あわせて、`:runtime-aot` 本体で `Math.fma` を参照した場合に API 26 署名で拒否され、`:runtime-aot-relaxed-simd` のクラスを参照した場合にコンパイルエラーになることも確認します。

### 3. `Wasm2KtCheckTask` 機能出力と専用検証タスクによる `minSdk` ビルド時検証

`Wasm2KtCheckTask` は既存の `plan.json` 検査に加えて `decomposedDir` 配下の `core*.wasm` を軽量スキャンし、Relaxed SIMD 命令である `0xFD 0x100` から `0x113` の有無を含む機能メタデータファイルを `@OutputFile` として出力します。`AndroidWiring` の `androidComponents.onVariants` では、各コンポーネントとバリアントの組ごとに `@CacheableTask` の専用検証タスク `wasm2ktVerifyAndroidApi<Cap><Variant>` を登録し、機能メタデータファイルと `variant.minSdk.apiLevel` および `variant.minSdk.codename` を入力として渡した上で、バリアント別 `Wasm2KtGenerateTask` の `dependsOn` に接続します。

専用検証タスクは、コンポーネントが Relaxed SIMD 命令を含み、かつ対象バリアントが API 33 未満である場合にビルド時エラーを送出します。この検査は `wasm2kt.failOnUnsupportedFeatures` の値にかかわらず常にハードエラーとし、失敗時は出力スタンプファイルを生成しません。エラーメッセージには対象コンポーネント名、ソースファイル名、バリアント名、検出した `minSdk`、および必要最小 API レベル 33 と対処方法を含めます。なお、`minSdkPreview` 指定時は `codename != null` かつ `apiLevel` が直前の安定 API レベルとなる AGP 仕様を踏まえ、プレビュー版が API 32 相当の `apiLevel` を返す場合は API 33 相当として扱うか明示的に拒否するかを実装時のユニットテストで定義します。

このビルド時検証は `io.github.wasm2kt` プラグインが対象とする `com.android.application` および `com.android.library` モジュールに適用されます。プラグインを使わず生成コードとランタイム JAR を手動で組み込む構成については、互換性ドキュメントで Relaxed SIMD 利用時の API 33 要件および `compileSdk` 33 以上・検証済み AGP と D8 の前提を明示します。

### 4. JVM 17 ターゲット・既存不変条件の維持と ADR 管理

`:runtime-aot-relaxed-simd` を含む全ランタイムモジュールのコンパイルターゲットと `AotCoreCompiler` が出力するクラスファイルバージョンは、引き続き JVM 17 を維持します。`java.lang.foreign`、`invokedynamic`、定数プール動的エントリ `condy`、およびランタイム層でのリフレクションと `ServiceLoader` の禁止規約もすべて維持します。

本判断は新規 ADR-0028 として記録し、既存の承認済み ADR 本文は書き換えません。本 ADR が承認された際に、[docs/adr/README.md](README.md) の ADR-0023 および ADR-0027 のステータス欄へ `Relaxed SIMD 利用時の Android API 33 要件は → ADR-0028` の注記を追記します。実際のモジュール追加、プラグイン検証、およびドキュメント反映は、Issue #345 の実装時または先行する準備 PR で実施します。

## 結果とトレードオフ

本決定により、通常の Wasm コンポーネントおよび固定長 SIMD128 コンポーネントを使うすべての Android アプリは、現行の `minSdk = 26` と Android 8 から 12 までの端末サポートをそのまま維持できます。`samples/android`、`samples/android-wasi-fs`、および下流アプリである `pixelfray` に対して `minSdk` 引き上げを強制しません。一方で、Relaxed SIMD を使うコンポーネントではリフレクションや実行時分岐を持ち込まずに `Math.fma` による 1 回丸めの融合積和演算を直接利用でき、ARM64 の `fmadd` や FMA3 対応 x86_64 CPU 上でハードウェア FMA 命令へ写像される余地を確保できます。また、`Wasm2KtDecomposeTask`、`Wasm2KtCheckTask`、`Wasm2KtCompileTask`、および `Wasm2KtGenerateTask` のビルドキャッシュと並列実行性も損ないません。

一方で、次の制約と波及影響が生じます。

* 公開ランタイムモジュールの 1 件増加と Animal Sniffer 署名の 2 系統管理
* Relaxed SIMD 利用アプリに対する Android 8 から 12 サポート終了
* 非縮小ビルドで DEX に残存する際の `dex2oat` 検証挙動と `compileSdk` 前提
* FMA3 非搭載 x86_64 環境でのソフトウェア FMA フォールバック特性
* 非 Relaxed SIMD 領域における API 26 制約の継続と直接 JAR 依存の境界

1 つ目として、`:runtime-aot-relaxed-simd` モジュールの追加により公開アーティファクトが 1 つ増え、`gradle/libs.versions.toml` で API 26 署名と API 33 署名の 2 系統を保守する必要があります。また、`gummy-bears-api-33` の D8 組み込みバックポート前提に合わせ、Relaxed SIMD を利用する下流 Android アプリは `compileSdk` 33 以上かつ検証済み AGP と D8 を使う必要があります。

2 つ目として、Relaxed SIMD を含むコンポーネントを採用する Android アプリまたはバリアントは `minSdk` を 33 以上へ引き上げる必要があり、Android 8 から 12 までの端末は対象外になります。`relaxed_madd` と `relaxed_nmadd` 以外の Relaxed SIMD 命令だけを使うコンポーネントや、到達不能関数にのみ Relaxed SIMD 命令が残るコンポーネントも、機能単位の静的判定基準により同様に API 33 要件の対象になります。

3 つ目として、Debug ビルド、`samples/android:benchmark` のような `isMinifyEnabled = false` の Release ビルド、または広範な keep ルールや `-dontshrink` 指定のあるビルドでは、`:runtime-aot-relaxed-simd` のクラスが R8 で除去されず DEX に残存します。API 26 から 32 の実機では、インストール時やバックグラウンド最適化時に `dex2oat` が未解決の `Math.fma` に対して soft verification failure を記録し、該当クラスの AOT コンパイルをスキップするログが出ます。該当クラスを最小の専用クラスへ隔離しているため実行時クラッシュや他クラスへの検証波及は避けられますが、このログ特性は既知のトレードオフとなります。

4 つ目として、ARM64 実機では ARMv8-A で `fmadd` が標準装備されているためハードウェア命令へ写像されやすい一方で、FMA3 命令を持たない x86_64 環境では OpenJDK や Android libcore の `BigDecimal` ベースのソフトウェア FMA へフォールバックし、通常の乗加算より遅く一時オブジェクト割り当ても生じ得る点に留意が必要です。

5 つ目として、基盤 4 モジュールは API 26 互換のまま維持するため、将来 `LinearMemory` 等で `VarHandle` のような API 33 以降の API を採用したくなった場合は、別途 ADR で検討する必要があります。また、`io.github.wasm2kt` プラグインを経由しない直接 JAR 依存では専用検証タスクが働かないため、互換性ドキュメントでの明記に委ねる境界が残ります。

### 実装時の更新対象と検証計画

本 ADR の承認後に Issue #345 の実装または先行準備 PR で更新する対象は次のとおりです。

* `settings.gradle.kts` と新規モジュール `:runtime-aot-relaxed-simd` の追加および `maven-publish` 適用
* `runtime-aot/build.gradle.kts` への `runtimeOnly(project(":runtime-aot-relaxed-simd"))` 追加と `aot-compiler/build.gradle.kts` への直接依存追加
* `gradle/libs.versions.toml` への classifier なし `com.toasttab.android:gummy-bears-api-33` 定義およびコメント更新
* `gradle-plugin/build.gradle.kts` の `publishAllPublicationsToTestRepository` 依存リストへの `:runtime-aot-relaxed-simd` 追加
* `decomposer/src/lib.rs` の `WasmFeatures::RELAXED_SIMD` 有効化と `decomposer/dist/` の再生成
* `Wasm2KtCheckTask` の `core*.wasm` 軽量命令スキャン・機能メタデータ出力と `AndroidWiring` の専用検証タスク `wasm2ktVerifyAndroidApi<Cap><Variant>` 追加
* `Wasm2KtPlugin.kt` の KDoc と `Wasm2KtPluginFunctionalTest.kt` のテスト拡充
* `CLAUDE.md`、`CONTRIBUTING.md`、`CONTRIBUTING.ja.md`、`docs/STATUS.md`、および `CHANGELOG.md`
* `docs/reference/compatibility.md`、`docs/reference/gradle-plugin.md`、`docs/reference/feature-support.md`、`docs/explanation/architecture.md`、および対応する `docs/en/` 配下の英語版ドキュメント
* Issue #345 の `Math.fma` 実装方針とモジュール構成の更新

なお、Relaxed SIMD コンポーネントを用いた `Wasm2KtPluginFunctionalTest.kt` のエンドツーエンド検証を動かすには、上記の `decomposer` 側の `WasmFeatures::RELAXED_SIMD` 有効化およびパーサー側の `0xFD 0x100` から `0x113` 受理が前提となります。

検証では、基盤 4 モジュールの API 26 `animalsnifferMain` と `:runtime-aot-relaxed-simd` の API 33 `animalsnifferMain` の双方が通過することを確認します。あわせて、`:runtime-aot` 本体で `Math.fma` が API 26 署名により拒否され `:runtime-aot-relaxed-simd` 参照がコンパイルエラーとなること、および `:runtime-aot-relaxed-simd` で D8 非バックポートの非 API 33 API が拒否されることを負例検証で確認します。

機能テストと Android ビルドでは、`Wasm2KtPluginFunctionalTest.kt` で Relaxed SIMD コンポーネントに対する `minSdk = 26` ハードエラー、`minSdk = 33` 通過、1 プロジェクト内に `minSdk = 26` と `minSdk = 33` の productFlavor が混在する場合のバリアント別判定、`Wasm2KtCompileTask` と `Wasm2KtGenerateTask` の Build Cache・Configuration Cache 非汚染、および既存 R8 `mapping.txt` 検査での `:runtime-aot-relaxed-simd` クラス除去を検証します。さらに、`./gradlew check`、`:integration-tests:prTest`、`samples/android` の `assembleDebug`・`:benchmark:assembleReleaseAndroidTest` および `samples/android-wasi-fs` の `assembleDebug` といった `minSdk = 26` かつ非縮小のビルドで D8 エラーや Android Lint の新規エラーが出ないこと、ならびに CI の `emulator` ジョブにおける API 34 エミュレータ上のテスト通過を確認します。なお、CI の `emulator` ジョブは API 34 であり API 33 実機またはエミュレータでの直接実行は含まれないため、API 33 固有の適合性は `animalsnifferMain` と API 34 エミュレータ上の実行検証の組み合わせで担保する位置づけとします。
