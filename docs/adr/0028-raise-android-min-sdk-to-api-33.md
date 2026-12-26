# 0028. Math.fma 利用に向けた Android 最小対応 API レベルの API 33 への引き上げ

* ステータス: 提案
* 日付: 2026-12-26
* 関連: [ADR-0022](0022-wasi03-scope-and-host-configuration.md)、[ADR-0023](0023-custom-wasm-compiler-and-static-jvm-backend.md)、[ADR-0025](0025-async-aot-wire-layer-r8-stripping.md)、[ADR-0026](0026-map-type-support.md)、[ADR-0027](0027-aot-only-recorded-oracle-and-self-hosted-decomposer.md)、Issue #80、Issue #326、Issue #345、Issue #352、Issue #353

## 背景

現在の `wasm-component-kotlin` では、ランタイム層である `:runtime-api`、`:runtime-canonical`、`:runtime-aot`、および `:runtime-wasi` と生成コードについて、JVM 17 と Android API 26 の互換性を不変条件として維持しています。静的検査は `gradle/libs.versions.toml` で指定している `net.sf.androidscents.signature:android-api-level-26:8.0.0_r2` を用いて、各ランタイムモジュールの `animalsnifferMain` タスクで実行しています。あわせて、サンプルアプリである `samples/android` の `:app` と `:benchmark`、`samples/android-wasi-fs` の `:app`、および `gradle-plugin` の機能テストは `minSdk = 26` を指定しており、`samples/android` の `:baselineprofile` は `minSdk = 28` を指定しています。

一方で、Issue #326、#352、#353、および #345 で計画している Core Wasm SIMD128 と Relaxed SIMD の純 JVM 実装では、浮動小数点の積和演算を扱う 4 命令への対応が必要です。対象となる命令は `f32x4.relaxed_madd`、`f32x4.relaxed_nmadd`、`f64x2.relaxed_madd`、および `f64x2.relaxed_nmadd` です。

Java 標準ライブラリの `java.lang.Math.fma` は Java 9 で導入され、1 回丸めの融合積和演算を提供します。しかし Android フレームワークでは `Math.fma` が API 33 以降で追加されており、API 26 から 32 までの環境では存在しません。D8 と R8 の組み込みメソッドバックポートおよび Google の `coreLibraryDesugaring` が提供する `desugar_jdk_libs` のいずれでも、`Math.fma` は API 26 へバックポートされません。そのため、現行の API 26 互換基準のままでは `:runtime-aot` や生成コードから `Math.fma` を直接呼び出せません。

Relaxed SIMD 仕様では 2 回丸めとなる通常の乗加算も許容実装として認められています。それでも `Math.fma` を利用できれば、1 回丸めの融合積和演算をそのまま記述でき、ARM64 の `fmadd` や x86 の FMA3 命令へ ART や HotSpot が写像する余地を残せます。さらに、Android API 33 を下限とすることで、将来的に [ADR-0023](0023-custom-wasm-compiler-and-static-jvm-backend.md) で見送っていた `java.lang.invoke.VarHandle` などの Java 9 から 11 相当の標準 API を検討する際の障壁も下がります。

現在のリポジトリは初回公開前の実験的段階にあり、Maven Central と Gradle Plugin Portal への成果物公開はまだ行っていません。また、CI の [.github/workflows/ci.yml](../../.github/workflows/ci.yml) と [.github/workflows/bench.yml](../../.github/workflows/bench.yml) が使用する Android エミュレータはすでに API 34 を採用しています。

一方で、Android の最小対応 API レベルを API 26 から API 33 へ 7 バージョン引き上げると、Android 8 から 12 までの端末が対象外になります。あわせて、現行の `net.sf.androidscents.signature` は API 32 の `12.1_r2` で更新が止まっており API 33 の署名を提供していないため、Animal Sniffer の署名アーティファクトを切り替える必要があります。さらに、ランタイム 4 モジュールは AAR ではなく純 JVM JAR として配布するため、下流アプリが `minSdk` 33 未満のままビルドした場合の防御策も設計に含める必要があります。

本 ADR では次の 5 つの論点について設計判断を提案します。

* Android 最小対応 API レベルと `Math.fma` の利用方式
* `animalsnifferMain` 向け Android API 33 署名の調達方式
* 純 JVM JAR 配布における下流アプリの `minSdk` 検証方式
* ランタイム層の JVM ターゲットバージョンの扱い
* 既存 ADR との関係および実装移行の範囲

## 検討した選択肢

### 1. Android 最小対応 API レベルと `Math.fma` の利用方式

* Android API 26 を維持して非融合の通常乗加算のみで実装する案
* Android API 26 を維持して実行時分岐または純 Java ソフトウェア FMA を使う案
* ビルド時の `minSdk` に応じて `Math.fma` と通常乗加算を AOT で出し分ける案
* 補助技術やモジュール分離で局所対応する案
* Android 最小対応 API レベルを一律で API 33 へ引き上げて `Math.fma` を直接利用する案

第 1 の選択肢は現行の API 26 互換を維持し、`relaxed_madd` と `relaxed_nmadd` を 2 回丸めの乗加算のみで実装する案です。Android 8 から 12 までの端末互換性を維持でき、仕様上の適合性も満たします。しかし、融合積和による 1 回丸めの精度とハードウェア FMA 命令への写像機会を失います。将来的に API 33 以降の標準 API を使いたい場面でも再び API 26 制約に突き当たります。

第 2 の選択肢は `minSdk 26` を維持したまま、API 33 以上の環境でのみ `Math.fma` へ分岐するか、純 Java のソフトウェア計算で 1 回丸めの FMA を再現する案です。下位端末対応を保ちつつ 1 回丸めを実現できる点が長所です。しかし、`:runtime-aot` は Android SDK に依存しない純 JVM モジュールであり、`android.os.Build.VERSION.SDK_INT` を直接参照できません。リフレクションや `MethodHandle` で存在確認を行う方式は、[ADR-0023](0023-custom-wasm-compiler-and-static-jvm-backend.md) で定めたリフレクション不使用および R8 keep ルール不要という不変条件と衝突します。`BigDecimal` や Dekker 分割による純 Java ソフトウェア FMA も、計算コストとコードサイズが大きく Wasm の数値演算ホットループには適しません。

第 3 の選択肢は Android Gradle Plugin の Variant API である `androidComponents.onVariants` から取得できる `variant.minSdk` やコンパイルオプションに応じて、ビルド時に `Math.fma` と通常乗加算を出し分ける案です。JVM ビルドと `minSdk` 33 以上の Android ビルドでは `Math.fma` を使い、`minSdk` 33 未満の Android ビルドでは 2 回丸めの乗加算を出力します。リフレクションも実行時分岐も増やさず Android 8 から 12 互換を維持できる点が長所です。一方で、`Wasm2KtCompileTask` のキャッシュ入力と出力生成経路が `minSdk` 依存で分岐し、丸め挙動の検証マトリクスも 2 系統へ二重化します。さらに今後 `VarHandle` など別の API 33 機能を検討するたびに同様の二重生成が増えるため、保守負荷が高まります。

第 4 の選択肢として、`coreLibraryDesugaring`、Multi-Release JAR、および `:runtime-aot` のみ API 33 とするモジュール分離を検討しました。`coreLibraryDesugaring` は `Math.fma` が `desugar_jdk_libs` の対象外であるため成立せず、仮に対象であっても全利用アプリに desugaring 設定を課します。Multi-Release JAR は Android の D8 と R8 が `META-INF/versions/` を Android API レベルで切り替える仕組みを持たないため使えません。`:runtime-aot` のみ API 33 とするモジュール分離も、すべての AOT 利用者が `:runtime-aot` に依存するため実益が乏しく、互換基準の保守だけが増えます。

第 5 の選択肢はランタイム層と生成コードの最小対応 Android API レベルを一律で API 33 へ引き上げ、`Math.fma` を直接呼び出す案です。リフレクション、実行時分岐、および `minSdk` 別の二重コンパイルを持ち込まず、純 JVM 構成と単一の検証マトリクスを保ったまま 1 回丸めの融合積和演算を実装できます。短所として、Relaxed SIMD 仕様上は 2 回丸めでも適合可能であるにもかかわらず Android 8 から 12 までの端末が対象外となり、サンプルアプリや下流アプリでも `minSdk` の引き上げが必要になります。

### 2. `animalsnifferMain` 向け Android API 33 署名の調達方式

* Maven Central の `com.toasttab.android:gummy-bears-api-33` へ切り替える案
* Android SDK 33 の `android.jar` から自前で署名を生成する案
* `animalsnifferMain` による検査を廃止し `-Xjdk-release=17` のみとする案

現行の `net.sf.androidscents.signature` には API 32 までしか公開されておらず、API 33 の署名が存在しません。

第 1 の選択肢は Toast が Maven Central へ公開している Animal Sniffer 向け Android API 署名である `com.toasttab.android:gummy-bears-api-33` の classifier なし版へ切り替える案です。D8 や R8 の組み込みバックポートを考慮した Android API 33 署名を提供しており、既存の `ru.vyarus.animalsniffer` プラグインと `animalsnifferMain` タスク構成をそのまま維持できます。なお、`:coreLib2`、`:coreLib2Minimal`、および `:coreLib2Nio` などの classifier 付き版を選ぶと全下流アプリへ `coreLibraryDesugaring` の有効化を強制する結果になるため、classifier なし版に限定する必要があります。また、D8 組み込みバックポート対象のメソッドが許可されるため、導入時の負例検証では D8 でもバックポートされない非 API 33 API を使う必要があります。

第 2 の選択肢は Android SDK 33 の `android.jar` からビルド時または事前生成スクリプトで Animal Sniffer 署名を自前生成する案です。外部署名配布元への依存を避けられる点が長所です。しかし、生成ツールの保守コストが増え、Android SDK を必須としないホスト JVM 単体の `./gradlew check` 実行前提と衝突します。

第 3 の選択肢は `animalsnifferMain` を廃止して Kotlin および Java コンパイラの `-Xjdk-release=17` のみで検査する案です。設定が単純になる一方で、Android API 33 には存在しない JDK 12 から 17 の API や一部の `java.nio` メソッドを誤ってランタイム層へ混入させるリスクを静的に検知できなくなります。

### 3. 純 JVM JAR 配布における下流アプリの `minSdk` 検証方式

* `gradle-plugin` の `AndroidWiring` で `variant.minSdk` が 33 未満のビルドをエラーにする案
* ビルド時検査は設けずドキュメント記載のみで案内する案

ランタイム 4 モジュールはいずれも `org.jetbrains.kotlin.jvm` でビルドされる純 JVM JAR であり AAR ではありません。そのため、`AndroidManifest.xml` の `minSdkVersion` マージによるビルド時ブロックが働かず、Android Lint の `NewApi` も依存 JAR 内部や生成 JAR 内部を既定では検知しません。

第 1 の選択肢は `gradle-plugin` の `AndroidWiring` にある `androidComponents.onVariants` で各バリアントの `variant.minSdk` を確認し、33 未満を検出した際に明確なメッセージでビルドを失敗させる案です。Android 8 から 12 実機での実行時 `NoSuchMethodError` をビルド時に防げます。`tooling` クラスへ触れずに Gradle プラグイン側だけで完結するため、[ADR-0004](0004-isolated-tooling-classloader.md) のクラスローダー分離にも反しません。短所として、一時的に `minSdk` 33 未満のままビルドを試す用途では明示的な引き上げが必要になります。

第 2 の選択肢はビルド時検査を設けずドキュメント記載のみで案内する案です。プラグイン実装を変更せずに済みますが、下流アプリが `minSdk = 26` のまま更新した際にビルドが静かに通過し、実機実行時のクラッシュへつながります。

### 4. ランタイム層の JVM ターゲットバージョンの扱い

* JVM ターゲットは JVM 17 のまま維持し Android 下限のみを API 33 へ引き上げる案
* Android API 33 化と同時にランタイム層の JVM ターゲットも JVM 21 へ引き上げる案

第 1 の選択肢はランタイム 4 モジュールと生成クラスファイルのバージョンを JVM 17 のまま維持する案です。`Math.fma` は Java 9 で導入されているため、JVM 17 ターゲットのままで利用できます。サーバーやデスクトップの JVM 17 利用者を不要に排除せずに済みます。

第 2 の選択肢はビルドツール層と揃えてランタイム層も JVM 21 へ引き上げる案です。ツールチェーン全体でバージョンを統一できる利点はありますが、`Math.fma` 利用の目的に対して過剰な互換性破壊となります。

### 5. 既存 ADR の更新方針

* 新規 ADR-0028 を起番して承認時に `docs/adr/README.md` へ相互参照を追記する案
* 既存の承認済み ADR 本文を直接書き換える案

第 1 の選択肢は [docs/adr/README.md](README.md) の確定済み ADR を書き換えない規約に従い、新規 ADR-0028 として判断を記録する案です。過去の判断経緯を損なわず、変更点を単一ファイルでレビューできます。第 2 の選択肢は参照箇所を集約できますが、規約に反し変更理由の履歴も追いにくくなります。

## 決定

全 5 論点について次のとおり決定します。

### 1. Android 最小対応 API レベルの API 33 への引き上げと `Math.fma` 仕様

ランタイム層である `:runtime-api`、`:runtime-canonical`、`:runtime-aot`、および `:runtime-wasi` と生成コードの最小対応 Android API レベルを、API 26 から API 33 へ引き上げます。この変更により、`:runtime-aot` から `java.lang.Math.fma` を直接呼び出せるようになります。

`animalsnifferMain` はランタイム 4 モジュールの `main` ソースセットのみを直接検査し、`:aot-compiler` が出力する生成バイトコード自体は直接検査しません。そのため、`Math.fma` を含む Relaxed SIMD の演算呼び出しは原則として `:runtime-aot` の静的ヘルパーへ集約して `animalsnifferMain` の検査対象へ乗せます。生成バイトコードから直接標準ライブラリを呼ぶ場合も、Android サンプルの D8・R8 ビルドとテストで API 33 適合性を確認します。

Issue #345 で実装する融合積和の 4 命令は、1 回丸めの融合積和演算を標準の決定論的実装とします。対象は次の 2 組です。

* `f32x4.relaxed_madd` と `f64x2.relaxed_madd`
* `f32x4.relaxed_nmadd` と `f64x2.relaxed_nmadd`

`relaxed_madd` の 2 命令は `Math.fma(a, b, c)`、`relaxed_nmadd` の 2 命令は `Math.fma(-a, b, c)` で実装します。`relaxed_nmadd` に `-Math.fma(a, b, -c)` ではなく `Math.fma(-a, b, c)` を用いる理由は、符号付きゼロの規則を満たすためです。`a`、`b`、`c` がすべて `+0.0` の場合、`-Math.fma(a, b, -c)` は `-0.0` を返してしまい、正しい `+0.0` と食い違います。`Math.fma(-a, b, c)` であれば、符号付きゼロの全 8 通りの組み合わせと NaN および無限大の扱いが IEEE 754 および Wasm Relaxed SIMD の許容仕様に適合します。また、有限値同士の積が中間でオーバーフローし `c` が無限大または逆符号の有限値となる入力では、1 回丸めの `Math.fma` と 2 回丸めの乗加算で結果が分かれます。そのため、命令レベルの適合検証には公式 `relaxed-simd/` の `either` アサーションを用い、記録型オラクル `oracle/` では FMA 非搭載 CPU 上の Wasmtime と結果が分岐し得る点に留意してシナリオを設計します。

あわせて、本 ADR の承認後に Issue #345、#326、#352、および #353 の Android 互換基準と `Math.fma` 方針を更新します。

一方で、API 33 で新たに利用可能となる `java.lang.invoke.VarHandle` やその他の Java 9 から 11 相当 API を使った既存実装の書き換えは、本 ADR のスコープには含めません。`LinearMemory` などの既存経路に対する変更は、性能および R8 サイズの実測に加え、`@PolymorphicSignature` を持つメソッドの D8・ART 変換挙動と JVM 17 互換性を個別に検証する別課題として扱います。

### 2. JVM 17 ターゲットおよびバイトコード不変条件の維持

ランタイム 4 モジュールのコンパイルターゲットと `AotCoreCompiler` が出力するクラスファイルバージョンは、引き続き JVM 17 を維持します。また、`java.lang.foreign`、`invokedynamic`、定数プール動的エントリ `condy`、およびランタイム層でのリフレクションと `ServiceLoader` の禁止規約はすべて維持します。

### 3. `animalsnifferMain` 署名の移行

静的互換性検査は引き続き `animalsnifferMain` を必須とし、署名アーティファクトを `net.sf.androidscents.signature:android-api-level-26:8.0.0_r2` から classifier なしの `com.toasttab.android:gummy-bears-api-33` へ切り替えます。`:coreLib2`、`:coreLib2Minimal`、および `:coreLib2Nio` などの classifier 付き署名は、`coreLibraryDesugaring` の強制につながるため使用しません。利用するバージョンは実装移行 PR の時点で Maven Central から取得可能な安定版を固定し、`gradle/libs.versions.toml` で一元管理します。

移行 PR では `Math.fma` の呼び出しが `animalsnifferMain` を通過することを確認します。あわせて、D8 でもバックポートされない非 API 33 API である `java.util.HexFormat` や `java.net.http.HttpClient` 等を一時的に参照し、`animalsnifferMain` で検知されることを負例検証で確認します。また、下流の Android アプリが D8 組み込みバックポートを処理できる検証済み AGP と D8 を使用する前提を互換性ドキュメントへ明記します。

### 4. `gradle-plugin` での `minSdk` ビルド時検証の導入

純 JVM JAR 配布に伴う実行時 `NoSuchMethodError` を防ぐため、`gradle-plugin` の `AndroidWiring` にある `androidComponents.onVariants` で各バリアントの `minSdk` を検査します。`minSdk` が 33 未満のバリアントを検出した場合は、最小対応 API レベルが 33 である旨と対処方法を示すエラーメッセージでビルド時エラーとします。この検証は `Wasm2KtPluginFunctionalTest.kt` に異常系テストとして追加します。なお、このビルド時検査は `io.github.wasm2kt` プラグインを適用した Android モジュールを対象としており、プラグインを使わずランタイム JAR に直接依存するモジュールについては互換性ドキュメントで最小対応 API レベルを明示します。

### 5. ADR 管理と段階的な反映

本判断は新規 ADR-0028 として記録し、既存の承認済み ADR 本文は書き換えません。本 ADR が承認された際に、[docs/adr/README.md](README.md) の ADR-0022、ADR-0023、ADR-0025、ADR-0026、および ADR-0027 のステータス欄へ `Android 最小対応 API レベルは → ADR-0028` の注記を追記します。

実際のビルド設定、プラグイン検証、テスト、サンプルアプリ、およびドキュメントの更新は、本 ADR の承認後に専用の実装 PR として実施します。

## 結果とトレードオフ

本決定により、リフレクション、実行時分岐、および `minSdk` 別の二重コンパイルを導入することなく、`:runtime-aot` から `Math.fma` を直接利用できるようになります。Relaxed SIMD の融合積和 4 命令を 1 回丸めで実装でき、ARM64 の `fmadd` や FMA3 対応 x86_64 CPU 上で ART や HotSpot がハードウェア FMA 命令へ写像する機会を確保できます。純 JVM 構成と R8 keep ルール不要という既存の設計原則も維持できます。

一方で、次の制約と波及影響が生じます。

* Android 8 から 12 までの端末サポート終了
* サンプルアプリと下流アプリでの `minSdk` 引き上げ
* FMA3 非搭載 x86_64 環境でのソフトウェア FMA フォールバック特性
* Animal Sniffer 署名配布元の変更と検証前提
* 関連コード・テスト・ドキュメントの一括更新

1 つ目として、Relaxed SIMD 仕様上は 2 回丸めでも適合可能であるにもかかわらず、最小対応レベルを API 26 から API 33 へ 7 バージョン引き上げるため、Android 8 から 12 までの端末はサポート対象外となります。なお、現在の `wasm-component-kotlin` は初回公開前の段階であり、既公開の外部利用者に対する後方互換性の破壊は発生しません。

2 つ目として、`samples/android`、`samples/android-wasi-fs`、および本プロジェクトを利用する `pixelfray` などの下流アプリは、本変更を含む版へ追従する際に `minSdk` を 33 以上へ引き上げる必要があります。特に `pixelfray` は `:app` が `minSdk = 26`、`:baselineprofile` が `minSdk = 28` であり、下流リポジトリ側でも `minSdk = 26` 維持の方針を見直す判断が必要になります。

3 つ目として、ARM64 実機では ARMv8-A で `fmadd` が標準装備されているためハードウェア命令へ写像されやすい一方で、FMA3 命令を持たない x86_64 環境では OpenJDK や Android libcore の `BigDecimal` ベースのソフトウェア FMA へフォールバックし、通常の乗加算より遅く一時オブジェクト割り当ても生じ得る点に留意が必要です。

4 つ目として、Animal Sniffer の署名を `net.sf.androidscents.signature` から classifier なしの `com.toasttab.android:gummy-bears-api-33` へ変更するため、D8 組み込みバックポートを含む署名範囲と下流アプリの AGP・D8 前提を明確に保つ必要があります。

5 つ目として、承認後の実装 PR では次の箇所を更新対象とします。

* `gradle/libs.versions.toml` の `android-api-signature` 定義およびコメント
* `runtime-api`・`runtime-canonical`・`runtime-aot` の `build.gradle.kts` 内コメント
* `gradle-plugin` の `AndroidWiring` における `minSdk < 33` ビルド時検査と `Wasm2KtPluginFunctionalTest.kt`
* `samples/android` の `:app`・`:benchmark`・`:baselineprofile` の `build.gradle.kts` および `samples/android/benchmark/measure-overhead-r8-size.sh`
* `samples/android-wasi-fs/app/build.gradle.kts`
* `LinearMemory.kt`、`WasiFilesystem.kt`、`ReadOnlyTreeDescriptor.kt`、および `GeneratorUnitTest.kt` の API 26 表記
* `CLAUDE.md`、`CONTRIBUTING.md`、`CONTRIBUTING.ja.md`、`README.md`、`README.ja.md`、`docs/STATUS.md`、および `CHANGELOG.md`
* `docs/reference/compatibility.md`、`docs/tutorials/android-quickstart.md`、`docs/explanation/architecture.md`、`docs/guides/choosing-a-backend.md`、`docs/guides/host-imports.md` および対応する `docs/en/` 配下の英語版ドキュメント
* Issue #326、#345、#352、および #353 の互換基準と `Math.fma` 実装方針

なお、日英の `performance.md` および `docs/notes/` 配下に記録されている `minSdk 26` や API 26 の記述は過去の計測条件および検討履歴の記録であるため、更新対象から除外してそのまま残します。

### 検証計画

承認後の実装 PR では、4 つのランタイムモジュールすべてで `animalsnifferMain` が通過することと、D8 非バックポートの非 API 33 API に対する負例検知を確認します。あわせて、`./gradlew check`、`:integration-tests:prTest`、`Wasm2KtPluginFunctionalTest.kt` での `minSdk = 26` 拒否テスト、`samples/android` の `:app:testDebugUnitTest`・`:app:assembleRelease`・`:benchmark:testReleaseUnitTest`・`:benchmark:assembleReleaseAndroidTest`、`samples/android-wasi-fs` のユニットテスト・リリースビルド・androidTest ビルド、および CI の `emulator` ジョブを通過させます。

なお、CI の `emulator` ジョブが用いるエミュレータは API 34 であり、新しい最小対応レベルである API 33 の実機またはエミュレータ上での直接実行は CI に含まれません。したがって、API 33 固有の互換性は `animalsnifferMain` による静的検査と API 34 エミュレータ上の実行検証の組み合わせで担保する位置づけとします。
