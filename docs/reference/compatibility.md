# 互換性とバージョン要件

> [English](../en/reference/compatibility.md)

> [!NOTE]
> [ADR-0027](../adr/0027-aot-only-recorded-oracle-and-self-hosted-decomposer.md) Phase 3 に基づき、`rust-bridge`、`:runtime-wasmtime`、`:runtime-chicory`、`Wasm2KtBackend.CHICORY`、および `wasm2kt bridge` は削除しました。現在の対象バックエンドは `AOT` のみです。

このリポジトリで検証・固定しているツールとランタイムのバージョン一覧です。

## 1. 利用者側の要件

| 項目 | AOT / CHICORY + Gradle プラグイン | Wasmtime + CLI | 備考 |
| :--- | :--- | :--- | :--- |
| ビルド時の JDK | JDK 21 | JDK 21 | `tooling` や `gradle-plugin` などが JVM 21 を対象とするため、`gradle/gradle-daemon-jvm.properties` で JDK 21 を指定しています |
| **実行時の JVM / Android** | **JVM 17 以上** / **Android `minSdk 26` 以上**、Relaxed SIMD 利用時は **`minSdk 33` 以上** | **JVM 21 以上** | `runtime-api`、`runtime-canonical`、`runtime-aot`、および `runtime-wasi` は JVM 17 ターゲットかつ `animalsnifferMain` で Android API 26 のシグネチャに対して検査済みです。Relaxed SIMD 向けの `runtime-aot-relaxed-simd` は [ADR-0028](../adr/0028-relaxed-simd-android-api-33-requirement.md) に従い Android API 33 署名で検査し、`compileSdk` 33 以上と検証済み AGP・D8 を前提とします。自動ビルド時検証 `wasm2ktVerifyAndroidApi<Cap><Variant>` は `io.github.wasm2kt` プラグインを適用した `com.android.application` と `com.android.library` に対して動作するため、生成コードとランタイム JAR を手動組み込みする場合は利用者側で `minSdk` 33 以上を担保してください。関連する課題は [#80](https://github.com/chikoski/wasm-component-kotlin/issues/80) です |
| Kotlin | 2.5.0 で検証 | 2.5.0 で検証 | 生成コードはコンテキストパラメータを使用します。`apiVersion` 未固定の Kotlin 2.5.0 でビルドするため成果物は Kotlin 2.5 メタデータで出力されます。利用側も Kotlin 2.4 以上が必要です |
| Gradle | 9.9.4 で検証 | 9.9.4 で検証 | Kotlin/JVM および Android 向け `functionalTest` とサンプルビルドで設定キャッシュ再利用を確認済みです |
| Android Gradle Plugin | `gradle-api` 9.5.1、サンプル 9.5.3 で検証 | — | プラグイン本体は `gradle-api` 9.5.1 に対してビルドしています。`samples/android` と `samples/android-wasi-fs` は AGP 9.5.3 のビルトイン Kotlin 構成です。AGP 8 系は検証対象外です |

## 2. コンポーネント処理・ネイティブツールチェーンのバージョン

| ツール / ライブラリ | バージョン | 用途と方針 |
| :--- | :--- | :--- |
| **Chicory** | `1.7.5` | `runtime-chicory`（実行時）および `tooling`（ビルド時コンパイラ、分解ツール実行用 WASI） |
| **Wasmtime / `wasmtime-environ`** | `=48.0.12`（LTS） | `rust-bridge` の `wasmtime` と `decomposer` の `wasmtime-environ` を同じ LTS の同じパッチ版に固定（[ADR-0010](../adr/0010-wasmtime-lts.md)） |
| **Rust ツールチェーン** | `1.97.0` | `rust-bridge/rust-toolchain.toml` と `decomposer/rust-toolchain.toml` で固定（[#38](https://github.com/chikoski/wasm-component-kotlin/issues/38)） |
| **`wasm-tools`** | `1.258.0` | CI とローカルの `integration-tests` / CLI で使用（`cargo install wasm-tools --version 1.258.0 --locked`）。Gradle プラグインのみの利用では不要 |

## 3. モジュール別のターゲット JVM

| モジュール | JVM ターゲット | Android API 検査 |
| :--- | :--- | :--- |
| `runtime-api` | 17 | API 26（`animalsnifferMain`） |
| `runtime-canonical` | 17 | API 26（`animalsnifferMain`） |
| `runtime-aot` | 17 | API 26（`animalsnifferMain`） |
| `runtime-aot-relaxed-simd` | 17 | API 33（`animalsnifferMain`、classifier なし `gummy-bears-api-33`） |
| `runtime-wasi` | 17 | API 26（`animalsnifferMain`） |
| `ast` / `generator` / `cli` / `aot-compiler` / `tooling` / `gradle-plugin` | 21 | —（ビルド時・ホスト専用） |
