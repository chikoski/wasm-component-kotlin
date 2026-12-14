#!/usr/bin/env bash
# Builds optimized Rust guest variants for overhead comparison (#233, #236) without touching fixtures/overhead-rust.wasm.
# Verified with rustc 1.100.1 (pinned in rust-toolchain.toml) and wasm-tools 1.258.0.
# Pass --with-wasm-opt (or WITH_WASM_OPT=1) to also emit Binaryen wasm-opt (verified with version 134) variants:
#   ./build.sh --with-wasm-opt
set -euo pipefail
cd "$(dirname "$0")"
rustup target add wasm32-unknown-unknown >/dev/null

WITH_WASM_OPT="${WITH_WASM_OPT:-0}"
for arg in "$@"; do
  case "$arg" in
    --with-wasm-opt) WITH_WASM_OPT=1 ;;
    *) echo "Unknown argument: $arg" >&2; exit 1 ;;
  esac
done

if [ "$WITH_WASM_OPT" = "1" ] && ! command -v wasm-opt >/dev/null 2>&1; then
  echo "wasm-opt not found in PATH" >&2
  exit 1
fi

CORE_WASM="target/wasm32-unknown-unknown/release/overhead_rust_opt_fixture.wasm"
STACK_FLAG="-C link-arg=-zstack-size=65536"
WASM_OPT_FEATURES="--enable-bulk-memory-opt --enable-multivalue --enable-mutable-globals --enable-nontrapping-float-to-int --enable-sign-ext"

build_core() {
  local features="$1"
  RUSTFLAGS="$STACK_FLAG" cargo build --locked --release --target wasm32-unknown-unknown \
    --no-default-features --features "$features"
}

emit_component() {
  local core_path="$1"
  local out_name="$2"
  wasm-tools component new "$core_path" -o "../../$out_name"
  wasm-tools validate "../../$out_name"
}

emit_wasmopt_component() {
  local opt_level="$1"
  local out_name="$2"
  local opt_core="target/wasm32-unknown-unknown/release/overhead_rust_opt_fixture.${out_name}.core.wasm"
  wasm-opt "$opt_level" --strip-debug $WASM_OPT_FEATURES "$CORE_WASM" -o "$opt_core"
  emit_component "$opt_core" "$out_name"
}

build_variant() {
  local base_name="$1"
  local features="$2"
  local extra_opts="${3:-}"
  build_core "$features"
  emit_component "$CORE_WASM" "${base_name}.wasm"
  if [ "$WITH_WASM_OPT" = "1" ]; then
    emit_wasmopt_component "-Os" "${base_name}-wasmopt.wasm"
    for opt in $extra_opts; do
      case "$opt" in
        -Oz) emit_wasmopt_component "-Oz" "${base_name}-wasmopt-oz.wasm" ;;
        -O3) emit_wasmopt_component "-O3" "${base_name}-wasmopt-o3.wasm" ;;
        *) echo "Unsupported extra opt flag: $opt" >&2; exit 1 ;;
      esac
    done
  fi
}

build_variant "overhead-rust-stack64k" "std" "-Oz -O3"
build_variant "overhead-rust-talc" "alloc-talc,no-ctors-guard" "-O3"
build_variant "overhead-rust-lolalloc" "alloc-lol,no-ctors-guard" "-Oz"
build_variant "overhead-rust-bump" "alloc-bump,no-ctors-guard"
