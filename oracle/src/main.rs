//! CLI entry point for generating or verifying `oracle/golden/*.json` (ADR-0027).

mod normalize;
mod runner;
mod scenario;

use std::fs;
use std::path::{Path, PathBuf};

use wasmtime::error::Context;
use wasmtime::{bail, Result};
use scenario::ScenarioFile;

fn main() -> Result<()> {
    let repo_root = Path::new(env!("CARGO_MANIFEST_DIR"))
        .parent()
        .context("oracle crate must live directly under repository root")?;
    let mut scenarios_dir = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("scenarios");
    let mut golden_dir = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("golden");
    let mut fixtures_dir = repo_root.join("fixtures");
    let mut check_only = false;

    let mut args = std::env::args().skip(1);
    while let Some(arg) = args.next() {
        match arg.as_str() {
            "--scenarios-dir" => {
                scenarios_dir = PathBuf::from(args.next().context("--scenarios-dir requires a path")?);
            }
            "--golden-dir" => {
                golden_dir = PathBuf::from(args.next().context("--golden-dir requires a path")?);
            }
            "--fixtures-dir" => {
                fixtures_dir = PathBuf::from(args.next().context("--fixtures-dir requires a path")?);
            }
            "--check" => {
                check_only = true;
            }
            other => bail!("Unknown argument: {other}"),
        }
    }

    let mut scenario_paths: Vec<PathBuf> = fs::read_dir(&scenarios_dir)
        .with_context(|| format!("Failed to read scenarios directory {}", scenarios_dir.display()))?
        .collect::<std::io::Result<Vec<_>>>()?
        .into_iter()
        .map(|entry| entry.path())
        .filter(|path| path.extension().and_then(|s| s.to_str()) == Some("json"))
        .collect();
    scenario_paths.sort();

    if scenario_paths.is_empty() {
        bail!("No scenario JSON files found in {}", scenarios_dir.display());
    }

    let engine = runner::create_engine()?;
    if !check_only {
        fs::create_dir_all(&golden_dir)
            .with_context(|| format!("Failed to create golden directory {}", golden_dir.display()))?;
    }

    let mut stale = Vec::new();
    for path in scenario_paths {
        let file_name = path
            .file_name()
            .and_then(|s| s.to_str())
            .context("Non-UTF-8 scenario filename")?;
        let text = fs::read_to_string(&path)
            .with_context(|| format!("Failed to read scenario {}", path.display()))?;
        let spec: ScenarioFile = serde_json::from_str(&text)
            .with_context(|| format!("Failed to parse scenario {}", path.display()))?;
        let actual_value = runner::run_scenario(&engine, &fixtures_dir, &spec)
            .with_context(|| format!("Failed to execute scenario {file_name}"))?;
        let mut rendered = serde_json::to_string_pretty(&actual_value)?;
        rendered.push('\n');

        let golden_path = golden_dir.join(file_name);
        if check_only {
            let expected = fs::read_to_string(&golden_path).unwrap_or_default();
            if expected != rendered {
                stale.push(golden_path.display().to_string());
            }
        } else {
            fs::write(&golden_path, rendered)
                .with_context(|| format!("Failed to write golden {}", golden_path.display()))?;
        }
    }

    if !stale.is_empty() {
        bail!("Stale oracle golden files:\n  {}", stale.join("\n  "));
    }

    Ok(())
}
