# コンポーネント作者向けガイド

> [English](../en/guides/authoring-components.md)

> [!NOTE]
> [ADR-0027](../adr/0027-aot-only-recorded-oracle-and-self-hosted-decomposer.md) Phase 3 に基づき、`rust-bridge`、`:runtime-wasmtime`、`:runtime-chicory`、`Wasm2KtBackend.CHICORY`、および `wasm2kt bridge` は削除しました。現在の対象バックエンドは `AOT` のみです。

このガイドでは、Rust などで WebAssembly コンポーネント（`.wasm`）を作成し、`wasm2kt` のホストから呼び出す際の条件と注意点を説明します。

## 1. コンポーネントの条件

`wasm2kt` が受け取る `.wasm` は、**WebAssembly Component Model 形式のバイナリ**である必要があります（Core WebAssembly モジュール単体ではありません）。
対応している WIT の型や機能の詳細は [機能の対応表](../reference/feature-support.md) にまとめています。

Chicory バックエンドを利用する場合は、WASI 0.3 の対応範囲、`flags` の上限、合成コンポーネントの仕様に注意してください。

WASI 0.3 向けのホスト実装は `runtime-wasi` で提供しています。現在は `wasi:random`、`wasi:clocks`、`wasi:cli`、`wasi:filesystem` に対応しており、`wasi:http` と `wasi:sockets` は未対応です。WASI に依存しないライブラリコンポーネントを作る場合は `wasm32-unknown-unknown` ターゲットと `wit-bindgen` を組み合わせてください。

`wasm-tools` 1.258 以降は 33 個以上のフラグを持つ `flags` 型を仕様上の制限として拒否します。

複数の子コンポーネントを合成する場合、メモリを持つコンポーネント間の文字列や `list` の受け渡しに加えて、`resource` の受け渡しと共有テーブルにも対応しています。文字列と `list` の変換の設計は [ADR-0013](../adr/0013-multi-memory-adapters.md) を参照してください。現在の具体的な対応範囲は [機能の対応表](../reference/feature-support.md) にまとめています。

## 2. Rust でコンポーネントを作る例

このリポジトリの `fixtures/` と同様に、`wasm32-unknown-unknown` と `wit-bindgen`、`wasm-tools component new` を使う最小の手順です。

### `Cargo.toml`

```toml
[package]
name = "my-component"
version = "0.1.0"
edition = "2021"

[lib]
crate-type = ["cdylib"]

[dependencies]
wit-bindgen = "0.41"
```

### ビルド手順

```bash
# 1. Core wasm モジュールをビルドする
cargo build --release --target wasm32-unknown-unknown

# 2. WIT 定義を埋め込み、Component Model の .wasm に変換する
wasm-tools component embed wit/ target/wasm32-unknown-unknown/release/my_component.wasm -o embedded.wasm
wasm-tools component new embedded.wasm -o my-component.wasm
```

`cargo component` を使う場合で、WASI の import を含めたくないときは、`wasm32-unknown-unknown` ターゲットを使うか、不要な標準出力・環境変数アクセスを避けてください。

## 3. 未対応機能の事前検査 `failOnUnsupportedFeatures`

Gradle プラグインでビルドする際、`wasm2ktCheck<Name>` タスクは分解後の `plan.json` を検査し、選択されたバックエンドで未対応の機能が含まれていれば警告を出します。詳細は [#39](https://github.com/chikoski/wasm-component-kotlin/issues/39) と [#78](https://github.com/chikoski/wasm-component-kotlin/issues/78) を参照してください。なお、`AOT` と `CHICORY` の双方で非同期機能および WASI 0.3 をサポートしています。既定の `AOT` バックエンドで未対応の Core Wasm 機能が検出された場合は、コンパイルタスクが `UnsupportedWasmFeatureException` を送出して `Wasm2KtBackend.CHICORY` への切り替えを案内します。

CI などで未対応機能の使用をビルドエラーにしたい場合は、`build.gradle.kts` で `failOnUnsupportedFeatures.set(true)` を設定します。

```kotlin
wasm2kt {
    failOnUnsupportedFeatures.set(true)
    components {
        register("myComponent") {
            source.set(file("src/main/wasm/my-component.wasm"))
            packageName.set("com.example.mycomponent")
        }
    }
}
```

## 4. 関数の大きさとパフォーマンス

Chicory のビルド時コンパイラは wasm の各関数を JVM メソッドへ変換し、さらにビルドパイプライン内の `JvmMethodSplitter` が 7,500 バイトを目安に大きなメソッドを自動分割します。これにより、多くの関数で HotSpot JVM と Android ART の双方がネイティブコンパイルを適用できます。自動分割の設計は [ADR-0021](../adr/0021-split-large-chicory-methods.md) にまとめています。

ビルドパイプラインには 4 つのサイズ境界があります。

* JVM クラスファイル上限の 64 KB
* HotSpot JIT 上限の 8,000 バイト
* Android ART コンパイラ上限の 16,383 DEX コード単位
* 自動分割の目標上限である 7,500 バイト

Chicory のコード生成段階で 64 KB を超えた関数は、バイトコードが出力されず Chicory のインタプリタ実行へフォールバックします。この状態の関数は `JvmMethodSplitter` でも分割できません。`regex` クレートの DFA のような巨大関数でこの警告が出た場合は、ゲスト側の関数分割を検討してください。

分割後も 21,000 JVM バイト以上または 8,000 JVM バイト超のメソッドが残った場合は、`wasm2ktCompileWarnings<Name>` タスクが ART 上限や HotSpot 上限の警告を表示します。デスクトップやサーバーの JVM で HotSpot 上限の警告が出た場合は `-XX:-DontCompileHugeMethods` の指定が有効です。詳細は [トラブルシューティング](troubleshooting.md) と [性能とサイズ](../explanation/performance.md) に記載しています。

## 5. Rust コンポーネントのメモリ・サイズ・境界コスト最適化

標準の `std` 構成でビルドした Rust 製 Wasm コンポーネントは、手書き WAT と比べて初期メモリ量、バイナリサイズ、および小サイズ入力時の呼び出しオーバーヘッドが大きくなります。この差が生じる主な要因は以下の 4 点です。

* 既定の 1 MiB スタックによる初期線形メモリの増大
* 汎用アロケータ `dlmalloc` と `std` のパニック整形コードによるバイナリ肥大化
* エクスポート関数先頭の初回初期化ガードによる分岐負荷
* 呼び出しごとの `Vec` と `String` の確保と解放

標準 `std` 構成を維持したまま一部の設定だけを変える方法から、`no_std` と軽量アロケータを組み合わせる方法まで段階的に適用できます。比較用の再現構成とビルドスクリプトは [`fixtures/src/overhead-rust-opt`](../../fixtures/src/overhead-rust-opt) に配置しています。

### スタックサイズの縮小

Rust の `wasm32-unknown-unknown` ターゲットでは既定で 1 MiB のスタックが確保されるため、初期線形メモリが 17 ページすなわち 1,088 KiB になります。セッション生成時に全ページがゼロ初期化されるため、初回および 2 回目の `openSession` の起動時間が長くなります。

リンカ引数 `-C link-arg=-zstack-size=65536` を指定してスタックを 64 KiB へ縮小すると、初期線形メモリは 2 ページすなわち 128 KiB へ減少します。`.data` セクションが小さく合計が 64 KiB 以下に収まる場合は、`-zstack-size=32768` を指定すると初期線形メモリが 1 ページになることを `overhead-rust-opt` の `alloc-talc` 構成で確認しています。ビルド時に恒常的に適用するには、クレート直下の `.cargo/config.toml` に設定を記述します。

```toml
[target.wasm32-unknown-unknown]
rustflags = ["-C", "link-arg=-zstack-size=65536"]
```

スタックを縮小すると、深い再帰呼び出しや大きなローカル配列を扱う処理でスタックオーバーフローが起きやすくなります。`rustc` は `wasm32-unknown-unknown` を既定で `--stack-first` 配置でリンクするため、スタックは `__stack_pointer` からアドレス 0 方向へ伸び、`.data` はその上位アドレスに配置されます。そのため、スタック領域を超過するとアドレス 0 未満の境界外メモリアクセスとなり、ホスト側には `ComponentTrapException` として送出されます。想定する最大コール深度とローカル変数サイズを見積もった上で、十分な余裕を残して値を決めてください。

### 軽量アロケータと `no_std` 構成

既定の `std` 環境では汎用アロケータ `dlmalloc` とパニックメッセージ整形機能がリンクされ、小規模なコンポーネントでもコア関数数と `.data` サイズが増えます。`#[global_allocator]` を軽量アロケータへ差し替え、さらに `#![no_std]` と `extern crate alloc` へ移行すると、コードサイズと静的データ量を削減できます。

再現に利用した主な軽量アロケータの選択肢は以下の 3 種類です。

* `talc`
* `lol_alloc`
* リセット型バンプアロケータ

`talc` は WebAssembly 向けのビニング戦略 `WasmBinning` を備えた汎用アロケータです。任意の順序で確保と解放を行うステートフルなコンポーネントや `resource` 保持にも対応します。`overhead-rust-opt` クレートで `std` を維持したまま `--no-default-features --features std,alloc-talc` と `-zstack-size=65536` を指定してビルドしたところ、`.wasm` サイズは `17,547 B` から `5,066 B` となり、コア関数数は `13` 件、`.data` は `12 B` でした。ただし、この `std` と `talc` の組み合わせについては `.wasm` 構造の検査のみを実施し、R8 サイズと `:benchmarks:benchOverhead` の計測対象には含めていません。また、`talc` はメタデータ管理に伴う固定命令があるため、16 B 程度の極めて小さい単発確保を繰り返す経路では `dlmalloc` より呼び出し時間が長くなる場合があります。`lol_alloc` はフリーリスト方式の小さいアロケータであり、シングルスレッド前提の `AssumeSingleThreaded` と組み合わせてコードサイズを抑えます。ただし、空き領域の探索がフリーリスト長に比例するため、多数のブロックを長期保持し断片化しやすい用途には向きません。

以下の `Cargo.toml` と `src/lib.rs` は、`#![no_std]` と `talc` を組み合わせた最小構成の例です。

```toml
[package]
name = "my-opt-component"
version = "0.1.0"
edition = "2021"

[lib]
crate-type = ["cdylib"]

[dependencies]
wit-bindgen = { version = "=0.63.0", default-features = false, features = ["macros", "realloc"] }
talc = "=5.2.0"

[profile.release]
opt-level = 3
lto = true
strip = true
codegen-units = 1
panic = "abort"
```

```rust
#![no_std]

extern crate alloc;

use alloc::string::String;
use alloc::vec::Vec;

#[panic_handler]
fn panic(_info: &core::panic::PanicInfo) -> ! {
    core::arch::wasm32::unreachable();
}

#[global_allocator]
static ALLOCATOR: talc::cell::TalcSyncCell<talc::wasm::WasmGrowAndClaim, talc::wasm::WasmBinning> =
    talc::cell::TalcSyncCell::new_wasm(talc::wasm::WasmGrowAndClaim);
```

さらに小サイズ呼び出しの確保コストを抑えたい場合は、リセット型バンプアロケータが使えます。生存中の確保数を数えてゼロになった時点でバンプポインタを `__heap_base` へ戻すことで、手書き WAT のスクラッチリセットに近い動作を `GlobalAlloc` として実装できます。ただし、呼び出しをまたいで `static` や `resource` にヒープ領域を保持し続けると生存数がゼロにならず、途中の解放領域を再利用できません。加えて、単一の呼び出し内であっても `realloc` や `Vec` の拡張で解放された領域は生存数がゼロになるまで回収されないため、呼び出し中の最大線形メモリ使用量はペイロードサイズを上回る場合があります。状態を保持せず単一呼び出し内の再確保が少ないリクエスト応答型コンポーネントに限定して採用してください。

`no_std` 構成には機能面と保守面の制約が伴います。`std::io`、`std::fs`、および `std::collections::HashMap` などの標準ライブラリ型や多くの汎用クレートは利用できません。また、`#[panic_handler]` で `core::arch::wasm32::unreachable` を直接呼ぶ構成ではパニック文字列が生成されません。結果として、障害発生時のエラーメッセージが得られなくなります。プロファイル設定では、`opt-level = "z"` を使うと `.wasm` サイズをさらに削れます。一方で LLVM によるループアンローリングが抑止されるため、計算ループの実行速度を維持したい場合は `opt-level = 3` を選択してください。

### `wit-bindgen` の初回初期化ガード省略

`wit-bindgen` は既定で全エクスポート関数の先頭に `run_ctors_once` を挿入します。この関数は静的コンストラクタ `__wasm_call_ctors` を一度だけ実行するため、呼び出しごとにフラグ読み出しと分岐を行います。C や C++ の静的初期化子や `ctor` クレートを使わない純粋な Rust コンポーネントでは `__wasm_call_ctors` が空になります。そのため、`generate!` マクロに `disable_run_ctors_once_workaround: true` を指定すると毎回のロードと分岐を除去できます。

```rust
wit_bindgen::generate!({
    path: "overhead.wit",
    world: "overhead",
    disable_run_ctors_once_workaround: true,
});
```

静的コンストラクタを含むクレートや C ライブラリをリンクする構成でこのオプションを有効にすると、初期化処理が実行されず不正動作の原因になります。`strip = true` を外したビルドに対して `wasm-tools print` や `wasm-tools objdump` を実行し、`__wasm_call_ctors` が空であることを確認した上で適用してください。

### `wasm-opt` によるバイナリ最適化

Binaryen の `wasm-opt` が導入されている環境では、`cargo build` が出力した Core Wasm モジュールに対して `wasm-tools component new` の前段で最適化パスを適用できます。Rust 1.100.1 の `wasm32-unknown-unknown` 出力には `memory.copy` 命令が含まれるため、`wasm-opt` version 134 では `--enable-bulk-memory-opt` の指定が必須です。本リポジトリの再現ビルドでは、さらに標準的な Wasm 命令を扱う `--enable-multivalue`、`--enable-mutable-globals`、`--enable-nontrapping-float-to-int`、および `--enable-sign-ext` を併用しています。なお、通常の Gradle ビルドや CI は `wasm-opt` を前提としません。

```bash
wasm-opt -Os --strip-debug \
  --enable-bulk-memory-opt --enable-multivalue --enable-mutable-globals \
  --enable-nontrapping-float-to-int --enable-sign-ext \
  target/wasm32-unknown-unknown/release/my_opt_component.wasm \
  -o target/wasm32-unknown-unknown/release/my_opt_component.opt.wasm
wasm-tools component new \
  target/wasm32-unknown-unknown/release/my_opt_component.opt.wasm \
  -o my-opt-component.wasm
wasm-tools validate my-opt-component.wasm
```

`overhead-rust-opt` の全 4 構成と同一ツールチェインで再ビルドした標準 `std` 構成に対し、`wasm-opt` version 134 で `-Os`、`-Oz`、および `-O3` に `--strip-debug` を組み合わせて検証しました。`-Os` と `-Oz` は今回の小規模コンポーネントでは大半の構成で同一または 2 B 差の結果となり、`no_std` 構成でも `.wasm` サイズが約 5〜7%、R8 縮小後の非圧縮 DEX が約 5% 縮小しました。`talc`、`lol_alloc`、およびリセット型バンプアロケータでは未使用の関数テーブルと `elem` セグメントが削除されるため、AOT 生成物から間接呼び出しテーブル用クラスが消えて DEX クラス数が 18 件から 16 件へ減ります。

標準 `std` を維持した `rust-stack64k` では、`.wasm` サイズが `17,547 B` から `14,970 B` へ、コア関数数が 50 件から 37 件へ、`.data` サイズが `1,117 B` から `657 B` へ縮小しました。さらに空の `__wasm_call_ctors` 呼び出しがインライン化により関数本体から消えるため、Host JVM の `uppercase-ascii` 4 KiB が `10.04 µs` から `6.67 µs` へ短縮し、Android ART の `checksum-bytes` 16 B も `128.30 ns` から `49.65 ns` へ短縮しました。

最適化レベルの使い分けは以下の 3 通りを基準にしてください。

* コードサイズと境界速度を両立する既定選択の `-Os`
* コードサイズ最小化を優先する `-Oz`
* 実行速度優先でインライン化を強める `-O3`

今回の計測では、`-Oz` を選んでも `lcg-sum` 100 万回や 64 KiB バイト列処理のループ速度は Host JVM と ART の双方で低下しませんでした。ただし、複雑な制御構造や分岐を含む大きなコンポーネントでは `-Oz` がループ展開や分岐展開を抑える場合があるため、サイズと速度の均衡を重視する通常用途では `-Os` を推奨します。サイズ最優先で数バイト単位の削減を求める場合は `-Oz`、命令数増加を許容して分岐や小関数のインライン化を優先する場合は `-O3` を選んでください。また、AOT バックエンドが未対応の `simd128` や `tail-call`、例外処理命令の生成を避けるため、`--all-features` ではなく必要な機能フラグのみを明示することを推奨します。比較構成の再現コマンドは `fixtures/src/overhead-rust-opt/build.sh --with-wasm-opt` です。

### 構成ごとの実測サイズと出力一致

`overhead.wit` の 5 関数を同一仕様で実装し、`AotOverheadParityTest` と `OverheadParityTest` で純 Kotlin、手書き WAT、標準 Rust、および `wasm-opt` 適用済み各構成との全入力一致を確認しました。あわせて 64 KiB 入力の 500 回反復時に線形メモリページ数が増加しないこと、および 128 KiB 入力時に `memory.grow` が正しく動作することも検証しています。以下の表は `#217` 統合後の `origin/main` 基準における `.wasm` サイズと R8 縮小後サイズの実測値です。`wasm-opt` 適用欄の数値は `wasm-opt` version 134 による `-Os` と `--strip-debug` の適用結果です。

| 構成 | `.wasm` サイズ | コア関数数 | `.data` サイズ | 初期ページ数 | R8 APK サイズ | 非圧縮 DEX サイズ | DEX メソッド数 |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `wat-aot` | 1,419 B | 7 件 | 0 B | 2 ページ | 29,043 B | 16,240 B | 117 件 |
| `rust-aot` | 12,444 B | 25 件 | 186 B | 17 ページ | 41,080 B | 37,096 B | 176 件 |
| `rust-stack64k-aot` | 17,547 B | 50 件 | 1,117 B | 2 ページ | 45,321 B | 45,804 B | 205 件 |
| `rust-stack64k-wasmopt-aot` | 14,970 B | 37 件 | 657 B | 2 ページ | 45,244 B | 45,540 B | 204 件 |
| `rust-talc-aot` | 4,868 B | 11 件 | 12 B | 2 ページ | 34,173 B | 25,156 B | 161 件 |
| `rust-talc-wasmopt-aot` | 4,522 B | 11 件 | 9 B | 2 ページ | 33,824 B | 23,872 B | 152 件 |
| `rust-lolalloc-aot` | 4,051 B | 11 件 | 23 B | 2 ページ | 33,265 B | 23,944 B | 157 件 |
| `rust-lolalloc-wasmopt-aot` | 3,860 B | 10 件 | 20 B | 2 ページ | 32,756 B | 22,664 B | 147 件 |
| `rust-bump-aot` | 2,542 B | 8 件 | 12 B | 2 ページ | 31,617 B | 20,812 B | 146 件 |
| `rust-bump-wasmopt-aot` | 2,414 B | 8 件 | 9 B | 2 ページ | 31,204 B | 19,724 B | 139 件 |

標準ベースラインの `overhead-rust.wasm` を現在の `rustc` 1.100.1 で再ビルドすると `std` のパニック周辺コードが増えます。再ビルド結果は `17,550 B`、50 関数、`.data` `1,119 B`、初期 17 ページとなります。これに `wasm-opt -Os --strip-debug` を適用すると `15,358 B`、37 関数、`.data` `659 B` へ減りました。`rust-stack64k-aot` は別クレートである `overhead-rust-opt` 側で `std` フィーチャと `panic = "abort"` を含むリリースプロファイルを用いて `-zstack-size=65536` を適用した構成であり、サイズは同一ツールチェインで再ビルドしたベースラインとほぼ同等です。スタック縮小単体で初期メモリが 17 ページから 2 ページへ下がる一方、`dlmalloc` と `std` のコードサイズ自体は残ります。

これに対し、`no_std` と軽量アロケータおよび初期化ガード省略を組み合わせた `rust-talc-aot` では、同一 `rustc` 1.100.1 基準の `rust-stack64k-aot` 比較で `.wasm` が `17,547 B` から `4,868 B` へ、非圧縮 DEX が `45,804 B` から `25,156 B` へ縮小しました。さらに `wasm-opt -Os --strip-debug` を併用した `rust-bump-wasmopt-aot` では `.wasm` が `2,414 B`、非圧縮 DEX が `19,724 B`、DEX クラス数が 16 件、メソッド数が 139 件まで下がっています。また、Host JVM 上の `:benchmarks:benchOverhead` では、`open-close-session` が `rust-aot` の `28.96 µs` から全 2 ページ構成で `19.90〜21.17 µs` へ短縮しました。`-Oz` と `-O3` の差分および ARM64 Android 16 エミュレーター上の ART ベンチマーク比較の詳細は [性能とサイズ](../explanation/performance.md) 第 16 節に記載しています。

### 構成の選び方

用途に応じた構成の目安は以下の 3 パターンです。

* `std` の互換性を優先する構成
* 一般的な `no_std` 向け軽量構成
* ステートレス小サイズ向け特化構成

既存クレートや `std` API が必要な場合は、`-zstack-size=65536` の指定と `#[global_allocator]` の `talc` 差し替えを優先して検討してください。なお、`std` と `talc` の併用は `.wasm` サイズ縮小の事前確認にとどまり、R8 とベンチマークの定量評価は未実施です。`std` への依存を外せる場合は、`#![no_std]` と `talc` に `disable_run_ctors_once_workaround: true` を組み合わせる構成が機能制約とコードサイズの均衡を取る選択肢になります。状態を保持せず毎回の呼び出しで確保と解放が完結し、かつ呼び出し中の再確保も少ないホットパスでは、リセット型バンプアロケータが今回の比較構成の中で最小の DEX サイズと最小の 16 B 呼び出し時間を示しました。
