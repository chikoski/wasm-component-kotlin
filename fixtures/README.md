# fixtures

テスト用の WebAssembly コンポーネントと、その WIT です。integration-tests、tooling、gradle-plugin の functionalTest、
decomposer（`decomposer/regenerate-fixtures.sh`）で共有しています。

| ファイル | 内容 | ソース |
| :--- | :--- | :--- |
| `arithmetic` | 四則演算（最小構成） | — |
| `live_calc` | ホスト import | — |
| `counter` | resource（own / borrow、static） | — |
| `roundtrip` | record / variant / enum / flags / option / result / u64 / 文字列、interface の import / export | — |
| `types` | ADR-0006 の型マッピング（`option` → `T?`、`list<u8>`、`char`、ネストした option）と、タグ付きの option と紛らわしい record（ADR-0009） | [`src/types`](src/types)（`build.sh` で再ビルド） |
| `host-res` | ホスト定義 resource（import した interface の `blob`、world 直下の `ticket`）と、ホストを呼ぶコンポーネント定義 resource | [`src/host-res`](src/host-res)（`build.sh` で再ビルド） |
| `same-name` | 短い名前が同じ interface（`example:http/types` と `example:fs/types`）を、両方 import と export する（#32、ADR-0011）。import 側のホスト resource と export 側のコンポーネント定義 resource | [`src/same-name`](src/same-name)（`build.sh` で再ビルド） |
| `heavy` | 性能とサイズの計測用（Rust の std + regex + serde_json、1.2 MB）。[docs/performance.md](../docs/performance.md) | [`src/heavy`](src/heavy)（`build.sh` で再ビルド） |
| `overhead-wat` | Kotlin・手書き WAT・Rust のオーバーヘッド比較用手書き WAT コンポーネント（#212） | [`src/overhead-wat`](src/overhead-wat)（`build.sh` で再ビルド） |
| `overhead-rust` | Kotlin・手書き WAT・Rust のオーバーヘッド比較用 Rust 製コンポーネント（#212） | [`src/overhead-rust`](src/overhead-rust)（`build.sh` で再ビルド） |
| `overhead-rust-stack64k` | `std` 構成のまま `-zstack-size=65536` を適用した Rust 比較用コンポーネント（#233、`rustc 1.100.1` / `wasm-tools 1.258.0`） | [`src/overhead-rust-opt`](src/overhead-rust-opt)（`build.sh` で再ビルド） |
| `overhead-rust-talc` | `#![no_std]` + `talc` + `64 KiB` スタック + 初期化ガード無効化の Rust 比較用コンポーネント（#233、`rustc 1.100.1` / `wasm-tools 1.258.0`） | [`src/overhead-rust-opt`](src/overhead-rust-opt)（`build.sh` で再ビルド） |
| `overhead-rust-lolalloc` | `#![no_std]` + `lol_alloc` + `64 KiB` スタック + 初期化ガード無効化の Rust 比較用コンポーネント（#233、`rustc 1.100.1` / `wasm-tools 1.258.0`） | [`src/overhead-rust-opt`](src/overhead-rust-opt)（`build.sh` で再ビルド） |
| `overhead-rust-bump` | `#![no_std]` + リセット型バンプアロケータ + `64 KiB` スタック + 初期化ガード無効化の Rust 比較用コンポーネント（#233、`rustc 1.100.1` / `wasm-tools 1.258.0`） | [`src/overhead-rust-opt`](src/overhead-rust-opt)（`build.sh` で再ビルド） |
| `overhead-rust-stack64k-wasmopt` | `overhead-rust-stack64k` へ `wasm-opt -Os --strip-debug` を適用した比較用コンポーネント（#236、`wasm-opt` version 134） | [`src/overhead-rust-opt`](src/overhead-rust-opt)（`build.sh --with-wasm-opt` で再ビルド） |
| `overhead-rust-stack64k-wasmopt-oz` | `overhead-rust-stack64k` へ `wasm-opt -Oz --strip-debug` を適用した比較用コンポーネント（#236、`wasm-opt` version 134） | [`src/overhead-rust-opt`](src/overhead-rust-opt)（`build.sh --with-wasm-opt` で再ビルド） |
| `overhead-rust-stack64k-wasmopt-o3` | `overhead-rust-stack64k` へ `wasm-opt -O3 --strip-debug` を適用した比較用コンポーネント（#236、`wasm-opt` version 134） | [`src/overhead-rust-opt`](src/overhead-rust-opt)（`build.sh --with-wasm-opt` で再ビルド） |
| `overhead-rust-talc-wasmopt` | `overhead-rust-talc` へ `wasm-opt -Os --strip-debug`（`-Oz` と同一バイナリ）を適用した比較用コンポーネント（#236、`wasm-opt` version 134） | [`src/overhead-rust-opt`](src/overhead-rust-opt)（`build.sh --with-wasm-opt` で再ビルド） |
| `overhead-rust-talc-wasmopt-o3` | `overhead-rust-talc` へ `wasm-opt -O3 --strip-debug` を適用した比較用コンポーネント（#236、`wasm-opt` version 134） | [`src/overhead-rust-opt`](src/overhead-rust-opt)（`build.sh --with-wasm-opt` で再ビルド） |
| `overhead-rust-lolalloc-wasmopt` | `overhead-rust-lolalloc` へ `wasm-opt -Os --strip-debug` を適用した比較用コンポーネント（#236、`wasm-opt` version 134） | [`src/overhead-rust-opt`](src/overhead-rust-opt)（`build.sh --with-wasm-opt` で再ビルド） |
| `overhead-rust-lolalloc-wasmopt-oz` | `overhead-rust-lolalloc` へ `wasm-opt -Oz --strip-debug`（`-O3` と同一バイナリ）を適用した比較用コンポーネント（#236、`wasm-opt` version 134） | [`src/overhead-rust-opt`](src/overhead-rust-opt)（`build.sh --with-wasm-opt` で再ビルド） |
| `overhead-rust-bump-wasmopt` | `overhead-rust-bump` へ `wasm-opt -Os --strip-debug`（`-Oz`・`-O3` と同一バイナリ）を適用した比較用コンポーネント（#236、`wasm-opt` version 134） | [`src/overhead-rust-opt`](src/overhead-rust-opt)（`build.sh --with-wasm-opt` で再ビルド） |
| `abi-edge` | Canonical ABI の検証用。core の値をそのまま返し、不正な char / 判別子 / 文字列 / ポインタ、`cabi_realloc` の異常を起こす | [`src/abi-edge`](src/abi-edge)（手書きの WAT。`build.sh` で再ビルド） |
| `res-edge` | resource の所有権の検証用。コンポーネント定義の resource を、生のハンドル番号で操作する（返したハンドルの再利用など。#31） | [`src/res-edge`](src/res-edge)（手書きの WAT。`build.sh` で再ビルド） |
| `composed-str` | 子コンポーネントがそれぞれメモリを持ち、文字列（3 つのエンコーディングのすべての組み合わせ）と list を受け渡す合成コンポーネント。アダプターが 2 つのメモリを import し、transcoder と trap を使う（#47） | [`src/composed-str`](src/composed-str)（`gen-wat.py` が WAT を生成。`build.sh` で再ビルド） |
| `composed-res` | 子コンポーネントの間で resource を受け渡す合成コンポーネント。アダプターが resource の受け渡しの組み込み関数を使う（#70） | [`src/composed-res`](src/composed-res)（手書きの WAT。`build.sh` で再ビルド） |
| `async-stream` | async（#16）。callback 形式と stackful 形式の async export、ホストとの間の `stream<u32>` と `future<u32>` | [`src/async-stream`](src/async-stream)（手書きの WAT。`build.sh` で再ビルド） |
| `async-import` | ホストの `async func` の import（ADR-0019）。async / 同期の lower、async でない export からの呼び出し、callback 形式の export での取り消し | [`src/async-import`](src/async-import)（手書きの WAT。`build.sh` で再ビルド） |
| `map-type` | `map<K, V>` 型の往復、複数キー型、`option`・入れ子マップ、重複キー後勝ちの確認用（#71、[ADR-0026](../docs/adr/0026-map-type-support.md)） | [`src/map-type`](src/map-type)（手書きの WAT。`build.sh` で再ビルド） |
| `fixed-length-list` | 未対応の型 `list<u32, 2>` を使う export。ビルド時の警告（#39）と、使ったときだけ失敗することの確認用（#71） | [`src/fixed-length-list`](src/fixed-length-list)（手書きの WAT。`build.sh` で再ビルド） |
| `async-pipeline` | Rust 製非同期パイプラインコンポーネント。ホストの非同期関数インポート、`stream`、`future` の組み合わせを利用します | [`src/async-pipeline`](src/async-pipeline) |
| `wasi-03` | Rust 製 WASI 0.3 コンポーネント。カスタム import に加えて `random`、`clocks`、`cli`、`filesystem` の各 WASI 0.3 パッケージと非同期ストリームを利用します | [`src/wasi-03`](src/wasi-03) |
| `wasi-cli` | Rust 製 WASI 0.3 CLI コンポーネント。標準の `wasi:cli/run` をエクスポートし、引数、環境変数、標準入力、ファイル読み書きを実行します | [`src/wasi-cli`](src/wasi-cli) |
| `calculator` | WIT のみ（コード生成と InMemory セッションのテスト用）。`calculator.json` は `wasm-tools component wit calculator.wit --json` の出力 | — |

`calculator.json`、`types.json`、`host-res.json`、`roundtrip.json`、`same-name.json` は、`generator` のユニットテストの入力です（`wasm-tools component wit <name>.wit --json` の出力。wasm-tools を使わずに実行できるよう、コミットしています）。`.wit` を変えたら、同じコマンドで作り直してください。

`src/` 以下にソースがあるものは、Rust（`types`、`host-res`、`same-name`、`async-pipeline`、`wasi-03`、`wasi-cli`）と wasm-tools で再ビルドできます。再ビルドしたら `decomposer/regenerate-fixtures.sh` も実行してください。
