# Architecture Decision Records (ADR)

重要な設計判断を、その時点の背景・選択肢・結果とともに記録します。形式は [MADR](https://adr.github.io/madr/) を簡略化したものです。

* 1 判断 = 1 ファイル。連番 `NNNN-短い名前.md`
* 一度確定した ADR は書き換えません。方針が変わったら新しい ADR を作り、古い ADR のステータスを「置き換え済み（→ ADR-XXXX）」に更新します
* 新しい ADR は [template.md](template.md) をコピーして作成します

| ADR | タイトル | ステータス |
| :--- | :--- | :--- |
| [0001](0001-chicory-backend-for-android.md) | Android 向けに Chicory バックエンドをビルド時コンパイル方式で採用する | 置き換え済み（→ ADR-0027） |
| [0002](0002-wasmtime-environ-decomposer.md) | コンポーネントの分解に wasmtime-environ を使い、分解ツールを wasm で同梱する | 置き換え済み（→ ADR-0027） |
| [0003](0003-json-value-boundary.md) | バックエンド間の値の受け渡しに JSON 境界を共有する（フェーズ A） | 置き換え済み（→ ADR-0015） |
| [0004](0004-isolated-tooling-classloader.md) | ビルド時ツールを Gradle ワーカーの独立クラスローダーで実行する | 承認 |
| [0005](0005-async-and-wasi03-chicory-only.md) | async と WASI 0.3 は Chicory バックエンドだけで進める | 置き換え済み（→ ADR-0027） |
| [0006](0006-type-mapping.md) | WIT → Kotlin の型マッピングを見直す | 承認（world の形は → ADR-0012、`map<K, V>` 型は → ADR-0026） |
| [0007](0007-canonical-abi-validation.md) | Canonical ABI の検証は仕様に従い、トラップとホストのエラーを分ける | 承認 |
| [0008](0008-host-defined-resources.md) | ホスト定義 resource を interface + Imports で表し、rep の表で受け渡す | 承認 |
| [0009](0009-json-boundary-option-tag-and-scalar-types.md) | JSON 境界で option のタグを型に基づいて判定し、スカラーの JSON 型を検査する | 置き換え済み（→ ADR-0015） |
| [0010](0010-wasmtime-lts.md) | decomposer と rust-bridge を同じ Wasmtime の LTS に揃える | 承認、補足注記: `rust-bridge` 廃止後は `decomposer` と記録型 `oracle` を同じ Wasmtime LTS に固定する → ADR-0027 |
| [0011](0011-qualified-interface-keys.md) | interface を完全修飾名で識別し、Kotlin では WIT の構造を package に写す | 承認 |
| [0012](0012-world-at-package-top-level.md) | world を package のトップレベルに生成し、export した interface はマーカーを context に取る | 承認 |
| [0013](0013-multi-memory-adapters.md) | 合成コンポーネントのアダプターを multi-memory で検証し、async の組み込み関数を使わない形で生成する | 承認 |
| [0014](0014-interface-mappings.md) | 既存の package の interface を対応表（with）で使い、ライブラリはマニフェストで提供する interface を示す | 承認 |
| [0015](0015-binary-value-boundary.md) | 値の受け渡しを型に沿ったバイナリ形式にし、Wasmtime にはコンポーネントごとの型付きブリッジを加える | 承認、補足注記: Wasmtime 型付きブリッジと Chicory バックエンドは廃止し、非同期 AOT 経路でバイナリ形式を維持する → ADR-0027 |
| [0016](0016-typed-bridge-from-wit-json.md) | 型付きブリッジの Rust の型を wit.json から生成し、bindgen! を使わない | 置き換え済み（→ ADR-0027） |
| [0017](0017-component-model-conformance-suite.md) | Component Model の公式テストスイートを写して取り込み、既知の失敗をスキップリストで管理する | 承認 |
| [0018](0018-async-abi-on-chicory.md) | Chicory の async ABI は仕様の定義を移植し、スレッドで継続を表す | 承認（ホストとの境界は → ADR-0019、Phase 3 の `:runtime-canonical` 共通化と AOT 共有は → ADR-0023） |
| [0019](0019-suspending-async-boundary.md) | async の境界をコルーチンにし、ホストの async な import も suspend fun にする | 承認 |
| [0020](0020-wasi03-filesystem-sandboxing-and-mounts.md) | WASI 0.3 ファイルシステムのサンドボックス方針と宣言的マウント設定 | 承認 |
| [0021](0021-split-large-chicory-methods.md) | Chicory が生成する大きなメソッドをバイトコード単位で分割する | 置き換え済み（→ ADR-0027） |
| [0022](0022-wasi03-scope-and-host-configuration.md) | WASI 0.3 の対応範囲とホスト側設定 API の設計 | 承認、補足注記: `wasi:clocks/timezone` の不安定機能扱いは → ADR-0034 |
| [0023](0023-custom-wasm-compiler-and-static-jvm-backend.md) | R8 と ART 最適化に向けた自作 Core Wasm コンパイラと静的 Kotlin 配線バックエンドの設計 | 承認、補足注記: Relaxed SIMD 利用時の Android API 33 要件は → ADR-0028、SIMD128 と Relaxed SIMD の AOT 設計は → ADR-0029、自前 Core Wasm バイナリパーサーは → ADR-0030、Core Wasm 3.0 例外処理の AOT 設計は → ADR-0031、Core Wasm 3.0 末尾呼び出し命令の AOT 設計は → ADR-0032、Core Wasm 3.0 型付き関数参照と一般化参照型の AOT 設計は → ADR-0033 |
| [0024](0024-default-backend-and-chicory-role.md) | Gradle プラグインの既定バックエンドの切り替えと Chicory バックエンドの位置づけ | 置き換え済み（→ ADR-0027） |
| [0025](0025-async-aot-wire-layer-r8-stripping.md) | AOT バックエンドの非同期および WASI 0.3 コンポーネントにおけるワイヤ層 R8 除去の方針 | 承認、Phase 5 再評価でも維持 → [評価記録](../notes/adr-0027-phase5-evaluation.md) |
| [0026](0026-map-type-support.md) | Component Model の `map<K, V>` 型サポート設計 | 承認 |
| [0027](0027-aot-only-recorded-oracle-and-self-hosted-decomposer.md) | AOT 専用アーキテクチャへの一本化、記録型 Wasmtime オラクル、および decomposer のセルフホスト化 | 承認、補足注記: Relaxed SIMD 利用時の Android API 33 要件は → ADR-0028、残存 `chicory-wasm` 置換による完全脱 Chicory は → ADR-0030 |
| [0028](0028-relaxed-simd-android-api-33-requirement.md) | Relaxed SIMD 利用時に限った Android API 33 要件と Math.fma の隔離設計 | 承認 |
| [0029](0029-core-wasm-simd128-and-relaxed-simd-aot-design.md) | Core Wasm SIMD128 および Relaxed SIMD の AOT コンパイラとランタイム設計 | 承認 |
| [0030](0030-self-contained-core-wasm-binary-parser.md) | chicory-wasm を置き換える自前 Kotlin Core Wasm バイナリパーサーの設計 | 承認 |
| [0031](0031-core-wasm-exception-handling-aot-design.md) | Core Wasm 3.0 例外処理の AOT コンパイラとランタイム設計 | 承認 |
| [0032](0032-core-wasm-tail-call-aot-design.md) | Core Wasm 3.0 末尾呼び出し命令の AOT コンパイラとランタイム設計 | 承認 |
| [0033](0033-core-wasm-function-references-aot-design.md) | Core Wasm 3.0 型付き関数参照と一般化参照型 function-references の AOT コンパイラとランタイム設計 | 承認 |
| [0034](0034-wasi-clocks-timezone-unstable-and-wit-sync.md) | `wasi:clocks/timezone` の不安定機能扱いと `runtime-wasi/wit` の同期検証方針 | 承認 |
