//! Pure-Rust componentizer using `wit_component::ComponentEncoder`.
//!
//! Converts the `wasm32-unknown-unknown` core module produced by `wasm2kt-decomposer-component`
//! (which embeds its WIT world metadata via `wit-bindgen`) into a validated zero-import
//! WebAssembly component without requiring the external `wasm-tools` CLI.
//!
//! Usage: `wasm2kt-componentize <core.wasm> <out-component.wasm>`

use anyhow::{bail, Context, Result};
use wit_component::ComponentEncoder;

fn main() -> Result<()> {
    let args: Vec<String> = std::env::args().collect();
    if args.len() != 3 {
        bail!(
            "usage: {} <core.wasm> <out-component.wasm>",
            args.first().map(String::as_str).unwrap_or("wasm2kt-componentize")
        );
    }
    let core_bytes = std::fs::read(&args[1]).with_context(|| format!("reading {}", args[1]))?;
    let component = ComponentEncoder::default()
        .module(&core_bytes)
        .context("failed to load core module into ComponentEncoder")?
        .validate(true)
        .encode()
        .context("failed to encode WebAssembly component")?;
    std::fs::write(&args[2], component).with_context(|| format!("writing {}", args[2]))?;
    Ok(())
}
