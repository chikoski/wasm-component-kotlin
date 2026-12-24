# CLI Reference (`wasm2kt`)

> [日本語](../../reference/cli.md)

> [!NOTE]
> Under [ADR-0027](../../adr/0027-aot-only-recorded-oracle-and-self-hosted-decomposer.md) Phase 3, `rust-bridge`, `:runtime-wasmtime`, `:runtime-chicory`, `Wasm2KtBackend.CHICORY`, and `wasm2kt bridge` have been removed. `AOT` is now the only supported backend.

The `wasm2kt` CLI provides two subcommands corresponding to build steps:

* `wasm2kt generate` (default when no subcommand is given): Generates Kotlin bindings from `.wit` / `.wasm` / JSON AST.
* `wasm2kt bridge`: Generates and builds a Rust typed Wasmtime bridge crate for one or more components ([ADR-0016](../../adr/0016-typed-bridge-from-wit-json.md), Japanese).

Inside this repository, run it via `./gradlew :cli:run --args="..."` (or `./gradlew run --args="..."`, with the repository root as the working directory).

---

## 1. `wasm2kt generate`

```text
Usage: wasm2kt generate [<options>] [<input-path>]
```

Omitting `generate` and running `wasm2kt <input-path> -o ... -p ...` behaves identically.

### Arguments and Options

| Argument / Option | Required | Description |
| :--- | :--- | :--- |
| `<input-path>` | Required unless `--from-json` | Path to a `.wit` file, WIT package directory, `.wasm` component binary, or JSON AST file. Reads from stdin when omitted with `--from-json` |
| `-o`, `--output=<path>` | Required | Output directory for generated `.kt` files |
| `-p`, `--package=<text>` | Required | Base package name for generated Kotlin code |
| `-w`, `--world=<text>` | Optional | Target WIT `world` name when the input defines multiple worlds |
| `--from-json` | Optional | Treats input directly as `wasm-tools component wit --json` output without invoking `wasm-tools` |
| `--no-wasmtime` | Optional | Omits Wasmtime FFM and JNI session implementations |
| `--with=<interface=package>` | Optional (repeatable) | Skips generating an imported fully qualified interface (e.g., `wasi:filesystem/types@0.3.0=wasm2kt.wasi.wasi.filesystem.types`) and reuses types and `Linker.add` from the given package ([ADR-0014](../../adr/0014-interface-mappings.md), Japanese) |
| `--library=<path>` | Optional (repeatable) | Jar or resource directory produced by `--interfaces-only`. Reuses any imported interface whose manifest version matches |
| `--no-library-interfaces` | Optional | Disables automatic manifest matching from `--library`, applying only explicit `--with` mappings |
| `--interfaces-only` | Optional | Generates only imported interfaces and their manifest (`META-INF/wasm2kt/interfaces/<package>.json`) without generating a world or session |
| `--resources-output=<path>` | Optional | Output directory for `--interfaces-only` manifests (defaults to `--output`) |
| `--bridge-id=<text>` | Optional | Opens Wasmtime sessions using this component ID in a typed bridge (`wasm2kt bridge`) ([ADR-0016](../../adr/0016-typed-bridge-from-wit-json.md), Japanese) |
| `--wasm-tools-path=<text>` | Optional | Path to the `wasm-tools` executable (default: `"wasm-tools"`) |

### Examples

```bash
# Generate from a .wit file
./gradlew run --args="generate fixtures/counter.wit -o build/generated -p com.example.counter"

# Generate from a .wasm with a typed bridge ID
./gradlew run --args="generate fixtures/counter.wasm -o build/generated -p com.example.counter --bridge-id counter"

# Pipe JSON AST directly from wasm-tools
wasm-tools component wit --json fixtures/counter.wasm | ./gradlew run --args="generate --from-json -o build/generated -p com.example.counter"
```

---

## 2. `wasm2kt bridge`

Generates a typed Wasmtime bridge (Rust Cargo crate and native shared library) from one or more components ([ADR-0016](../../adr/0016-typed-bridge-from-wit-json.md), Japanese).
Because only one Wasmtime bridge library is loaded per process, pass multiple `--component` flags to a single `wasm2kt bridge` invocation when using multiple components.

```text
Usage: wasm2kt bridge [<options>]
```

### Options

| Option | Required | Description |
| :--- | :--- | :--- |
| `-o`, `--output=<path>` | Required | Output directory for the generated Cargo crate |
| `--component=<id=path>` | Required (1+) | Component ID (matching `generate --bridge-id`) and path to `.wasm` / `.wit` / `.json` |
| `--world=<id=world>` | Optional (repeatable) | Target world name for a component whose WIT defines multiple worlds |
| `--build` | Optional | Runs `cargo build --release --locked` after generating the crate and prints the built shared library path |
| `--target=<triple>` | Optional | Rust target triple (defaults to host platform) |
| `--target-dir=<path>` | Optional | Cargo `target` directory; sharing across builds avoids recompiling Wasmtime crates |
| `--resources-output=<path>` | Optional (requires `--build`) | Copies the built shared library to `<path>/META-INF/wasm2kt/native/<platform>/` so `runtime-wasmtime` discovers it automatically on the classpath ([#65](https://github.com/chikoski/wasm-component-kotlin/issues/65)) |
| `--cargo=<text>` | Optional | Path to the `cargo` executable (default: `"cargo"`) |
| `--wasm-tools-path=<text>` | Optional | Path to the `wasm-tools` executable (default: `"wasm-tools"`) |

### Example

```bash
./gradlew run --args="bridge -o build/typed-bridge \
  --component counter=fixtures/counter.wasm \
  --component types=fixtures/types.wasm \
  --build \
  --resources-output build/typed-bridge-resources"
```
