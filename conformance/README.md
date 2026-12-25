# Component Model の公式テストスイート

`component-model/` は、[WebAssembly/component-model](https://github.com/WebAssembly/component-model) の `test/` を、決まったコミットで写したものです。コミットは `component-model/COMMIT`、ライセンスは同じディレクトリの `LICENSE` と `LICENSE-APACHE` に置いています。
AOT バックエンドが仕様に適合しているかを、記録型 Wasmtime オラクルとは別に仕様の正解で確かめるために使います。[ADR-0017](../docs/adr/0017-component-model-conformance-suite.md) と [ADR-0027](../docs/adr/0027-aot-only-recorded-oracle-and-self-hosted-decomposer.md) に基づき、`ConformanceTest` は廃止され、現在は `AotConformanceTest` と `AotPhase2ConformanceTest` を実行します。Core Wasm 2.0 仕様の適合性テストは [Core Wasm 2.0 公式テストスイート](core-wasm/README.md) に独立して配置しています。

## 実行

```bash
./gradlew :integration-tests:test --tests 'wasm2kt.conformance.AotConformanceTest'
./gradlew :integration-tests:test --tests 'wasm2kt.conformance.AotPhase2ConformanceTest'
```

`AotConformanceTest` が `.wast` を `wasm-tools json-from-wast` で変換し、コンポーネントを同梱の decomposer で分解して AOT バックエンドで実行します。テストは `values/strings.wast:23 assert_return f1` のような形式でコマンドごとに 1 つ生成されます。`AotPhase2ConformanceTest` は `values/` と `resources/` の同期項目をビルド時 Phase 2 直接結合経路でコンパイルして実行します。

対象のディレクトリは `values/`、`resources/`、`async/` です。`validation/`、`linking/`、`binary/` は実行対象に含めていません。`assert_trap` は `ComponentTrapException` になることを確かめます。エラーメッセージの文言は比較しません。`assert_invalid` は分解が失敗すること、`assert_uninstantiable` はインスタンス化が `ComponentTrapException` になることを確かめます。コマンドごとに 20 秒の制限を設け、async の task が終わらない場合でも実行全体が止まらないようにしています。

## 失敗を管理する

既知の失敗は `skip-aot.txt` に、理由と Issue の番号を付けて書きます。`skip.txt` は旧 Chicory 経路の履歴リンク向けにのみ残しています。

* ファイル単体指定
* ファイル名と行番号の指定

ファイル名のみを書くとそのファイル全体をスキップし、コロンと行番号を添えると該当コマンドだけをスキップします。仕様リポジトリの `nyi.txt` に載ったファイルもスキップします。載せたコマンドが通るようになるとテストは陳腐化エラーとして失敗するため、直した時点で `skip-aot.txt` から削除してください。コンポーネントを作れなかったときは、そのコンポーネントに対するコマンドを失敗ではなくスキップにします。

現在の `skip-aot.txt` には、`wasmtime-environ` 48 が同一インスタンスや祖先インスタンスへの再入を無条件トラップへコンパイルする制約に起因する `async/` の 30 件のみを残しています。また、上流 PR #776 で強化された `validation/outer-alias.wast` および `validation/outer-alias-component-type.wast` の `outer` エイリアス検証は、`decomposer` が利用する `wasmparser` 0.254 の範囲に依存します。いずれも [ADR-0010](../docs/adr/0010-wasmtime-lts.md) で定めた Wasmtime LTS 更新時にあわせて追従する方針です。

## 更新する

```bash
conformance/update.sh <コミット>
```

更新したら `AotConformanceTest` と `AotPhase2ConformanceTest` を実行し、`skip-aot.txt` を精査します。新しいテストが `wasm-tools` で変換できないときは、そのファイルを `skip-aot.txt` に載せます。
