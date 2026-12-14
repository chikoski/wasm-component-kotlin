#!/usr/bin/env bash
# Measures R8-minified release APK size, uncompressed DEX size, DEX class count, DEX method count,
# and surviving wire-layer classes for minimal Android apps (#212, #233):
#   1. kotlin-only        (pure KotlinOverhead, no wasm2kt plugin/runtime)
#   2. wat-aot            (fixtures/overhead-wat.wasm with Wasm2KtBackend.AOT)
#   3. rust-aot           (fixtures/overhead-rust.wasm with Wasm2KtBackend.AOT)
#   4. rust-stack64k-aot         (fixtures/overhead-rust-stack64k.wasm with Wasm2KtBackend.AOT)
#   5. rust-stack64k-wasmopt-aot (fixtures/overhead-rust-stack64k-wasmopt.wasm with Wasm2KtBackend.AOT)
#   6. rust-stack64k-wasmopt-oz-aot  (fixtures/overhead-rust-stack64k-wasmopt-oz.wasm with Wasm2KtBackend.AOT)
#   7. rust-stack64k-wasmopt-o3-aot  (fixtures/overhead-rust-stack64k-wasmopt-o3.wasm with Wasm2KtBackend.AOT)
#   8. rust-talc-aot             (fixtures/overhead-rust-talc.wasm with Wasm2KtBackend.AOT)
#   9. rust-talc-wasmopt-aot     (fixtures/overhead-rust-talc-wasmopt.wasm with Wasm2KtBackend.AOT)
#  10. rust-talc-wasmopt-o3-aot  (fixtures/overhead-rust-talc-wasmopt-o3.wasm with Wasm2KtBackend.AOT)
#  11. rust-lolalloc-aot         (fixtures/overhead-rust-lolalloc.wasm with Wasm2KtBackend.AOT)
#  12. rust-lolalloc-wasmopt-aot (fixtures/overhead-rust-lolalloc-wasmopt.wasm with Wasm2KtBackend.AOT)
#  13. rust-lolalloc-wasmopt-oz-aot (fixtures/overhead-rust-lolalloc-wasmopt-oz.wasm with Wasm2KtBackend.AOT)
#  14. rust-bump-aot             (fixtures/overhead-rust-bump.wasm with Wasm2KtBackend.AOT)
#  15. rust-bump-wasmopt-aot     (fixtures/overhead-rust-bump-wasmopt.wasm with Wasm2KtBackend.AOT)
# Builds inside <repo>/.tmp/r8-overhead-size and cleans it up on exit.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../../.." && pwd)"
WORK_DIR="$REPO_ROOT/.tmp/r8-overhead-size"

cleanup() {
  rm -rf "$WORK_DIR"
}
trap cleanup EXIT

rm -rf "$WORK_DIR"
mkdir -p "$WORK_DIR/kotlin-only/src/main/kotlin/com/example/size" \
         "$WORK_DIR/wat-aot/src/main/kotlin/com/example/size" \
         "$WORK_DIR/rust-aot/src/main/kotlin/com/example/size" \
         "$WORK_DIR/rust-stack64k-aot/src/main/kotlin/com/example/size" \
         "$WORK_DIR/rust-stack64k-wasmopt-aot/src/main/kotlin/com/example/size" \
         "$WORK_DIR/rust-stack64k-wasmopt-oz-aot/src/main/kotlin/com/example/size" \
         "$WORK_DIR/rust-stack64k-wasmopt-o3-aot/src/main/kotlin/com/example/size" \
         "$WORK_DIR/rust-talc-aot/src/main/kotlin/com/example/size" \
         "$WORK_DIR/rust-talc-wasmopt-aot/src/main/kotlin/com/example/size" \
         "$WORK_DIR/rust-talc-wasmopt-o3-aot/src/main/kotlin/com/example/size" \
         "$WORK_DIR/rust-lolalloc-aot/src/main/kotlin/com/example/size" \
         "$WORK_DIR/rust-lolalloc-wasmopt-aot/src/main/kotlin/com/example/size" \
         "$WORK_DIR/rust-lolalloc-wasmopt-oz-aot/src/main/kotlin/com/example/size" \
         "$WORK_DIR/rust-bump-aot/src/main/kotlin/com/example/size" \
         "$WORK_DIR/rust-bump-wasmopt-aot/src/main/kotlin/com/example/size"

cat > "$WORK_DIR/gradle.properties" <<'EOF'
android.useAndroidX=true
org.gradle.jvmargs=-Xmx2g
kotlin.code.style=official
EOF

cat > "$WORK_DIR/settings.gradle.kts" <<EOF
pluginManagement {
    includeBuild("$REPO_ROOT")
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.PREFER_SETTINGS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "overhead-r8-size"
includeBuild("$REPO_ROOT")
include(":kotlin-only", ":wat-aot", ":rust-aot", ":rust-stack64k-aot", ":rust-stack64k-wasmopt-aot", ":rust-stack64k-wasmopt-oz-aot", ":rust-stack64k-wasmopt-o3-aot", ":rust-talc-aot", ":rust-talc-wasmopt-aot", ":rust-talc-wasmopt-o3-aot", ":rust-lolalloc-aot", ":rust-lolalloc-wasmopt-aot", ":rust-lolalloc-wasmopt-oz-aot", ":rust-bump-aot", ":rust-bump-wasmopt-aot")
EOF

cat > "$WORK_DIR/build.gradle.kts" <<'EOF'
plugins {
    id("com.android.application") version "9.5.3" apply false
    id("org.jetbrains.kotlin.jvm") version "2.5.0" apply false
}
EOF

if [ -f "$REPO_ROOT/samples/android/local.properties" ]; then
  cp "$REPO_ROOT/samples/android/local.properties" "$WORK_DIR/local.properties"
fi

cat > "$WORK_DIR/kotlin-only/build.gradle.kts" <<'EOF'
plugins {
    id("com.android.application")
}

android {
    namespace = "com.example.size.kotlin"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.example.size.kotlin"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}
EOF

cp "$REPO_ROOT/samples/android/benchmark/src/main/kotlin/com/example/wasm2kt/bench/KotlinOverhead.kt" \
  "$WORK_DIR/kotlin-only/src/main/kotlin/com/example/size/KotlinOverhead.kt"
sed -i.bak 's/^package com\.example\.wasm2kt\.bench$/package com.example.size/' \
  "$WORK_DIR/kotlin-only/src/main/kotlin/com/example/size/KotlinOverhead.kt"
rm -f "$WORK_DIR/kotlin-only/src/main/kotlin/com/example/size/KotlinOverhead.kt.bak"

cat > "$WORK_DIR/kotlin-only/src/main/AndroidManifest.xml" <<'EOF'
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android">
    <application android:label="kotlin-only">
        <activity android:name="com.example.size.MainActivity" android:exported="true">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
        </activity>
    </application>
</manifest>
EOF

cat > "$WORK_DIR/kotlin-only/src/main/kotlin/com/example/size/MainActivity.kt" <<'EOF'
package com.example.size

import android.app.Activity
import android.os.Bundle
import android.widget.TextView

class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val a = intent.getIntExtra("a", 1)
        val b = intent.getIntExtra("b", 2)
        val n = intent.getIntExtra("n", 1000).toUInt()
        val raw = intent.getByteArrayExtra("raw") ?: byteArrayOf(1, 2, 3, 4)
        val text = intent.getStringExtra("text") ?: "Hello, Wasm 123!"
        val sum = KotlinOverhead.add(a, b)
        val lcg = KotlinOverhead.lcgSum(1u, n)
        val cksum = KotlinOverhead.checksumBytes(raw)
        val xform = KotlinOverhead.transformBytes(raw)
        val upper = KotlinOverhead.uppercaseAscii(text)
        setContentView(TextView(this).apply {
            this.text = "$sum:$lcg:$cksum:${xform.size}:$upper"
        })
    }
}
EOF

write_aot_module() {
  local dir="$1"
  local pkg="$2"
  local wasm_name="$3"
  local comp_class="$4"
  local reg_name="$5"
  local label="$6"

  cat > "$dir/build.gradle.kts" <<EOF
import wasm2kt.gradle.Wasm2KtBackend

plugins {
    id("com.android.application")
    id("io.github.wasm2kt")
}

android {
    namespace = "$pkg"
    compileSdk = 35
    defaultConfig {
        applicationId = "$pkg"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

wasm2kt {
    components {
        register("$reg_name") {
            source.set(file("$REPO_ROOT/fixtures/$wasm_name"))
            packageName.set("$pkg.wasm")
            backend.set(Wasm2KtBackend.AOT)
        }
    }
}
EOF

  cat > "$dir/src/main/AndroidManifest.xml" <<EOF
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android">
    <application android:label="$label">
        <activity android:name="com.example.size.MainActivity" android:exported="true">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
        </activity>
    </application>
</manifest>
EOF

  cat > "$dir/src/main/kotlin/com/example/size/MainActivity.kt" <<EOF
package com.example.size

import android.app.Activity
import android.os.Bundle
import android.widget.TextView
import $pkg.wasm.$comp_class
import $pkg.wasm.add
import $pkg.wasm.checksumBytes
import $pkg.wasm.lcgSum
import $pkg.wasm.transformBytes
import $pkg.wasm.uppercaseAscii
import $pkg.wasm.withSession

class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val a = intent.getIntExtra("a", 1)
        val b = intent.getIntExtra("b", 2)
        val n = intent.getIntExtra("n", 1000).toUInt()
        val raw = intent.getByteArrayExtra("raw") ?: byteArrayOf(1, 2, 3, 4)
        val text = intent.getStringExtra("text") ?: "Hello, Wasm 123!"
        val out = withSession($comp_class) {
            val sum = add(a, b)
            val lcg = lcgSum(1u, n)
            val cksum = checksumBytes(raw)
            val xform = transformBytes(raw)
            val upper = uppercaseAscii(text)
            "\$sum:\$lcg:\$cksum:\${xform.size}:\$upper"
        }
        setContentView(TextView(this).apply { this.text = out })
    }
}
EOF
}

write_aot_module "$WORK_DIR/wat-aot" "com.example.size.wat" "overhead-wat.wasm" "OverheadWatComponent" "overhead-wat" "wat-aot"
write_aot_module "$WORK_DIR/rust-aot" "com.example.size.rust" "overhead-rust.wasm" "OverheadRustComponent" "overhead-rust" "rust-aot"
write_aot_module "$WORK_DIR/rust-stack64k-aot" "com.example.size.ruststack64k" "overhead-rust-stack64k.wasm" "OverheadRustStack64kComponent" "overhead-rust-stack64k" "rust-stack64k-aot"
write_aot_module "$WORK_DIR/rust-stack64k-wasmopt-aot" "com.example.size.ruststack64kwasmopt" "overhead-rust-stack64k-wasmopt.wasm" "OverheadRustStack64kWasmoptComponent" "overhead-rust-stack64k-wasmopt" "rust-stack64k-wasmopt-aot"
write_aot_module "$WORK_DIR/rust-stack64k-wasmopt-oz-aot" "com.example.size.ruststack64kwasmoptoz" "overhead-rust-stack64k-wasmopt-oz.wasm" "OverheadRustStack64kWasmoptOzComponent" "overhead-rust-stack64k-wasmopt-oz" "rust-stack64k-wasmopt-oz-aot"
write_aot_module "$WORK_DIR/rust-stack64k-wasmopt-o3-aot" "com.example.size.ruststack64kwasmopto3" "overhead-rust-stack64k-wasmopt-o3.wasm" "OverheadRustStack64kWasmoptO3Component" "overhead-rust-stack64k-wasmopt-o3" "rust-stack64k-wasmopt-o3-aot"
write_aot_module "$WORK_DIR/rust-talc-aot" "com.example.size.rusttalc" "overhead-rust-talc.wasm" "OverheadRustTalcComponent" "overhead-rust-talc" "rust-talc-aot"
write_aot_module "$WORK_DIR/rust-talc-wasmopt-aot" "com.example.size.rusttalcwasmopt" "overhead-rust-talc-wasmopt.wasm" "OverheadRustTalcWasmoptComponent" "overhead-rust-talc-wasmopt" "rust-talc-wasmopt-aot"
write_aot_module "$WORK_DIR/rust-talc-wasmopt-o3-aot" "com.example.size.rusttalcwasmopto3" "overhead-rust-talc-wasmopt-o3.wasm" "OverheadRustTalcWasmoptO3Component" "overhead-rust-talc-wasmopt-o3" "rust-talc-wasmopt-o3-aot"
write_aot_module "$WORK_DIR/rust-lolalloc-aot" "com.example.size.rustlolalloc" "overhead-rust-lolalloc.wasm" "OverheadRustLolallocComponent" "overhead-rust-lolalloc" "rust-lolalloc-aot"
write_aot_module "$WORK_DIR/rust-lolalloc-wasmopt-aot" "com.example.size.rustlolallocwasmopt" "overhead-rust-lolalloc-wasmopt.wasm" "OverheadRustLolallocWasmoptComponent" "overhead-rust-lolalloc-wasmopt" "rust-lolalloc-wasmopt-aot"
write_aot_module "$WORK_DIR/rust-lolalloc-wasmopt-oz-aot" "com.example.size.rustlolallocwasmoptoz" "overhead-rust-lolalloc-wasmopt-oz.wasm" "OverheadRustLolallocWasmoptOzComponent" "overhead-rust-lolalloc-wasmopt-oz" "rust-lolalloc-wasmopt-oz-aot"
write_aot_module "$WORK_DIR/rust-bump-aot" "com.example.size.rustbump" "overhead-rust-bump.wasm" "OverheadRustBumpComponent" "overhead-rust-bump" "rust-bump-aot"
write_aot_module "$WORK_DIR/rust-bump-wasmopt-aot" "com.example.size.rustbumpwasmopt" "overhead-rust-bump-wasmopt.wasm" "OverheadRustBumpWasmoptComponent" "overhead-rust-bump-wasmopt" "rust-bump-wasmopt-aot"

"$REPO_ROOT/gradlew" -p "$WORK_DIR" --no-daemon \
    :kotlin-only:assembleRelease :wat-aot:assembleRelease :rust-aot:assembleRelease \
    :rust-stack64k-aot:assembleRelease :rust-stack64k-wasmopt-aot:assembleRelease :rust-stack64k-wasmopt-oz-aot:assembleRelease :rust-stack64k-wasmopt-o3-aot:assembleRelease \
    :rust-talc-aot:assembleRelease :rust-talc-wasmopt-aot:assembleRelease :rust-talc-wasmopt-o3-aot:assembleRelease \
    :rust-lolalloc-aot:assembleRelease :rust-lolalloc-wasmopt-aot:assembleRelease :rust-lolalloc-wasmopt-oz-aot:assembleRelease \
    :rust-bump-aot:assembleRelease :rust-bump-wasmopt-aot:assembleRelease

python3 - "$WORK_DIR" "$REPO_ROOT" <<'PY'
import os
import struct
import sys
import zipfile

work_dir, repo_root = sys.argv[1], sys.argv[2]
configs = [
    ("kotlin-only", None),
    ("wat-aot", os.path.join(repo_root, "fixtures", "overhead-wat.wasm")),
    ("rust-aot", os.path.join(repo_root, "fixtures", "overhead-rust.wasm")),
    ("rust-stack64k-aot", os.path.join(repo_root, "fixtures", "overhead-rust-stack64k.wasm")),
    ("rust-stack64k-wasmopt-aot", os.path.join(repo_root, "fixtures", "overhead-rust-stack64k-wasmopt.wasm")),
    ("rust-stack64k-wasmopt-oz-aot", os.path.join(repo_root, "fixtures", "overhead-rust-stack64k-wasmopt-oz.wasm")),
    ("rust-stack64k-wasmopt-o3-aot", os.path.join(repo_root, "fixtures", "overhead-rust-stack64k-wasmopt-o3.wasm")),
    ("rust-talc-aot", os.path.join(repo_root, "fixtures", "overhead-rust-talc.wasm")),
    ("rust-talc-wasmopt-aot", os.path.join(repo_root, "fixtures", "overhead-rust-talc-wasmopt.wasm")),
    ("rust-talc-wasmopt-o3-aot", os.path.join(repo_root, "fixtures", "overhead-rust-talc-wasmopt-o3.wasm")),
    ("rust-lolalloc-aot", os.path.join(repo_root, "fixtures", "overhead-rust-lolalloc.wasm")),
    ("rust-lolalloc-wasmopt-aot", os.path.join(repo_root, "fixtures", "overhead-rust-lolalloc-wasmopt.wasm")),
    ("rust-lolalloc-wasmopt-oz-aot", os.path.join(repo_root, "fixtures", "overhead-rust-lolalloc-wasmopt-oz.wasm")),
    ("rust-bump-aot", os.path.join(repo_root, "fixtures", "overhead-rust-bump.wasm")),
    ("rust-bump-wasmopt-aot", os.path.join(repo_root, "fixtures", "overhead-rust-bump-wasmopt.wasm")),
]
forbidden_wire = (
    "wasm2kt.runtime.WitWriter ",
    "wasm2kt.runtime.WitReader ",
    "wasm2kt.runtime.ComponentBackend ",
    "wasm2kt.runtime.Linker ",
    "wasm2kt.runtime.canonical.CanonicalAbi ",
    "wasm2kt.runtime.canonical.Lowerer ",
    "wasm2kt.runtime.canonical.Lifter ",
    "wasm2kt.runtime.canonical.FuncType ",
    "wasm2kt.runtime.canonical.WitType ",
    "wasm2kt.runtime.canonical.AsyncAbi ",
    "wasm2kt.runtime.canonical.StackSwitching ",
)

print("config\twasm_bytes\tapk_bytes\tdex_bytes\tdex_classes\tdex_methods\tdata_res_bytes\twire_classes\tmeta_or_plan")
for name, wasm_path in configs:
    wasm_bytes = os.path.getsize(wasm_path) if wasm_path else 0
    apk_dir = os.path.join(work_dir, name, "build", "outputs", "apk", "release")
    apks = [os.path.join(apk_dir, f) for f in os.listdir(apk_dir) if f.endswith(".apk")]
    assert len(apks) == 1, f"{name}: expected 1 APK in {apk_dir}, found {apks}"
    apk_path = apks[0]
    apk_bytes = os.path.getsize(apk_path)

    dex_bytes = 0
    dex_classes = 0
    dex_methods = 0
    data_res_bytes = 0
    meta_or_plan = 0

    with zipfile.ZipFile(apk_path) as zf:
        for info in zf.infolist():
            if info.filename.startswith("classes") and info.filename.endswith(".dex"):
                raw = zf.read(info.filename)
                dex_bytes += len(raw)
                # DEX header: method_ids_size @ 88, class_defs_size @ 96
                dex_methods += struct.unpack_from("<I", raw, 88)[0]
                dex_classes += struct.unpack_from("<I", raw, 96)[0]
            elif info.filename.endswith(".data"):
                data_res_bytes += info.file_size
            elif info.filename.endswith(".meta") or info.filename.endswith("plan.json"):
                meta_or_plan += 1

    mapping_path = os.path.join(work_dir, name, "build", "outputs", "mapping", "release", "mapping.txt")
    wire_classes = 0
    if os.path.exists(mapping_path):
        with open(mapping_path, encoding="utf-8") as mf:
            for line in mf:
                if " -> " in line and not line.startswith(" ") and "R8$$REMOVED" not in line:
                    if any(line.startswith(p) for p in forbidden_wire):
                        wire_classes += 1

    print(f"{name}\t{wasm_bytes}\t{apk_bytes}\t{dex_bytes}\t{dex_classes}\t{dex_methods}\t{data_res_bytes}\t{wire_classes}\t{meta_or_plan}")
PY
