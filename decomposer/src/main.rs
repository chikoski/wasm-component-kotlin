//! Native CLI binary: `wasm2kt-decompose <component.wasm> <out-dir>`.
//!
//! Output: `<out-dir>/plan.json`, `<out-dir>/core<N>.wasm`, and `<out-dir>/wit.json`
//! (or `<out-dir>/wit-error.txt` when the component's WIT cannot be decoded).

use anyhow::{bail, Context, Result};
use std::path::Path;
use wasm2kt_decomposer::decompose_component;

fn main() -> Result<()> {
    let args: Vec<String> = std::env::args().collect();
    if args.len() != 3 {
        bail!(
            "usage: {} <component.wasm> <out-dir>",
            args.first().map(String::as_str).unwrap_or("wasm2kt-decompose")
        );
    }
    let bytes = std::fs::read(&args[1]).with_context(|| format!("reading {}", args[1]))?;
    let out_dir = Path::new(&args[2]);
    std::fs::create_dir_all(out_dir)?;

    let decomposed = decompose_component(&bytes)?;
    for (file, wasm) in &decomposed.modules {
        std::fs::write(out_dir.join(file), wasm)?;
    }
    std::fs::write(out_dir.join("plan.json"), &decomposed.plan_json)?;

    let _ = std::fs::remove_file(out_dir.join("wit-error.txt"));
    if let Some(wit) = &decomposed.wit_json {
        std::fs::write(out_dir.join("wit.json"), wit)?;
    } else if let Some(err) = &decomposed.wit_error {
        let _ = std::fs::remove_file(out_dir.join("wit.json"));
        eprintln!("warning: {err}");
        std::fs::write(out_dir.join("wit-error.txt"), format!("{err}\n"))?;
    }
    Ok(())
}
