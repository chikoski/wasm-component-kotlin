//! In-memory WIT parsing matching `wit-parser`'s `Resolve::push_file` and `Resolve::push_dir`.
//!
//! Because the self-hosted decomposer runs on `wasm32-unknown-unknown` with zero imports,
//! all inputs arrive as `(path, raw_bytes)` entries rather than filesystem paths.
//!
//! Rules mirroring `wit_parser::Resolve::push_dir`:
//! - Paths must be relative and use `/` separators. Absolute paths, `..`, `\`, NUL bytes,
//!   empty paths, empty segments (`a//b`), trailing `/`, and duplicate normalized paths are
//!   rejected explicitly. Leading `./` and intermediate `.` segments are normalized away.
//! - Symlinks do not exist in the in-memory representation; host callers are responsible for
//!   handling them before building the file list (matching `wit-parser`: ignore top-level
//!   directory symlinks, follow `deps/` directory symlinks non-recursively, and follow file
//!   symlinks whose extension matches).
//! - Top-level files are included only if their filename ends with `.wit`. Unrelated files
//!   and subdirectories other than `deps/` are ignored.
//! - Direct entries under `deps/` are processed in sorted entry-name order:
//!   - `deps/<pkg>/*.wit`: parsed as a single dependency package (non-recursive; nested
//!     `deps/<pkg>/deps/` and deeper subdirectories are ignored, and non-`.wit` files are
//!     ignored).
//!   - `deps/<name>.wit`: parsed as a single-file dependency package.
//!   - `deps/<name>.wasm` or `deps/<name>.wat`: decoded as a wasm-encoded WIT package and
//!     merged directly into `Resolve` (actual components are rejected).
//!   - Other files directly in `deps/` (e.g. `.DS_Store`, `README.md`) are ignored.
//! - Invalid UTF-8 in `.wit` and `.wat` inputs is rejected with an error naming the path.
//!   Binary `.wasm` encoded WIT packages accept arbitrary bytes.
//! - Syntax and intra-package parse errors retain the `SourceMap` returned by
//!   `SourceMap::parse`'s `Err((self, ParseError))` and render full source-span diagnostics
//!   via `ParseError::render`.

use anyhow::{anyhow, bail, Context, Result};
use std::collections::{BTreeMap, BTreeSet};
use wit_parser::decoding::{decode, DecodedWasm};
use wit_parser::{Resolve, SourceMap, UnresolvedPackageGroup};

/// An in-memory file entry for WIT parsing.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct WitFile {
    /// Relative path separated by `/`.
    pub path: String,
    /// Raw file bytes.
    pub contents: Vec<u8>,
}

/// Parses a single in-memory WIT file (`.wit`, `.wasm`, or `.wat`) into `wit.json`.
pub fn parse_wit_file_to_json(file: &WitFile) -> Result<String> {
    let norm = normalize_relative_path(&file.path)?;
    let mut resolve = Resolve::new();
    if let Some(group) = parse_single_file(&mut resolve, &norm, &file.contents)? {
        resolve
            .push_group(*group)
            .with_context(|| format!("failed to resolve WIT file [{norm}]"))?;
    }
    Ok(serde_json::to_string_pretty(&resolve)?)
}

/// Parses an in-memory WIT directory (following `Resolve::push_dir` rules) into `wit.json`.
pub fn parse_wit_dir_to_json(files: &[WitFile]) -> Result<String> {
    let mut seen = BTreeSet::new();
    let mut top_wit: BTreeMap<String, &[u8]> = BTreeMap::new();
    let mut dep_entries: BTreeMap<String, DepEntry<'_>> = BTreeMap::new();

    for file in files {
        let norm = normalize_relative_path(&file.path)?;
        if !seen.insert(norm.clone()) {
            bail!("duplicate WIT input path [{norm}]");
        }
        let segments: Vec<&str> = norm.split('/').collect();
        match segments.as_slice() {
            [name] => {
                if name.ends_with(".wit") {
                    top_wit.insert(norm, &file.contents);
                }
            }
            ["deps", name] => {
                match extension_of(name) {
                    Some("wit") | Some("wat") | Some("wasm") => {
                        if let Some(existing) = dep_entries.get(*name) {
                            match existing {
                                DepEntry::Dir(_) => {
                                    bail!("conflicting file and directory entry in deps/ [{name}]")
                                }
                                DepEntry::File { .. } => {
                                    bail!("duplicate dependency entry in deps/ [{name}]")
                                }
                            }
                        }
                        dep_entries.insert(
                            (*name).to_string(),
                            DepEntry::File {
                                path: norm,
                                contents: &file.contents,
                            },
                        );
                    }
                    _ => {}
                }
            }
            ["deps", pkg_dir, filename] => {
                if !filename.ends_with(".wit") {
                    continue;
                }
                match dep_entries
                    .entry((*pkg_dir).to_string())
                    .or_insert_with(|| DepEntry::Dir(BTreeMap::new()))
                {
                    DepEntry::Dir(map) => {
                        map.insert(norm, &file.contents);
                    }
                    DepEntry::File { .. } => {
                        bail!("conflicting file and directory entry in deps/ [{pkg_dir}]")
                    }
                }
            }
            // Non-recursive: ignore `deps/<pkg>/deps/...`, `deps/<pkg>/<sub...>/...`,
            // and any top-level subdirectory other than `deps/`.
            _ => {}
        }
    }

    let top_group = parse_wit_group(top_wit.into_iter())
        .context("failed to parse package directory")?;

    let mut resolve = Resolve::new();
    let mut dep_groups = Vec::new();
    for (name, entry) in dep_entries {
        match entry {
            DepEntry::Dir(dir_files) => {
                let group = parse_wit_group(dir_files.into_iter())
                    .with_context(|| format!("failed to parse dependency package [deps/{name}]"))?;
                dep_groups.push(group);
            }
            DepEntry::File { path, contents } => {
                if let Some(group) = parse_single_file(&mut resolve, &path, contents)? {
                    dep_groups.push(*group);
                }
            }
        }
    }

    resolve
        .push_groups(top_group, dep_groups)
        .context("failed to resolve WIT directory")?;
    Ok(serde_json::to_string_pretty(&resolve)?)
}

enum DepEntry<'a> {
    File { path: String, contents: &'a [u8] },
    Dir(BTreeMap<String, &'a [u8]>),
}

fn parse_wit_group<'a>(
    entries: impl Iterator<Item = (String, &'a [u8])>,
) -> Result<UnresolvedPackageGroup> {
    let mut map = SourceMap::new();
    for (path, bytes) in entries {
        let text = std::str::from_utf8(bytes)
            .map_err(|_| anyhow!("input file is not valid utf-8 [{path}]"))?;
        map.push_str(&path, text);
    }
    parse_source_map_with_diagnostics(map)
}

fn parse_single_file(
    resolve: &mut Resolve,
    path: &str,
    contents: &[u8],
) -> Result<Option<Box<UnresolvedPackageGroup>>> {
    let ext = extension_of(path);
    let is_wasm_encoded = matches!(ext, Some("wasm") | Some("wat"))
        || wat::Detect::from_bytes(contents).is_wasm();
    if is_wasm_encoded {
        let wasm_bytes = wat::parse_bytes(contents)
            .map_err(|err| anyhow!("failed to parse wasm/wat WIT package [{path}]: {err}"))?;
        return match decode(&wasm_bytes)
            .with_context(|| format!("failed to decode WIT package [{path}]"))?
        {
            DecodedWasm::Component(..) => {
                bail!("found an actual component instead of an encoded WIT package in wasm [{path}]")
            }
            DecodedWasm::WitPackage(decoded_resolve, _pkg) => {
                resolve.merge(decoded_resolve)?;
                Ok(None)
            }
        };
    }

    let text = std::str::from_utf8(contents)
        .map_err(|_| anyhow!("input file is not valid utf-8 [{path}]"))?;
    let mut map = SourceMap::new();
    map.push_str(path, text);
    let group = parse_source_map_with_diagnostics(map)?;
    Ok(Some(Box::new(group)))
}

fn parse_source_map_with_diagnostics(map: SourceMap) -> Result<UnresolvedPackageGroup> {
    map.parse()
        .map_err(|(source_map, err)| anyhow!("{}", err.render(&source_map)))
}

fn extension_of(filename: &str) -> Option<&str> {
    let (_, ext) = filename.rsplit_once('.')?;
    if ext.is_empty() || ext.contains('/') {
        None
    } else {
        Some(ext)
    }
}

/// Validates and normalizes a relative `/`-separated path for in-memory WIT inputs.
fn normalize_relative_path(raw: &str) -> Result<String> {
    if raw.is_empty() {
        bail!("WIT input path must not be empty");
    }
    if raw.contains('\0') {
        bail!("WIT input path must not contain NUL bytes");
    }
    if raw.contains('\\') {
        bail!("WIT input path must use `/` separators: [{raw}]");
    }
    if raw.starts_with('/') {
        bail!("WIT input path must be relative: [{raw}]");
    }
    if raw.ends_with('/') {
        bail!("WIT input path must refer to a file, not a directory: [{raw}]");
    }

    let mut out = Vec::new();
    for seg in raw.split('/') {
        match seg {
            "" => bail!("WIT input path must not contain empty segments: [{raw}]"),
            "." => continue,
            ".." => bail!("WIT input path must not contain `..`: [{raw}]"),
            other => out.push(other),
        }
    }
    if out.is_empty() {
        bail!("WIT input path must refer to a file: [{raw}]");
    }
    Ok(out.join("/"))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::path::PathBuf;
    use wit_component::encode as encode_wit_package;

    fn wit_file(path: &str, contents: impl AsRef<[u8]>) -> WitFile {
        WitFile {
            path: path.to_string(),
            contents: contents.as_ref().to_vec(),
        }
    }

    fn encode_package_wasm(name: &str, source: &str) -> Vec<u8> {
        let mut resolve = Resolve::new();
        let pkg = resolve.push_source(name, source).unwrap();
        encode_wit_package(&resolve, pkg).unwrap()
    }

    /// Creates a minimal valid WAT-encoded WIT package by emitting a component type
    /// encoding directly in WAT text format (valid under `wat::parse_bytes` + `wit_parser::decoding::decode`).
    fn encode_package_wat(pkg_ns_name: &str, iface_name: &str) -> Vec<u8> {
        let full_iface = format!("{pkg_ns_name}/{iface_name}");
        format!(
            r#"(component
  (type $t
    (component
      (type $i (instance (export "ping" (func (result string)))))
      (export "{full_iface}" (instance (type $i)))
    )
  )
  (export "{pkg_ns_name}/wit" (type $t))
)"#
        )
        .into_bytes()
    }

    #[test]
    fn single_wit_file_matches_resolve_push_source() {
        let src = r#"
package test:single@0.1.0;

interface math {
    add: func(a: s32, b: s32) -> s32;
}

world app {
    export math;
}
"#;
        let actual = parse_wit_file_to_json(&wit_file("app.wit", src)).unwrap();
        let mut resolve = Resolve::new();
        resolve.push_source("app.wit", src).unwrap();
        let expected = serde_json::to_string_pretty(&resolve).unwrap();
        assert_eq!(actual, expected);
    }

    #[test]
    fn single_wasm_and_wat_encoded_wit_packages_parse() {
        let wasm_pkg = encode_package_wasm(
            "dep.wit",
            "package test:bin@0.1.0;\ninterface api { greet: func(s: string) -> string; }\n",
        );
        let wasm_json = parse_wit_file_to_json(&wit_file("dep.wasm", &wasm_pkg)).unwrap();
        let v: serde_json::Value = serde_json::from_str(&wasm_json).unwrap();
        assert_eq!(v["packages"][0]["name"], "test:bin@0.1.0");
        assert!(v["interfaces"][0]["functions"]["greet"].is_object());

        let wat_pkg = encode_package_wat("test:txt", "echo");
        let wat_json = parse_wit_file_to_json(&wit_file("dep.wat", &wat_pkg)).unwrap();
        let v: serde_json::Value = serde_json::from_str(&wat_json).unwrap();
        assert_eq!(v["packages"][0]["name"], "test:txt");
        assert!(v["interfaces"][0]["functions"]["ping"].is_object());
    }

    #[test]
    fn component_wasm_is_rejected_as_wit_package() {
        let dir = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../fixtures/arithmetic.wasm");
        let bytes = std::fs::read(&dir).unwrap();
        let err = parse_wit_file_to_json(&wit_file("arithmetic.wasm", &bytes)).unwrap_err();
        assert!(
            err.to_string()
                .contains("found an actual component instead of an encoded WIT package"),
            "unexpected error: {err:#}"
        );
    }

    #[test]
    fn dir_with_deps_matches_resolve_push_dir_and_ignores_unrelated_and_nested_deps() {
        let main_a = r#"
package test:root@0.1.0;

interface local {
    record point { x: s32, y: s32 }
}
"#;
        let main_b = r#"
package test:root@0.1.0;

world root {
    import test:dirdep/types@0.1.0;
    import test:filedep/ops@0.1.0;
    import test:wasmdep/bin@0.1.0;
    import test:watdep/txt;
    export local;
}
"#;
        let dirdep_a = "package test:dirdep@0.1.0;\ninterface types { type id = u64; }\n";
        let dirdep_b = "package test:dirdep@0.1.0;\ninterface extra { ping: func(); }\n";
        let filedep = "package test:filedep@0.1.0;\ninterface ops { double: func(x: u32) -> u32; }\n";
        let wasmdep = encode_package_wasm(
            "wasmdep.wit",
            "package test:wasmdep@0.1.0;\ninterface bin { tag: func() -> string; }\n",
        );
        let watdep = encode_package_wat("test:watdep", "txt");

        // Deliberately supply files in unsorted order and include ignored entries.
        let files = vec![
            wit_file("./world.wit", main_b),
            wit_file("README.md", "ignored top-level doc"),
            wit_file("extra.wasm", &wasmdep),
            wit_file("sub/ignored.wit", "package test:ignored; interface x {}"),
            wit_file("deps/.DS_Store", [0u8, 1, 2, 3]),
            wit_file("deps/README.md", "ignored deps doc"),
            wit_file("deps/z-wat.wat", &watdep),
            wit_file("deps/m-wasm.wasm", &wasmdep),
            wit_file("deps/a-dir/b.wit", dirdep_b),
            wit_file("deps/a-dir/a.wit", dirdep_a),
            wit_file("deps/a-dir/notes.txt", "ignored"),
            wit_file("deps/a-dir/deps/nested.wit", "package test:nested; interface bad {}"),
            wit_file("deps/a-dir/sub/deep.wit", "package test:deep; interface bad {}"),
            wit_file("deps/f-file.wit", filedep),
            wit_file("a-types.wit", main_a),
        ];

        let actual = parse_wit_dir_to_json(&files).unwrap();
        let parsed: serde_json::Value = serde_json::from_str(&actual).unwrap();
        let pkg_names: BTreeSet<&str> = parsed["packages"]
            .as_array()
            .unwrap()
            .iter()
            .map(|p| p["name"].as_str().unwrap())
            .collect();
        assert_eq!(
            pkg_names,
            BTreeSet::from([
                "test:root@0.1.0",
                "test:dirdep@0.1.0",
                "test:filedep@0.1.0",
                "test:wasmdep@0.1.0",
                "test:watdep",
            ])
        );
        // Deterministic regardless of input slice order.
        let mut reversed = files;
        reversed.reverse();
        assert_eq!(actual, parse_wit_dir_to_json(&reversed).unwrap());

        // Compare against real filesystem `Resolve::push_dir` (inside target/, never /tmp).
        let tmp = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("target/test-tmp-wit-push-dir");
        let _ = std::fs::remove_dir_all(&tmp);
        std::fs::create_dir_all(tmp.join("deps/a-dir/deps")).unwrap();
        std::fs::create_dir_all(tmp.join("sub")).unwrap();
        std::fs::write(tmp.join("a-types.wit"), main_a).unwrap();
        std::fs::write(tmp.join("world.wit"), main_b).unwrap();
        std::fs::write(tmp.join("README.md"), "ignored").unwrap();
        std::fs::write(tmp.join("sub/ignored.wit"), "package test:ignored; interface x {}").unwrap();
        std::fs::write(tmp.join("deps/.DS_Store"), [0u8, 1, 2, 3]).unwrap();
        std::fs::write(tmp.join("deps/a-dir/a.wit"), dirdep_a).unwrap();
        std::fs::write(tmp.join("deps/a-dir/b.wit"), dirdep_b).unwrap();
        std::fs::write(
            tmp.join("deps/a-dir/deps/nested.wit"),
            "package test:nested; interface bad {}",
        )
        .unwrap();
        std::fs::write(tmp.join("deps/f-file.wit"), filedep).unwrap();
        std::fs::write(tmp.join("deps/m-wasm.wasm"), &wasmdep).unwrap();
        std::fs::write(tmp.join("deps/z-wat.wat"), &watdep).unwrap();

        let mut resolve = Resolve::new();
        // Enable parity comparison only without `.wat` since wit-parser's push_dir uses `wat` too.
        let push_dir_res = resolve.push_dir(&tmp);
        let _ = std::fs::remove_dir_all(&tmp);
        push_dir_res.unwrap();
        let expected = serde_json::to_string_pretty(&resolve).unwrap();
        assert_eq!(actual, expected);
    }

    #[test]
    fn parse_error_formats_source_map_span_diagnostics() {
        let broken = "package test:bad;\ninterface i {\n  broken: func(x: );\n}\n";
        let err = parse_wit_file_to_json(&wit_file("dir/broken.wit", broken)).unwrap_err();
        let msg = format!("{err:#}");
        assert!(msg.contains("dir/broken.wit:3:"), "missing file/line location: {msg}");
        assert!(msg.contains("broken: func(x: );"), "missing source snippet: {msg}");
        assert!(msg.contains('^'), "missing caret underline: {msg}");

        // Also check parse_wit_dir propagates SourceMap diagnostics for files in deps/.
        let files = vec![
            wit_file("root.wit", "package test:root;\nworld w {}\n"),
            wit_file("deps/dep/bad.wit", broken),
        ];
        let dir_err = parse_wit_dir_to_json(&files).unwrap_err();
        let dir_msg = format!("{dir_err:#}");
        assert!(dir_msg.contains("deps/dep/bad.wit:3:"), "missing dep location: {dir_msg}");
        assert!(dir_msg.contains('^'), "missing caret underline: {dir_msg}");
    }

    #[test]
    fn invalid_utf8_is_rejected_for_wit_and_wat() {
        let bad_utf8: &[u8] = &[0xff, 0xfe, 0x00, 0x80];
        let err = parse_wit_file_to_json(&wit_file("bad.wit", bad_utf8)).unwrap_err();
        assert!(err.to_string().contains("not valid utf-8"), "got: {err:#}");
        assert!(err.to_string().contains("bad.wit"), "got: {err:#}");

        let dir_err = parse_wit_dir_to_json(&[
            wit_file("root.wit", "package test:root;\nworld w {}\n"),
            wit_file("deps/pkg/bad.wit", bad_utf8),
        ])
        .unwrap_err();
        assert!(format!("{dir_err:#}").contains("not valid utf-8"), "got: {dir_err:#}");

        let wat_err = parse_wit_file_to_json(&wit_file("bad.wat", bad_utf8)).unwrap_err();
        assert!(
            format!("{wat_err:#}").contains("failed to parse wasm/wat")
                || format!("{wat_err:#}").contains("utf-8"),
            "got: {wat_err:#}"
        );
    }

    #[test]
    fn invalid_paths_and_duplicates_are_rejected() {
        for bad in [
            "",
            "/",
            "/abs.wit",
            "../up.wit",
            "deps/../up.wit",
            "deps\\win.wit",
            "deps/",
            "deps//a.wit",
            "bad\0.wit",
            ".",
        ] {
            let err = parse_wit_file_to_json(&wit_file(bad, "package a:b;")).unwrap_err();
            assert!(!err.to_string().is_empty(), "expected error for {bad:?}");
        }

        let dup_err = parse_wit_dir_to_json(&[
            wit_file("./root.wit", "package a:b;\nworld w {}\n"),
            wit_file("root.wit", "package a:b;\nworld w {}\n"),
        ])
        .unwrap_err();
        assert!(dup_err.to_string().contains("duplicate WIT input path"), "got: {dup_err:#}");
    }
}
