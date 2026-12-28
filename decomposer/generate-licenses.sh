#!/usr/bin/env bash
# Generates decomposer/dist/THIRD_PARTY_LICENSES.txt deterministically and offline.
#
# Uses pinned cargo-about (0.9.3) with `--frozen --fail` to collect authentic license texts
# and copyright notices, filters out non-linked proc-macro crates via `cargo tree`, and appends
# the fixed Rust toolchain / compiler-builtins section from decomposer/about.hbs.
set -euo pipefail
cd "$(dirname "$0")"

readonly EXPECTED_CARGO_ABOUT_VERSION="0.9.3"
readonly OUTPUT_FILE="dist/THIRD_PARTY_LICENSES.txt"
readonly CONFIG_FILE="about.toml"
readonly TEMPLATE_FILE="about.hbs"

if ! command -v cargo-about >/dev/null 2>&1; then
  echo "error: cargo-about ${EXPECTED_CARGO_ABOUT_VERSION} is required to generate ${OUTPUT_FILE}." >&2
  echo "install: https://github.com/EmbarkStudios/cargo-about/releases/tag/${EXPECTED_CARGO_ABOUT_VERSION}" >&2
  exit 1
fi

actual_version="$(cargo-about --version | awk '{print $2}')"
if [ "${actual_version}" != "${EXPECTED_CARGO_ABOUT_VERSION}" ]; then
  echo "error: expected cargo-about ${EXPECTED_CARGO_ABOUT_VERSION}, found ${actual_version}." >&2
  echo "install: https://github.com/EmbarkStudios/cargo-about/releases/tag/${EXPECTED_CARGO_ABOUT_VERSION}" >&2
  exit 1
fi

if ! command -v python3 >/dev/null 2>&1; then
  echo "error: python3 is required to filter linked wasm32-unknown-unknown crates deterministically." >&2
  exit 1
fi

# Ensure build-wasm.sh's RUSTC wrapper and RUSTFLAGS do not affect cargo metadata/tree.
unset RUSTC RUSTFLAGS

mkdir -p target dist
readonly JSON_FILE="target/cargo-about.json"

cargo-about generate \
  --workspace \
  --config "${CONFIG_FILE}" \
  --frozen \
  --fail \
  --format json \
  --output-file "${JSON_FILE}"

# Verify about.hbs stays syntactically valid for direct cargo-about rendering too.
cargo-about generate \
  --workspace \
  --config "${CONFIG_FILE}" \
  --frozen \
  --fail \
  --output-file "target/cargo-about-template-check.txt" \
  "${TEMPLATE_FILE}"

python3 - "${JSON_FILE}" "${TEMPLATE_FILE}" "${OUTPUT_FILE}" <<'PY'
import hashlib
import json
import re
import subprocess
import sys

json_path, template_path, output_path = sys.argv[1:4]

# Determine the exact set of third-party crates linked into the wasm32-unknown-unknown component.
tree_out = subprocess.check_output(
    [
        "cargo",
        "tree",
        "-p",
        "wasm2kt-decomposer-component",
        "--locked",
        "--offline",
        "--target",
        "wasm32-unknown-unknown",
        "-e",
        "normal,no-proc-macro",
        "--prefix",
        "none",
        "--format",
        "{p}",
    ],
    text=True,
)
workspace_crates = {"wasm2kt-decomposer", "wasm2kt-decomposer-component"}
linked = set()
for line in tree_out.splitlines():
    match = re.match(r"^(\S+)\s+v(\S+)", line.strip())
    if match and match.group(1) not in workspace_crates:
        linked.add((match.group(1), match.group(2)))

if not linked:
    raise SystemExit("error: cargo tree returned no linked third-party crates")

with open(json_path, "r", encoding="utf-8") as fh:
    data = json.load(fh)

# Collect (license_id, normalized_text, text_sha256) -> list of crate metadata dicts.
groups = {}
found = set()
crate_meta = {}
for lic in data["licenses"]:
    crates_in_group = []
    for usage in lic["used_by"]:
        krate = usage["crate"]
        key = (krate["name"], krate["version"])
        if key not in linked:
            continue
        found.add(key)
        crate_meta[key] = {
            "name": krate["name"],
            "version": krate["version"],
            "license": krate.get("license") or lic["id"],
            "repository": krate.get("repository") or "",
        }
        crates_in_group.append(key)
    if not crates_in_group:
        continue
    text = lic["text"].replace("\r\n", "\n").replace("\r", "\n").strip("\n")
    effective_id = lic["id"]
    if effective_id == "Apache-2.0" and "LLVM Exceptions to the Apache 2.0 License" in text:
        effective_id = "Apache-2.0 WITH LLVM-exception"
    digest = hashlib.sha256(text.encode("utf-8")).hexdigest()
    group_key = (effective_id, digest)
    if group_key not in groups:
        groups[group_key] = {"id": effective_id, "text": text, "crates": set()}
    groups[group_key]["crates"].update(crates_in_group)

missing = sorted(linked - found)
if missing:
    raise SystemExit(f"error: linked crates missing from cargo-about output: {missing}")

with open(template_path, "r", encoding="utf-8") as fh:
    template_text = fh.read().replace("\r\n", "\n").replace("\r", "\n")

begin_marker = "{{!-- BEGIN_FIXED_TOOLCHAIN_SECTION --}}\n"
end_marker = "{{!-- END_FIXED_TOOLCHAIN_SECTION --}}"
start = template_text.index(begin_marker) + len(begin_marker)
end = template_text.index(end_marker)
fixed_section = template_text[start:end].strip("\n")

lines = []
lines.append("Third-Party Licenses for Self-Hosted wasm2kt Decomposer")
lines.append("=======================================================")
lines.append("")
lines.append("This file lists the third-party Rust crates and target toolchain components")
lines.append("statically linked into decomposer/dist/core0.wasm (target: wasm32-unknown-unknown).")
lines.append("Build-time dependencies, dev-dependencies, proc-macro crates, and non-target")
lines.append("platform crates are excluded because they are not linked into the binary.")
lines.append("")
lines.append("Generated deterministically offline by decomposer/generate-licenses.sh using cargo-about.")
lines.append("")
lines.append("Linked Crates Summary")
lines.append("---------------------")
lines.append("")
for key in sorted(linked):
    meta = crate_meta[key]
    lines.append(f"- {meta['name']} {meta['version']} ({meta['license']})")
lines.append("")
lines.append("Crate License Texts and Copyright Notices")
lines.append("-----------------------------------------")
lines.append("")

for group_key in sorted(
    groups.keys(),
    key=lambda k: (k[0], sorted(groups[k]["crates"]), k[1]),
):
    group = groups[group_key]
    sorted_crates = sorted(group["crates"])
    header = ", ".join(f"{name} {version}" for name, version in sorted_crates)
    lines.append("=" * 80)
    lines.append(f"License: {group['id']}")
    lines.append(f"Used by: {header}")
    for key in sorted_crates:
        meta = crate_meta[key]
        repo_part = f" - {meta['repository']}" if meta["repository"] else ""
        lines.append(f"  - {meta['name']} {meta['version']} [{meta['license']}]{repo_part}")
    lines.append("-" * 80)
    lines.append("")
    lines.append(group["text"])
    lines.append("")

lines.append("")
lines.append(fixed_section)
lines.append("")

output = "\n".join(lines)
with open(output_path, "w", encoding="utf-8", newline="\n") as fh:
    fh.write(output)
PY

if command -v sha256sum >/dev/null; then sha256sum "${OUTPUT_FILE}"; else shasum -a 256 "${OUTPUT_FILE}"; fi
