#!/usr/bin/env bash
# Runs the ART Kotlin vs WAT AOT vs Rust AOT overhead measurements (#212) on the connected
# device or emulator and writes results to $1 (default build/overhead-results).
# Build first: ./gradlew -p samples/android :benchmark:assembleReleaseAndroidTest
set -euo pipefail
cd "$(dirname "$0")"
out="${1:-build/overhead-results}"
runs="${COLD_RUNS:-9}"
apk=build/outputs/apk/androidTest/release/benchmark-release-androidTest.apk
pkg=com.example.wasm2kt.bench.test
runner="$pkg/androidx.benchmark.junit4.AndroidBenchmarkRunner"
suppress="EMULATOR,LOW-BATTERY,UNLOCKED"
profiling_mode="${BENCH_PROFILING:-None}"
mkdir -p "$out"

adb shell rm -rf "/sdcard/Android/media/$pkg" || true
adb install -r -t "$apk"
adb shell getprop ro.build.fingerprint > "$out/device.txt"
adb shell cat /proc/cpuinfo | grep -m1 -i "model name" >> "$out/device.txt" || true
adb shell nproc >> "$out/device.txt" || true

# Cold start: every `am instrument` starts a new process.
adb logcat -c
for i in $(seq 1 "$runs"); do
  for m in kotlin overheadWatAot overheadRustAot overheadRustStack64kAot overheadRustTalcAot overheadRustLolallocAot overheadRustBumpAot overheadRustStack64kWasmoptAot overheadRustStack64kWasmoptOzAot overheadRustTalcWasmoptAot overheadRustLolallocWasmoptAot overheadRustBumpWasmoptAot; do
    adb shell am instrument -w -e class "com.example.wasm2kt.bench.OverheadColdStartProbe#$m" \
      -e androidx.benchmark.suppressErrors "$suppress" "$runner" > /dev/null
  done
done
adb logcat -d -s wasm2kt-bench:I | grep PHASE > "$out/art-cold-start.txt"
echo "== device"; cat "$out/device.txt"
echo "== cold start"; sed 's/^.*PHASE /PHASE /' "$out/art-cold-start.txt"

# Compile ahead of time right before OverheadBenchmark so cold-start stays comparable to fresh
# install while steady-state ART benchmarks reflect dex2oat speed code rather than verify+JIT.
adb shell cmd package compile -m speed -f "$pkg"
adb shell rm -rf "/sdcard/Android/media/$pkg"
adb shell mkdir -p "/sdcard/Android/media/$pkg"

# Steady state: run OverheadBenchmark in batches of 15 methods to avoid emulator storage ENOSPC
# caused by per-test Perfetto trace files.
python3 - <<'PY' "$out" "$pkg" "$runner" "$suppress" "$profiling_mode"
import glob, json, os, re, shutil, subprocess, sys

out, pkg, runner, suppress, profiling_mode = sys.argv[1:6]
with open("src/androidTest/kotlin/com/example/wasm2kt/bench/OverheadBenchmark.kt", encoding="utf-8") as f:
    methods = re.findall(r"@Test fun (\w+)\(", f.read())

media_root = os.path.join(out, "media")
shutil.rmtree(media_root, ignore_errors=True)
merged_benchmarks = []
with open(os.path.join(out, "art-overhead-calls.txt"), "w", encoding="utf-8") as logf:
    for idx in range(0, len(methods), 15):
        chunk = methods[idx:idx + 15]
        cls_arg = ",".join(f"com.example.wasm2kt.bench.OverheadBenchmark#{m}" for m in chunk)
        subprocess.run(["adb", "shell", "rm", "-rf", f"/sdcard/Android/media/{pkg}"], check=False)
        subprocess.run(["adb", "shell", "mkdir", "-p", f"/sdcard/Android/media/{pkg}"], check=True)
        res = subprocess.run([
            "adb", "shell", "am", "instrument", "-w", "-r",
            "-e", "class", cls_arg,
            "-e", "androidx.benchmark.suppressErrors", suppress,
            "-e", "androidx.benchmark.profiling.mode", profiling_mode,
            runner,
        ], capture_output=True, text=True)
        logf.write(res.stdout)
        if res.stderr:
            logf.write(res.stderr)
            sys.stderr.write(res.stderr)
        sys.stdout.write(res.stdout)
        batch_dir = os.path.join(media_root, f"batch-{idx // 15}")
        os.makedirs(batch_dir, exist_ok=True)
        subprocess.run(["adb", "pull", f"/sdcard/Android/media/{pkg}/", batch_dir], check=True)
        batch_benchmarks = []
        for jf in glob.glob(os.path.join(batch_dir, "**", "*benchmarkData.json"), recursive=True):
            with open(jf, encoding="utf-8") as jfh:
                batch_benchmarks.extend(json.load(jfh).get("benchmarks", []))
        merged_benchmarks.extend(batch_benchmarks)
        if res.returncode != 0 or "FAILURES!!!" in res.stdout or not batch_benchmarks:
            raise SystemExit(res.returncode or 1)

merged_path = os.path.join(out, "benchmarkData-merged.json")
with open(merged_path, "w", encoding="utf-8") as mf:
    json.dump({"benchmarks": merged_benchmarks}, mf, indent=2)
print(f"== merged {len(merged_benchmarks)} benchmarks into {merged_path}")
PY
