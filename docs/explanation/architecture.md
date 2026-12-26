# アーキテクチャ

> [English](../en/explanation/architecture.md)

このドキュメントでは、`wasm2kt` のモジュール構成、ビルド時パイプライン、および `AOT` 実行時ランタイムの全体構造を説明します。ビルド順序の詳細は [ビルドの順序](build-pipeline.md)、関数呼び出し時の処理は [呼び出しの経路](call-path.md)、個別の設計判断は [ADR](../adr/README.md) を参照してください。

## 1. 全体像

`wasm2kt` は [ADR-0027](../adr/0027-aot-only-recorded-oracle-and-self-hosted-decomposer.md) に基づく AOT 専用ツールです。旧バックエンドである `rust-bridge`、`:runtime-wasmtime`、および `:runtime-chicory` は削除済みです。ビルド時にコンポーネントを分解し、コアモジュールを静的 JVM バイトコードへ変換して実行します。

```mermaid
flowchart TD
    subgraph Build["ビルド時"]
        WASM[".wasm / .wit"] -->|"tooling (セルフホスト Decomposer)"| WIT["wit.json + plan.json + coreN.wasm"]
        WIT -->|"ast + generator / tooling"| KT["生成 Kotlin コード (World DSL)"]
        WIT -->|"aot-compiler (AotComponentCompiler)"| AOTJAR["静的 JVM クラス + .data"]
    end

    subgraph Runtime["実行時"]
        KT -->|"DirectCanonicalAbi (AOT 同期)"| AOTRT["runtime-aot"]
        AOTRT --> AOTJAR
        KT -->|"WitWriter / WitReader (バイナリ境界)"| API["runtime-api"]
        API -->|"ComponentBackend (AOT 非同期 / WASI 0.3)"| AOTRT
        API -->|"AotMappedImportBridge (ADR-0014 with)"| AOTRT
        CANON["runtime-canonical (DirectCanonicalAbi / AsyncAbi)"] --> AOTRT
        WASI["runtime-wasi"] --> API
    end

    subgraph Verify["検証時"]
        ORACLE["oracle/ (記録型 Wasmtime 48 LTS)"] -->|"oracle/golden/"| TESTS["integration-tests (RecordedWasmtimeOracleTest)"]
        AOTRT --> TESTS
    end
```

## 2. モジュール構成

各モジュールの役割と対象 JVM バージョンを次の表に示します。

| モジュール | 役割 | JVM |
| :--- | :--- | :--- |
| `ast` | `wit.json` 形式のデシリアライズモデル `WitResolve` | 21 |
| `generator` | KotlinPoet によるホストバインディング生成 `WitToKotlinPoetConverter` と `InterfaceManifest` | 21 |
| `cli` | `generate` サブコマンドを持つ `wasm2kt` コマンド | 21 |
| `aot-compiler` | `:ast`、`:generator`、`Decomposer` に依存しないコア AOT コンパイラ層。`AotCoreCompiler`、`AotComponentCompiler`、型付き IR、`BuildPlan` を提供 | 21 |
| `tooling` | セルフホスト版 `Decomposer` のビルド時生成と実行、`AotComponentCodegen`、`DirectAotComponentEmitter`、`PlanCheck` | 21 |
| `gradle-plugin` | `io.github.wasm2kt` プラグイン。Gradle Worker の独立クラスローダーで `tooling` を実行 | 21 |
| `runtime-api` | 生成コードとランタイムの契約。`ComponentBackend`、`Linker`、`HostResourceTable`、`WitWriter`、`WitReader` を提供 | 17、Android API 26 互換 |
| `runtime-canonical` | 共通 Canonical ABI と Async ABI 層。`DirectCanonicalAbi`、`CanonicalAbi`、`AsyncAbi`、`Concurrency`、`ComponentGuard`、`HandleTable` を提供 | 17、Android API 26 互換 |
| `runtime-aot` | 静的 AOT 実行時基盤。`AotComponentFactory`、`AotComponentRuntime`、`AotMappedImportBridge`、`LinearMemory`、`AotComponentBackend` を提供し、`:runtime-aot-relaxed-simd` を `runtimeOnly` で推移提供 | 17、Android API 26 互換 |
| `runtime-aot-relaxed-simd` | Relaxed SIMD の `Math.fma` 向け隔離ヘルパー `WasmRelaxedSimdFmaOps` を提供（[ADR-0028](../adr/0028-relaxed-simd-android-api-33-requirement.md)） | 17、Android API 33 互換 |
| `runtime-wasi` | WASI 0.3 の `random`、`clocks`、`cli`、`filesystem` ホスト実装 | 17、Android API 26 互換 |
| `decomposer/` | `wasmtime-environ` 48 LTS ベースの Rust ワークスペース。共通ライブラリ、ネイティブ CLI、ゼロインポートの `wasm32-unknown-unknown` WIT コンポーネントで構成 | — |
| `oracle/` | Wasmtime 48 LTS 固定の記録型オラクル。`oracle/scenarios/` から `oracle/golden/` を生成 | — |
| `test-support` / `integration-tests` | テスト補助、`RecordedWasmtimeOracleTest`、AOT 差分・厳密・E2E テスト、公式適合テスト | 21 |

`gradle-plugin` の分離実行は [ADR-0004](../adr/0004-isolated-tooling-classloader.md) に従います。`decomposer/` は `dist/` に再現可能な `plan.json`、`wit.json`、`core0.wasm`、および `THIRD_PARTY_LICENSES.txt` を保持します。ビルド時 Core Wasm バイナリパーサーは [ADR-0030](../adr/0030-self-contained-core-wasm-binary-parser.md) に基づき `:aot-compiler` 内の自前 Kotlin 実装である `CoreWasmParser` へ置き換え済みであり、リポジトリ全体に Chicory 依存は残っていません。

## 3. コード生成と値の境界

`Decomposer` が出力した `wit.json` は `WitResolve` へ読み込まれます。world の関数、`Session`、`withSession`、および `imports` は指定パッケージのトップレベルへ生成します。配置規則は [ADR-0012](../adr/0012-world-at-package-top-level.md) に従います。import した interface は `<base>.<ns>.<pkg>.<iface>`、export した interface は `<base>.exports.<ns>.<pkg>.<iface>` に配置します。修飾キー規則は [ADR-0011](../adr/0011-qualified-interface-keys.md) に従います。

値の受け渡し経路はコンポーネントの種別によって分かれます。同期コンポーネントのローカルな境界では、バイナリ列を通さない `DirectCanonicalAbi` の静的直接結合コードを生成します。非同期コンポーネント、WASI 0.3 コンポーネント、および [ADR-0014](../adr/0014-interface-mappings.md) の `with` 対応付けを伴う境界では、リフレクションや JSON を使わず、型に沿って静的に生成した `WitWriter` と `WitReader` のバイナリ形式を用います。詳細は [ADR-0015](../adr/0015-binary-value-boundary.md) にあります。

## 4. セルフホスト `decomposer` とビルド時 AOT コンパイル

`decomposer/` は `wasmtime-environ` 48 LTS を用いて `.wasm` コンポーネントをコアモジュール群、`plan.json`、および `wit.json` へ分解します。同じコンポーネント内に `wit-parser` によるインメモリ `.wit` パース機能も統合しています。WASI 依存を持たない `wasm32-unknown-unknown` ターゲットでビルドし、純正 Rust の `ComponentEncoder` で WIT コンポーネント化します。

`:tooling` のビルドタスクは `decomposer/dist/` の成果物を `:aot-compiler` で事前コンパイルします。このとき `AotCompileOptions` の `emitLineNumbers` に `false` を指定し、既定の `512 MB` ヒープ内でコアモジュールとコンポーネント配線の生成および `verifyAll` を完了させます。生成した `.class`、`.data`、および直接結合 Kotlin バインディングを `:tooling` JAR へ同梱します。そのため利用者の環境には Rust、Chicory 実行系、および外部 `wasm-tools` CLI は不要です。

通常のコンポーネントビルドでは、`CoreWasmParser` がコア Wasm モジュールを型付き IR へ変換します。続いて `AotCoreCompiler` と `IrMethodSplitter` が `CoreNInstance` 系の JVM バイトコードと静的データセグメントの `.data` ファイルを直接出力します。実行時には `plan.json`、`.meta`、Chicory、およびリフレクションへ依存しません。

Core Wasm 2.0 固定長 SIMD128 の全 236 命令と Core Wasm 3.0 Relaxed SIMD の全 20 命令は、[ADR-0029](../adr/0029-core-wasm-simd128-and-relaxed-simd-aot-design.md) に基づき 2 本の `long` 表現でコンパイルします。複雑なレーン演算は `:runtime-aot` の静的ヘルパー群へ分離し、Android API 26 互換と R8 ツリーシェイクを維持しています。`Math.fma` を用いる Relaxed SIMD の FMA 4 命令のみ [ADR-0028](../adr/0028-relaxed-simd-android-api-33-requirement.md) に従い `:runtime-aot-relaxed-simd` へ隔離しました。あわせて Gradle プラグインが、Relaxed SIMD 命令を含むコンポーネントに対して Android バリアント別に `minSdk` 33 以上を検証します。

## 5. 実行時経路

### 同期コンポーネント

同期コンポーネントでは `DirectAotComponentEmitter` が `plan.json` のインスタンス化手順とホスト呼び出し境界を静的 Kotlin コードへ展開します。生成された `<Name>Component` は `AotComponentFactory` を実装し、直接結合モードの `Session` と接続します。エクスポート関数とローカルのホスト import は `DirectCanonicalAbi` と `AotComponentRuntime` を介して `LinearMemory` へ直接アクセスします。

`with` 対応付けを持つ外部ライブラリ interface だけが `AotMappedImportBridge` を通じて `Linker` へ接続されます。外部ライブラリを伴わない純粋な同期コンポーネントの Release APK では、R8 により `WitWriter`、`WitReader`、`Linker`、`CanonicalAbi`、`AsyncAbi` などが除去されます。

### 非同期および WASI 0.3 コンポーネント

非同期コンポーネントと WASI 0.3 コンポーネントでは、`AotComponentCodegen` が `AotComponentBackend` を用いる `ComponentBackendFactory` 配線を選択します。生成コード側は `ComponentSession` 契約の `BackendComponentSession` を介して `WitWriter` と `WitReader` で値をやり取りします。

`AotComponentBackend` は内部の `AotAsyncHost` を通じて `AsyncBackendHost` を実装し、`:runtime-canonical` の `AsyncAbi` と `Concurrency` を呼び出します。これによりコールバック形式および stackful 形式の task、`stream`、`future`、協調スレッド、および WASI 0.3 ランタイムを実行します。コアモジュールが fused adapter 経由で渡す `FuncRef` は `RawCallableCoreModule` と `AotComponentBackend.packFuncRef` でディスパッチします。

`AsyncBackendHost` は `:runtime-canonical` の単体テストが `AotComponentBackend` なしで `AsyncAbi` を検証するための境界として維持しています。また、[ADR-0025](../adr/0025-async-aot-wire-layer-r8-stripping.md) の Phase 5 再検討により、非同期および WASI 0.3 構成におけるワイヤ層 R8 除去の非採用方針を維持しています。実測内訳は [adr-0027-phase5-evaluation.md](../notes/adr-0027-phase5-evaluation.md) を参照してください。

## 6. 記録型 Wasmtime オラクルによる検証

`rust-bridge` のライブ比較を廃止した代わりに、独立した Rust クレート `oracle/` が Wasmtime 48 LTS の `Val` API を直接呼び出して結果を記録します。宣言的な入力シナリオ定義である `oracle/scenarios/` からゴールデン出力 `oracle/golden/` を生成し、リポジトリへコミットします。

Kotlin 側の `RecordedWasmtimeOracleTest` は同じ入力シナリオを `AOT` バックエンドで実行し、記録済み出力と比較します。日常の PR テストではネイティブ共有ライブラリ、FFM preview フラグ、および Rust ビルドは不要です。オラクル本体やシナリオ、フィクスチャを変更した際は CI の `oracle` ジョブが再実行と差分検査を行います。
