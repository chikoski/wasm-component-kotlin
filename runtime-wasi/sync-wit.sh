#!/usr/bin/env bash
# Verifies runtime-wasi/wit against upstream WebAssembly/WASI and regenerates runtime-wasi/wit.json.
# Usage:
#   runtime-wasi/sync-wit.sh check [--ref <tag-or-commit>] [--upstream-dir <path>]
#   runtime-wasi/sync-wit.sh regenerate
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
wit_dir="$here/wit"
wit_json="$here/wit.json"
upstream_file="$wit_dir/UPSTREAM"
expected_wasm_tools_version="1.258.0"

usage() {
  cat <<'EOF' >&2
Usage:
  runtime-wasi/sync-wit.sh check [--ref <tag-or-commit>] [--upstream-dir <path>]
  runtime-wasi/sync-wit.sh regenerate
EOF
  exit 2
}

find_wasm_tools() {
  if [[ -n "${WASM_TOOLS_BIN:-}" ]]; then
    printf '%s\n' "$WASM_TOOLS_BIN"
  elif [[ -x "$HOME/.cargo/bin/wasm-tools" ]]; then
    printf '%s\n' "$HOME/.cargo/bin/wasm-tools"
  elif command -v wasm-tools >/dev/null 2>&1; then
    command -v wasm-tools
  else
    echo "error: wasm-tools not found (set WASM_TOOLS_BIN or install wasm-tools $expected_wasm_tools_version)" >&2
    exit 1
  fi
}

check_wasm_tools_version() {
  local bin="$1"
  local actual
  actual="$("$bin" --version 2>/dev/null | awk '{print $2}' || true)"
  if [[ -n "$actual" && "$actual" != "$expected_wasm_tools_version" ]]; then
    echo "warning: wasm-tools version is $actual (CI pins $expected_wasm_tools_version)" >&2
  fi
}

verify_stable_excludes_timezone() {
  local json_path="$1"
  local label="$2"
  python3 - "$json_path" "$label" <<'PY'
import json
import sys

path, label = sys.argv[1], sys.argv[2]
with open(path, encoding="utf-8") as f:
    doc = json.load(f)

errors = []
for pkg in doc.get("packages", []):
    if pkg.get("name", "").startswith("wasi:clocks@"):
        if "timezone" in pkg.get("interfaces", {}):
            errors.append(f"{label}: package {pkg['name']} unexpectedly includes interface 'timezone'")

for idx, iface in enumerate(doc.get("interfaces", [])):
    if iface.get("name") == "timezone":
        errors.append(f"{label}: interfaces[{idx}] unexpectedly defines 'timezone'")

interfaces = doc.get("interfaces", [])
for world in doc.get("worlds", []):
    for key, item in world.get("imports", {}).items():
        if isinstance(item, dict) and "interface" in item:
            iface_id = item["interface"]["id"]
            if 0 <= iface_id < len(interfaces) and interfaces[iface_id].get("name") == "timezone":
                errors.append(f"{label}: world '{world.get('name')}' imports '{key}' referencing timezone")
        elif "timezone" in key:
            errors.append(f"{label}: world '{world.get('name')}' imports unexpected key '{key}'")

if errors:
    for err in errors:
        print(f"error: {err}", file=sys.stderr)
    sys.exit(1)
PY
}

action="${1:-check}"
if [[ "$action" == "-h" || "$action" == "--help" ]]; then
  usage
fi
if [[ $# -gt 0 ]]; then
  shift
fi

ref_override=""
upstream_dir=""
while [[ $# -gt 0 ]]; do
  case "$1" in
    --ref)
      [[ $# -ge 2 ]] || usage
      ref_override="$2"
      shift 2
      ;;
    --upstream-dir)
      [[ $# -ge 2 ]] || usage
      upstream_dir="$2"
      shift 2
      ;;
    -h|--help)
      usage
      ;;
    *)
      echo "error: unknown option '$1'" >&2
      usage
      ;;
  esac
done

case "$action" in
  check)
    if [[ -n "$ref_override" && -n "$upstream_dir" ]]; then
      echo "error: --ref and --upstream-dir cannot be used together" >&2
      usage
    fi
    ;;
  regenerate)
    if [[ -n "$ref_override" || -n "$upstream_dir" ]]; then
      echo "error: regenerate does not accept --ref or --upstream-dir" >&2
      usage
    fi
    ;;
  *)
    echo "error: unknown command '$action'" >&2
    usage
    ;;
esac

wasm_tools="$(find_wasm_tools)"
check_wasm_tools_version "$wasm_tools"

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

case "$action" in
  regenerate)
    "$wasm_tools" component wit "$wit_dir" --features clocks-timezone --json > "$work/wit.json"
    "$wasm_tools" component wit "$wit_dir" --json > "$work/wit-stable.json"
    verify_stable_excludes_timezone "$work/wit-stable.json" "runtime-wasi/wit (no features)"
    mv "$work/wit.json" "$wit_json"
    echo "Regenerated $wit_json with --features clocks-timezone (and verified stable output excludes timezone)."
    ;;

  check)
    if [[ ! -f "$upstream_file" ]]; then
      echo "error: missing $upstream_file" >&2
      exit 1
    fi
    # Read KEY=VALUE entries from UPSTREAM without executing arbitrary shell code.
    repo=""
    tag=""
    commit=""
    while IFS='=' read -r k v || [[ -n "$k" ]]; do
      case "$k" in
        REPO) repo="$v" ;;
        TAG) tag="$v" ;;
        COMMIT) commit="$v" ;;
      esac
    done < "$upstream_file"

    if [[ -n "$upstream_dir" ]]; then
      wasi_root="$upstream_dir"
    else
      target_ref="${ref_override:-${commit:-$tag}}"
      if [[ -z "$repo" || -z "$target_ref" ]]; then
        echo "error: REPO and COMMIT/TAG must be set in $upstream_file" >&2
        exit 1
      fi
      wasi_root="$work/upstream"
      git -C "$work" init -q upstream
      git -C "$wasi_root" remote add origin "$repo"
      git -C "$wasi_root" fetch -q --depth 1 origin "$target_ref"
      git -C "$wasi_root" checkout -q FETCH_HEAD
    fi

    stage="$work/stage"
    mkdir -p "$stage/deps/clocks" "$stage/deps/filesystem" "$stage/deps/random" "$stage/deps/sockets"
    cp "$wasi_root"/proposals/cli/wit/*.wit "$stage/"
    cp "$wasi_root"/proposals/clocks/wit/*.wit "$stage/deps/clocks/"
    cp "$wasi_root"/proposals/filesystem/wit/*.wit "$stage/deps/filesystem/"
    cp "$wasi_root"/proposals/random/wit/*.wit "$stage/deps/random/"
    cp "$wasi_root"/proposals/sockets/wit/*.wit "$stage/deps/sockets/"

    "$wasm_tools" component wit "$stage" --features clocks-timezone --json > "$work/upstream-features.json"
    "$wasm_tools" component wit "$stage" --json > "$work/upstream-stable.json"
    "$wasm_tools" component wit "$wit_dir" --features clocks-timezone --json > "$work/local-features.json"
    "$wasm_tools" component wit "$wit_dir" --json > "$work/local-stable.json"

    verify_stable_excludes_timezone "$work/upstream-stable.json" "upstream (no features)"
    verify_stable_excludes_timezone "$work/local-stable.json" "runtime-wasi/wit (no features)"

    python3 - "$work/upstream-features.json" "$work/local-features.json" "$wit_json" <<'PY'
import json
import sys

upstream_path, local_path, committed_path = sys.argv[1:4]
with open(upstream_path, encoding="utf-8") as f:
    upstream = json.load(f)
with open(local_path, encoding="utf-8") as f:
    local = json.load(f)
with open(committed_path, encoding="utf-8") as f:
    committed = json.load(f)

TARGET_PKG_BASES = {"wasi:clocks", "wasi:filesystem", "wasi:random", "wasi:cli"}


def pkg_base(name: str) -> str:
    return name.split("@", 1)[0]


def normalize_doc(doc: dict) -> dict:
    packages = doc["packages"]
    interfaces = doc["interfaces"]
    types = doc["types"]
    worlds = doc["worlds"]

    iface_fqn = {}
    for pkg in packages:
        pname = pkg["name"]
        for iname, iid in pkg.get("interfaces", {}).items():
            iface_fqn[iid] = f"{pname}/{iname}"

    def norm_type_ref(t, seen=()):
        if isinstance(t, str):
            return t
        if isinstance(t, int):
            td = types[t]
            name = td.get("name")
            owner = td.get("owner")
            if name is not None and isinstance(owner, dict) and "interface" in owner:
                owner_fqn = iface_fqn.get(owner["interface"])
                # Named types owned by an interface are compared by qualified name so cross-interface
                # `use` references remain index-independent; definitions themselves are compared below.
                if owner_fqn is not None:
                    return {"$ref": f"{owner_fqn}#{name}"}
            if t in seen:
                return {"$cycle": len(seen) - seen.index(t)}
            return norm_type_kind(td["kind"], seen + (t,))
        return t

    def norm_type_kind(kind, seen):
        if isinstance(kind, str):
            return kind
        if not isinstance(kind, dict):
            return kind
        out = {}
        for k, v in kind.items():
            if k == "record":
                out[k] = {
                    "fields": [
                        {"name": fld["name"], "type": norm_type_ref(fld["type"], seen)}
                        for fld in v["fields"]
                    ]
                }
            elif k == "variant":
                out[k] = {
                    "cases": [
                        {
                            "name": c["name"],
                            "type": norm_type_ref(c["type"], seen) if c.get("type") is not None else None,
                        }
                        for c in v["cases"]
                    ]
                }
            elif k == "enum":
                out[k] = {"cases": [c["name"] for c in v["cases"]]}
            elif k == "flags":
                out[k] = {"flags": [fl["name"] for fl in v["flags"]]}
            elif k == "tuple":
                out[k] = {"types": [norm_type_ref(et, seen) for et in v["types"]]}
            elif k in ("list", "option", "stream", "future", "type", "handle"):
                if k == "handle":
                    out[k] = {hk: norm_type_ref(hv, seen) for hk, hv in v.items()}
                else:
                    out[k] = norm_type_ref(v, seen) if v is not None else None
            elif k == "result":
                out[k] = {
                    "ok": norm_type_ref(v["ok"], seen) if v.get("ok") is not None else None,
                    "err": norm_type_ref(v["err"], seen) if v.get("err") is not None else None,
                }
            elif k == "fixed-length-list":
                out[k] = [norm_type_ref(v[0], seen), v[1]]
            elif k == "map":
                out[k] = [norm_type_ref(v[0], seen), norm_type_ref(v[1], seen)]
            else:
                out[k] = v
        return out

    def norm_func(fn: dict) -> dict:
        kind = fn["kind"]
        if isinstance(kind, dict):
            norm_kind = {k: norm_type_ref(v, ()) for k, v in kind.items()}
        else:
            norm_kind = kind
        res = {
            "name": fn["name"],
            "kind": norm_kind,
            "params": [
                {"name": p["name"], "type": norm_type_ref(p["type"], ())}
                for p in fn.get("params", [])
            ],
            "stability": fn.get("stability"),
        }
        if "result" in fn:
            res["result"] = norm_type_ref(fn["result"], ())
        if "results" in fn:
            res["results"] = {
                rk: norm_type_ref(rv, ()) for rk, rv in fn["results"].items()
            } if isinstance(fn["results"], dict) else [norm_type_ref(rv, ()) for rv in fn["results"]]
        return res

    norm_pkgs = {}
    for pkg in packages:
        pname = pkg["name"]
        if pkg_base(pname) not in TARGET_PKG_BASES:
            continue
        pkg_ifaces = {}
        for iname, iid in sorted(pkg.get("interfaces", {}).items()):
            iface = interfaces[iid]
            iface_types = {}
            for tname, tid in sorted(iface.get("types", {}).items()):
                td = types[tid]
                iface_types[tname] = {
                    "kind": norm_type_kind(td["kind"], (tid,)),
                    "stability": td.get("stability"),
                }
            iface_funcs = {
                fname: norm_func(fn)
                for fname, fn in sorted(iface.get("functions", {}).items())
            }
            pkg_ifaces[iname] = {
                "stability": iface.get("stability"),
                "types": iface_types,
                "functions": iface_funcs,
            }
        norm_pkgs[pname] = pkg_ifaces

    cli_imports = {}
    for pkg in packages:
        if pkg_base(pkg["name"]) != "wasi:cli":
            continue
        wid = pkg.get("worlds", {}).get("imports")
        if wid is None:
            continue
        world = worlds[wid]
        for key, item in world.get("imports", {}).items():
            if not (isinstance(item, dict) and "interface" in item):
                cli_imports[key] = item
                continue
            iid = item["interface"]["id"]
            fqn = iface_fqn[iid]
            if pkg_base(fqn.split("/", 1)[0]) == "wasi:sockets":
                continue
            # Upstream `include wasi:*/imports` omits item-level stability for stable imports,
            # inheriting the interface's own stability; normalize both sides to effective stability.
            eff_stability = item["interface"].get("stability") or interfaces[iid].get("stability")
            cli_imports[fqn] = eff_stability

    return {"packages": norm_pkgs, "cli_imports": cli_imports}


u_norm = normalize_doc(upstream)
l_norm = normalize_doc(local)

errors = []
if u_norm["packages"] != l_norm["packages"]:
    u_pkgs = set(u_norm["packages"])
    l_pkgs = set(l_norm["packages"])
    if u_pkgs != l_pkgs:
        errors.append(f"package set mismatch: upstream={sorted(u_pkgs)}, local={sorted(l_pkgs)}")
    for pname in sorted(u_pkgs & l_pkgs):
        u_if = u_norm["packages"][pname]
        l_if = l_norm["packages"][pname]
        if set(u_if) != set(l_if):
            errors.append(f"{pname}: interface set mismatch: upstream={sorted(u_if)}, local={sorted(l_if)}")
        for iname in sorted(set(u_if) & set(l_if)):
            if u_if[iname] != l_if[iname]:
                for field in ("stability", "types", "functions"):
                    if u_if[iname][field] != l_if[iname][field]:
                        errors.append(
                            f"{pname}/{iname}.{field} mismatch:\n"
                            f"  upstream: {json.dumps(u_if[iname][field], sort_keys=True)}\n"
                            f"  local:    {json.dumps(l_if[iname][field], sort_keys=True)}"
                        )

if u_norm["cli_imports"] != l_norm["cli_imports"]:
    errors.append(
        "wasi:cli/imports world mismatch (excluding wasi:sockets):\n"
        f"  upstream: {json.dumps(u_norm['cli_imports'], sort_keys=True)}\n"
        f"  local:    {json.dumps(l_norm['cli_imports'], sort_keys=True)}"
    )

if local != committed:
    errors.append("runtime-wasi/wit.json does not match `wasm-tools component wit runtime-wasi/wit --features clocks-timezone --json`")

if errors:
    for err in errors:
        print(f"error: {err}", file=sys.stderr)
    sys.exit(1)

print(
    f"OK: runtime-wasi/wit and runtime-wasi/wit.json match upstream packages "
    f"{sorted(l_norm['packages'])} ({len(l_norm['cli_imports'])} cli/imports interfaces)."
)
PY
    ;;

  *)
    usage
    ;;
esac
