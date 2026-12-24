# oracle

ADR-0027 で採用した記録型 Wasmtime オラクルの独立 Rust クレートです。宣言的な入力シナリオを Wasmtime 48 LTS で実行し、決定的なゴールデン出力を `oracle/golden/` に記録します。Kotlin 側の `RecordedWasmtimeOracleTest` が同じ入力シナリオを AOT バックエンドで実行し、記録済みのゴールデン出力と照合します。

## 構成

主要ファイルとディレクトリは次のとおりです。

* `Cargo.toml` と `Cargo.lock`
* `rust-toolchain.toml`
* `src/main.rs`
* `src/scenario.rs`
* `src/normalize.rs`
* `src/runner.rs`
* `scenarios/`
* `golden/`

`Cargo.toml` は `wasmtime` を `decomposer/Cargo.toml` の `wasmtime-environ` と同じ `=48.0.12` に固定します。`rust-toolchain.toml` は `decomposer/rust-toolchain.toml` と同じ `1.97.0` に固定します。`scenarios/` にはフィクスチャごとの入力シナリオ JSON を置き、`golden/` にはオラクルが出力した期待結果 JSON を保存します。

## 実行と再生成

リポジトリルートから `oracle/` ディレクトリへ移動し、以下のコマンドで検証と再生成を実行します。

```sh
cargo clippy --locked --all-targets -- -D warnings
cargo test --locked
cargo run --locked
```

`cargo run --locked -- --check` を指定すると、既存ファイルへ書き込まずに `oracle/golden/` との一致を検証できます。再生成の再現性は `git diff --exit-code oracle/golden/` で確認します。

## 入力シナリオ規約

各シナリオ JSON は 1 つのフィクスチャを対象とし、複数の独立セッションを定義します。セッションは `host_mock` と `steps` を持ちます。各ステップの操作種別は `invoke`、`drop-resource`、`resolve` の 3 種です。

大容量入力を JSON に直接展開するとファイルが肥大化するため、シナリオでは `$gen` 生成子を使用できます。

* `byte-seq`
* `opt-s32-seq`
* `u32-seq`
* `repeat-str`
* `char`

`byte-seq` は `len`、`mul`、`add` からバイト列を生成します。`opt-s32-seq` は `noneEvery` ごとに `null` を含む `option<s32>` 列を生成します。`u32-seq` は等差数列、`repeat-str` は文字列反復、`char` は符号位置からの単一文字生成を担います。

## 正規化規則

Phase 1 で確定した出力正規化規則は以下の 5 項目です。

* 大容量ペイロードのダイジェスト化
* マップの型タグ付き正規キーと重複キーの扱い
* 整数とフラグの表現
* 浮動小数点数の表現
* 結果種別と既知仕様差の切り分け

### 大容量ペイロードのダイジェスト化

生データのまま JSON へ出力すると差分可読性が低下するため、閾値を超える値は `$digest` オブジェクトへ正規化します。バイト列である `list<u8>` の閾値は 1,024 バイトです。超過時は先頭 16 バイトと末尾 16 バイトのサンプルに加え、生バイト列に対する SHA-256 の小文字 16 進ダイジェストを記録します。

一般リストである `list<T>` の閾値は 256 要素です。超過時は先頭 8 要素と末尾 8 要素の正規化済みサンプルに加え、正規化バイト列に対する SHA-256 ダイジェストを記録します。正規化バイト列は ADR-0015 の形式と一致するリトルエンディアン符号化とし、要素数 `u32` の後に各要素の正規化バイト列を連結します。

文字列である `string` の閾値は UTF-8 で 1,024 バイトです。超過時は先頭 32 個と末尾 32 個の Unicode スカラー値をサンプルとして記録し、UTF-8 バイト列に対する SHA-256 ダイジェストを付与します。

### マップの型タグ付き正規キーと重複キーの扱い

Wasmtime の汎用 `Val::Map` は要素列を順序付きで保持するため、ハッシュマップ由来の非決定性は発生しません。ただし比較時の一意性を保つため、`map<K, V>` の各エントリには型タグ付き正規キー `key_id` を付与します。`key_id` はキー型のタグ名とコロンに続き、キーの正規化バイト列を小文字 16 進文字列へ変換した形式です。たとえば文字列 `"a"` は `string:0100000061`、`u32` の `42` は `u32:2a000000` となります。

エントリ配列は `key_id` の ASCII 辞書順で安定ソートし、`$map` オブジェクトに格納します。安定ソートを用いるため、同一キーが複数現れる場合もワイヤ上の相対順序を保持します。重複キーの後勝ち規則はオラクル正規化で畳み込まず、型付き Kotlin `Map<K, V>` を検証する `AotPhase2DifferentialTest` などの AOT テストで直接確認します。

### 整数とフラグの表現

`s8`、`u8`、`s16`、`u16`、`s32`、`u32`、`s64` は JSON 整数として記録します。`u64` は精度欠落を防ぐため、常に 10 進文字列で記録します。`flags` は有効なフラグ名を ASCII 辞書順に並べた文字列配列として記録します。`record` のフィールドはキー名で昇順ソートします。

### 浮動小数点数の表現

`f32` と `f64` では `-0.0` と `+0.0` を明確に区別します。すべての NaN 値は決定性を保つため正規 Quiet NaN のビット列へ丸めます。`f32` の正規 NaN は `0x7fc00000`、`f64` の正規 NaN は `0x7ff8000000000000` です。

出力形式は `$f32` または `$f64` と `bits` を持つオブジェクトです。`+0.0` の `f32` は `0x00000000`、`-0.0` の `f32` は `0x80000000` として記録します。`+0.0` の `f64` は `0x0000000000000000`、`-0.0` の `f64` は `0x8000000000000000` として記録します。比較では `bits` の完全一致を要求します。

### 結果種別と既知仕様差の切り分け

各ステップの結果は次の種別に分類します。

* `ok`
* `guest_trap`
* `host_arg_error`
* `host_import_exception`
* `duplicate_borrow_own`
* `arg_count_mismatch`
* `resolve_error`

Wasmtime 固有のエラーメッセージ文言はゴールデン出力に含めません。`host_import_exception` では元の例外型名と `poisoned` 状態を記録します。`poisoned` は Wasmtime が `Trap` を返した場合、または同一セッションの後続ステップが `cannot enter component instance` を観測した場合に `true` として記録します。`duplicate_borrow_own` では `poisoned` が `false` であることを記録し、Kotlin 側で `IllegalStateException` かつハンドル継続利用可能であることを確認します。

ADR-0007 で記録された既知仕様差として、lift 中のトラップ後に同一インスタンスを poison するかどうかは Wasmtime 48 と仕様準拠実装で異なります。lift 中のトラップ自体は Wasmtime 48 では `poisoned` が `false` となる一方、AOT は仕様の `trap_if` に従って `poisoned` が `true` となります。比較テストではその場合でも種別や他フィールドの一致と AOT 側の `poisoned` が `true` であることを確認します。該当する後続ステップのみシナリオ上で `exclude_reason` に `adr-0007-post-lift-trap-poison` を付与します。比較テストではその後続ステップについて AOT 側が poison されることを確認しつつ、Wasmtime 側の戻り値との比較から除外します。

## 変更統制

`oracle/golden/` 配下のファイルはテストケースそのものとして扱います。手編集は禁止です。更新は必ず Rust オラクルの再実行によって行い、差分が許容される理由は入力シナリオの拡張、フィクスチャの仕様変更、および Wasmtime LTS の更新の 3 種に限ります。
