#!/usr/bin/env bash
# Rebuilds the self-hosted decomposer WIT component for wasm32-unknown-unknown (zero imports),
# self-decomposes it with the native decomposer binary, and updates decomposer/dist/.
#
# The build is reproducible: the toolchain is pinned in rust-toolchain.toml, dependencies in
# Cargo.lock, and machine-specific paths (Cargo home, checkout location) are remapped so they
# don't end up in panic messages. CI rebuilds it and fails if dist/ differs.
set -euo pipefail
cd "$(dirname "$0")"
here="$(pwd -P)"
cargo_home="$(cd "${CARGO_HOME:-$HOME/.cargo}" && pwd -P)"

# Cargo hashes `rustc -vV` (including `host:`) into every crate's `-C metadata`, which
# changes mangled symbol hashes and LTO ordering across host OSes. Normalize `host:` so
# macOS and Linux CI produce a byte-identical module.
rustc_bin="$(rustup which rustc)"
mkdir -p target
rustc_wrapper="${here}/target/rustc-linux-host.sh"
cat >"$rustc_wrapper" <<EOF
#!/usr/bin/env bash
if [ "\$#" -eq 1 ] && [ "\$1" = "-vV" ]; then
  "$rustc_bin" -vV | sed 's/^host: .*/host: x86_64-unknown-linux-gnu/'
  exit 0
fi
exec "$rustc_bin" "\$@"
EOF
chmod +x "$rustc_wrapper"

# 1. Build the native CLI binaries (decomposer + pure-Rust ComponentEncoder wrapper).
unset RUSTC RUSTFLAGS
cargo build --locked --release --bin wasm2kt-decompose --bin wasm2kt-componentize

# 2. Build the zero-import wasm32-unknown-unknown core module with reproducible path remapping.
export RUSTC="$rustc_wrapper"
export RUSTFLAGS="--remap-path-prefix=${cargo_home}=/cargo --remap-path-prefix=${here}=/decomposer"
export SOURCE_DATE_EPOCH=0
cargo build --locked --release --target wasm32-unknown-unknown -p wasm2kt-decomposer-component

unset RUSTC RUSTFLAGS

core_wasm="${here}/target/wasm32-unknown-unknown/release/wasm2kt_decomposer_component.wasm"
component_wasm="${here}/target/wasm32-unknown-unknown/release/wasm2kt-decomposer-component.wasm"

# 3. Componentize with pure-Rust wit_component::ComponentEncoder (no external wasm-tools needed).
"${here}/target/release/wasm2kt-componentize" "${core_wasm}" "${component_wasm}"

# 4. Self-decompose into reproducible dist/ artifacts (plan.json, wit.json, core0.wasm).
stage_dir="${here}/target/dist-stage"
rm -rf "${stage_dir}"
mkdir -p "${stage_dir}"
"${here}/target/release/wasm2kt-decompose" "${component_wasm}" "${stage_dir}"

if [ -f "${stage_dir}/wit-error.txt" ]; then
  echo "error: self-decomposition produced wit-error.txt:" >&2
  cat "${stage_dir}/wit-error.txt" >&2
  exit 1
fi
if [ ! -f "${stage_dir}/core0.wasm" ] || [ -f "${stage_dir}/core1.wasm" ]; then
  echo "error: expected exactly one core module (core0.wasm) from self-decomposition" >&2
  ls -la "${stage_dir}" >&2
  exit 1
fi

# Verify zero imports on core0.wasm and reduced Core Wasm feature compatibility when wasm-tools is available.
if command -v wasm-tools >/dev/null 2>&1; then
  if wasm-tools objdump "${stage_dir}/core0.wasm" | grep -qE '^[[:space:]]*imports '; then
    echo "error: core0.wasm must have zero imports:" >&2
    wasm-tools objdump "${stage_dir}/core0.wasm" | grep -E '^[[:space:]]*imports ' >&2
    exit 1
  fi
  wasm-tools validate \
    --features="-simd,-relaxed-simd,-exceptions,-legacy-exceptions,-tail-call,-gc,-memory64,-threads" \
    "${stage_dir}/core0.wasm"
fi

mkdir -p dist
rm -f dist/core*.wasm dist/plan.json dist/wit.json dist/wit-error.txt dist/wasm2kt-decompose.wasm
cp "${stage_dir}/plan.json" "${stage_dir}/wit.json" "${stage_dir}/core0.wasm" dist/

sha256_cmd() {
  if command -v sha256sum >/dev/null; then sha256sum "$@"; else shasum -a 256 "$@"; fi
}
sha256_cmd dist/plan.json dist/wit.json dist/core0.wasm

"${here}/generate-licenses.sh"
