# 性能とサイズの計測結果

> [English](../en/explanation/performance.md)

このドキュメントでは、Chicory バックエンド（JVM / Android ART）と Wasmtime バックエンド（汎用ブリッジ / 型付きブリッジ）の呼び出し時間、初回インスタンス化時間、およびバイナリサイズ（APK サイズ）の計測結果をまとめます。

## 1. 要点（現行実装: バイナリ境界 + 型付きブリッジ）

生成コードとバックエンドの間をバイナリ形式（`WitWriter` / `WitReader`、[ADR-0015](../adr/0015-binary-value-boundary.md)）にし、Wasmtime に型付きブリッジ（[ADR-0016](../adr/0016-typed-bridge-from-wit-json.md)）を導入した後の主な数値です。

* **小さな呼び出し（`add(s32, s32) -> s32`）**:
  * Chicory AOT（JVM）: 約 **0.19〜0.31 µs**
  * Chicory AOT（ART エミュレーター）: 約 **2.3〜5.8 µs**
  * Wasmtime（JVM、FFM / JNI）: 約 **0.48〜1.05 µs**
* **64 KiB の `list<u8>` の往復（`echo-bytes`）**:
  * Chicory AOT（JVM）: 約 **12〜27 µs**
  * Wasmtime 型付きブリッジ（JVM）: 約 **28〜29 µs**
  * Wasmtime 汎用ブリッジ（JVM）: 約 **3.4〜5.7 ms**（`Val::U8` を要素ごとに変換するため）
  * Chicory AOT（ART エミュレーター）: 約 **0.26〜0.38 ms**
* **計算性能**:
  * 小さな関数のループ（`lcg-sum`）は、Chicory AOT と Wasmtime でほぼ同等（約 1.1 倍）です（インタプリタ比で約 168 倍高速）
  * 大きな wasm 関数への対応については、ビルド時の `JvmMethodSplitter` が 7,500 バイトを目安にメソッドを自動分割します。分割の設計と背景は [ADR-0021](../adr/0021-split-large-chicory-methods.md) に記載しています
  * 分割後も 8,000 バイトを超えるディスパッチメソッドなどはデスクトップ JVM では `-XX:-DontCompileHugeMethods` で改善し、64 KB を超える関数は Chicory のインタプリタにフォールバックします
* **初回の `openSession`**:
  * ART で 57 ms（最小コンポーネント）〜 239 ms（1.2 MB のコンポーネント）。2 回目以降は 0.2〜10 ms
* **Android APK サイズ（release、R8 適用後）**:
  * ランタイム一式 + サンプル 2 コンポーネントで **+181 KB**、1.2 MB の `heavy` コンポーネントで **+920 KB**

---

## 2. 計測環境と方法

| 項目 | 内容 |
| :--- | :--- |
| JVM | GitHub Actions `ubuntu-latest`（2 vCPU）、Temurin 21.0.13。2 秒ウォームアップ後、0.7 秒 × 5 回の中央値 |
| ART | 同じランナー上の Android 14（API 34、x86_64）エミュレーター（KVM、4 コア）、Jetpack Microbenchmark 1.3.4、非 debuggable の release テスト APK |
| コンポーネント | `arithmetic`（最小）、`types`（文字列・バイト列・record）、`heavy`（Rust の `std` + `regex` + `serde_json`、1.19 MB、[`fixtures/src/heavy`](../../fixtures/src/heavy)） |
| 初回計測 | 新しいプロセスで `openSession` と最初の呼び出しにかかる時間を計り、9 回の中央値を取得 |

> ART の数値はエミュレーター上のものであり、実機ではありません。また GitHub Actions ランナーの CPU 個体差により、ジョブ間で絶対値が 30〜70% 前後変動するため、同じ表の中での比較を基準にしてください。

---

## 3. 呼び出しとデータ受け渡しの時間

### 3.1 バイナリ境界（JVM と ART）

以下の表は `#58` の最適化前に GitHub Actions CI 上で取得した計測値です。最適化前後の比較値は同じ節の後半に掲載しています。

| 呼び出し | Chicory AOT (JVM) | Wasmtime 汎用 FFM (JVM) | Chicory AOT (ART) |
| :--- | ---: | ---: | ---: |
| `add(s32, s32)`（core 直接） | 50 ns | — | 43〜49 ns |
| `add(s32, s32)`（`ComponentBackend.invoke`） | 153 ns | — | 0.86〜1.9 µs |
| `add(s32, s32)`（生成 DSL） | **186 ns** | **705 ns**（JNI: 479 ns） | **2.3〜5.8 µs** |
| `echo-name`（5 文字の文字列） | 1.5 µs | 0.97 µs | 8.3〜29 µs |
| `echo-bytes`（16 B） | 0.76 µs | 1.4 µs | 3.9〜4.8 µs |
| `echo-bytes`（1 KiB） | 0.99 µs | 29 µs | 6.1〜9.2 µs |
| `echo-bytes`（64 KiB） | **12.4 µs** | **3.4 ms** | **0.26〜0.38 ms** |
| `echo-blob`（record、1 KiB を含む） | 4.1 µs | 30 µs | 21〜43 µs |
| `sort-bytes`（64 KiB） | 4.9 ms | 2.3 ms | 25〜27 ms |
| `json-roundtrip`（13 KiB 文字列） | 752 µs | 119 µs | 4.2〜4.5 ms |

64 KiB の `echo-bytes`（JVM Chicory AOT: 12.4 µs）の内訳は、生成コード側の `WitWriter` / `WitReader` 変換が 5.3 µs、`ComponentBackend.invoke`（lower / lift と wasm 実行）が 6.9 µs です。

上表の取得時点では、5 文字の文字列を渡す `echo-name` が 16 B の `echo-bytes` より時間を要していました。`echo-bytes` の 16 B は JVM で 0.76 µs、ART で 3.9〜4.8 µs でした。同じ表で `echo-name` は JVM で 1.5 µs、ART で 8.3〜29 µs でした。

原因の切り分けと最適化前後の比較は、ローカルの Android 16 ARM64 エミュレーター上の非 debuggable な release テスト APK で実施しました。変更前のトレースでは、`WitWriter.string` や `Utf8.isValid` のほかに `echo-name` の `option<string>` を扱う `CanonicalAbi` のレイアウト計算と `Intrinsics.areEqual` 連鎖が繰り返し実行されていました。`echoName5_aot_dsl` のトレースには `Intrinsics.areEqual` が 430 回、`WitType$Str.equals` が 221 回、`WitType$Variant.equals` が 169 回、`WitType$Tuple.equals` が 39 回、`Arrays$ArrayItr.hasNext` が 51 回、`Integer.valueOf` が 44 回含まれていました。

この結果を受けて `runtime-chicory` の境界処理を最適化しました。`WitType` のアラインメント、サイズ、フラット化表現、および `FuncType` の引数型とフラット要素数を各インスタンスに遅延キャッシュしています。これにより呼び出しごとの型レイアウト再計算と `equals` の連鎖を省きました。あわせて `Lowerer` と `Lifter` で `variant` やリスト処理における `MutableList<Long>`、`LongArray`、`Pair`、`Triple` の一時確保を減らしました。ただし `WitReader.region` は非インライン関数のため `storeString` の戻り値で `Long` のボックス化は残ります。さらに `ChicoryComponentInstance` では `resolve` 時に `ExportFunction`、`CanonOptions`、`Memory`、`cabi_realloc`、`post_return` を保持します。`Context` 内のリソース追跡用コレクションもハンドルが渡されたときだけ生成する形へ改めました。

同じ Android 16 ARM64 エミュレーター上の比較では、再計算の削減と一時確保の抑制により実行時間とアロケーション回数が減少しました。

| 指標 | `echoName5_aot_dsl` 変更前 | `echoName5_aot_dsl` 変更後 | `echoBytes16_aot_dsl` 変更前 | `echoBytes16_aot_dsl` 変更後 |
| :--- | ---: | ---: | ---: | ---: |
| 最小値 | 8,309 ns | 770.71 ns | 5,170 ns | 721.58 ns |
| 中央値 | 11,331.95 ns | 846.18 ns | 6,899.99 ns | 794.56 ns |
| アロケーション | 113.0 回 | 26.0 回 | 61.0 回 | 25.0 回 |
| メソッドエントリ | 2,915 回 | 1,229 回 | 1,877 回 | 1,147 回 |

変更後のエミュレーター計測で `echoName5_aot_dsl` と `echoBytes16_aot_dsl` の差は最小値で 49.13 ns、アロケーション回数で 1 回になりました。これにより `#58` が対象とした文字列受け渡しの追加コストは解消しています。なお上記の結果はエミュレーター上の値です。実機での検証やセクション 3.1 全体の CI 基準表の更新は、セクション 7 の手順による定常更新として別に対応します。

変更後の実装について Apple Silicon 機上の Host JVM でも `echo` 系ベンチマークを計測しました。macOS 上の OpenJDK 21 環境における `chicory-aot/dsl` の計測結果は、`echo-name` が 355 ns、`echo-bytes` の 16 B が 328 ns、1 KiB が 354 ns、64 KiB が 7.17 µs、`echo-blob` の 1 KiB レコードが 713 ns です。同じ環境で `echo-name` は `wasmtime-jni/dsl` が 638 ns、`wasmtime-ffm/dsl` が 853 ns でした。同じ Apple Silicon 機での最適化前ベンチマークは取得していません。そのため CI の 1.5 µs との前後比較ではなく、変更後の同一環境での参照値として記載しています。

単一コンポーネントを扱う `echo-name` とは別経路として、複数のメモリを持つコンポーネントを合成する際には `Transcoder` が使われます。`echo-name` 自体は `Transcoder` を通りませんが、関連課題の整理として `Transcoder` の実装も変更しました。以前は UTF-8 検証で生成していた `CharsetDecoder` と、UTF-16 から UTF-8 への変換で確保していた中間 `String` を削除しています。現在は `Utf8.isValid` と `Utf8.isValidUtf16` を使い、UTF-8 バイト列を直接メモリへ書き出します。なお `readUtf16` の `CharArray` や `ByteArrayOutputStream` の確保は残ります。この `Transcoder` 変更後の Android ART 上での再計測は未実施です。

### 3.2 Wasmtime の汎用ブリッジと型付きブリッジの比較（JVM）

同じランナー（AMD EPYC 7763）上で、同じブリッジライブラリに対して汎用経路と型付き経路（[ADR-0016](../adr/0016-typed-bridge-from-wit-json.md)）を比較した結果です。

| 呼び出し | 汎用 FFM | 型付き FFM | 汎用 JNI | 型付き JNI | Chicory AOT（参考） |
| :--- | ---: | ---: | ---: | ---: | ---: |
| `add(s32, s32)` | 1.05 µs | 872 ns | 837 ns | 654 ns | 313 ns |
| `echo-name`（5 文字） | 1.47 µs | 1.21 µs | 1.33 µs | 1.07 µs | — |
| `echo-bytes`（16 B） | 2.28 µs | 1.18 µs | 2.14 µs | 1.02 µs | 1.33 µs |
| `echo-bytes`（1 KiB） | 57 µs | **1.6 µs** | 58 µs | 1.5 µs | 1.6 µs |
| `echo-bytes`（64 KiB） | 5.72 ms | **28.8 µs** | 5.74 ms | 28.3 µs | 27.4 µs |
| `echo-blob`（record、1 KiB） | 61 µs | 2.35 µs | 61 µs | 2.19 µs | 6.8 µs |
| `sort-bytes`（64 KiB） | 4.84 ms | **1.27 ms** | — | — | 8.9 ms |
| `json-roundtrip`（13 KiB） | 218 µs | 217 µs | — | — | 1.2 ms |
| `regex-count`（14 KiB） | 106 µs | 106 µs | — | — | — |

---

## 4. 計算の性能と大きな wasm 関数の影響（`heavy`）

| 呼び出し | Chicory AOT (JVM) | Chicory AOT (`-XX:-DontCompileHugeMethods`) | Chicory インタプリタ (JVM) | Wasmtime FFM | Chicory AOT (ART) |
| :--- | ---: | ---: | ---: | ---: | ---: |
| `lcg-sum`（整数ループ 100 万回） | 593 µs | 611 µs | 99.7 ms | 513 µs | 5.6 ms |
| `json-roundtrip`（13 KiB） | 752〜914 µs | 937 µs | 51.3 ms | 119〜306 µs | 4.2〜6.3 ms |
| `regex-count`（16 B、主にパターンコンパイル） | 1.2 ms | 1.7 ms | 5.8 ms | 20 µs | 2.0 ms |
| `regex-count`（14 KiB） | 3.7 ms | **1.1 ms** | 16.7 ms | 70 µs | 16.4 ms |

* 上記の表は `JvmMethodSplitter` 導入前のベースライン計測値です
* 分割前は `regex-count` 関連を含む 13 個のメソッドが JVM バイトコードで 8,000 バイトを超え、HotSpot の既定である `-XX:+DontCompileHugeMethods` 下では JIT コンパイルされませんでした。`-XX:-DontCompileHugeMethods` を指定したときは 14 KiB の `regex-count` が 3.7 ms から 1.1 ms に短縮されていました

### 4.1 メソッド分割後の比較と ART 上限への対応

ビルド時の `JvmMethodSplitter` は、7,500 バイトを超えるメソッドを自動分割します。この分割により、`heavy` コンポーネントでは 13 個のメソッドが分割され、HotSpot 上限超過のメソッドは 1 個、最大 8,121 バイトに減りました。Android ART の命令数上限である 16,383 DEX コード単位を超えるメソッドは 0 個になっています。詳細は [ADR-0021](../adr/0021-split-large-chicory-methods.md) にまとめています。

`samples/android-glitch-camera` の `png-glitch-component.wasm` では、分割前にコアモジュールごとに 31 個のメソッドが HotSpot の 8,000 バイト上限を超えていました。Android の `nonMinifiedRelease` ビルドを `emulator-5554` で AOT コンパイルすると、`dex2oat64` は 4 つの `func_*` メソッドをコンパイル対象外としてスキップしました。分割後はコアモジュール 0 の 34 個のメソッドが分割され、すべての `func_*` メソッドが 6,724 DEX コード単位以下に収まりました。ディスパッチ用の `call_dispatch_0` は名前フィルタにより分割対象外となるため 15,377 JVM バイト、13,440 DEX コード単位のまま残りますが、`dex2oat64` の上限超過ログは `app-nonMinifiedRelease` と R8 適用後の `app-release` の双方で 0 件になりました。

`cyber_sort` プリセットを用い、解像度 960×540、`PngFilterOption.NONE`、ウォームアップ 10 回、本計測 20 回の条件で 1 フレームあたりの処理時間を計測しました。デスクトップは OpenJDK 21、Android は `emulator-5554` 上の非 `debuggable` である `nonMinifiedRelease` ビルドを使用しました。

| 実行環境と条件 | 分割前の中央値 | 分割後の中央値 | 分割前の平均値 | 分割後の平均値 |
| :--- | ---: | ---: | ---: | ---: |
| Host JVM 既定設定 | 198.27 ms | 10.50 ms | 195.75 ms | 10.57 ms |
| Host JVM huge メソッド制限無効 | 19.71 ms | 10.99 ms | 19.48 ms | 11.02 ms |
| Android ART AOT 最大最適化 | 558.92 ms | 334.01 ms | 569.87 ms | 335.11 ms |
| Android ART 検証のみ JIT 併用 | 528.24 ms | 337.19 ms | 544.23 ms | 348.75 ms |

デスクトップ Host JVM では既定設定のまま 198.27 ms から 10.50 ms へ短縮し、`-XX:-DontCompileHugeMethods` なしの状態で同等以上の速度が出ています。Android ART でも、`dex2oat64` と JIT の両方で 4 メソッドのインタプリタフォールバックが解消し、558.92 ms から 334.01 ms へ短縮しました。

なお、`debuggable` が有効な `debug` ビルドを同じエミュレーターで実行した場合、`cmd package compile -m everything` を実行しても `dexopt` は `verify` 状態のままになります。そのため `debug` ビルド上の同じ計測では 1,148.60 ms から 1,173.16 ms かかり、Android 実環境での性能確認には非 `debuggable` ビルドが必要です。

---

## 5. 初回のインスタンス化

| 項目 | Chicory AOT (JVM) | Wasmtime FFM (JVM) | Chicory AOT (ART) |
| :--- | ---: | ---: | ---: |
| `arithmetic`: 最初の `openSession` | 147〜205 ms | 244 ms | 57 ms |
| `arithmetic`: 2 回目の `openSession` | 0.2 ms | 2.2 ms | 0.2 ms |
| `heavy`: 最初の `openSession` | 276〜373 ms | 853〜1144 ms | 239 ms |
| `heavy`: 2 回目の `openSession` | 1.9 ms | 904 ms | 9.8 ms |

* Chicory では、初回のみマシンクラスのロードと `.meta`・`plan.json` の解析が行われ、2 回目以降はインスタンスの生成のみで完了します
* Wasmtime の `openSession` は毎回 `.wasm` をコンパイルします（事前に `precompileComponent` で `.cwasm` を作って `openPrecompiledSession` を使えば省略できます）

---

## 6. サイズ

### 6.1 ビルド時の出力（Chicory AOT）

| コンポーネント | `.wasm` | 関数数 | インタプリタ関数 | マシンクラス | `.meta` | ビルド時間 |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: |
| `arithmetic` | 0.4 KB | 4 | 0 | 43 KB | 0.1 KB | — |
| `types` | 19 KB | 70 | 0 | 83 KB | 1.6 KB | 0.3 s |
| `heavy` | 1.19 MB | 1,012 | 1 | 1.33 MB | 432 KB | 1.6 s |

### 6.2 Android APK サイズ（release、R8 適用後）

| アプリ構成 | APK サイズ | 増加分 |
| :--- | ---: | ---: |
| コンポーネントなし（空の Activity のみ） | 24.6 KB | — |
| `samples/android`（`roundtrip` + `counter`） | 205 KB | **+181 KB** |
| `heavy` のみ | 944 KB | **+920 KB** |

`samples/android` の dex（333 KB、R8 適用後）の内訳は、Chicory（runtime + wasm）が 147 KB、Kotlin 標準ライブラリが 68 KB、`kotlinx.serialization`（`plan.json` 解析用）が 59 KB、`wasm2kt` ランタイムが 44 KB、生成コードが 11 KB です。

---

## 7. Chicory バックエンドと AOT バックエンドの同一コミット比較

`#186` に伴い、同じコミット上で `CHICORY` バックエンドと `AOT` バックエンドを計測し比較しました。[ADR-0023](../adr/0023-custom-wasm-compiler-and-static-jvm-backend.md) の Phase 1 では、まだ `ComponentBackend` 経由のバイナリワイヤ境界を経由します。したがって、本節は R8 最適化・ART 事前コンパイル・初回起動・Core Wasm 実行の差分に焦点を当てて記載します。

### 7.1 計測環境と対象

デスクトップ計測には macOS Apple Silicon 環境の OpenJDK 21.0.13 を使用しました。ビルド統計では `arithmetic`、`types`、`heavy` を対象に `Prepare` で両バックエンドの生成時間と出力サイズを記録しています。

Android のリリースサイズ比較には `compileSdk 35`、`minSdk 26`、`JavaVersion.VERSION_17`、`isMinifyEnabled = true`、および `proguard-android-optimize.txt` の条件を用いました。対象は `samples` に相当する `roundtrip` と `counter` の組、`heavy.wasm` 単体、および `1.8 MiB` の `png-glitch-component.wasm` です。それぞれ純粋な `CHICORY` のみ、および純粋な `AOT` のみのリリース APK を個別に生成して比較しました。

Android ART の実行時間と `dex2oat64` 検査には、ローカルの ARM64 Android 16 エミュレーター `Medium_Phone_API_36.1` を使用しました。非 `debuggable` のリリース用テスト APK および R8 縮小済みリリース APK を導入し、`adb shell cmd package compile -m speed -f` による事前コンパイルも確認しています。

### 7.2 ビルド時出力と R8 適用後 APK サイズ

以下の表は、Host JVM 向けビルドにおける両バックエンドの出力差分です。

| コンポーネント | 関数数 | インタプリタ実行関数 | 分割対象・補助メソッド数 | 生成クラス合計サイズ | メタまたはデータ領域サイズ | ビルド時間 |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: |
| `arithmetic` Chicory | 4 | 0 | — | 42,999 B | `.meta` 70 B | 1,452 ms |
| `arithmetic` AOT | 4 | 0 | 0 / 0 | 1,755 B | `.data` 0 B | 35 ms |
| `types` Chicory | 70 | 0 | — | 83,062 B | `.meta` 1,562 B | 97 ms |
| `types` AOT | 70 | 0 | 1 / 2 | 65,492 B | `.data` 640 B | 107 ms |
| `heavy` Chicory | 1,012 | 1 | — | 1,349,649 B | `.meta` 432,255 B | 1,774 ms |
| `heavy` AOT | 1,012 | 0 | 46 / 185 | 3,044,102 B | `.data` 369,924 B | 877 ms |

`heavy` のような大規模コンポーネントでは、ビルド直後の生 `.class` サイズは `AOT` のほうが `3.04 MB` と大きくなります。これは、`AOT` がすべての Core Wasm 関数を静的分割してバイトコード化するためです。その結果、Chicory で残っていたインタプリタ実行関数と 8,000 バイト上限超過の警告は、`AOT` では 0 件になりました。`heavy` のコンパイル時間も `1,774 ms` から `877 ms` へ短縮しています。

Android アプリに組み込んで R8 で縮小すると、`runtime-chicory`、`kotlinx.serialization`、および `.meta` と `plan.json` の除去が効いて傾向が逆転します。

| 構成とバックエンド | リリース APK | 非圧縮 DEX | DEX クラス数 | DEX メソッド ID | `.meta` と `plan.json` | `.data` 資源 | `wasm2ktCompile` | R8 縮小時間 | 全体ビルド時間 |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `samples` Chicory | 243,797 B | 488,664 B | 589 | 3,061 | 19,492 B | 0 B | 0.22 s | 9.18 s | 18.85 s |
| `samples` AOT | 55,847 B | 76,468 B | 103 | 618 | 0 B | 24 B | 0.15 s | 3.15 s | 13.53 s |
| `heavy` Chicory | 990,410 B | 1,859,204 B | 580 | 5,059 | 436,851 B | 0 B | 2.08 s | 15.43 s | 26.18 s |
| `heavy` AOT | 805,797 B | 1,359,168 B | 82 | 1,429 | 0 B | 369,924 B | 0.84 s | 13.60 s | 24.10 s |
| `png-glitch` Chicory | 1,524,654 B | 3,209,448 B | 604 | 6,992 | 168,179 B | 0 B | 4.45 s | 25.28 s | 39.07 s |
| `png-glitch` AOT | 1,290,954 B | 2,454,168 B | 122 | 2,144 | 0 B | 125,200 B | 1.42 s | 16.95 s | 29.28 s |

`samples` 構成では APK が `243,797 B` から `55,847 B` へ、非圧縮 DEX が `488,664 B` から `76,468 B` へ縮小しました。`heavy` と `png-glitch` でも DEX クラス数とメソッド ID 数が 7 割前後減少し、`wasm2ktCompile` と R8 の処理時間もともに短縮しています。これは R8 が静的配線を解析して未使用の型やヘルパーを除去できるためです。

### 7.3 ARM64 `dex2oat64` による事前コンパイル

`heavy` と `png-glitch` の R8 縮小済みリリース APK を `emulator-5554` へ導入し、`cmd package compile -m speed -f` を実行しました。4 つの APK はいずれも終了コード 0 で `dex2oat64` を完了し、命令数上限超過によるメソッドのスキップログは 0 件でした。

ただし `Chicory` 版では関数インデックス 262 がビルド時点でインタプリタフォールバックに回っており、`dex2oat` 対象外の関数が残っています。一方の `AOT` 版では全関数が DEX へ出力され、`heavy` で `dex2oat` 壁時計時間が `1,810 ms` から `652 ms` へ、`.odex` サイズが `8,199,224 B` から `5,262,696 B` へ減りました。`png-glitch` でも `1,421 ms` から `1,026 ms` へ、`.odex` サイズが `13,601,108 B` から `8,611,148 B` へ縮小しています。

### 7.4 初回インスタンス化と `.data` 読み込みコスト

新規プロセスでの初回起動時間を、Host JVM は 9 回の中央値、ARM64 ART は 5 回の中央値で比較しました。

| 対象と環境 | `CHICORY` 初回 open | `CHICORY` 初回合計 | `AOT` 初回 open | `AOT` 初回合計 |
| :--- | ---: | ---: | ---: | ---: |
| `arithmetic` Host JVM | 79.34 ms | 93.46 ms | 18.62 ms | 41.55 ms |
| `heavy` Host JVM | 125.69 ms | 155.83 ms | 26.39 ms | 49.94 ms |
| `arithmetic` ARM64 ART | 7.312 ms | 7.613 ms | 0.501 ms | 0.662 ms |
| `heavy` ARM64 ART | 74.184 ms | 75.446 ms | 3.841 ms | 4.357 ms |

`AOT` では実行時の `plan.json` 解析、`.meta` パース、および Chicory マシンの初期化が不要になり、静的データセグメントの `.data` 読み込みのみが残ります。特に ART 上では `heavy` の初回合計が `75.446 ms` から `4.357 ms` へ短縮しました。`heavy` の 2 回目以降の `openSession` は Host JVM で `0.59 ms`、ART で `0.920 ms` です。

### 7.5 定常状態実行と NaN ビット保存の検証

同じ Apple Silicon Host JVM 上で計測した、`aot/dsl` と他バックエンドの定常呼び出し中央値です。

| 呼び出し | `aot/dsl` | `chicory-aot/dsl` | `chicory-interp/dsl` | `wasmtime-ffm/dsl` | `wasmtime-jni/dsl` |
| :--- | ---: | ---: | ---: | ---: | ---: |
| `add(s32, s32)` | 169.3 ns | 181.8 ns | 256.0 ns | 701.3 ns | 622.5 ns |
| `echo-name` 5 文字 | 334.4 ns | 442.6 ns | 3.42 µs | 859.8 ns | 788.1 ns |
| `echo-bytes` 16 B | 311.9 ns | 371.6 ns | 3.18 µs | 1.20 µs | 1.13 µs |
| `echo-bytes` 1 KiB | 320.0 ns | 402.3 ns | 3.01 µs | 19.21 µs | 19.01 µs |
| `echo-bytes` 64 KiB | 9.44 µs | 11.93 µs | 14.66 µs | 1.08 ms | 1.08 ms |
| `echo-blob` 1 KiB record | 649.8 ns | 770.9 ns | 6.95 µs | 19.63 µs | 19.53 µs |
| `lcg-sum` 100 万回 | 303.5 µs | 307.9 µs | 62.82 ms | 324.2 µs | 324.0 µs |
| `regex-count` 16 B | 42.0 µs | 132.0 µs | 2.73 ms | 10.6 µs | 10.5 µs |
| `regex-count` 14 KiB | 179.3 µs | 403.2 µs | 8.17 ms | 51.3 µs | 49.1 µs |
| `json-roundtrip` 13 KiB | 366.5 µs | 626.9 µs | 25.66 ms | 106.9 µs | 107.3 µs |
| `sort-bytes` 64 KiB | 582.0 µs | 4.19 ms | 91.35 ms | 1.35 ms | 1.36 ms |

`png-glitch-component.wasm` に対する 256×256 ピクセルの `Invert` プリセット計測でも、`CHICORY` の `open+listFilters` `119.15 ms`、`processFrame` `2.727 ms`、PNG `glitch` `11.271 ms` に対し、`AOT` はそれぞれ `32.53 ms`、`1.732 ms`、`10.410 ms` でした。`sort-bytes` や `regex-count` で `AOT` が有利な一方、`regex-count` のような正規表現処理ではなお Wasmtime のほうが約 3.6 倍高速です。

ARM64 Android 16 エミュレーター上の `CallBenchmark` では、Perfetto トレースのストレージ不足で全 32 ケースのうち 8 ケースが完走しました。完了した指標の中央値は、`add_staticAot_dsl` が `263.53 ns`、`add_staticAot_backend` が `97.56 ns`、`add_aot_core` が `14.72 ns`、`add_interp_dsl` が `548.94 ns`、`codecBytes1024_wire` が `345.82 ns`、`echoBlob1024_aot_dsl` が `2,295.26 ns`、`regexCount16B_staticAot_dsl` が `135.24 µs`、`jsonRoundtrip13KiB_staticAot_dsl` が `825.86 µs` です。残り 24 ケースの同一エミュレーター上ペア比較は今回のストレージ枯渇により未取得であり、Linux KVM の CI や実機での後続計測に残しています。

なお、`emulator-5554` 上の `AotComponentInstrumentedTest` により、`AOT` コンポーネントの E2E 動作と、ART 上における NaN ビット表現の保存を確認しました。ローカルの ARM64 環境では、`WasmNumerics` の `reinterpret` 群と `LinearMemory` の `F32`/`F64` ロード・ストア、および `AOT` コンパイル済みコードと同等の `intBitsToFloat`/`floatToRawIntBits` 系変換でシグナリング NaN を含むビット列が破壊されず保持されます。一方、CI の `emulator` ジョブは `x86_64` 構成で実行されるため、実機および ARM64 での検証は本節のローカル計測が基準です。

### 7.6 制約と Phase 2・Phase 3 への展開

Phase 1 の `AOT` バックエンドには、構築時点での技術的制約と設計上のトレードオフがありました。

* 非同期コンポーネント非対応
* バイナリワイヤ境界の残存
* `ByteArray` によるロードとストアの実装

Phase 1 では非同期コンポーネントと WASI 0.3 に未対応であり、生成バインディングとバックエンドの間にも `WitWriter` と `WitReader` の直列化が残っていました。同期コンポーネント向けのバイナリ境界除去は `#187` の Phase 2 で完了し、非同期コンポーネントと WASI 0.3 の実行対応は `#188` の Phase 3 で完了しています。一方、`LinearMemory` は Android API 26 互換のため `ByteArray` へのバイト単位シフトで 4 バイトや 8 バイトのアクセスを実装しており、高頻度メモリアクセスに対する代替手段の評価は今後の検討課題です。

---

## 8. Phase 2 静的直結 AOT の実測結果

`#187` により、World DSL から生成済みの Core Wasm 関数を直接呼び出す静的 Canonical ABI 配線を導入しました。Phase 2 の `AOT` では `WitWriter`、`WitReader`、および `ComponentBackend.invoke` を通らず、`DirectCanonicalAbi` と生成済み Lower や Lift コードが直接 `LinearMemory` と Core Wasm 関数を結ぶ構造です。

### 8.1 Host JVM における Phase 2 と Phase 1 の定常呼び出し比較

Apple Silicon macOS 環境の OpenJDK 21.0.13 で、Phase 2 経路の `aot/dsl` と Phase 1 経路の `aot-p1/dsl`、および `chicory-aot/dsl` や Wasmtime を同一プロセス設定で計測しました。

| 呼び出し | `aot/dsl` | `aot-p1/dsl` | `chicory-aot/dsl` | `chicory-interp/dsl` | `wasmtime-ffm/dsl` | `wasmtime-jni/dsl` |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: |
| `add(s32, s32)` | 14.8 ns | 183.5 ns | 196.7 ns | 270.2 ns | 736.6 ns | 660.8 ns |
| `echo-name` 5 文字 | 77.9 ns | 339.7 ns | 453.6 ns | 4.15 µs | 895.4 ns | 820.1 ns |
| `echo-bytes` 16 B | 42.3 ns | 326.3 ns | 408.3 ns | 3.85 µs | 1.24 µs | 1.18 µs |
| `echo-bytes` 1 KiB | 73.6 ns | 342.5 ns | 443.1 ns | 3.60 µs | 19.63 µs | 19.44 µs |
| `echo-bytes` 64 KiB | 3.01 µs | 9.61 µs | 12.08 µs | 15.53 µs | 1.11 ms | 1.10 ms |
| `echo-blob` 1 KiB record | 214.5 ns | 669.9 ns | 797.9 ns | 8.39 µs | 20.44 µs | 19.87 µs |
| `lcg-sum` 100 万回 | 311.2 µs | 311.3 µs | 314.2 µs | 60.95 ms | 332.3 µs | 331.7 µs |
| `regex-count` 16 B | 41.9 µs | 43.2 µs | 132.6 µs | 2.74 ms | 10.8 µs | 10.7 µs |
| `regex-count` 14 KiB | 178.1 µs | 174.1 µs | 371.7 µs | 8.25 ms | 54.3 µs | 52.6 µs |
| `json-roundtrip` 13 KiB | 376.3 µs | 374.6 µs | 621.0 µs | 25.56 ms | 109.0 µs | 108.4 µs |
| `sort-bytes` 64 KiB | 579.4 µs | 585.1 µs | 4.64 ms | 92.47 ms | 1.38 ms | 1.38 ms |

`add(s32, s32)` は `aot-p1/dsl` の `183.5 ns` から `14.8 ns` へ短縮しました。`echo-bytes` の `1 KiB` や `echo-blob` といった境界の往復が重い呼び出しでも、バイナリ直列化と中間ボックス化を省いたことで呼び出しオーバーヘッドが小さくなっています。一方で、`regex-count` や `json-roundtrip` のように Wasm 内部の計算が支配的な処理は、Phase 1 と Phase 2 で実行時間はほぼ同等です。

### 8.2 R8 による未使用エクスポートとワイヤ層の除去

Phase 2 で `Session` と `<Name>Component` を直接結んだことで、Android のリリースビルド時に R8 がアプリから呼ばれないエクスポートと到達不能な Core Wasm 関数を除去できるようになりました。`isMinifyEnabled = true` の空の `Activity` を用いて、`heavy.wasm` と `png-glitch-component.wasm` の R8 縮小結果を計測しました。

| 対象アプリと公開呼び出し構成 | リリース APK | 非圧縮 DEX | DEX クラス数 | DEX メソッド ID | 残存するワイヤ系クラス | 残存する `__export_` メソッド |
| :--- | ---: | ---: | ---: | ---: | ---: | :--- |
| `heavy` で `lcgSum` のみ呼び出し | 153,084 B | 26,224 B | 15 | 54 | 0 件 | `__export_2_lcgSum` のみ |
| `heavy` で全 4 エクスポート呼び出し | 791,673 B | 1,324,716 B | 23 | 1,039 | 0 件 | 全 4 種 |
| `png-glitch` で `validateRecipe` のみ呼び出し | 1,274,059 B | 2,407,276 B | 42 | 1,587 | 0 件 | `__export_10_validateRecipe` のみ |

`heavy` で `lcgSum` のみを呼ぶ構成では、全 4 エクスポートを呼ぶ構成と比べて `classes.dex` が `1,324,716 B` から `26,224 B` へ減少し、メソッド数も `1,039` 件から `54` 件へ減りました。`WitWriter`、`WitReader`、`ComponentBackend`、`Linker`、`CanonicalAbi`、`FuncType`、`WitType` といった動的ワイヤ系のクラスも APK に残りません。ただし、`elem` セグメント経由で関数テーブルへ登録される間接呼び出し対象関数は、モジュール初期化処理 `<init>` から参照されるため、現状でも R8 による到達不能判定の対象外として残ります。

### 8.3 初回起動と Android 16 ARM64 ART での実測

Host JVM での 9 回実行中央値における Phase 1 `aot-p1` と Phase 2 `aot` の初回起動比較を以下に示します。

| 対象とフェーズ | `aot-p1` | `aot` |
| :--- | ---: | ---: |
| `arithmetic` 初回 open | 18.65 ms | 5.24 ms |
| `arithmetic` 初回 total | 41.44 ms | 24.48 ms |
| `heavy` 初回 open | 26.47 ms | 12.95 ms |
| `heavy` 初回 total | 49.92 ms | 34.27 ms |

ローカルの ARM64 Android 16 エミュレーター `Medium_Phone_API_36.1` 上で、`CHICORY` と Phase 2 `AOT` を `ColdStartProbe` および `CallBenchmark` で比較した結果は以下のとおりです。

| ART 計測項目 | `CHICORY` | Phase 2 `AOT` |
| :--- | ---: | ---: |
| `arithmetic` 初回 open / 合計 | 3.687 ms / 3.836 ms | 0.185 ms / 0.238 ms |
| `heavy` 初回 open / 合計 | 80.531 ms / 84.646 ms | 4.952 ms / 5.607 ms |
| `CallBenchmark` `add` 中央値 | 864.3 ns | 11.6 ns |
| `CallBenchmark` `echoName5` 中央値 | 7,124.8 ns | 500.2 ns |
| `CallBenchmark` `echoBytes1024` 中央値 | 1,325.2 ns | 2,193.5 ns |
| `CallBenchmark` `echoBlob1024` 中央値 | 2,462.2 ns | 655.9 ns |

ART 上の `echoBytes1024` は最小値が Phase 2 で `748.4 ns`、`CHICORY` で `1,184.4 ns` だったものの、中央値は `CHICORY` のほうが小さく出ました。この原因調査は [#205](https://github.com/chikoski/wasm-component-kotlin/issues/205) で実施し、以降の再計測結果と要因を次項に整理しています。

#### `#205` の `echoBytes1024` 原因調査と改善後の再計測

同じ `Medium_Phone_API_36.1` 上で `dex2oat` のコンパイル状態、`oatdump` の機械語生成、DEX バイトコード、`logcat`、および再計測の分布を調べた結果、上記の中央値逆転は再計測では再現しませんでした。`#187` 時点で使った `run-on-device.sh` は `cmd package compile -m speed` を実行しない `verify` 状態のままで `CallBenchmark` 全 31 テストを連続実行しており、`benchmark-junit4:1.3.4` で既定で有効になる Perfetto トレースとメソッドトレースの出力が端末側のストレージを消費して `ENOSPC` や強い I/O 競合を引き起こしうる条件になっていました。一方、今回の検証では `CallBenchmark` 全件一括実行を `verify` 状態で再現した際に 11 テストで合計約 794 MB のトレース出力後に `trace_config.pb` 作成で `ENOSPC` が発生しました。

`dex2oat` を `speed` モードで事前適用した上で `oatdump` によりコンパイル結果を検査したところ、`TypesAotComponent$Instance.__export_2_echoBytes`、`Core0FuncGroup_0.func_21`、`AotComponentRuntime.lowerByteArray`、`DirectCanonicalAbi.liftByteArray`、および `LinearMemory.readBytes` と `writeBytes` はいずれも ARM64 ネイティブコードへコンパイルされており、インタプリタフォールバックは見つかりませんでした。

あわせて DEX バイトコードの点検により、呼び出し回数の多い経路で不要な間接呼び出しと測定ループ内の確保が見つかりました。`AotComponentRuntime` の `lowerByteArray` と `lowerString` では `mem.writeBytes` のデフォルト引数により `CanonicalMemory.writeBytes$default` を経由する呼び出しが生成されていたため、4 引数指定の直接呼び出しへ改めました。また、`CallBenchmark` で測定ループ内にあった `Payloads.bytes.getValue` による `Int` ボックス化と `Blob` 生成をループ外へ移動し、`run-on-device.sh` にも `ColdStartProbe` 後の `cmd package compile -m speed -f`、既定での `profiling.mode None` 指定、および計測前の出力ディレクトリ削除を追加しました。

修正後の APK に対して `cmd package compile -m speed -f` と `profiling.mode None` を適用し、出力ディレクトリをテストごとに削除しながら対象メソッドを 1 件ずつ呼び出して、`echoBytes1024` を順序交互で 3 回、あわせて近傍項目を 1 回ずつ再計測した結果を以下に示します。なお、`run-on-device.sh` では既定の `profiling.mode None` で全 31 テストを 1 回の実行へまとめています。

| 修正後の ART 計測項目 | `CHICORY` 最小値 | `CHICORY` 中央値 | `CHICORY` アロケーション | Phase 2 `AOT` 最小値 | Phase 2 `AOT` 中央値 | Phase 2 `AOT` p90 | Phase 2 `AOT` アロケーション |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `add` | 427.0 ns | 469.6 ns | 22 回 | 15.2 ns | 15.6 ns | 16.0 ns | 0 回 |
| `echoName5` | 1,101.1 ns | 1,184.3 ns | 28 回 | 174.6 ns | 180.9 ns | 195.2 ns | 5 回 |
| `echoBytes16` | 1,447.0 ns | 1,492.3 ns | 27 回 | 126.8 ns | 138.0 ns | 155.6 ns | 1 回 |
| `echoBytes1024` 1 回目 | 1,894.7 ns | 1,997.3 ns | 29 回 | 208.3 ns | 285.7 ns | 351.1 ns | 1 回 |
| `echoBytes1024` 2 回目 | 1,485.4 ns | 1,609.0 ns | 29 回 | 343.1 ns | 376.2 ns | 429.3 ns | 1 回 |
| `echoBytes1024` 3 回目 | 1,439.7 ns | 1,522.8 ns | 29 回 | 256.8 ns | 286.7 ns | 609.6 ns | 1 回 |
| `echoBytes65536` | 70,686.0 ns | 78,579.6 ns | 34 回 | 16,102.7 ns | 17,333.7 ns | 19,929.4 ns | 1 回 |
| `echoBlob1024` | 3,099.0 ns | 3,353.7 ns | 39 回 | 470.1 ns | 504.9 ns | 543.1 ns | 7 回 |

修正後の `echoBytes1024` では Phase 2 `AOT` の中央値が `285.7 ns` から `376.2 ns` の範囲に収まり、`CHICORY` の `1,522.8 ns` から `1,997.3 ns` に対して一貫して短い結果になりました。アロケーション回数も `echoBytes1024` と `echoBytes65536` で 2 回から戻り値 `ByteArray` 分のみの 1 回へ、`echoBlob1024` で 10 回から 7 回へ減っています。なお、修正前の `verify` 状態における単独計測でも Phase 2 `AOT` の `echoBytes1024` 中央値は `262.5 ns` から `338.5 ns`、修正前の `speed` 状態における 3 回計測でも `356.5 ns` から `370.2 ns` であり、いずれの条件でも `AOT` のほうが短く推移しました。

同じ ARM64 Android 16 エミュレーター `Medium_Phone_API_36.1` で `benchmark-release-androidTest.apk` を導入し、`cmd package compile -m speed -f com.example.wasm2kt.bench.test` の後に計算系 5 組を追加計測しました。端末環境は `google/sdk_gphone64_arm64/emu64a:16/BP41.250916.009.A1/14246511:user/release-keys`、アーキテクチャは `aarch64` です。ストレージ枯渇を防ぐため、`am instrument` に `-e androidx.benchmark.suppressErrors EMULATOR,LOW-BATTERY,UNLOCKED` と `-e androidx.benchmark.profiling.mode None` を指定して `CallBenchmark` の対象メソッドを 1 件ずつ実行し、計測ごとに端末側の出力ディレクトリを削除して取得しました。

| ART 計算計測項目 | `CHICORY` 中央値 | `CHICORY` アロケーション | Phase 2 `AOT` 中央値 | Phase 2 `AOT` アロケーション |
| :--- | ---: | ---: | ---: | ---: |
| `lcgSum1e6` | 2.18 ms | 25 回 | 1.43 ms | 0 回 |
| `regexCount16B` | 797.6 µs | 8,802 回 | 132.4 µs | 6 回 |
| `regexCount14KiB` | 1.17 ms | 9,349 回 | 908.2 µs | 6 回 |
| `jsonRoundtrip13KiB` | 5.51 ms | 9,341 回 | 1.26 ms | 4 回 |
| `sortBytes64KiB` | 12.90 ms | 34 回 | 5.06 ms | 1 回 |

計算系 5 項目のすべてで Phase 2 `AOT` の中央値が `CHICORY` を下回りました。`lcgSum1e6` の最小値は `CHICORY` の `2.14 ms` に対し Phase 2 `AOT` が `291.4 µs` です。`regexCount16B`、`regexCount14KiB`、および `jsonRoundtrip13KiB` ではアロケーション回数が 8,802〜9,349 回から 4〜6 回へ減少し、`lcgSum1e6` では 0 回になっています。

---

## 9. Phase 3 非同期と WASI 0.3 の AOT 実測結果

`#188` と `#207` に伴い、Phase 3 で追加された自作 `AOT` バックエンドの非同期および WASI 0.3 実行経路について、`CHICORY` バックエンドとの比較計測を実施しました。ここではビルド時生成物、Host JVM の定常呼び出しと初回起動、および Android R8 リリースビルドのサイズを示します。

### 9.1 ビルド時生成物とコンパイル時間

`async-stream`、`async-pipeline`、および `wasi-03` の 3 コンポーネントについて、Apple Silicon macOS 上の OpenJDK 21.0.13 で両バックエンドの生成サイズとビルド時間を比較しました。`CHICORY` では全コンポーネントともインタプリタ実行関数が 0 件でしたが、`.meta` と `plan.json` が出力されます。なお `PrepareAsync` における `CHICORY` 側のビルド時間は `ComponentBuild.run` による分解工程を含む計測であり、`AOT` 側は分解済み出力を再利用して `AotComponentCompiler` と `AotComponentCodegen` のみを計測しています。

| コンポーネントとバックエンド | 関数数 | 分割対象と補助メソッド | 生成クラス数と合計サイズ | メタまたはデータ領域 | ビルド時間 |
| :--- | ---: | :--- | :--- | :--- | ---: |
| `async-stream` Chicory | 16 | — | 6 件 / 91,862 B | `.meta` 604 B / `plan.json` 12,862 B | 2,212 ms |
| `async-stream` AOT | 16 | 0 / 0 | 4 件 / 9,603 B | `.data` 0 B | 124 ms |
| `async-pipeline` Chicory | 217 | — | 12 件 / 270,149 B | `.meta` 11,234 B / `plan.json` 23,765 B | 164 ms |
| `async-pipeline` AOT | 217 | 2 / 5 | 11 件 / 244,765 B | `.data` 7,780 B | 374 ms |
| `wasi-03` Chicory | 206 | — | 12 件 / 282,310 B | `.meta` 15,323 B / `plan.json` 46,580 B | 230 ms |
| `wasi-03` AOT | 206 | 3 / 7 | 10 件 / 267,044 B | `.data` 11,008 B | 223 ms |

`async-stream` の Chicory ビルド時間 2,212 ms には、同一プロセス内で最初に動作する Chicory と `wasm-tools` 関連のウォームアップが含まれます。`AOT` 側では `.meta` と `plan.json` が生成されず、`async-pipeline` と `wasi-03` でも静的初期化用の `.data` のみが出力されます。

### 9.2 Host JVM の定常呼び出しと初回起動

同じ Apple Silicon macOS の OpenJDK 21.0.13 環境で、定常状態の呼び出し中央値と新規 JVM プロセス 9 回の初回起動中央値を計測しました。`async-stream` フィクスチャの `count-up` は解放を行わないバンプアロケータを 1 ページ 64 KiB のメモリ上で使う設計のため、数千回以上の連続呼び出しを行う定常ベンチマークでは `double` と `sum` を対象にしています。`wasi-03` の `run-summary` には 1.0 ms の `monotonic_clock::wait_for` 待機が含まれ、タイマー待機と入出力が支配的なため定常計測では `aot` と `chicory-aot` の 2 系統のみを比較しています。

| 対象とバックエンド | `aot` | `chicory-aot` | `chicory-interp` |
| :--- | ---: | ---: | ---: |
| `async-stream` `double(21)` | 18.5 µs | 19.2 µs | 16.6 µs |
| `async-stream` `sum(32)` | 195.3 µs | 199.1 µs | 219.2 µs |
| `async-pipeline` `process-items(3)` | 114.4 µs | 122.5 µs | 558.5 µs |
| `wasi-03` `run-summary` | 1.98 ms | 1.96 ms | — |

定常状態では、非同期スケジューリングや `run_summary` 内の 1.0 ms タイマー待機が支配的な部分で `aot` と `chicory-aot` が近接しています。一方、新規 JVM プロセスでの初回起動時間は `AOT` が短くなりました。

| 対象とフェーズ | `aot` 中央値 | `chicory-aot` 中央値 |
| :--- | ---: | ---: |
| `async-pipeline` 初回 `open` | 36.25 ms | 99.57 ms |
| `async-pipeline` 初回合計 | 93.66 ms | 149.33 ms |
| `async-pipeline` 2 回目 `open` | 0.33 ms | 1.48 ms |
| `wasi-03` 初回 `open` | 75.03 ms | 123.40 ms |
| `wasi-03` 初回合計 | 135.43 ms | 180.77 ms |
| `wasi-03` 2 回目 `open` | 0.41 ms | 1.50 ms |

### 9.3 Android R8 リリース APK と DEX サイズ

`compileSdk 35`、`minSdk 26`、`JavaVersion.VERSION_17`、`isMinifyEnabled = true`、および `proguard-android-optimize.txt` の条件で、空の `Activity` から非同期エクスポートを呼び出す最小 Android アプリを計測用の一時 composite build 上に構築し、`assembleRelease` の出力サイズを取得しました。対象は `async-pipeline` と `addWasiDependency` を有効にした `wasi-03` で、それぞれ `CHICORY` と `AOT` のリリース APK を計測しています。なおこの計測用プロジェクトは計測後に削除しており、リポジトリ内の常設検証は `Wasm2KtPluginFunctionalTest` が担います。

| 構成とバックエンド | リリース APK | 非圧縮 DEX | DEX クラス数 | DEX メソッド ID | `.meta` と `plan.json` | `.data` 資源 | `wasm2ktCompile` | R8 縮小時間 |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `async-pipeline` Chicory | 313,234 B | 634,020 B | 657 | 3,481 | 34,999 B | 0 B | 0.291 s | 9.941 s |
| `async-pipeline` AOT | 184,337 B | 329,308 B | 375 | 1,832 | 0 B | 7,780 B | 0.495 s | 8.302 s |
| `wasi-03` Chicory | 339,633 B | 677,476 B | 727 | 3,754 | 61,903 B | 0 B | 0.361 s | 7.419 s |
| `wasi-03` AOT | 218,026 B | 398,052 B | 462 | 2,238 | 0 B | 11,008 B | 0.522 s | 4.286 s |

`AOT` の採用により、`async-pipeline` では APK サイズが `313,234 B` から `184,337 B` へ、非圧縮 DEX が `634,020 B` から `329,308 B` へ縮小しました。`wasi-03` でも APK サイズが `339,633 B` から `218,026 B` へ、非圧縮 DEX が `677,476 B` から `398,052 B` へ減っています。ただし、現在の Phase 3 非同期経路は `AotComponentBackend` 経由で `WitWriter`、`WitReader`、`ComponentBackend`、`AsyncAbi`、`CanonicalAbi` を使うため、R8 後の DEX にワイヤ層および非同期 ABI 関連クラスが残存します。このワイヤ層除去の実現性検討は [#206](https://github.com/chikoski/wasm-component-kotlin/issues/206) で実施し、費用対効果と保守負荷および `:runtime-wasi`・`with` 境界の制約を踏まえ、現時点では導入しない方針を [ADR-0025](../adr/0025-async-aot-wire-layer-r8-stripping.md) で決定しました。

---

## 10. Android ART の AOT バックエンドにおける Kotlin・手書き WAT・Rust 製 Wasm コンポーネントの比較

[#212](https://github.com/chikoski/wasm-component-kotlin/issues/212) では、同じ処理を純 Kotlin、手書き WAT の Wasm コンポーネント、および Rust 製 Wasm コンポーネントで実装し、Android ART 上でのオーバーヘッドを計測しました。純 Kotlin と手書き WAT の差から自作 `AOT` バックエンドと Canonical ABI 境界のコストを切り出しています。さらに手書き WAT と Rust 製 Wasm コンポーネントの差から、Rust の標準ライブラリ、アロケータ、`wit-bindgen`、およびコード生成に由来する影響を切り分けています。

### 10.1 計測条件とワークロード

計測はローカルの ARM64 Android 16 エミュレーター `Medium_Phone_API_36.1` 上で実施しました。端末指紋は `google/sdk_gphone64_arm64/emu64a:16/BP41.250916.009.A1/14246511:user/release-keys` です。Wasm の実行には既定の `Wasm2KtBackend.AOT` のみを使用し、`CHICORY` と Wasmtime は対象外としています。

ベンチマークは `samples/android/benchmark` の `OverheadBenchmark` と `OverheadColdStartProbe` で実行しました。定常状態の計測前には `cmd package compile -m speed -f` を実行し、`androidx.benchmark.profiling.mode` を `None` に固定しています。本節の数値はエミュレーター上のものであり、物理実機の絶対値とは異なる点に留意してください。

比較対象として次の 5 つの関数を共通のアルゴリズムで実装しました。

* 最小呼び出し `add`
* 純粋計算 `lcg-sum`
* バイト列集計 `checksum-bytes`
* バイト列変換 `transform-bytes`
* 文字列変換 `uppercase-ascii`

`add` は 32 ビット符号付き整数の加算を行い、呼び出し境界そのものの固定コストを測ります。`lcg-sum` は 100 万回の線形合同法ループを実行し、メモリ確保のない純粋演算を比較します。`checksum-bytes` は FNV-1a 32 ビットハッシュを算出し、入力データの境界転送と読み取り走査を測ります。`transform-bytes` は各バイトを変換して新しいバイト列を返し、出力メモリ確保とリフティングの影響を切り出します。`uppercase-ascii` は UTF-8 文字列中の ASCII 小文字を大文字へ変換し、UTF-16 と UTF-8 の相互変換コストを比較します。

手書き WAT 版の [`overhead-wat`](../../fixtures/src/overhead-wat) は 2 ページ 128 KiB の初期線形メモリを持ち、単純なバンプアロケータを採用しています。`cabi_realloc` は容量不足時の `memory.grow` や古い領域のコピーを伴いつつバンプポインタを進めるのみで、`transform-bytes` と `uppercase-ascii` は戻り値リフティング後の `cabi_post_reset` で、`checksum-bytes` は処理完了時の関数本体内でバンプポインタを `0x100` へ戻します。`add` と `lcg-sum` は線形メモリを確保しません。一方、Rust 版の [`overhead-rust`](../../fixtures/src/overhead-rust) は `wasm32-unknown-unknown`、`wit-bindgen` 0.63.0、`opt-level = 3`、`lto = true`、`strip = true`、および `codegen-units = 1` でビルドし、標準ライブラリ `std` と汎用アロケータ `dlmalloc` を含みます。なお、両者のメモリ確保戦略の違い自体も Rust 処理系がもたらす差の一部として扱います。

### 10.2 定常状態の実行時間とアロケーション回数

`OverheadBenchmark` で 3 者すべての全 30 項目を計測した結果を以下に示します。スカラー引数の定数畳み込みと結果の死コード削除を防ぐため、3 者すべてで非 `final` フィールドからスカラー入力を読み取り、戻り値を共通のアキュムレータへ加算しています。

| ワークロード | Kotlin 中央値 | Kotlin 最小値 | Kotlin アロケーション | WAT AOT 中央値 | WAT AOT 最小値 | WAT AOT アロケーション | Rust AOT 中央値 | Rust AOT 最小値 | Rust AOT アロケーション |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `add` | 0.76 ns | 0.73 ns | 0 回 | 15.17 ns | 14.72 ns | 0 回 | 15.40 ns | 14.77 ns | 0 回 |
| `lcg-sum` 100 万回 | 952.82 µs | 938.13 µs | 0 回 | 962.72 µs | 950.25 µs | 0 回 | 314.33 µs | 305.91 µs | 0 回 |
| `checksum-bytes` 16 B | 5.74 ns | 5.54 ns | 0 回 | 102.68 ns | 100.69 ns | 0 回 | 165.28 ns | 163.11 ns | 0 回 |
| `checksum-bytes` 1 KiB | 906.77 ns | 894.10 ns | 0 回 | 4,009.84 ns | 3,950.02 ns | 0 回 | 1,602.12 ns | 1,578.68 ns | 0 回 |
| `checksum-bytes` 64 KiB | 60.89 µs | 60.21 µs | 0 回 | 255.57 µs | 251.71 µs | 0 回 | 93.49 µs | 92.55 µs | 0 回 |
| `transform-bytes` 16 B | 10.56 ns | 10.09 ns | 1 回 | 135.49 ns | 100.47 ns | 1 回 | 339.81 ns | 332.81 ns | 1 回 |
| `transform-bytes` 1 KiB | 568.86 ns | 530.13 ns | 1 回 | 8,283.21 ns | 8,013.41 ns | 1 回 | 8,239.38 ns | 8,094.10 ns | 1 回 |
| `transform-bytes` 64 KiB | 36.59 µs | 33.23 µs | 1 回 | 522.54 µs | 512.32 µs | 1 回 | 522.45 µs | 509.85 µs | 1 回 |
| `uppercase-ascii` 16 B | 25.62 ns | 22.38 ns | 2 回 | 237.35 ns | 229.66 ns | 3 回 | 410.81 ns | 398.98 ns | 3 回 |
| `uppercase-ascii` 4 KiB | 7.23 µs | 6.87 µs | 2 回 | 40.19 µs | 38.51 µs | 3 回 | 44.91 µs | 43.49 µs | 3 回 |

### 10.3 初回起動時間

新規プロセスごとに `OverheadColdStartProbe` を 9 回実行し、初回呼び出しとセッション構築の経過時間の中央値を算出しました。純 Kotlin は初回関数呼び出しと 2 回目呼び出しを、Wasm コンポーネント 2 種はそれに加えて初回と 2 回目の `openSession` を計測しています。なお、各フェーズの経過時刻を先に記録してからログを出力しているため、`Log.i` の処理時間は各値に含まれません。

| 対象 | 初回 `open` | 初回呼び出し | 初回合計 | 2 回目呼び出し | 2 回目 `open` |
| :--- | ---: | ---: | ---: | ---: | ---: |
| Kotlin | — | 0.034 ms | 0.034 ms | 0.004 ms | — |
| WAT AOT | 0.178 ms | 0.046 ms | 0.224 ms | 0.006 ms | 0.006 ms |
| Rust AOT | 0.326 ms | 0.040 ms | 0.368 ms | 0.005 ms | 0.025 ms |

### 10.4 R8 リリース APK・DEX サイズとメソッド数

`compileSdk 35`、`minSdk 26`、`isMinifyEnabled = true`、および `proguard-android-optimize.txt` の条件で、5 関数すべてを呼び出す最小 Android アプリを 3 構成でビルドしました。`kotlin-only` は `io.github.wasm2kt` を使わず純 Kotlin のみを含み、`wat-aot` と `rust-aot` は既定の `AOT` バックエンドで各 `.wasm` を組み込んでいます。

| 構成 | `.wasm` | リリース APK | 非圧縮 DEX | DEX クラス数 | DEX メソッド ID | `.data` 資源 | 残存するワイヤ系クラス | `.meta` と `plan.json` |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `kotlin-only` | 0 B | 20,870 B | 2,604 B | 1 件 | 22 件 | 0 B | 0 件 | 0 件 |
| `wat-aot` | 1,419 B | 29,987 B | 18,996 B | 16 件 | 120 件 | 0 B | 0 件 | 0 件 |
| `rust-aot` | 12,444 B | 40,276 B | 37,268 B | 19 件 | 168 件 | 184 B | 0 件 | 0 件 |

### 10.5 オーバーヘッドの内訳と考察

Wasm 自作 `AOT` バックエンド自体がもたらす固定オーバーヘッドは、`add` における純 Kotlin の 0.76 ns と手書き WAT の 15.17 ns の差である約 14.41 ns に表れています。これは `enterDirect`、`exitDirect`、`guardGuest`、およびインスタンス参照の経由によるコストです。一方、メモリアロケーション回数は `add`、`lcg-sum`、`checksum-bytes`、および `transform-bytes` で純 Kotlin と同数に抑えられており、`uppercase-ascii` のみ入力文字列の UTF-8 変換用 `ByteArray` 確保により 1 回増加します。

バイト列や文字列の処理では、線形メモリとの往復コピーと境界検査が実行時間差の主因です。`checksum-bytes` では 64 KiB の入力時に純 Kotlin が 60.89 µs であるのに対し、手書き WAT は 255.57 µs となりました。入力データの `LinearMemory.writeBytes` コピーに加え、1 バイト読み取りごとの `LinearMemory` 境界検査が加算されるためです。`transform-bytes` の 64 KiB では入出力両方向のコピーと 1 バイト単位の読み書きが生じるため、純 Kotlin の 36.59 µs に対して手書き WAT は 522.54 µs、Rust は 522.45 µs と両者ほぼ同じ値へ収束しました。

Rust 処理系に由来するオーバーヘッドは、小サイズ呼び出しのメモリ管理、初回起動コスト、およびバイナリサイズに現れています。16 B 入力における手書き WAT と Rust の差は、`checksum-bytes` で 102.68 ns に対して 165.28 ns の約 62.6 ns、`uppercase-ascii` で 237.35 ns に対して 410.81 ns の約 173.5 ns、`transform-bytes` で 135.49 ns に対して 339.81 ns の約 204.3 ns でした。コンパイル済み `overhead-rust.wasm` を検査したところ、Rust 側では各エクスポート先頭の初回初期化ガードに加えて汎用アロケータ `dlmalloc` による `cabi_realloc` と `post-return` 解放、`Vec` の構築と破棄が実行されています。

バイナリサイズと初回起動時間でも Rust 処理系の影響が確認できます。R8 縮小後の比較では、手書き WAT に対して Rust 版は `.wasm` が 1,419 B から 12,444 B へ、非圧縮 DEX が 18,996 B から 37,268 B へ、DEX メソッド ID 数が 120 件から 168 件へ増加しました。`overhead-rust.wasm` には 25 個のコア関数と 184 B の `.data` 静的データが含まれ、初期線形メモリも手書き WAT の 2 ページ 128 KiB に対し Rust 既定の 17 ページ 1,088 KiB が確保されます。この結果、初回 `openSession` は 0.178 ms から 0.326 ms へ、2 回目 `openSession` は 0.006 ms から 0.025 ms へ増加しました。

一方で、最適化コンパイラとしての Rust と LLVM はループ処理で純 Kotlin と手書き WAT を上回る結果も示しました。`lcg-sum` では純 Kotlin の 952.82 µs と手書き WAT の 962.72 µs に対し、Rust は 314.33 µs となりました。`overhead-rust.wasm` の該当関数を解析すると、`opt-level = 3` により 4 回分のループアンローリングと、直列依存を解く式展開が行われています。`checksum-bytes` でも LLVM が FNV-1a ループを 8 回アンローリングしているため、1 KiB と 64 KiB では手書き WAT より Rust のほうが短時間で完了しました。

以上より、自作 `AOT` バックエンドでの Wasm 利用は、スカラー計算や大きなバッファを扱う場合でも呼び出し固定費約 14 ns 程度で動作し、データ転送量が支配的な領域では線形メモリコピーと要素アクセスコストが律速となります。Rust 処理系については、小規模データの往復では汎用アロケータと `wit-bindgen` 境界が約 63 ns から 204 ns の追加コストおよび非圧縮 DEX 18,272 B 分の増加を招く一方、計算主体のホットループでは LLVM の自動最適化が加算分を上回る効果を出す場合があることを確認しました。

---

## 11. LinearMemory 境界検査と AOT 最適化の実測結果

[#225](https://github.com/chikoski/wasm-component-kotlin/issues/225) では、`LinearMemory` の境界検査と拡張方式、および `AOT` コンパイラのロード・ストア命令出力を見直しました。主な変更点は以下の 4 項目です。

* 32 ビット整数演算による境界検査の簡素化
* オフセット 0 命令の専用オーバーロード追加と直接配線
* 論理サイズと物理配列容量の分離による幾何級数的 `grow` 拡張
* `memory.grow` を伴わないメモリのビルド時固定サイズ配列特化

境界検査では、論理メモリ上限を 32,767 ページまでに制限する仕様を前提として、有効アドレス計算と範囲判定を `Long` ではなく 32 ビット `Int` 演算へ置き換えました。負値や加算オーバーフローによる折り返しはトラップ条件へ自然に含まれるため、1 回のロードやストアごとの 64 ビット変換を省けます。あわせて、Wasm 命令の `offset` が 0 の場合は `offset` を加算しない専用オーバーロードを `LinearMemory` と `AotOps` に用意し、`WasmBytecodeEmitter` から直接呼び出す構成にしました。

`LinearMemory.grow` では、論理サイズ `byteLength` と物理配列長 `data.size` を分離しました。物理容量を超える成長時のみ配列を再確保し、1 回の拡張における余剰容量は最大 1,024 ページ、すなわち 64 MiB に制限しています。また、`OutOfMemoryError` が発生した場合は要求ページ数どおりの確保へフォールバックし、仕様どおり `-1` 応答と安定動作を両立させます。さらに、`AotComponentCompiler` と `AotCoreCompiler` がコンポーネント全体で拡張不能と判定したメモリについては、インスタンスクラスに配列フィールド `mem_N_data` を保持し、`AotOps` の `ByteArray` 直接オーバーロードと定数 `memory.size` を生成します。

### 11.1 Host JVM の前後比較と `memory.grow` 計測

Apple Silicon macOS 環境の OpenJDK 21.0.13 上で、実装前後の `:benchmarks:bench` 定常値および `memory.grow` 連続拡張を比較しました。定常呼び出しベンチマークの対象コンポーネントである `arithmetic` と `types` は拡張を行わない固定サイズメモリを持ち、`heavy` は `memory.grow` を含むため固定サイズ特化の対象外です。

| ワークロード `aot/dsl` | 実装前 | 実装後 |
| :--- | ---: | ---: |
| `add(s32, s32)` | 14 ns | 15 ns |
| `echo-name` 5 文字 | 78 ns | 75 ns |
| `echo-bytes` 16 B | 42 ns | 42 ns |
| `echo-bytes` 1 KiB | 72 ns | 72 ns |
| `echo-bytes` 64 KiB | 2.54 µs | 2.77 µs |
| `echo-blob` 1 KiB record | 210 ns | 213 ns |
| `lcg-sum` 100 万回 | 300.15 µs | 306.35 µs |
| `regex-count` 16 B | 41.98 µs | 41.94 µs |
| `regex-count` 14 KiB | 173.56 µs | 169.46 µs |
| `json-roundtrip` 13 KiB | 372.67 µs | 358.86 µs |
| `sort-bytes` 64 KiB | 569.26 µs | 618.68 µs |

Host JVM の定常実行時間は、HotSpot C2 による最適化がもともと効くため、`json-roundtrip` が `372.67 µs` から `358.86 µs` へ、`regex-count` 14 KiB が `173.56 µs` から `169.46 µs` へ短縮した一方、計測揺らぎの範囲内で前後に推移しました。一方、1 ページから 256 ページまで 1 ページずつ 255 回連続で `grow` を呼ぶ比較計測では、毎回厳密サイズを複製する従来方式の `54,256.36 µs` に対し、実装後の同一ハーネス比較で `606.84 µs`、`:benchmarks:bench` 内の `memory / grow` 計測で `595.03 µs` となりました。

### 11.2 Android ART の前後比較と R8 APK・DEX サイズ

ARM64 Android 16 エミュレーター `Medium_Phone_API_36.1` 上で、`OverheadBenchmark`、`OverheadColdStartProbe`、および R8 リリースサイズを実装前後で計測しました。`overhead-wat` と `overhead-rust` はいずれも内部で `memory.grow` を呼ぶため、ここでの差は主に 32 ビット整数境界検査とオフセット 0 専用経路に由来します。なお、実装後の `OverheadBenchmark` 30 件のうち `transformBytes65536_rust_aot`、`checksumBytes16_kotlin`、`add_kotlin`、`uppercaseAscii16_wat_aot`、`transformBytes65536_kotlin` の 5 件は、初回一括計測時に Perfetto トレース出力が端末ストレージ容量の上限へ達したため、領域を整理した上で追加実行して取得しています。

| ART `OverheadBenchmark` 項目 | Kotlin 前 | Kotlin 後 | WAT AOT 前 | WAT AOT 後 | Rust AOT 前 | Rust AOT 後 |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: |
| `add` | 0.74 ns | 0.74 ns | 12.70 ns | 17.36 ns | 13.10 ns | 17.04 ns |
| `lcg-sum` 100 万回 | 948.17 µs | 947.60 µs | 960.39 µs | 955.81 µs | 308.03 µs | 309.51 µs |
| `checksum-bytes` 16 B | 5.92 ns | 5.83 ns | 52.57 ns | 47.02 ns | 90.21 ns | 73.55 ns |
| `checksum-bytes` 1 KiB | 903.08 ns | 901.58 ns | 2,059.90 ns | 1,775.43 ns | 1,487.75 ns | 1,098.51 ns |
| `checksum-bytes` 64 KiB | 60.79 µs | 60.65 µs | 129.61 µs | 113.71 µs | 92.71 µs | 68.03 µs |
| `transform-bytes` 16 B | 10.91 ns | 10.49 ns | 104.68 ns | 104.10 ns | 154.17 ns | 122.78 ns |
| `transform-bytes` 1 KiB | 481.62 ns | 540.54 ns | 3,224.31 ns | 2,231.24 ns | 3,135.10 ns | 1,610.40 ns |
| `transform-bytes` 64 KiB | 34.46 µs | 34.95 µs | 200.99 µs | 140.48 µs | 205.83 µs | 102.90 µs |
| `uppercase-ascii` 16 B | 36.10 ns | 35.95 ns | 166.49 ns | 160.80 ns | 225.01 ns | 191.40 ns |
| `uppercase-ascii` 4 KiB | 7.57 µs | 7.29 µs | 23.78 µs | 21.75 µs | 26.14 µs | 20.21 µs |

メモリアクセスを伴う ART ワークロード全体で実行時間が短縮しました。`transform-bytes` では Rust 版が 1 KiB で `3,135.10 ns` から `1,610.40 ns` へ、64 KiB で `205.83 µs` から `102.90 µs` へ、WAT 版も 1 KiB で `3,224.31 ns` から `2,231.24 ns` へ、64 KiB で `200.99 µs` から `140.48 µs` へ短縮しています。`checksum-bytes` 64 KiB でも Rust 版が `92.71 µs` から `68.03 µs` へ、WAT 版が `129.61 µs` から `113.71 µs` へ改善しました。他方、`add` のような十数ナノ秒の呼び出しはエミュレーター上の計測揺らぎの影響を受けやすく、再計測前の途中ログでは WAT 版が `12.71 ns`、Rust 版が `13.05 ns` でした。

| 対象 | 初回 `open` 前 | 初回 `open` 後 | 初回合計 前 | 初回合計 後 |
| :--- | ---: | ---: | ---: | ---: |
| Kotlin | — | — | 0.028 ms | 0.028 ms |
| WAT AOT | 0.204 ms | 0.179 ms | 0.251 ms | 0.223 ms |
| Rust AOT | 0.298 ms | 0.310 ms | 0.339 ms | 0.355 ms |

| 構成 | APK 前 | APK 後 | DEX 前 | DEX 後 | メソッド 前 | メソッド 後 |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: |
| `kotlin-only` | 20,870 B | 20,870 B | 2,604 B | 2,604 B | 22 件 | 22 件 |
| `wat-aot` | 29,987 B | 30,411 B | 18,996 B | 19,264 B | 120 件 | 122 件 |
| `rust-aot` | 40,276 B | 41,120 B | 37,268 B | 38,624 B | 168 件 | 170 件 |

R8 縮小後のサイズは、`wat-aot` で APK が 424 B、非圧縮 DEX が 268 B、`rust-aot` で APK が 844 B、非圧縮 DEX が 1,356 B、メソッド数が各 2 件増加しました。これは `LinearMemory` のオフセット 0 専用オーバーロード保持に伴う増加であり、既存コードとの互換性を保った範囲に収まっています。

---

## 12. 境界コピー削減とループ配列巻き上げの実測結果

[#216](https://github.com/chikoski/wasm-component-kotlin/issues/216) では、[#225](https://github.com/chikoski/wasm-component-kotlin/issues/225) の構造を基盤として、Canonical ABI 境界のデータコピー削減と実行ループ内における配列参照の巻き上げを実装しました。あわせて 4 バイトと 8 バイトのリトルエンディアン読み書きの代替実装もベンチマークで評価し、採否を判断しました。

採用した改善項目は以下のとおりです。

* `lowerString` と `liftString` における線形メモリ配列への直接符号化および直接検証
* `lowerByteArray` と `liftByteArray` における重複範囲検査と中間配列複製の除去
* 1 バイト境界検査への `Integer.compareUnsigned` 適用とコールドなエラー整形の切り出し
* `memory.grow` および関数呼び出しを含まない関数・ループへの配列参照と `byteLength` の巻き上げ

文字列境界では、`AotComponentRuntime.lowerString` が `DirectCanonicalAbi` の `measureUtf8` や `measureUtf16`、`isLatin1AndValidate` で事前に長さ検証と孤立サロゲート拒否を行います。続いて `cabi_realloc` を呼び出した後に `mem.backingArray()` を取得し、`encodeUtf8Into` や `encodeUtf16LeInto`、`encodeLatin1Into` で線形メモリの配列へ直接書き込みます。同様に `DirectCanonicalAbi.liftString` と `liftByteArray` も `CanonicalMemory.backingByteArrayOrNull` を通じて `memory.byteSize` 基準の範囲検証の後に配列スライスを直接検証および複製します。`AotComponentRuntime.lowerByteArray` も `writeBytesVerified` によって重複範囲検査を省きました。

ループ最適化では、`WasmBytecodeEmitter` が内部に `Call`、`CallIndirect`、`OutlinedCallNode`、および対象メモリの非固定 `MemoryGrow` を含まない純粋なループと関数を検出します。固定サイズメモリでは `mem_N_data` を、拡張可能メモリでは `backingArray` と `byteLength` の組をループ突入前または関数入口で JVM ローカル変数へ読み込み、`AotOps` の固定配列向けメソッドおよび `Bounded` 系メソッドを呼び出します。ループ内の `memory.size` もローカルの `byteLength` から右シフトで算出するため、反復ごとのフィールド参照とメソッド呼び出しが不要です。

### 12.1 4 バイトおよび 8 バイト読み書きの比較評価

Java 17 および Android API 26 互換を保ちつつ 4 バイトと 8 バイトのリトルエンディアンアクセスを高速化できるか調べるため、従来のバイト単位シフトと `ByteBuffer.wrap` に `ByteOrder.LITTLE_ENDIAN` を指定する方式を Host JVM のマイクロベンチマークで比較しました。64 KiB 配列全体に対する 32 ビットおよび 64 ビットの書き込みと読み取り合計の実測値は以下のとおりです。

| アクセス幅と方式 | 64 KiB あたり実行時間 |
| :--- | ---: |
| 32 ビット 手動シフト | 18.85 µs |
| 32 ビット 都度 `ByteBuffer.wrap` | 3.81 µs |
| 32 ビット 事前保持 `ByteBuffer` | 3.72 µs |
| 64 ビット 手動シフト | 10.97 µs |
| 64 ビット 事前保持 `ByteBuffer` | 2.35 µs |

Host JVM のマイクロベンチマークでは `ByteBuffer` 方式が短い時間で完了しましたが、今回は不採用として従来のバイト単位シフトを維持しました。理由の第 1 は、固定サイズメモリ特化および今回のループ配列巻き上げが純粋な `ByteArray` を前提としており、各アクセスでの `ByteBuffer.wrap` は Android ART 上でオブジェクト確保または仮想メソッド呼び出しと `Buffer` 側の境界検査を招く点です。理由の第 2 は、`VarHandle` や `MethodHandles.byteArrayViewVarHandle` の利用には Android API 33 以降が必要であり、API 26 互換要件を満たさないためです。

### 12.2 `#225` からの Host JVM と Android ART 前後比較

Apple Silicon macOS 上の OpenJDK 21.0.13 における `:benchmarks:bench` の `#225` 完了時点と `#216` 実装後の比較は以下のとおりです。

| ワークロード `aot/dsl` | `#225` | `#216` |
| :--- | ---: | ---: |
| `add(s32, s32)` | 15 ns | 14 ns |
| `echo-name` 5 文字 | 75 ns | 50 ns |
| `echo-bytes` 16 B | 42 ns | 42 ns |
| `echo-bytes` 1 KiB | 72 ns | 71 ns |
| `echo-bytes` 64 KiB | 2.77 µs | 2.46 µs |
| `echo-blob` 1 KiB record | 213 ns | 206 ns |
| `lcg-sum` 100 万回 | 306.35 µs | 298.04 µs |
| `regex-count` 16 B | 41.94 µs | 39.45 µs |
| `regex-count` 14 KiB | 169.46 µs | 181.28 µs |
| `json-roundtrip` 13 KiB | 358.86 µs | 354.14 µs |
| `sort-bytes` 64 KiB | 618.68 µs | 584.03 µs |
| 連続 `grow` 1 から 256 ページ | 595.03 µs | 592.29 µs |

Host JVM では `echo-name` が `75 ns` から `50 ns` へ、`echo-bytes` 64 KiB が `2.77 µs` から `2.46 µs` へ、`sort-bytes` が `618.68 µs` から `584.03 µs` へ短縮しました。`lowerString` と `liftString` の一時配列確保を省いた効果が文字列境界に表れています。

同じ ARM64 Android 16 エミュレーター `Medium_Phone_API_36.1` 上で `OverheadBenchmark` 30 項目と `OverheadColdStartProbe`、および R8 リリースサイズを再計測しました。なお `OverheadBenchmark` の実装後計測は端末側ストレージの上限で Perfetto トレース書き込みが `ENOSPC` になるのを避けるため、15 件ずつの 2 バッチと末尾 2 件の追試に分けて取得しています。

| ART `OverheadBenchmark` 項目 | WAT `#225` | WAT `#216` | WAT 確保数変化 | Rust `#225` | Rust `#216` | Rust 確保数変化 | Kotlin `#216` | Kotlin 確保数 |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `add` | 17.36 ns | 12.26 ns | 0 → 0 | 17.04 ns | 12.98 ns | 0 → 0 | 0.77 ns | 0 |
| `lcg-sum` 100 万回 | 955.81 µs | 952.18 µs | 0 → 0 | 309.51 µs | 307.09 µs | 0 → 0 | 944.41 µs | 0 |
| `checksum-bytes` 16 B | 47.02 ns | 34.26 ns | 0 → 0 | 73.55 ns | 63.69 ns | 0 → 0 | 5.65 ns | 0 |
| `checksum-bytes` 1 KiB | 1,775.43 ns | 1,035.16 ns | 0 → 0 | 1,098.51 ns | 990.87 ns | 0 → 0 | 899.93 ns | 0 |
| `checksum-bytes` 64 KiB | 113.71 µs | 64.97 µs | 0 → 0 | 68.03 µs | 61.66 µs | 0 → 0 | 60.52 µs | 0 |
| `transform-bytes` 16 B | 104.10 ns | 65.25 ns | 1 → 1 | 122.78 ns | 93.16 ns | 1 → 1 | 11.33 ns | 1 |
| `transform-bytes` 1 KiB | 2,231.24 ns | 1,310.28 ns | 1 → 1 | 1,610.40 ns | 679.89 ns | 1 → 1 | 547.08 ns | 1 |
| `transform-bytes` 64 KiB | 140.48 µs | 82.15 µs | 1 → 1 | 102.90 µs | 39.62 µs | 1 → 1 | 35.97 µs | 1 |
| `uppercase-ascii` 16 B | 160.80 ns | 129.11 ns | 3 → 1 | 191.40 ns | 155.74 ns | 3 → 1 | 35.24 ns | 2 |
| `uppercase-ascii` 4 KiB | 21.75 µs | 16.42 µs | 3 → 1 | 20.21 µs | 13.83 µs | 3 → 1 | 7.44 µs | 2 |

ART 上のバイト列および文字列ワークロード全体で実行時間とアロケーション回数が減少しました。`checksum-bytes` 64 KiB では WAT 版が `113.71 µs` から `64.97 µs` へ、Rust 版が `68.03 µs` から `61.66 µs` へ短縮し、純 Kotlin の `60.52 µs` に近づいています。`transform-bytes` 64 KiB でも Rust 版が `102.90 µs` から `39.62 µs` へ、WAT 版が `140.48 µs` から `82.15 µs` へ改善しました。`uppercase-ascii` は WAT 版と Rust 版の双方で 1 呼び出しあたりのアロケーション回数が 3 回から戻り値 `String` 生成分のみの 1 回へ減り、実行時間も 4 KiB の Rust 版で `20.21 µs` から `13.83 µs` へ短縮しました。

| 対象 | 初回 `open` 前 | 初回 `open` 後 | 初回合計 前 | 初回合計 後 |
| :--- | ---: | ---: | ---: | ---: |
| Kotlin | — | — | 0.028 ms | 0.028 ms |
| WAT AOT | 0.179 ms | 0.188 ms | 0.223 ms | 0.235 ms |
| Rust AOT | 0.310 ms | 0.311 ms | 0.355 ms | 0.357 ms |

| 構成 | APK 前 | APK 後 | DEX 前 | DEX 後 | メソッド 前 | メソッド 後 |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: |
| `kotlin-only` | 20,870 B | 20,870 B | 2,604 B | 2,604 B | 22 件 | 22 件 |
| `wat-aot` | 30,411 B | 30,067 B | 19,264 B | 19,016 B | 122 件 | 120 件 |
| `rust-aot` | 41,120 B | 41,692 B | 38,624 B | 39,900 B | 170 件 | 175 件 |

初回起動時間は `#225` と同等に推移しました。R8 縮小後のサイズは、`wat-aot` でループ巻き上げにより通常の `LinearMemory` 経路が減った結果、APK が 344 B、非圧縮 DEX が 248 B 減少しました。`rust-aot` では `Bounded` 系ヘルパーの併用に伴い APK が 572 B、非圧縮 DEX が 1,276 B、メソッド数が 5 件増加しています。

---

## 13. AOT 定常呼び出し固定オーバーヘッド削減の実測結果

[#215](https://github.com/chikoski/wasm-component-kotlin/issues/215) では、エクスポート呼び出しごとの固定処理を見直し、定常パスの分岐数とインライン展開バイトコード量を削減しました。

採用した改善項目は以下のとおりです。

* `ComponentGuard` の状態フラグ統合とコールドパス分離
* `EnterSyncCall` 不在コンポーネント向けの `syncCallStack` 経路省略
* 非トラップフラットリフトに対する第 2 の `rt.guardGuest` 削減
* `AotComponentRuntime.guardGuest` の例外処理コールドパス分離

状態管理では、`ComponentGuard` の `closed`、`poisoned`、および `entered` の状態を単一の整数ビットフラグ `stateFlags` へ統合し、入口判定を 1 分岐へまとめました。例外生成と例外分類は非インラインのコールドパスへ切り出し、終了時はビットマスク解除によって `FLAG_POISONED` と `FLAG_CLOSED` を保持します。合成コンポーネント用の `enter-sync-call` トランポリンを含まないコンポーネントでは、`DirectAotComponentEmitter` が `enterDirectNoSync` と `exitDirectNoSync` を出力し、`syncDepth` 変数と `cleanupSyncCalls` の呼び出しを省きます。さらに、結果がフラット 1 スロット以内かつトラップし得ないプリミティブや 32 ビット以下の `Flags`、およびそれらのみで構成される `Record` と `Tuple` では、戻り値リフト側の重複した `rt.guardGuest` を省略しました。`AotComponentRuntime.guardGuest` 自体も例外分類と `onPoison` 通知を非インラインの `failGuest` へ移し、呼び出し側へ展開されるバイトコードを最小の `try` と `catch` のみに縮小しています。

### 13.1 Host JVM の前後比較

Apple Silicon macOS 上の OpenJDK 21.0.13.0.2 において、同一コミット基準の実装前後で `:benchmarks:bench` の定常呼び出し時間を比較しました。Android エミュレーターおよび実機が接続されていない環境で計測したため、Android ART の実測値と R8 APK・DEX サイズの前後比較は本環境では未取得です。

| ワークロード `aot/dsl` | 実装前 | 実装後 |
| :--- | ---: | ---: |
| `add(s32, s32)` | 14.5 ns | 14.2 ns |
| `echo-name` 5 文字 | 55.8 ns | 48.9 ns |
| `echo-bytes` 16 B | 41.7 ns | 41.9 ns |
| `echo-bytes` 1 KiB | 70.8 ns | 73.6 ns |
| `echo-bytes` 64 KiB | 2,501.4 ns | 2,813.0 ns |
| `echo-blob` 1 KiB record | 204.1 ns | 203.9 ns |
| `lcg-sum` 100 万回 | 300.93 µs | 356.37 µs |
| `regex-count` 16 B | 41.22 µs | 41.69 µs |
| `regex-count` 14 KiB | 185.85 µs | 169.30 µs |
| `json-roundtrip` 13 KiB | 356.03 µs | 342.89 µs |
| `sort-bytes` 64 KiB | 586.91 µs | 588.35 µs |
| 連続 `grow` 1 から 256 ページ | 595.67 µs | 595.04 µs |

Host JVM では HotSpot C2 がすでに多くの境界検査を最適化していたため、`add(s32, s32)` の中央値は `14.5 ns` から `14.2 ns` へ、最小値は `14.2 ns` から `13.4 ns` への推移にとどまりました。`echo-name` は `55.8 ns` から `48.9 ns` へ短縮した一方、`echo-bytes` 64 KiB や `lcg-sum` は実行ごとの計測揺らぎの範囲で前後しています。Android ART 上での定常呼び出し時間と R8 サイズへの効果確認は、エミュレーターまたは実機を用いた後続計測で評価します。

---

## 14. `wit-bindgen` 境界の `cabi_realloc` 直接呼び出しと `guardGuest` 統合の実測結果

[#217](https://github.com/chikoski/wasm-component-kotlin/issues/217) では、ホスト側の静的配線コード生成器である `DirectAotComponentEmitter` に対して境界呼び出しの最適化を実施しました。対象は `cabi_realloc` 呼び出し経路、`guardGuest` の展開構造、および `mayLeave` 遷移制御の 3 点です。

実装した変更項目は以下のとおりです。

* `cabi_realloc` の直接静的呼び出し化と未使用 `AotRealloc` ラッパーの除去
* エクスポート呼び出しにおける `guardGuest` ブロックの統合
* ホスト離脱不能コンポーネントに対する `mayLeave` 遷移の省略

1 つ目の改善では、`BuildInitializer.ExtractRealloc` からプライベート補助関数 `__alloc_<idx>` を生成し、`cabi_realloc` を静的に直接呼び出す形へ改めました。従来の `realloc_N: AotRealloc` フィールドとラムダ生成は、ADR-0014 のマップ済み import を持つコンポーネントのみへ限定しています。さらに文字列とバイト列のローワリングでは、ビルド時に確定する文字列エンコーディングへ特化し、`packPtrLen` による 64 ビットパックと実行時エンコーディング分岐を取り除きました。なお、`cabi_realloc` 内部での `memory.grow` による配列差し替えを反映するため、`mem.backingArray()` は `__alloc_<idx>` の呼び出し完了後に取得しています。

2 つ目の改善では、`buildDirectExportFun` 内のエクスポート本体呼び出し、`checkBorrowsDropped`、所有ハンドル移動マーク、戻り値リフティング、および `post-return` 実行を単一の `rt.guardGuest` ブロックへ統合しました。ホスト引数側の検証である `measureUtf8` や `checkLowerListLength`、`lowerChar`、および `checkLowerFlags*` は引き続き `guardGuest` の外に配置しています。これにより不正なホスト引数はインスタンスをポイズンせず、一方で戻り値リフティングと `post-return` に重複していた `try` と `catch` の例外テーブルを削減しました。

3 つ目の改善では、ホスト離脱を行い得るトランポリン群およびマップ済み import の有無からビルド時に `canLeave` を判定する仕組みを導入しました。対象は `LowerImport`、`ResourceNew`、`ResourceDrop`、および `enter-sync-call` と `exit-sync-call` 以外の `Async` です。これらを持たないコンポーネントでは `__alloc_<idx>` と `post-return` の周囲から `rt.guard.withoutLeaving` のフィールド書き換えと `try` および `finally` を省いています。離脱経路を持つコンポーネントでは従来どおり `withoutLeaving` を維持します。

### 14.1 Host JVM と R8 リリースサイズの前後比較

Apple Silicon macOS 上の OpenJDK 21.0.13.0.2 において、同一コミット基準の実装前後で `:benchmarks:bench` と `measure-overhead-r8-size.sh` を計測しました。本環境には Android エミュレーターおよび実機が接続されていないため、Android ART 上での定常呼び出し時間と初回起動時間の前後比較は未実施です。

| ワークロード `aot/dsl` | 実装前 | 実装後 |
| :--- | ---: | ---: |
| `add(s32, s32)` | 13.9 ns | 14.8 ns |
| `echo-name` 5 文字 | 52.2 ns | 46.3 ns |
| `echo-bytes` 16 B | 41.9 ns | 40.5 ns |
| `echo-bytes` 1 KiB | 80.0 ns | 69.1 ns |
| `echo-bytes` 64 KiB | 2,797.6 ns | 2,533.1 ns |
| `echo-blob` 1 KiB record | 206.5 ns | 202.3 ns |

Host JVM 上の `aot/dsl` では、`echo-name` の中央値が `52.2 ns` から `46.3 ns` へ、`echo-bytes` 1 KiB が `80.0 ns` から `69.1 ns` へ、`echo-bytes` 64 KiB が `2,797.6 ns` から `2,533.1 ns` へ短縮しました。`echo-blob` も `206.5 ns` から `202.3 ns` へ、`echo-bytes` 16 B も `41.9 ns` から `40.5 ns` へ推移しています。一方、整数のみの `add` は `13.9 ns` から `14.8 ns` となり、おおむね横ばいの結果でした。

Android R8 縮小後のリリースサイズ比較は以下のとおりです。

| 構成 | APK 前 | APK 後 | DEX 前 | DEX 後 | クラス 前 | クラス 後 | メソッド 前 | メソッド 後 |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `kotlin-only` | 20,870 B | 20,870 B | 2,604 B | 2,604 B | 1 件 | 1 件 | 22 件 | 22 件 |
| `wat-aot` | 29,275 B | 29,043 B | 16,604 B | 16,240 B | 16 件 | 15 件 | 119 件 | 117 件 |
| `rust-aot` | 41,128 B | 41,080 B | 37,496 B | 37,096 B | 20 件 | 19 件 | 177 件 | 176 件 |

R8 縮小後の結果では、`AotRealloc` ラムダクラスの除去により `wat-aot` と `rust-aot` の双方で DEX クラス数が 1 件減少し、メソッド数も `wat-aot` で 2 件、`rust-aot` で 1 件減りました。非圧縮 DEX サイズは `wat-aot` で 364 B、`rust-aot` で 400 B 縮小しています。APK 全体のサイズは `wat-aot` で 232 B、`rust-aot` で 48 B の減少となりました。なお、`wire_classes` と `meta_or_plan` はいずれも前後とも 0 件を維持しています。

---

## 15. Rust ゲスト側ビルド最適化の検証結果

[#233](https://github.com/chikoski/wasm-component-kotlin/issues/233) では、[#217](https://github.com/chikoski/wasm-component-kotlin/issues/217) によるホスト側境界最適化を統合した `origin/main` を基準として、Rust 製 Wasm コンポーネントのゲスト側ビルド設定が初期メモリ量、バイナリサイズ、および定常呼び出し時間へ与える影響を評価しました。既存の標準 `std` ベースライン `fixtures/overhead-rust.wasm` は変更せず、同一の `overhead.wit` 5 関数を実装する 4 種類の比較構成を [`fixtures/src/overhead-rust-opt`](../../fixtures/src/overhead-rust-opt) へ追加しています。

検証した比較対象は以下の 4 構成です。

* `rust-stack64k-aot`
* `rust-talc-aot`
* `rust-lolalloc-aot`
* `rust-bump-aot`

`rust-stack64k-aot` は標準 `std` と `dlmalloc` を維持したままリンカ引数 `-C link-arg=-zstack-size=65536` でスタックを 1 MiB から 64 KiB へ縮小した構成です。`rust-talc-aot`、`rust-lolalloc-aot`、および `rust-bump-aot` はいずれも 64 KiB スタックに加えて `#![no_std]` 化と `wit-bindgen` の `disable_run_ctors_once_workaround: true` を適用し、アロケータにそれぞれ `talc` 5.2.0、`lol_alloc` 0.4.1、および生存カウントがゼロで初期化するリセット型バンプアロケータを採用しています。なお、本計測環境には `wasm-opt` が未導入であったため、Binaryen による事後最適化の差分は未計測です。ガイドとトレードオフの詳細は [コンポーネント作者向けガイド](../guides/authoring-components.md) にまとめています。

### 15.1 生成バイナリと Android R8 リリースサイズの比較

`rustc` 1.100.1 と `wasm-tools` 1.258.0 で生成した各コンポーネントの構造と、#217 統合後の `measure-overhead-r8-size.sh` による R8 縮小後サイズは以下のとおりです。

| 構成 | `.wasm` サイズ | コア関数数 | `.data` サイズ | 初期ページ数 | APK サイズ | 非圧縮 DEX サイズ | DEX クラス数 | DEX メソッド数 |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `kotlin-only` | 0 B | — | 0 B | — | 20,870 B | 2,604 B | 1 件 | 22 件 |
| `wat-aot` | 1,419 B | 7 件 | 0 B | 2 ページ | 29,043 B | 16,240 B | 15 件 | 117 件 |
| `rust-aot` | 12,444 B | 25 件 | 186 B | 17 ページ | 41,080 B | 37,096 B | 19 件 | 176 件 |
| `rust-stack64k-aot` | 17,547 B | 50 件 | 1,117 B | 2 ページ | 45,321 B | 45,804 B | 19 件 | 205 件 |
| `rust-talc-aot` | 4,868 B | 11 件 | 12 B | 2 ページ | 34,173 B | 25,156 B | 18 件 | 161 件 |
| `rust-lolalloc-aot` | 4,051 B | 11 件 | 23 B | 2 ページ | 33,265 B | 23,944 B | 18 件 | 157 件 |
| `rust-bump-aot` | 2,542 B | 8 件 | 12 B | 2 ページ | 31,617 B | 20,812 B | 18 件 | 146 件 |

全構成で `wire_classes` と `meta_or_plan` は 0 件でした。`-zstack-size=65536` の適用により、初期線形メモリは全最適化構成で 17 ページ 1,088 KiB から 2 ページ 128 KiB へ減っています。

比較にあたってはツールチェイン差の切り分けに注意が必要です。既存の事前ビルド済み `rust-aot` は旧バージョンのコンパイラで生成されており、12,444 B、25 関数、`.data` 186 B ですが、同じ `fixtures/src/overhead-rust` を本環境の `rustc` 1.100.1 で再ビルドすると 17,550 B、50 関数、`.data` 1,119 B、初期 17 ページへ増加します。そのため、`rust-aot` との直接比較はコンパイラ版の差を含み、同一ツールチェイン下での実質的な比較基準は 1.100.1 で再ビルドしたベースラインまたは `rust-stack64k-aot` となります。

`no_std` 構成と軽量アロケータを用いた 3 構成では、パニック文字列整形や `dlmalloc` のコードが除かれ、同一ツールチェインの `rust-stack64k-aot` 比および事前ビルド済み `rust-aot` 比のいずれでも `.wasm` サイズ、DEX サイズ、およびメソッド数が縮小しました。最も小さい `rust-bump-aot` では非圧縮 DEX が `rust-aot` 比で `37,096 B` から `20,812 B` へ、メソッド数が 176 件から 146 件へ減少しています。

### 15.2 Host JVM 定常呼び出し時間とセッション生成の比較

Apple Silicon macOS 上の OpenJDK 21.0.13.0.2 において、`:benchmarks:benchOverhead` で純 Kotlin、WAT AOT、標準 Rust、および最適化 Rust 4 構成を比較しました。なお、本環境は `adb devices` で接続端末が 0 件のため、Android ART エミュレーターおよび実機での `OverheadBenchmark` と `OverheadColdStartProbe` の比較計測は未実施です。

| ワークロード | `kotlin` | `wat-aot` | `rust-aot` | `rust-stack64k-aot` | `rust-talc-aot` | `rust-lolalloc-aot` | `rust-bump-aot` |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `add` | 10.1 ns | 15.0 ns | 16.5 ns | 16.5 ns | 16.1 ns | 16.2 ns | 16.2 ns |
| `lcg-sum` 100 万回 | 317.10 µs | 936.47 µs | 295.13 µs | 296.48 µs | 295.76 µs | 296.20 µs | 296.54 µs |
| `checksum-bytes` 16 B | 17.3 ns | 31.3 ns | 41.3 ns | 39.4 ns | 57.2 ns | 29.0 ns | 25.5 ns |
| `checksum-bytes` 1 KiB | 894.3 ns | 934.3 ns | 963.7 ns | 963.4 ns | 982.4 ns | 949.8 ns | 949.5 ns |
| `checksum-bytes` 64 KiB | 59.82 µs | 60.32 µs | 60.80 µs | 60.86 µs | 60.59 µs | 60.49 µs | 60.68 µs |
| `transform-bytes` 16 B | 17.9 ns | 29.0 ns | 41.5 ns | 39.6 ns | 66.3 ns | 41.8 ns | 30.6 ns |
| `transform-bytes` 1 KiB | 98.0 ns | 463.2 ns | 346.1 ns | 347.8 ns | 375.2 ns | 340.6 ns | 336.5 ns |
| `transform-bytes` 64 KiB | 5.37 µs | 29.92 µs | 20.93 µs | 20.97 µs | 20.72 µs | 20.68 µs | 20.67 µs |
| `uppercase-ascii` 16 B | 23.8 ns | 43.9 ns | 79.7 ns | 75.7 ns | 87.6 ns | 59.5 ns | 48.9 ns |
| `uppercase-ascii` 4 KiB | 2.61 µs | 6.74 µs | 11.38 µs | 10.43 µs | 6.60 µs | 6.62 µs | 6.65 µs |
| `open-close-session` | — | 1.44 µs | 28.74 µs | 20.22 µs | 19.69 µs | 19.92 µs | 19.67 µs |

`open-close-session` は、初期線形メモリを 17 ページから 2 ページへ減らした全 4 構成で `28.74 µs` から `19.67〜20.22 µs` へ短縮しました。一方で、同じく 2 ページである `wat-aot` の `1.44 µs` との差は残っており、初期ページ数以外の初期化要因も影響しているものの、具体的な要因の切り分けは未実施です。`no_std` と軽量アロケータを組み合わせた 3 構成では `uppercase-ascii` 4 KiB も `11.38 µs` から `6.60〜6.65 µs` へ下がり、`wat-aot` の `6.74 µs` と同水準になっています。また、いずれの最適化構成も `opt-level = 3` を維持しているため、`lcg-sum` の `295.76〜296.54 µs` や 64 KiB 処理のループ最適化は損なわれませんでした。

16 B の小サイズ入力ではアロケータごとの特性差が明確に表れました。`rust-bump-aot` は `checksum-bytes` 16 B で `25.5 ns`、`transform-bytes` 16 B で `30.6 ns`、`uppercase-ascii` 16 B で `48.9 ns` となり、`rust-aot` 比で境界と確保の時間を短縮しました。`rust-lolalloc-aot` も `checksum-bytes` 16 B で `29.0 ns`、`uppercase-ascii` 16 B で `59.5 ns` へ短縮しています。一方、汎用ビニング機構を持つ `rust-talc-aot` は、16 B の単発確保と解放を毎呼び出しで行う経路において `checksum-bytes` 16 B が `57.2 ns`、`transform-bytes` 16 B が `66.3 ns` となり、`dlmalloc` より長くなりました。

---

## 16. `wasm-opt` 適用によるサイズと実行速度の比較結果

[#236](https://github.com/chikoski/wasm-component-kotlin/issues/236) では、第 15 節の比較構成群および同一 `rustc` で再ビルドした標準 `std` 構成に対し、`wasm-tools component new` の前段で Binaryen の `wasm-opt` を適用した場合のバイナリ構造、Android R8 縮小後サイズ、Host JVM 定常速度、および Android ART 性能を比較しました。既存の `fixtures/overhead-rust.wasm` と第 15 節の未適用バリアント群はそのまま保持し、`-Os`、`-Oz`、および `-O3` に `--strip-debug` を組み合わせた構成を並べて評価しています。

使用したツールチェインは `rustc` 1.100.1、`wasm-tools` 1.258.0、および `wasm-opt` version 134 です。`rustc` 1.100.1 の `wasm32-unknown-unknown` 出力は `memory.copy` 命令を含むため、`wasm-opt` 側では `--enable-bulk-memory-opt` の指定が必須でした。あわせて `--enable-multivalue`、`--enable-mutable-globals`、`--enable-nontrapping-float-to-int`、および `--enable-sign-ext` を有効にして最適化しています。比較対象の `overhead-rust-opt` 系 8 構成は `fixtures/src/overhead-rust-opt/build.sh --with-wasm-opt` で再生成でき、通常の Gradle ビルドや CI に `wasm-opt` 依存は加えていません。

### 16.1 最適化オプションごとのバイナリ構造差分

各構成へ `wasm-opt` の `-Os`、`-Oz`、および `-O3` と `--strip-debug` を適用し、`wasm-tools component new` と `wasm-tools validate` を通過したコンポーネントの `.wasm` サイズ、コア関数数、`.data` サイズ、および初期線形メモリページ数を以下に示します。`rust-std-1.100` は `fixtures/src/overhead-rust` を `rustc` 1.100.1 で再ビルドした基準です。

| 構成と最適化オプション | `.wasm` サイズ | コア関数数 | `.data` サイズ | 初期ページ数 |
| :--- | ---: | ---: | ---: | ---: |
| `rust-std-1.100` 未適用 | 17,550 B | 50 件 | 1,119 B | 17 ページ |
| `rust-std-1.100` `-Os`・`-Oz` | 15,358 B | 37 件 | 659 B | 17 ページ |
| `rust-std-1.100` `-O3` | 15,361 B | 36 件 | 659 B | 17 ページ |
| `rust-stack64k` 未適用 | 17,547 B | 50 件 | 1,117 B | 2 ページ |
| `rust-stack64k` `-Os`・`-Oz` | 14,970 B | 37 件 | 657 B | 2 ページ |
| `rust-stack64k` `-O3` | 14,971 B | 36 件 | 657 B | 2 ページ |
| `rust-talc` 未適用 | 4,868 B | 11 件 | 12 B | 2 ページ |
| `rust-talc` `-Os`・`-Oz` | 4,522 B | 11 件 | 9 B | 2 ページ |
| `rust-talc` `-O3` | 4,525 B | 11 件 | 9 B | 2 ページ |
| `rust-lolalloc` 未適用 | 4,051 B | 11 件 | 23 B | 2 ページ |
| `rust-lolalloc` `-Os` | 3,860 B | 10 件 | 20 B | 2 ページ |
| `rust-lolalloc` `-Oz`・`-O3` | 3,858 B | 10 件 | 20 B | 2 ページ |
| `rust-bump` 未適用 | 2,542 B | 8 件 | 12 B | 2 ページ |
| `rust-bump` `-Os`・`-Oz`・`-O3` | 2,414 B | 8 件 | 9 B | 2 ページ |

小規模な `no_std` 構成では最適化パスの収束が近く、`rust-bump` は `-Os`、`-Oz`、および `-O3` がバイト単位で同一のバイナリになりました。`rust-talc` は `-Os` と `-Oz` が同一で、`rust-lolalloc` は `-Oz` と `-O3` が同一です。いずれの構成でも `memory-packing` によりアクティブデータセグメントの先頭や末尾のゼロ列が除かれ、`.data` サイズが減りました。`rust-std-1.100` と `rust-stack64k` では `.wasm` サイズが約 12〜15% 減少し、コア関数数も 50 件から 36〜37 件へ減っています。また、`talc`、`lol_alloc`、およびリセット型バンプアロケータでは間接呼び出しが存在しないため、`wasm-opt` により未使用の `table` と `elem` セグメントが除去されました。

### 16.2 R8 縮小後の APK と DEX サイズ比較

`samples/android/benchmark/measure-overhead-r8-size.sh` を用いて、Android SDK 35、`minSdk 26`、AGP `9.5.3`、Kotlin `2.5.0`、`isMinifyEnabled = true` の条件で R8 縮小後サイズを計測しました。`rust-std-1.100` 系は同スクリプトと同一のアプリ雛形を用いて同一コミット上で個別に計測しています。全構成で `wire_classes` と `meta_or_plan` は 0 件でした。

| 構成 | `.wasm` サイズ | APK サイズ | 非圧縮 DEX サイズ | DEX クラス数 | DEX メソッド数 | `.data` 資源 |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: |
| `kotlin-only` | 0 B | 20,902 B | 2,604 B | 1 件 | 22 件 | 0 B |
| `wat-aot` | 1,419 B | 29,043 B | 16,240 B | 15 件 | 117 件 | 0 B |
| `rust-aot` | 12,444 B | 41,080 B | 37,096 B | 19 件 | 176 件 | 184 B |
| `rust-std-1.100` 未適用 | 17,550 B | 45,261 B | 45,760 B | 19 件 | 205 件 | 1,112 B |
| `rust-std-1.100-wasmopt` `-Os`・`-Oz` | 15,358 B | 45,105 B | 45,468 B | 19 件 | 204 件 | 653 B |
| `rust-std-1.100-wasmopt` `-O3` | 15,361 B | 45,073 B | 45,384 B | 19 件 | 204 件 | 653 B |
| `rust-stack64k-aot` | 17,547 B | 45,321 B | 45,804 B | 19 件 | 205 件 | 1,112 B |
| `rust-stack64k-wasmopt-aot` `-Os` | 14,970 B | 45,244 B | 45,540 B | 19 件 | 204 件 | 653 B |
| `rust-stack64k-wasmopt-oz-aot` `-Oz` | 14,970 B | 45,269 B | 45,552 B | 19 件 | 204 件 | 653 B |
| `rust-stack64k-wasmopt-o3-aot` `-O3` | 14,971 B | 45,213 B | 45,468 B | 19 件 | 204 件 | 653 B |
| `rust-talc-aot` | 4,868 B | 34,173 B | 25,156 B | 18 件 | 161 件 | 12 B |
| `rust-talc-wasmopt-aot` `-Os`・`-Oz` | 4,522 B | 33,824 B | 23,872 B | 16 件 | 152 件 | 9 B |
| `rust-talc-wasmopt-o3-aot` `-O3` | 4,525 B | 33,793 B | 23,788 B | 16 件 | 152 件 | 9 B |
| `rust-lolalloc-aot` | 4,051 B | 33,265 B | 23,944 B | 18 件 | 157 件 | 20 B |
| `rust-lolalloc-wasmopt-aot` `-Os` | 3,860 B | 32,756 B | 22,664 B | 16 件 | 147 件 | 17 B |
| `rust-lolalloc-wasmopt-oz-aot` `-Oz`・`-O3` | 3,858 B | 32,773 B | 22,672 B | 16 件 | 147 件 | 17 B |
| `rust-bump-aot` | 2,542 B | 31,617 B | 20,812 B | 18 件 | 146 件 | 12 B |
| `rust-bump-wasmopt-aot` `-Os`・`-Oz`・`-O3` | 2,414 B | 31,204 B | 19,724 B | 16 件 | 139 件 | 9 B |

`no_std` 構成では `wasm-opt` によって未使用の `table` と `elem` セグメントが取り除かれた結果、AOT コンパイラが関数テーブルと間接呼び出しディスパッチ用のクラスを出力しなくなりました。これにより DEX クラス数が 18 件から 16 件へ減少し、DEX メソッド数も `rust-talc` で 9 件、`rust-lolalloc` で 10 件、`rust-bump` で 7 件減りました。`rust-bump-wasmopt-aot` では非圧縮 DEX サイズが `20,812 B` から `19,724 B` へ縮小しています。`rust-stack64k` では `dlmalloc` が関数テーブルを参照するためクラス数 19 件は維持された一方、`.data` 資源が `1,112 B` から `653 B` へ減少し、`-O3` 版では `or` 連鎖の短絡分岐化などにより DEX サイズが `45,804 B` から `45,468 B` へ下がりました。なお、すべての `wasm-opt` 適用済み構成について `AotOverheadParityTest` と `OverheadParityTest` で出力一致、`memory.grow` 動作、および反復時の線形メモリ上限維持を確認しています。

### 16.3 Host JVM における定常呼び出し時間とセッション生成

Apple Silicon macOS 上の OpenJDK 21.0.13.0.2 環境で `./gradlew -Pwasm2kt.bench :benchmarks:benchOverhead` を実行し、全 14 構成の定常呼び出し時間と `open-close-session` を同一プロセスで比較しました。

| ワークロード | `rust-stack64k` 未適用 | `rust-stack64k` `-Os` | `rust-stack64k` `-Oz` | `rust-stack64k` `-O3` | `rust-talc` 未適用 | `rust-talc` `-Os` | `rust-talc` `-O3` |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `add` | 16.7 ns | 16.6 ns | 16.1 ns | 16.4 ns | 15.9 ns | 16.1 ns | 16.0 ns |
| `lcg-sum` 100 万回 | 301.11 µs | 300.11 µs | 300.94 µs | 300.75 µs | 299.30 µs | 298.73 µs | 299.26 µs |
| `checksum-bytes` 16 B | 39.3 ns | 37.8 ns | 38.7 ns | 38.6 ns | 58.6 ns | 59.7 ns | 59.7 ns |
| `checksum-bytes` 1 KiB | 961.2 ns | 960.6 ns | 960.3 ns | 957.4 ns | 970.1 ns | 970.6 ns | 970.1 ns |
| `checksum-bytes` 64 KiB | 60.84 µs | 60.94 µs | 60.99 µs | 61.03 µs | 60.31 µs | 60.61 µs | 60.70 µs |
| `transform-bytes` 16 B | 38.6 ns | 38.7 ns | 39.5 ns | 39.3 ns | 63.4 ns | 61.5 ns | 62.5 ns |
| `transform-bytes` 1 KiB | 349.4 ns | 345.6 ns | 350.1 ns | 345.2 ns | 374.0 ns | 372.0 ns | 375.5 ns |
| `transform-bytes` 64 KiB | 21.18 µs | 21.14 µs | 21.10 µs | 21.08 µs | 20.88 µs | 20.88 µs | 20.88 µs |
| `uppercase-ascii` 16 B | 72.2 ns | 60.5 ns | 60.5 ns | 60.5 ns | 83.9 ns | 82.3 ns | 84.2 ns |
| `uppercase-ascii` 4 KiB | 10.04 µs | 6.67 µs | 6.65 µs | 6.63 µs | 6.57 µs | 6.58 µs | 6.59 µs |
| `open-close-session` | 20.54 µs | 20.90 µs | 21.17 µs | 21.08 µs | 20.02 µs | 20.36 µs | 20.54 µs |

| ワークロード | `rust-lolalloc` 未適用 | `rust-lolalloc` `-Os` | `rust-lolalloc` `-Oz` | `rust-bump` 未適用 | `rust-bump` `-Os` | `wat-aot` | `rust-aot` |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `add` | 16.1 ns | 16.0 ns | 16.1 ns | 15.9 ns | 16.1 ns | 15.5 ns | 16.5 ns |
| `lcg-sum` 100 万回 | 298.99 µs | 298.95 µs | 298.71 µs | 299.02 µs | 300.59 µs | 941.47 µs | 302.76 µs |
| `checksum-bytes` 16 B | 28.7 ns | 27.8 ns | 28.5 ns | 29.9 ns | 29.1 ns | 30.0 ns | 41.9 ns |
| `checksum-bytes` 1 KiB | 946.4 ns | 943.2 ns | 942.2 ns | 939.5 ns | 939.9 ns | 959.3 ns | 956.2 ns |
| `checksum-bytes` 64 KiB | 60.64 µs | 60.75 µs | 60.67 µs | 61.06 µs | 60.63 µs | 61.52 µs | 60.89 µs |
| `transform-bytes` 16 B | 41.6 ns | 41.1 ns | 41.8 ns | 31.5 ns | 31.5 ns | 29.4 ns | 41.7 ns |
| `transform-bytes` 1 KiB | 346.6 ns | 350.6 ns | 351.0 ns | 338.4 ns | 338.5 ns | 446.4 ns | 353.0 ns |
| `transform-bytes` 64 KiB | 20.68 µs | 20.61 µs | 20.68 µs | 20.86 µs | 21.16 µs | 30.58 µs | 21.16 µs |
| `uppercase-ascii` 16 B | 61.8 ns | 61.7 ns | 61.3 ns | 49.1 ns | 49.2 ns | 44.0 ns | 65.2 ns |
| `uppercase-ascii` 4 KiB | 6.67 µs | 6.61 µs | 6.60 µs | 6.68 µs | 6.72 µs | 6.86 µs | 11.71 µs |
| `open-close-session` | 20.33 µs | 20.66 µs | 20.84 µs | 19.90 µs | 20.32 µs | 1.44 µs | 28.96 µs |

Host JVM では、`rust-stack64k` に対する `wasm-opt` の適用で `uppercase-ascii` の 16 B が `72.2 ns` から `60.5 ns` へ、4 KiB が `10.04 µs` から `6.63〜6.67 µs` へ短縮しました。`rust-stack64k` は `wit-bindgen` の `run_ctors_once` を保持しています。しかし、`wasm-opt` が空の `__wasm_call_ctors` 呼び出しをインライン化して関数内の `call` 命令を除去したため、`WasmBytecodeEmitter` による線形メモリ配列の巻き上げが有効化されています。一方、`lcg-sum` 100 万回や 64 KiB 処理のループ速度は `-Oz`、`-Os`、`-O3` のいずれでも未適用と同等であり、`-Oz` によるループ性能低下は生じませんでした。`no_std` 構成の 16 B 入力および `open-close-session` も適用前後でほぼ横ばいです。

### 16.4 Android ART における実行時間と初回起動比較

ローカルの ARM64 Android 16 エミュレーター `Medium_Phone_API_36.1` 上で `OverheadColdStartProbe` と `OverheadBenchmark` を計測しました。端末指紋は `google/sdk_gphone64_arm64/emu64a:16/BP41.250916.009.A1/14246511:user/release-keys` です。定常計測の前には `cmd package compile -m speed -f` を実行し、`androidx.benchmark.profiling.mode` を `None` に設定しています。なお、`OverheadBenchmark` 全 84 項目の初回一括実行時は 43 件完了後に端末ストレージの上限で `ENOSPC` が発生したため、残りの 41 件を 15 件以下の 3 バッチに分けて追加実行し、全 84 件の計測結果を統合しました。

新規プロセス 9 回の中央値による初回起動時間は以下のとおりです。

| 対象 | 初回 `open` | 初回呼び出し | 初回合計 | 2 回目呼び出し | 2 回目 `open` |
| :--- | ---: | ---: | ---: | ---: | ---: |
| `kotlin` | — | 0.029 ms | 0.029 ms | 0.005 ms | — |
| `wat-aot` | 0.175 ms | 0.044 ms | 0.222 ms | 0.006 ms | 0.006 ms |
| `rust-aot` | 0.336 ms | 0.047 ms | 0.382 ms | 0.005 ms | 0.026 ms |
| `rust-stack64k-aot` | 0.326 ms | 0.049 ms | 0.375 ms | 0.005 ms | 0.038 ms |
| `rust-stack64k-wasmopt-aot` `-Os` | 0.321 ms | 0.051 ms | 0.376 ms | 0.006 ms | 0.036 ms |
| `rust-stack64k-wasmopt-oz-aot` `-Oz` | 0.311 ms | 0.050 ms | 0.363 ms | 0.006 ms | 0.036 ms |
| `rust-talc-aot` | 0.308 ms | 0.030 ms | 0.337 ms | 0.005 ms | 0.022 ms |
| `rust-talc-wasmopt-aot` `-Os` | 0.277 ms | 0.034 ms | 0.312 ms | 0.006 ms | 0.021 ms |
| `rust-lolalloc-aot` | 0.300 ms | 0.030 ms | 0.330 ms | 0.005 ms | 0.023 ms |
| `rust-lolalloc-wasmopt-aot` `-Os` | 0.278 ms | 0.036 ms | 0.315 ms | 0.006 ms | 0.022 ms |
| `rust-bump-aot` | 0.288 ms | 0.029 ms | 0.317 ms | 0.005 ms | 0.022 ms |
| `rust-bump-wasmopt-aot` `-Os` | 0.271 ms | 0.036 ms | 0.315 ms | 0.006 ms | 0.022 ms |

`wasm-opt` を適用した構成では、テーブル初期化と `.data` サイズ縮小に伴い初回 `open` が `0.005〜0.031 ms` 短縮しました。定常状態の `OverheadBenchmark` 中央値の比較を以下に示します。

| ART ワークロード | `rust-stack64k` 未適用 | `rust-stack64k` `-Os` | `rust-talc` 未適用 | `rust-talc` `-Os` | `rust-lolalloc` 未適用 | `rust-lolalloc` `-Os` | `rust-bump` 未適用 | `rust-bump` `-Os` |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `add` | 9.34 ns | 8.61 ns | 7.99 ns | 7.91 ns | 7.88 ns | 7.99 ns | 8.06 ns | 7.91 ns |
| `lcg-sum` 100 万回 | 312.87 µs | 313.17 µs | 320.08 µs | 316.75 µs | 313.30 µs | 313.26 µs | 312.65 µs | 313.08 µs |
| `checksum-bytes` 16 B | 128.30 ns | 49.65 ns | 105.40 ns | 105.01 ns | 71.13 ns | 48.41 ns | 56.45 ns | 30.67 ns |
| `transform-bytes` 16 B | 86.62 ns | 171.91 ns | 139.52 ns | 134.46 ns | 91.93 ns | 86.01 ns | 54.57 ns | 51.62 ns |
| `uppercase-ascii` 16 B | 145.64 ns | 143.48 ns | 203.36 ns | 201.05 ns | 132.59 ns | 127.54 ns | 115.97 ns | 113.96 ns |

同一エミュレーター上の比較基準として、`wat-aot` の中央値は `add` が `8.20 ns`、`lcg-sum` 100 万回が `960.22 µs`、`checksum-bytes` 16 B が `28.40 ns`、`transform-bytes` 16 B が `52.82 ns`、`uppercase-ascii` 16 B が `111.97 ns` でした。純 Kotlin の中央値は `add` が `0.75 ns`、`lcg-sum` 100 万回が `978.34 µs`、`checksum-bytes` 16 B が `5.80 ns`、`transform-bytes` 16 B が `11.23 ns`、`uppercase-ascii` 16 B が `36.28 ns` です。

`rust-stack64k` については `lcg-sum` 100 万回の `-Oz` が `313.04 µs`、`-O3` が `312.40 µs` であり、ART 上でも `-Oz` によるループ劣化は見られませんでした。64 KiB と 4 KiB の比較では、`rust-stack64k` と `rust-bump` のいずれも `LinearMemory` の読み書きが支配的なため適用前後で同等でした。具体的には `checksum-bytes` 64 KiB が `62.41 µs` から `62.07 µs` および `61.38 µs` から `62.02 µs` となり、`transform-bytes` 64 KiB が `41.19 µs` から `39.56 µs` および `36.94 µs` から `38.28 µs`、`uppercase-ascii` 4 KiB が `14.06 µs` から `14.02 µs` および `14.84 µs` から `14.91 µs` となりました。

一方、16 B 小サイズ入力の `checksum-bytes` では `wasm-opt` による命令簡約化により ART 上の呼び出し時間が短縮しました。`rust-stack64k` は空の `__wasm_call_ctors` 呼び出し除去により `128.30 ns` から `49.65 ns` へ短縮し、`rust-lolalloc` は `71.13 ns` から `48.41 ns` へ下がっています。`rust-bump` も `i32.const 0` とオフセット指定ロードの畳み込みおよび分岐簡約化により `56.45 ns` から `30.67 ns` へ短縮し、`wat-aot` の `28.40 ns` に近づきました。なお、`transform-bytes` 16 B の `rust-stack64k-wasmopt-aot` は最小値 `78.40 ns` で未適用時の最小値 `78.63 ns` と同等だった一方、エミュレーター上の 50 回計測では後半のばらつきにより中央値が `171.91 ns` となりました。

---

## 17. Fixed-Width SIMD128 の R8 サイズ影響と Host JVM 計測

`#352` と `#353` で導入した Fixed-Width SIMD128 全 236 命令について、Android リリースビルド時の R8 縮小結果と Host JVM でのスカラー版との実行時間比較を計測しました。本設計では [ADR-0029](../adr/0029-core-wasm-simd128-and-relaxed-simd-aot-design.md) に従い、`v128` 値を 2 本の 64 ビット整数 `lo` と `hi` で表現しています。複雑なレーン演算は `:runtime-aot` のトップレベル静的メソッド群へ分離し、未使用命令を R8 がツリーシェイクできる構成としました。

### 17.1 R8 縮小後の DEX サイズへの影響

Android SDK 35、`minSdk 26`、AGP `9.5.3`、Kotlin `2.5.0`、`isMinifyEnabled = true` の条件で `samples/android :app:assembleRelease` をビルドし、生成 APK と R8 マッピングを検査しました。SIMD128 命令を使用しない通常コンポーネントで構成された `samples/android` では、APK サイズが `69,757 B`、非圧縮 DEX 合計が `93,932 B` で、`classes.dex` が `67,320 B`、`classes2.dex` が `26,612 B` でした。R8 マッピング内に `WasmSimdMemOps`、`WasmSimdIntOps`、`WasmSimdFloatOps`、`WasmSimdShuffleOps`、`V128Result`、および `V128Global` のクラスとメソッドは 1 件も残っていません。SIMD128 を使わないアプリへの DEX サイズ増加は `0 B` です。

一方、すべての SIMD128 ランタイム補助クラスが縮小なしで残る上限を把握するため、`d8 --release --min-api 26` で 6 クラス一式を直接変換してサイズを計測しました。

| 計測対象 | 生 `.class` 合計 | 非圧縮 DEX サイズ | DEX クラス数 | DEX メソッド ID 数 |
| :--- | ---: | ---: | ---: | ---: |
| 非 SIMD アプリでの残存分 | — | 0 B | 0 件 | 0 件 |
| SIMD ランタイム全 6 クラス一式 | 50,281 B | 30,728 B | 6 件 | 218 件 |

全 6 クラスの生 `.class` 内訳は `WasmSimdIntOps` が `23,040 B`、`WasmSimdMemOps` が `12,828 B`、`WasmSimdFloatOps` が `9,846 B`、`WasmSimdShuffleOps` が `1,477 B`、および `V128Result` と `V128Global` が合計 `3,090 B` です。実際のアプリでは各クラス内の未使用静的メソッドも R8 が個別に除去するため、SIMD128 を使用するコンポーネントにおけるランタイム補助クラスの増分は、使用命令数に応じて `0 B` から `30,728 B` 以下の範囲に収まります。

### 17.2 Host JVM におけるスカラー版と SIMD128 版の実行時間比較

Apple Silicon macOS 上の OpenJDK `21.0.13.0.2` で `./gradlew -Pwasm2kt.bench :benchmarks:benchSimd` を実行しました。2 秒のウォームアップ後に 0.7 秒の計測を 5 回行い、中央値を比較しています。すべてのカーネルでスカラー版と SIMD128 版の出力がビット単位で一致することを事前検証しました。

| カーネルと処理対象 | 実装方式 | 中央値 | 最小値 | 最大値 |
| :--- | :--- | ---: | ---: | ---: |
| `xor-32k` 32 KiB バイト排他的論理和 | スカラー `i8` | 5.78 µs | 5.75 µs | 5.79 µs |
| `xor-32k` 32 KiB バイト排他的論理和 | スカラー `i64` | 10.59 µs | 10.53 µs | 10.91 µs |
| `xor-32k` 32 KiB バイト排他的論理和 | SIMD128 `v128.xor` | 13.28 µs | 13.22 µs | 13.30 µs |
| `i8-add-32k` 32 KiB バイト加算 | スカラー `i8` | 5.94 µs | 5.92 µs | 5.96 µs |
| `i8-add-32k` 32 KiB バイト加算 | SIMD128 `i8x16.add` | 13.64 µs | 13.57 µs | 13.70 µs |
| `i16-dot-16k` 16,384 要素符号付き内積 | スカラー `i16` | 15.95 µs | 15.92 µs | 16.03 µs |
| `i16-dot-16k` 16,384 要素符号付き内積 | SIMD128 `i32x4.dot_i16x8_s` | 12.00 µs | 11.97 µs | 12.04 µs |
| `f32-add-8k` 8,192 要素単精度浮動小数点加算 | スカラー `f32` | 12.37 µs | 12.35 µs | 12.48 µs |
| `f32-add-8k` 8,192 要素単精度浮動小数点加算 | SIMD128 `f32x4.add` | 16.14 µs | 16.09 µs | 16.25 µs |

結果には命令の種類とメモリアクセス経路の特性が表れています。`i16-dot-16k` では、スカラー版で 16 ビット要素ごとに発生していた境界検査と読み込みを、16 バイト単位の `v128.load` へ 8 要素分まとめて集約できたため、SIMD128 版が `15.95 µs` から `12.00 µs` へ短縮しました。

一方、`xor-32k` と `i8-add-32k` ではスカラー `i8` 版のほうが速い結果になりました。これは 2 つの要因によるものです。

* HotSpot C2 の自動ベクトル化
* `LinearMemory` のバイト単位組立コスト

スカラー `i8` 版は `ByteArray` への単純な 1 バイト連続アクセスであるため、HotSpot C2 が ARM64 の NEON 命令へ自動ベクトル化できます。これに対し `LinearMemory` の 64 ビット読み込みと書き込みは Android API 26 互換のためバイト単位のシフト演算で実装されています。そのためスカラー `i64` 版の `10.59 µs` や SIMD128 版の `13.28 µs` ではこの組立コストが支配的になります。また `f32-add-8k` では 2 本の `long` からの 32 ビット抽出と `Float.intBitsToFloat`・`Float.floatToIntBits` による変換が加わるため、スカラー `f32` 版の `12.37 µs` に対して SIMD128 版は `16.14 µs` でした。

以上より、現行の 2-`long` 表現による SIMD128 実装の主目的は、Rust や C/C++ で `+simd128` を有効にしてビルドされた既存コンポーネントを JVM 17 と Android API 26 上で仕様どおりに動作させる互換性の確保にあります。ハードウェア SIMD 命令への直接変換による一律の高速化を目的としたものではありません。なお、Android ART 実機およびエミュレーター上での SIMD128 カーネル実行時間比較は本ステップでは未計測です。端末環境での再計測は今後の課題として残しています。

---

## 18. 再計測の手順

```bash
./gradlew -Pwasm2kt.bench :benchmarks:bench          # 定常状態（JVM）。-Pwasm2kt.bench.filter=<正規表現> で絞り込み可
./gradlew -Pwasm2kt.bench :benchmarks:benchOverhead  # オーバーヘッド比較用 Rust バリアント計測（JVM）
./gradlew -Pwasm2kt.bench :benchmarks:benchSimd      # スカラー版と SIMD128 版の比較計測（JVM）
./gradlew -Pwasm2kt.bench :benchmarks:benchTyped     # 型付きブリッジの計測（cargo でビルド）
./gradlew -Pwasm2kt.bench :benchmarks:coldStart      # 初回インスタンス化（JVM）
./gradlew -Pwasm2kt.bench :benchmarks:benchAsync     # 非同期と WASI 0.3 の定常状態（JVM）
./gradlew -Pwasm2kt.bench :benchmarks:coldStartAsync # 非同期と WASI 0.3 の初回起動（JVM）
./gradlew -Pwasm2kt.bench :benchmarks:profile -Pwasm2kt.bench.filter=regex
./gradlew :gradle-plugin:functionalTest --tests "*Wasm2KtPluginFunctionalTest*"  # R8 のワイヤ層クラス除去を含む検証
./gradlew -p samples/android :benchmark:assembleReleaseAndroidTest && samples/android/benchmark/run-on-device.sh
./gradlew -p samples/android :benchmark:assembleReleaseAndroidTest && samples/android/benchmark/run-overhead-on-device.sh
samples/android/benchmark/measure-overhead-r8-size.sh
```
