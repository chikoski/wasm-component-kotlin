# ホスト import と interface の共有

> [English](../en/guides/host-imports.md)

このガイドでは、コンポーネントが import する関数・interface・ホスト定義 `resource` を Kotlin 側で実装して渡す方法と、複数の world やライブラリ間で interface の型を共有する方法を説明します。

## 1. ホスト import の実装と `imports(...)`

WIT で import された関数や interface は、ホスト側（Kotlin）が実装してセッション開始時に渡します（[ADR-0011](../adr/0011-qualified-interface-keys.md)）。

* **world 直下の import**: 生成されたパッケージ直下の `interface Imports` を実装します
* **import された interface（例: `example:roundtrip/env-provider`）**: `<base>.<ns>.<pkg>.<iface>` パッケージに生成された Kotlin interface（例: `EnvProvider`）を実装します

world のファイルには、必要な import をすべて必須引数として受け取る `imports(...)` 関数が生成されます。どれかを渡し忘れるとコンパイルエラーになります。

```kotlin
import com.example.roundtrip.Imports
import com.example.roundtrip.RoundtripComponent
import com.example.roundtrip.example.roundtrip.env_provider.EnvProvider
import com.example.roundtrip.imports
import com.example.roundtrip.withSession

val hostImports = imports(
    exampleRoundtripEnvProvider = {
        object : EnvProvider {
            override fun getMultiplier(): Int = 6
            override fun formatTag(prefix: String, code: UInt): String = "$prefix#$code"
        }
    },
    // world 直下の import がある場合は world = { object : Imports { ... } } も引数に並ぶ
)

withSession(RoundtripComponent, hostImports) {
    // ...
}
```

各ラムダはセッションを開くたびに呼ばれるため、状態を持つ実装でもセッション間で混ざりません。セッション間で同じインスタンスを共有したい場合は、ラムダから同じオブジェクトを返します。

同期 AOT コンポーネントでは `imports` 関数が `AotImports` を返し、ローカルなホスト import は `Linker` を経由せず直接呼び出されます。非同期コンポーネントや CLI の単独生成では `imports` 関数が `ImportsFactory` を返します。どちらの構成でも、`imports` 関数に実装ファクトリを渡して `withSession`、`withSessionBlocking`、または `openSession` へ渡す書き方は共通です。

## 2. `Linker` と `ImportsFactory` の位置づけと直接利用

`Linker` は完全修飾キーとバイナリワイヤ形式でホスト import を登録するディスパッチャです。`ImportsFactory` はセッション開始時に `Linker` を供給するファクトリであり、通常はセッションごとに新しい `Linker` を生成します。

`async func`、`stream`、`future`、`error-context` などの非同期機能を使わない同期 AOT コンポーネントでは、`with` や `:runtime-wasi` を併用する場合も含めて、ローカルな import に対する `fun Linker.add` は生成されません。また、`withSession`、`withSessionBlocking`、および `openSession` は `AotImports` のみを受け取るため、同期コンポーネントへ `Linker` を直接渡せません。逆に、WIT に `async func` がなくても `stream`、`future`、`error-context` を使うコンポーネントは非同期経路で生成され、`ImportsFactory` と `Linker` を使います。

`Linker` と `ImportsFactory` が使われる主な場面は次の 3 つです。

* 非同期コンポーネントと CLI 単独生成におけるホスト import の登録と共有
* `with` や `--interfaces-only` による外部ライブラリおよび WASI 0.3 の合成と部分上書き
* テストやインメモリモックにおける `Linker.call` の直接呼び出し

非同期コンポーネントや CLI の `generate` サブコマンドで通常の world バインディングを生成した場合は、import した各 interface と world 直下の `Imports` に対して拡張関数 `fun Linker.add` が生成されます。これらの構成では `withSession`、`withSessionBlocking`、および `openSession` へ `ImportsFactory` または `Linker` を直接渡せます。なお、CLI に `--interfaces-only` を付けた場合は interface の型と `fun Linker.add` のみを生成するため、`withSession` と `openSession` は生成されません。複数のセッションで状態を分離したい場合は、セッションごとに新しい `Linker` を作る `ImportsFactory` で包みます。

```kotlin
import com.example.asyncapp.AsyncAppComponent
import com.example.asyncapp.example.async_app.logger.add
import com.example.asyncapp.withSession
import wasm2kt.runtime.ImportsFactory
import wasm2kt.runtime.Linker

val hostImports = ImportsFactory {
    Linker().apply {
        add(MyLogger())
    }
}

withSession(AsyncAppComponent, hostImports) {
    // ...
}
```

`Linker` インスタンス自体も自身を返す `ImportsFactory` を実装しています。そのため、`Linker` をそのまま渡すと、開いた全セッションで同じハンドラが共有されます。セッション使用中に `Linker` を変更しないでください。すべての登録はセッション開始前に完了させます。`Linker` や `ImportsFactory` を直接渡した場合、world が必要とするキーがすべて揃っているかはセッション開始時に検査され、不足があれば `IllegalArgumentException` が投げられます。

同期コンポーネントで `with` による外部ライブラリや `:runtime-wasi` を併用する場合は、`Linker` を直接 `withSession` へ渡すのではなく、`wasi03Imports` などの `ImportsFactory` を生成済み `imports` 関数の `base` 引数へ渡します。この場合、ローカルな import はコンパイル時に必須検査されます。一方、`base` 側のマップ済みキーに不足があるときはセッション開始時に `IllegalArgumentException` が投げられます。詳しくは第 4 節と第 5 節を参照してください。

リリースビルド時のサイズ面ではトレードオフがあります。`with` を使わない同期 AOT コンポーネントは `Linker` とバイナリワイヤ層を参照しないため、R8 でこれらを除去できます。一方、`with` 対応付けを使う構成や非同期コンポーネントでは、`Linker` とバイナリワイヤ層がリリースビルドに保持されます。

## 3. ホスト定義 `resource`（import された `resource`）

world 直下、または import した interface にある `resource` は、ホストが実装します（[ADR-0008](../adr/0008-host-defined-resources.md)）。

* リソース本体は `WitHostResource`（`AutoCloseable` を継承）を実装する Kotlin `interface` として生成され、メソッドのみを持ちます
* `constructor`（`new<Resource>`）と `static` 関数（`<resource><Func>`）は、そのリソースを含むホスト用 interface（または `Imports`）のメンバーになります

```wit
package example:host-res@0.1.0;

interface store {
    resource blob {
        constructor(init: list<u8>);
        size: func() -> u32;
        read: func() -> list<u8>;
        merge: static func(a: borrow<blob>, b: own<blob>) -> blob;
    }
}

world host-res {
    import store;
    export measure: func(b: borrow<blob>) -> u32;
}
```

```kotlin
import com.example.hostres.example.host_res.store.Blob
import com.example.hostres.example.host_res.store.Store
import com.example.hostres.imports
import com.example.hostres.measure
import com.example.hostres.withSession

class MemoryBlob(private val bytes: ByteArray) : Blob {
    override fun size(): UInt = bytes.size.toUInt()
    override fun read(): ByteArray = bytes
    override fun close() {
        // コンポーネントが最後の own ハンドルを drop したとき、またはセッション終了時に呼ばれる
    }
}

val hostImports = imports(
    exampleHostResStore = {
        object : Store {
            override fun newBlob(init: ByteArray): Blob = MemoryBlob(init)
            override fun blobMerge(a: Blob, b: Blob): Blob = MemoryBlob(a.read() + b.read())
        }
    },
)

withSession(component, hostImports) {
    // borrow: この呼び出しの間だけ貸し出され、呼び出し後もホスト側で使える
    val len = measure(MemoryBlob(byteArrayOf(1, 2, 3)))
}
```

### 所有権とライフサイクルの規則

* **own でゲストへ渡す**: 所有権がコンポーネントへ移り、コンポーネントが drop した時点で `close()` が呼ばれます。一度 own で渡してコンポーネントが保持している同じオブジェクトを、再度 own や borrow で渡すとエラーになります（[#37](https://github.com/chikoski/wasm-component-kotlin/issues/37)）
* **own でゲストから返される**: ホストの手元に所有権が戻るため、`close()` は呼ばれません
* **borrow でゲストへ渡す**: その呼び出しの間だけ貸し出されます。呼び出しが終わると貸し出しは解除され、ホスト側でそのまま使い続けられます
* **セッション終了時**: コンポーネントがまだ保持している own ハンドルのオブジェクトに対して `close()` が呼ばれます
* **スレッド制約**: ホスト定義 `resource` の受け渡しは、そのセッションの呼び出し中（同じスレッド）に限られます。同一セッションに対する複数スレッドからの呼び出しはセッション内で直列化されます（[#75](https://github.com/chikoski/wasm-component-kotlin/issues/75)）

## 4. 既存のパッケージの interface を共有する（`with`）

複数のコンポーネントが同じ WIT interface（たとえば `wasi:cli` や共通の型定義 interface）を import する場合、デフォルトでは各コンポーネントの出力先パッケージごとに別々の型が生成されます。
`with` を使うと、import した interface を既存のパッケージに対応付け、事前コンパイル済みの型と `Linker.add` 実装を複数のコンポーネントで共有できます。同期 AOT コンポーネントでも、`with` で対応付けた外部ライブラリの境界は `AotMappedImportBridge` を通じて `Linker` へ接続されます。設計の詳細は [ADR-0014](../adr/0014-interface-mappings.md) を参照してください。

### Gradle プラグインでの共有

1. **自動検出（デフォルト有効）**: コンパイルクラスパス上の依存ライブラリ（jar または別モジュール）に `META-INF/wasm2kt/interfaces/*.json` マニフェストが含まれており、コンポーネントが同じバージョンの interface を import している場合、プラグインは自動的にそのライブラリのパッケージを使います（`wasm2kt { useLibraryInterfaces.set(false) }` で無効化できます）
2. **明示的な指定**: コンポーネント定義の中で `with(interfaceName, packageName)` を指定します

```kotlin
wasm2kt {
    components {
        register("app") {
            source.set(file("src/main/wasm/app.wasm"))
            packageName.set("com.example.app")
            with("example:shared/types@0.1.0", "com.example.shared.example.shared.types")
        }
    }
}
```

### CLI での共有

共有用の interface ライブラリを作るには `--interfaces-only` を使い、利用側では `--library` または `--with` を指定します。

```bash
# 1. 共有したい interface とマニフェストだけを生成する
./gradlew run --args="generate shared.wit -o build/shared-src --resources-output build/shared-res -p com.example.shared --interfaces-only"

# 2. マニフェストを含むディレクトリや jar を指定して生成する（または --with で個別に指定する）
./gradlew run --args="generate app.wasm -o build/app-src -p com.example.app --library build/shared-res"
```

> **制約**: `with` で共有できるのは **import した interface のみ**です。export した interface の型は world ごとに生成されます。

## 5. WASI 0.3 のホスト実装を利用する

AOT ランタイムでは `runtime-wasi` モジュールが WASI 0.3 の標準ホスト実装を提供します。対象パッケージは次の 4 つです。

* `wasi:random`
* `wasi:clocks`
* `wasi:cli`
* `wasi:filesystem`

`wasi:random` は暗号論的および非暗号論的乱数を生成します。`wasi:clocks` は単調時計とシステム時計、および非同期待機を提供します。`wasi:cli` は環境変数、引数、終了コード、標準入出力の非同期ストリームを提供します。`wasi:filesystem` はホストディレクトリへの能力ベースのサンドボックスマウントを提供します。設計方針の詳細は [ADR-0020](../adr/0020-wasi03-filesystem-sandboxing-and-mounts.md)、[ADR-0022](../adr/0022-wasi03-scope-and-host-configuration.md)、および [ADR-0034](../adr/0034-wasi-clocks-timezone-unstable-and-wit-sync.md) を参照してください。

### Gradle プラグインでの設定

Gradle プラグインで `addWasiDependency` を有効にすると、プラグインと同じバージョンの `runtime-wasi` が依存関係に追加されます。`useLibraryInterfaces` が有効であれば、`runtime-wasi` に同梱されたマニフェストが検出され、WASI 0.3 の interface 型生成は自動で省略されます。

```kotlin
wasm2kt {
    addWasiDependency.set(true)
    components {
        register("wasi-app") {
            source.set(file("src/main/wasm/app.wasm"))
            packageName.set("com.example.app")
        }
    }
}
```

### `wasi03Imports` と生成済み `imports` の合成

`wasi03Imports` 関数は、セッションごとに独立した WASI 0.3 の環境を構築する `ImportsFactory` を返します。設定ブロックは `withSession` や `openSession` で新しいセッションを開始するたびに再評価されます。そのため、`stdin` や `stdout` にプロバイダ形式を指定すればセッション単位で新しいストリームを割り当てられます。

`wasi03Imports` の出力を生成済みワールドの `imports` 関数の `base` 引数に渡すと、WASI 以外のアプリ固有の import だけを追加で指定できます。マッピング済みの WASI 引数に個別ファクトリを渡した場合は `base` の実装を差し替えられます。`ImportsFactory` 同士を `+` 演算子や `Linker.addAll` で組み合わせることもできます。

```kotlin
val sessionOutputs = mutableListOf<ByteArrayOutputStream>()

val wasiBase = wasi03Imports {
    args("app", "--verbose")
    env("MODE" to "prod")
    stdin { ByteArrayInputStream("hello".encodeToByteArray()) }
    stdout { ByteArrayOutputStream().also { sessionOutputs += it } }
    mounts {
        readOnly("/assets", Paths.get("assets"))
        readWrite("/work", Paths.get("work"))
    }
}

val appImports = imports(
    base = wasiBase,
    exampleWasiAppAudit = { MyAuditImpl() },
)

withSession(AppComponent, appImports) {
    runSummary()
}
```

公開する WASI パッケージ群を制限したい場合は `includeRandom`、`includeClocks`、`includeCli`、`includeFilesystem` フラグを `false` に設定します。既定値はすべて `true` です。`includeFilesystem` を `false` にした場合は `mounts` などを同時に設定できません。なお、`wasi03Imports` で `includeFilesystem` を `false` にしても内部ビルダーがファイルシステム関連クラスを参照するため、R8 では除去されません。`wasi:filesystem` を import しない構成でリリースサイズを抑えたい場合は、`ImportsFactory` 内で `Linker.addWasiRandom` や `Linker.addWasiClocks` など必要なパッケージだけを個別登録します。`wasi:http` と `wasi:sockets` は P2 で追跡しています。

`wasi:clocks/timezone@0.3.0` は公式 WASI 仕様の `@unstable(feature = clocks-timezone)` 扱いであり、`wasi03Imports`、`Linker.addWasi03`、および既定引数の `Linker.addWasiClocks` では登録されません。利用する場合は `Wasi03.Builder` で `includeUnstableTimezone = true` を指定するか、`Linker.addWasiClocks` へ `timezone` 引数を明示するか、`Linker.addWasiTimezone` を呼び出します。`includeClocks` が `false` の状態で `includeUnstableTimezone = true` を指定した場合や、`includeClocks` または `includeUnstableTimezone` が `false` の状態で `zoneSupplier` を代入した場合は、`IllegalArgumentException` が送出されます。`Wasi03` を使わずに既定引数の `Linker.addWasiClocks` のみを呼ぶ構成では `WasiTimezone` を参照しないため、R8 による除去の余地を保てます。

### `wasi:filesystem` のサンドボックスとシンボリックリンクの仕様差分

標準の `WasiPathDescriptor` は、[ADR-0020](../adr/0020-wasi03-filesystem-sandboxing-and-mounts.md) に基づき事前オープンされたディレクトリ外への脱出を厳格に防ぎます。先頭のスラッシュ、バックスラッシュ、NUL 文字、および基準ディレクトリを越える `..` 参照はすべて `ErrorCode.NotPermitted` または `ErrorCode.Invalid` として拒否します。

シンボリックリンクの扱いでは、公式 `wasi:filesystem` 仕様の `path-resolution.md` と意図的な差分があります。公式の `path-resolution.md` では、作成や移動の時点ではルート外を指す相対シンボリックリンクを許可し、パス解決時にサンドボックス境界を検証します。一方、`WasiPathDescriptor` は ADR-0020 に従い、`symlink-at`、`rename-at`、および `readlink-at` の各操作時点でも基準ディレクトリ外を指す相対リンクや絶対リンクを `ErrorCode.NotPermitted` として直ちに拒否します。この仕様は、JVM 17 と Android API 26 の `java.nio.file.Path` に記述子相対の `openat` が存在しない制約を踏まえた設計です。解決時だけでなく作成や移動の段階から境界外リンクの混入を防いでいます。
