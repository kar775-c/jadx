#!/usr/bin/env bash
set -euo pipefail

APP_DIR="$(cd "$(dirname "$0")" && pwd)"
TOOLS_DIR="$APP_DIR/tools"
LIBS_DIR="$APP_DIR/libs"
mkdir -p "$TOOLS_DIR" "$LIBS_DIR"

if [ ! -f "$TOOLS_DIR/r8.jar" ]; then
  echo "[1/3] Downloading Google R8/D8 (9.6.3)..."
  curl -fL --retry 3 -o "$TOOLS_DIR/r8.jar" \
    "https://dl.google.com/dl/android/maven2/com/android/tools/r8/9.6.3/r8-9.6.3.jar"
else
  echo "[1/3] Cached: $TOOLS_DIR/r8.jar"
fi

if [ ! -f "$TOOLS_DIR/android-34.jar" ]; then
  echo "[2/3] Downloading android-34.jar..."
  curl -fL --retry 3 -o "$TOOLS_DIR/android-34.jar" \
    "https://raw.githubusercontent.com/Sable/android-platforms/master/android-34/android.jar"
else
  echo "[2/3] Cached: $TOOLS_DIR/android-34.jar"
fi

echo "[3/3] Resolving & downloading jadx-core 1.5.6 and input plugins from Maven..."
python3 - "$LIBS_DIR" <<'PYEOF'
import sys, urllib.request, xml.etree.ElementTree as ET
from pathlib import Path

LIBS_DIR = Path(sys.argv[1])
LIBS_DIR.mkdir(parents=True, exist_ok=True)
REPOS = [
    "https://repo1.maven.org/maven2",
    "https://dl.google.com/dl/android/maven2",
]

ROOTS = [
    ("io.github.skylot", "jadx-core", "1.5.6"),
    ("io.github.skylot", "jadx-dex-input", "1.5.6"),
    ("io.github.skylot", "jadx-smali-input", "1.5.6"),
    ("io.github.skylot", "jadx-java-input", "1.5.6"),
    ("io.github.skylot", "jadx-xapk-input", "1.5.6"),
    ("io.github.skylot", "jadx-apkm-input", "1.5.6"),
    ("io.github.skylot", "jadx-aab-input", "1.5.6"),
    ("io.github.skylot", "jadx-rename-mappings", "1.5.6"),
    ("org.slf4j", "slf4j-simple", "2.0.17"),
]

# Skip test/build-only/redundant artifacts not needed at runtime on Android
SKIP = {
    ("org.jetbrains", "annotations"),
    ("org.jetbrains.kotlin", "kotlin-stdlib-jdk7"),
    ("org.jetbrains.kotlin", "kotlin-stdlib-jdk8"),
    ("junit", "junit"),
    ("org.hamcrest", "hamcrest-core"),
    ("org.antlr", "antlr"),
    ("antlr", "antlr"),
    ("org.antlr", "ST4"),
    ("org.antlr", "stringtemplate"),
}

resolved = {}
pom_cache = {}

def fetch(url):
    req = urllib.request.Request(url, headers={"User-Agent": "jadx-mobile-builder/1.0"})
    with urllib.request.urlopen(req, timeout=25) as r:
        return r.read()

def fetch_pom(g, a, v):
    key = (g, a, v)
    if key in pom_cache:
        return pom_cache[key]
    path = f"{g.replace('.', '/')}/{a}/{v}/{a}-{v}.pom"
    for repo in REPOS:
        try:
            data = fetch(f"{repo}/{path}")
            pom_cache[key] = data
            return data
        except Exception:
            continue
    raise RuntimeError(f"POM not found: {g}:{a}:{v}")

def strip_ns(tag):
    return tag.split("}", 1)[1] if "}" in tag else tag

def parse_pom(g, a, v):
    root = ET.fromstring(fetch_pom(g, a, v))
    props = {"project.version": v, "project.groupId": g, "project.artifactId": a}
    dep_mgmt = {}

    for child in root:
        if strip_ns(child.tag) == "parent":
            pg = pa = pv = None
            for c in child:
                t = strip_ns(c.tag)
                if t == "groupId": pg = c.text.strip()
                elif t == "artifactId": pa = c.text.strip()
                elif t == "version": pv = c.text.strip()
            if pg and pa and pv:
                try:
                    p_props, p_mgmt, _ = parse_pom(pg, pa, pv)
                    props.update(p_props)
                    dep_mgmt.update(p_mgmt)
                except Exception:
                    pass
            break

    for child in root:
        if strip_ns(child.tag) == "properties":
            for p in child:
                if p.text:
                    props[strip_ns(p.tag)] = p.text.strip()

    def subst(val):
        if not val:
            return val
        for _ in range(5):
            if "${" not in val:
                break
            for k, pv in props.items():
                val = val.replace("${" + k + "}", pv)
        return val

    for child in root:
        if strip_ns(child.tag) == "dependencyManagement":
            for dc in child:
                if strip_ns(dc.tag) == "dependencies":
                    for dep in dc:
                        dg = da = dv = ds = dt = None
                        for f in dep:
                            ft = strip_ns(f.tag)
                            if ft == "groupId": dg = subst(f.text.strip() if f.text else "")
                            elif ft == "artifactId": da = subst(f.text.strip() if f.text else "")
                            elif ft == "version": dv = subst(f.text.strip() if f.text else "")
                            elif ft == "scope": ds = subst(f.text.strip() if f.text else "")
                            elif ft == "type": dt = subst(f.text.strip() if f.text else "")
                        if dg and da and dv:
                            if ds == "import" and dt == "pom":
                                try:
                                    _, imp_mgmt, _ = parse_pom(dg, da, dv)
                                    dep_mgmt.update(imp_mgmt)
                                except Exception:
                                    pass
                            else:
                                dep_mgmt[(dg, da)] = dv

    deps = []
    for child in root:
        if strip_ns(child.tag) == "dependencies":
            for dep in child:
                dg = da = dv = scope = opt = dtype = None
                excl = set()
                for f in dep:
                    ft = strip_ns(f.tag)
                    if ft == "groupId": dg = subst(f.text.strip() if f.text else "")
                    elif ft == "artifactId": da = subst(f.text.strip() if f.text else "")
                    elif ft == "version": dv = subst(f.text.strip() if f.text else "")
                    elif ft == "scope": scope = subst(f.text.strip() if f.text else "")
                    elif ft == "optional": opt = subst(f.text.strip() if f.text else "")
                    elif ft == "type": dtype = subst(f.text.strip() if f.text else "")
                    elif ft == "exclusions":
                        for ex in f:
                            eg = ea = None
                            for ef in ex:
                                eft = strip_ns(ef.tag)
                                if eft == "groupId": eg = ef.text.strip()
                                elif eft == "artifactId": ea = ef.text.strip()
                            if eg and ea:
                                excl.add((eg, ea))
                if opt == "true" or scope in ("test", "provided", "system") or (dtype and dtype != "jar"):
                    continue
                if not dv:
                    dv = dep_mgmt.get((dg, da))
                if dg and da and dv and "${" not in dv:
                    deps.append((dg, da, dv, excl))
    return props, dep_mgmt, deps

queue = [(g, a, v, set()) for g, a, v in ROOTS]
while queue:
    g, a, v, excl = queue.pop(0)
    if (g, a) in SKIP or (g, a) in excl or (g, "*") in excl or (g, a) in resolved:
        continue
    resolved[(g, a)] = v
    try:
        _, _, deps = parse_pom(g, a, v)
        for dg, da, dv, dexcl in deps:
            if (dg, da) not in resolved:
                queue.append((dg, da, dv, excl | dexcl))
    except Exception as e:
        print(f"WARN {g}:{a}:{v}: {e}", flush=True)

for (g, a), v in sorted(resolved.items()):
    jar_name = f"{a}-{v}.jar"
    dest = LIBS_DIR / jar_name
    if dest.exists() and dest.stat().st_size > 100:
        continue
    path = f"{g.replace('.', '/')}/{a}/{v}/{jar_name}"
    for repo in REPOS:
        try:
            data = fetch(f"{repo}/{path}")
            dest.write_bytes(data)
            print(f"Downloaded: {jar_name} ({len(data)//1024} KB)", flush=True)
            break
        except Exception:
            continue

print(f"All {len(resolved)} runtime JARs ready in {LIBS_DIR}")
PYEOF
