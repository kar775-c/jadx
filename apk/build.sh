#!/usr/bin/env bash
set -euo pipefail

APP_DIR="$(cd "$(dirname "$0")" && pwd)"
BUILD_DIR="$APP_DIR/build"
GEN_DIR="$BUILD_DIR/gen"
OBJ_DIR="$BUILD_DIR/obj"
DEX_DIR="$BUILD_DIR/dex"
APK_DIR="$BUILD_DIR/apk"
LIBS_DIR="$APP_DIR/libs"
TOOLS_DIR="$APP_DIR/tools"

ANDROID_JAR="$TOOLS_DIR/android-34.jar"
R8_JAR="$TOOLS_DIR/r8.jar"

if [ ! -f "$ANDROID_JAR" ]; then
  echo "ERROR: $ANDROID_JAR not found"
  exit 1
fi
if [ ! -f "$R8_JAR" ]; then
  echo "ERROR: $R8_JAR not found"
  exit 1
fi

rm -rf "$BUILD_DIR"
mkdir -p "$GEN_DIR" "$OBJ_DIR" "$DEX_DIR" "$APK_DIR"

echo "[1/6] Generating R.java with aapt..."
aapt package -f -m \
  -J "$GEN_DIR" \
  -M "$APP_DIR/AndroidManifest.xml" \
  -S "$APP_DIR/res" \
  -I "$ANDROID_JAR"

echo "[2/6] Compiling Java sources..."
LIBS_CP="$(find "$LIBS_DIR" -maxdepth 1 -name '*.jar' | paste -sd ':' -)"
mapfile -t JAVA_FILES < <(find "$APP_DIR/src" "$GEN_DIR" -name '*.java')
javac -encoding UTF-8 --release 11 -cp "$ANDROID_JAR:$LIBS_CP" -d "$OBJ_DIR" "${JAVA_FILES[@]}"

echo "[3/6] Patching desktop-only AWT classes & running D8 (multidex, min-api 26)..."
jar cf "$BUILD_DIR/app-classes.jar" -C "$OBJ_DIR" .
PATCHED_LIBS="$BUILD_DIR/libs-patched"
mkdir -p "$PATCHED_LIBS"
python3 - "$LIBS_DIR" "$PATCHED_LIBS" <<'PYEOF'
import glob, os, shutil, sys, zipfile

libs_dir, out_dir = sys.argv[1], sys.argv[2]
for jar in sorted(glob.glob(os.path.join(libs_dir, "*.jar"))):
    base = os.path.basename(jar)
    dest = os.path.join(out_dir, base)
    if base.startswith("jadx-core-"):
        # Strip desktop Res9patchStreamDecoder (uses javax.imageio/java.awt); our Android-safe version is in app-classes.jar
        with zipfile.ZipFile(jar, "r") as zin, zipfile.ZipFile(dest, "w", compression=zipfile.ZIP_STORED) as zout:
            for item in zin.infolist():
                if item.filename.startswith("jadx/core/utils/android/Res9patchStreamDecoder"):
                    print("  - stripped desktop class:", item.filename)
                    continue
                zout.writestr(item, zin.read(item.filename))
    else:
        shutil.copy2(jar, dest)
PYEOF

mapfile -t LIB_JARS < <(find "$PATCHED_LIBS" -maxdepth 1 -name '*.jar' | sort)
java -Xmx2048m -cp "$R8_JAR" com.android.tools.r8.D8 \
  --release \
  --min-api 26 \
  --lib "$ANDROID_JAR" \
  --output "$DEX_DIR" \
  "$BUILD_DIR/app-classes.jar" \
  "${LIB_JARS[@]}"

ls -lh "$DEX_DIR"

echo "[4/6] Staging Termux installer assets & packaging base APK..."
ROOT_DIR="$(cd "$APP_DIR/.." && pwd)"
mkdir -p "$APP_DIR/assets/termux"
cp -f "$APP_DIR/assets/www/index.html" "$ROOT_DIR/static/index.html"
cp -f "$ROOT_DIR/server.py" "$APP_DIR/assets/termux/server.py"
cp -f "$ROOT_DIR/DexPatcher.java" "$APP_DIR/assets/termux/DexPatcher.java"
cp -f "$ROOT_DIR/start.sh" "$APP_DIR/assets/termux/start.sh"
cp -f "$ROOT_DIR/jadx-cli.sh" "$APP_DIR/assets/termux/jadx-cli.sh"
cp -f "$ROOT_DIR/install-termux.sh" "$APP_DIR/assets/termux/install-termux.sh"
cp -f "$APP_DIR/assets/www/index.html" "$APP_DIR/assets/termux/index.html"

aapt package -f \
  -M "$APP_DIR/AndroidManifest.xml" \
  -S "$APP_DIR/res" \
  -A "$APP_DIR/assets" \
  -I "$ANDROID_JAR" \
  -F "$APK_DIR/app-unsigned.apk"

echo "[5/6] Merging classes*.dex, JADX resources, and META-INF/services into APK..."
python3 - "$APK_DIR/app-unsigned.apk" "$DEX_DIR" "$LIBS_DIR" <<'PYEOF'
import glob, os, sys, zipfile

apk_path, dex_dir, libs_dir = sys.argv[1], sys.argv[2], sys.argv[3]

services = {}  # service_path -> list of unique lines
extra_files = {}  # path -> bytes

SKIP_PREFIXES = (
    "META-INF/versions/",
    "META-INF/maven/",
    "META-INF/proguard/",
    "META-INF/com.android.tools/",
    "META-INF/native-image/",
    "google/protobuf/",
)
SKIP_EXACT = {
    "META-INF/MANIFEST.MF",
    "META-INF/INDEX.LIST",
    "META-INF/DEPENDENCIES",
    "META-INF/LICENSE",
    "META-INF/LICENSE.txt",
    "META-INF/NOTICE",
    "META-INF/NOTICE.txt",
    "LICENSE",
    "LICENSE.txt",
    "NOTICE",
    "NOTICE.txt",
    "module-info.class",
}

for jar in sorted(glob.glob(os.path.join(libs_dir, "*.jar"))):
    with zipfile.ZipFile(jar, "r") as z:
        for info in z.infolist():
            name = info.filename
            if name.endswith("/") or name.endswith(".class"):
                continue
            if name in SKIP_EXACT or any(name.startswith(p) for p in SKIP_PREFIXES):
                continue
            if name.startswith("META-INF/") and (name.endswith(".SF") or name.endswith(".DSA") or name.endswith(".RSA") or name.endswith(".EC")):
                continue
            if name.endswith(".proto"):
                continue
            if name.startswith("META-INF/services/"):
                lines = [ln.strip() for ln in z.read(name).decode("utf-8", "replace").splitlines() if ln.strip() and not ln.strip().startswith("#")]
                cur = services.setdefault(name, [])
                for ln in lines:
                    if ln not in cur:
                        cur.append(ln)
            else:
                if name not in extra_files:
                    extra_files[name] = z.read(name)

with zipfile.ZipFile(apk_path, "a", compression=zipfile.ZIP_DEFLATED) as apk:
    existing = set(apk.namelist())
    for dex in sorted(glob.glob(os.path.join(dex_dir, "classes*.dex"))):
        base = os.path.basename(dex)
        apk.write(dex, base)
        print(f"  + {base} ({os.path.getsize(dex)//1024} KB)")
    for spath, lines in sorted(services.items()):
        if spath not in existing:
            apk.writestr(spath, ("\n".join(lines) + "\n").encode("utf-8"))
            print(f"  + {spath} ({len(lines)} entries)")
    added_res = 0
    for rpath, data in sorted(extra_files.items()):
        if rpath not in existing:
            apk.writestr(rpath, data)
            added_res += 1
    print(f"  + {added_res} library resource files merged")
PYEOF

if command -v zipalign >/dev/null 2>&1; then
  zipalign -f 4 "$APK_DIR/app-unsigned.apk" "$APK_DIR/app-aligned.apk"
else
  cp "$APK_DIR/app-unsigned.apk" "$APK_DIR/app-aligned.apk"
fi

echo "[6/6] Signing APK..."
KEYSTORE="$APP_DIR/debug.keystore"
if [ ! -f "$KEYSTORE" ]; then
  keytool -genkeypair -v -keystore "$KEYSTORE" \
    -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass android -keypass android \
    -dname "CN=JadxMobile,O=JadxMobile,C=US"
fi

apksigner sign \
  --ks "$KEYSTORE" \
  --ks-key-alias androiddebugkey \
  --ks-pass pass:android \
  --key-pass pass:android \
  --out "$APP_DIR/JadxMobile.apk" \
  "$APK_DIR/app-aligned.apk"

apksigner verify --verbose "$APP_DIR/JadxMobile.apk"
if [ -d "/sdcard/Download" ] && [ -w "/sdcard/Download" ]; then
  cp -f "$APP_DIR/JadxMobile.apk" "/sdcard/Download/JadxMobile.apk"
  echo "Copied to /sdcard/Download/JadxMobile.apk"
fi
ls -lh "$APP_DIR/JadxMobile.apk"
echo "SUCCESS: $APP_DIR/JadxMobile.apk"
