#!/usr/bin/env python3
"""
JADX Mobile Web GUI Server
Zero-dependency Python 3 server wrapping official JADX CLI with a mobile-friendly IDE interface.
"""

import argparse
import html
import json
import mimetypes
import os
import re
import shutil
import subprocess
import sys
import threading
import time
import urllib.parse
import uuid
import zipfile
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

BASE_DIR = Path(__file__).resolve().parent
STATIC_DIR = BASE_DIR / "static"
PROJECTS_DIR = BASE_DIR / "projects"
UPLOADS_DIR = BASE_DIR / "uploads"
JADX_BIN = BASE_DIR / "jadx" / "bin" / "jadx"

PROJECTS_DIR.mkdir(parents=True, exist_ok=True)
UPLOADS_DIR.mkdir(parents=True, exist_ok=True)

ALLOWED_INPUT_EXTS = {".apk", ".dex", ".jar", ".class", ".smali", ".zip", ".aar", ".arsc", ".aab", ".xapk", ".apkm"}
IMAGE_EXTS = {".png", ".jpg", ".jpeg", ".gif", ".webp", ".svg", ".ico", ".bmp"}
TEXT_EXTS = {
    ".java", ".kt", ".xml", ".json", ".txt", ".smali", ".properties",
    ".gradle", ".yml", ".yaml", ".md", ".html", ".css", ".js", ".c", ".cpp", ".h",
    ".mf", ".pro", ".cfg", ".conf", ".ini", ".sh", ".sql", ".csv", ".aidl", ".proto"
}

JOBS = {}
JOBS_LOCK = threading.Lock()


def safe_slug(name: str) -> str:
    stem = Path(name).stem
    slug = re.sub(r"[^a-zA-Z0-9._-]+", "_", stem).strip("._-")
    if not slug:
        slug = "app"
    return f"{slug[:48]}_{int(time.time())}"


def resolve_inside(root: Path, rel: str) -> Path:
    root_resolved = root.resolve()
    rel_clean = (rel or "").lstrip("/")
    target = (root_resolved / rel_clean).resolve()
    try:
        target.relative_to(root_resolved)
    except ValueError:
        raise PermissionError("Path escapes root directory")
    return target


_JADX_VERSION_CACHE = None


def get_jadx_version() -> str:
    global _JADX_VERSION_CACHE
    if _JADX_VERSION_CACHE is not None:
        return _JADX_VERSION_CACHE
    if not JADX_BIN.exists():
        return "not installed"
    try:
        res = subprocess.run([str(JADX_BIN), "--version"], capture_output=True, text=True, timeout=10)
        v = (res.stdout or res.stderr).strip() or "unknown"
        _JADX_VERSION_CACHE = v
        return v
    except Exception as e:
        return f"error: {e}"


def list_installed_apps(include_system: bool = False) -> list:
    pm_bin = "/system/bin/pm" if os.path.exists("/system/bin/pm") else shutil.which("pm")
    if not pm_bin:
        return []
    cmd = [pm_bin, "list", "packages", "-f"]
    if not include_system:
        cmd.append("-3")
    try:
        res = subprocess.run(cmd, capture_output=True, text=True, timeout=15)
    except Exception:
        return []
    apps = []
    for raw in (res.stdout or "").splitlines():
        line = raw.strip()
        if not line.startswith("package:") or "=" not in line:
            continue
        body = line[len("package:"):]
        # Use rsplit because Android 11+ /data/app/~~base64==/ paths contain '='
        apk_path, pkg = body.rsplit("=", 1)
        apk_path = apk_path.strip()
        pkg = pkg.strip()
        if not apk_path or not pkg:
            continue
        try:
            st = os.stat(apk_path)
            size = st.st_size
        except OSError:
            continue
        is_sys = not apk_path.startswith("/data/app/")
        parts = [p for p in pkg.split(".") if p]
        label = parts[-1] if parts else pkg
        if len(parts) >= 2 and label.lower() in ("android", "app", "mobile", "client", "main", "release"):
            label = f"{parts[-2]}.{label}"
        apps.append({
            "label": label,
            "package": pkg,
            "apk_path": apk_path,
            "size": size,
            "system": is_sys,
        })
    apps.sort(key=lambda x: (x["label"].lower(), x["package"].lower()))
    return apps


def get_dir_stats(project_dir: Path) -> dict:
    src_count = 0
    res_count = 0
    total_size = 0
    sources_dir = project_dir / "sources"
    resources_dir = project_dir / "resources"
    if sources_dir.exists():
        for root, _, files in os.walk(sources_dir):
            src_count += len(files)
            for f in files:
                try:
                    total_size += os.path.getsize(os.path.join(root, f))
                except OSError:
                    pass
    if resources_dir.exists():
        for root, _, files in os.walk(resources_dir):
            res_count += len(files)
            for f in files:
                try:
                    total_size += os.path.getsize(os.path.join(root, f))
                except OSError:
                    pass
    manifest = None
    for cand in ["resources/AndroidManifest.xml", "AndroidManifest.xml"]:
        if (project_dir / cand).is_file():
            manifest = cand
            break
    return {
        "source_files": src_count,
        "resource_files": res_count,
        "size_bytes": total_size,
        "manifest_path": manifest,
    }


def list_projects() -> list:
    items = []
    for entry in sorted(PROJECTS_DIR.iterdir(), key=lambda p: p.stat().st_mtime, reverse=True):
        if not entry.is_dir():
            continue
        meta_file = entry / "project.json"
        if meta_file.is_file():
            try:
                meta = json.loads(meta_file.read_text(encoding="utf-8"))
            except Exception:
                meta = {"id": entry.name, "name": entry.name}
        else:
            meta = {"id": entry.name, "name": entry.name, "created_at": int(entry.stat().st_mtime)}
        meta["id"] = entry.name
        items.append(meta)
    return items


def run_decompile_job(job_id: str, input_path: Path, project_id: str, options: dict):
    out_dir = PROJECTS_DIR / project_id
    out_dir.mkdir(parents=True, exist_ok=True)

    threads = max(1, min(int(options.get("threads", 4)), 8))
    mem_mb = max(512, min(int(options.get("max_mem_mb", 2048)), 6144))

    cmd = [
        str(JADX_BIN),
        "-d", str(out_dir),
        "-j", str(threads),
    ]
    if options.get("show_bad_code", True):
        cmd.append("--show-bad-code")
    if options.get("deobf", False):
        cmd.extend([
            "--deobf",
            "--deobf-cfg-file", str(out_dir / "deobf.jobf"),
            "--deobf-cfg-file-mode", "overwrite",
        ])
    if options.get("no_res", False):
        cmd.append("--no-res")
    if options.get("no_imports", False):
        cmd.append("--no-imports")
    if options.get("escape_unicode", False):
        cmd.append("--escape-unicode")
    cmd.append(str(input_path))

    env = os.environ.copy()
    env["JAVA_OPTS"] = f"-Xmx{mem_mb}m -XX:+UseG1GC"

    with JOBS_LOCK:
        JOBS[job_id]["command"] = " ".join(cmd)
        JOBS[job_id]["status"] = "running"

    log_lines = []
    start_ts = time.time()

    try:
        proc = subprocess.Popen(
            cmd,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            errors="replace",
            bufsize=1,
            env=env,
        )
        with JOBS_LOCK:
            JOBS[job_id]["pid"] = proc.pid
            JOBS[job_id]["proc"] = proc

        assert proc.stdout is not None
        for raw_line in proc.stdout:
            line = raw_line.rstrip("\r\n")
            if not line:
                continue
            log_lines.append(line)
            if len(log_lines) > 400:
                log_lines = log_lines[-400:]
            progress = None
            m = re.search(r"(\d+)%", line)
            if m:
                progress = int(m.group(1))
            with JOBS_LOCK:
                JOBS[job_id]["logs"] = list(log_lines)
                if progress is not None:
                    JOBS[job_id]["progress"] = progress

        ret = proc.wait()
        elapsed = round(time.time() - start_ts, 2)

        with JOBS_LOCK:
            was_cancelled = JOBS[job_id].get("cancelled", False)

        if was_cancelled:
            shutil.rmtree(out_dir, ignore_errors=True)
            with JOBS_LOCK:
                JOBS[job_id]["status"] = "cancelled"
                JOBS[job_id]["elapsed"] = elapsed
            return

        stats = get_dir_stats(out_dir)
        # JADX sometimes returns exit code 1 when some methods have warnings/errors even though decompilation succeeded
        has_output = (stats["source_files"] + stats["resource_files"]) > 0

        if ret == 0 or has_output:
            meta = {
                "id": project_id,
                "name": options.get("display_name") or input_path.name,
                "source_path": str(input_path),
                "created_at": int(time.time()),
                "elapsed_sec": elapsed,
                "exit_code": ret,
                "options": options,
                **stats,
            }
            (out_dir / "project.json").write_text(json.dumps(meta, ensure_ascii=False, indent=2), encoding="utf-8")
            with JOBS_LOCK:
                JOBS[job_id]["status"] = "done"
                JOBS[job_id]["progress"] = 100
                JOBS[job_id]["exit_code"] = ret
                JOBS[job_id]["elapsed"] = elapsed
                JOBS[job_id]["project"] = meta
        else:
            shutil.rmtree(out_dir, ignore_errors=True)
            with JOBS_LOCK:
                JOBS[job_id]["status"] = "error"
                JOBS[job_id]["exit_code"] = ret
                JOBS[job_id]["elapsed"] = elapsed
                JOBS[job_id]["error"] = f"jadx завершился с кодом {ret} без выходных файлов"
    except Exception as e:
        with JOBS_LOCK:
            JOBS[job_id]["status"] = "error"
            JOBS[job_id]["error"] = str(e)
            JOBS[job_id]["logs"].append(f"ERROR: {e}")


def build_tree_nodes(project_dir: Path, rel_path: str, collapse_packages: bool = True) -> list:
    target = resolve_inside(project_dir, rel_path)
    if not target.is_dir():
        return []

    dirs = []
    files = []
    for entry in target.iterdir():
        if entry.name == "project.json" and target == project_dir.resolve():
            continue
        if entry.is_dir():
            # Optionally collapse single-child package directories inside sources/
            cur = entry
            label_parts = [entry.name]
            is_in_sources = rel_path == "sources" or rel_path.startswith("sources/")
            if collapse_packages and is_in_sources:
                while True:
                    try:
                        children = list(cur.iterdir())
                    except OSError:
                        break
                    if len(children) == 1 and children[0].is_dir():
                        cur = children[0]
                        label_parts.append(cur.name)
                    else:
                        break
            node_rel = str(cur.relative_to(project_dir.resolve())).replace("\\", "/")
            dirs.append({
                "name": ".".join(label_parts) if is_in_sources and len(label_parts) > 1 else "/".join(label_parts),
                "path": node_rel,
                "type": "dir",
            })
        elif entry.is_file():
            node_rel = str(entry.relative_to(project_dir.resolve())).replace("\\", "/")
            try:
                sz = entry.stat().st_size
            except OSError:
                sz = 0
            files.append({
                "name": entry.name,
                "path": node_rel,
                "type": "file",
                "size": sz,
                "ext": entry.suffix.lower(),
            })

    dirs.sort(key=lambda x: x["name"].lower())
    files.sort(key=lambda x: x["name"].lower())
    return dirs + files


def search_project(project_dir: Path, query: str, mode: str = "code", use_regex: bool = False, case_sensitive: bool = False, limit: int = 150) -> dict:
    if not query:
        return {"results": [], "truncated": False}

    flags = 0 if case_sensitive else re.IGNORECASE
    try:
        pattern = re.compile(query if use_regex else re.escape(query), flags)
    except re.error as e:
        return {"results": [], "truncated": False, "error": f"Ошибка regex: {e}"}

    results = []
    truncated = False

    if mode == "class":
        roots = [project_dir / "sources", project_dir / "resources"]
        for r in roots:
            if not r.exists():
                continue
            for dirpath, _, filenames in os.walk(r):
                for fn in filenames:
                    full = Path(dirpath) / fn
                    rel = str(full.relative_to(project_dir)).replace("\\", "/")
                    if pattern.search(rel):
                        results.append({
                            "path": rel,
                            "name": fn,
                            "line": 1,
                            "snippet": rel,
                        })
                        if len(results) >= limit:
                            truncated = True
                            return {"results": results, "truncated": truncated}
        return {"results": results, "truncated": truncated}

    # Content search
    if mode == "code":
        search_roots = [project_dir / "sources"]
    elif mode == "res":
        search_roots = [project_dir / "resources"]
    else:
        search_roots = [project_dir / "sources", project_dir / "resources"]

    search_roots = [r for r in search_roots if r.exists()]
    if not search_roots:
        return {"results": [], "truncated": False}

    rg_bin = shutil.which("rg")
    if rg_bin:
        cmd = [rg_bin, "--line-number", "--no-heading", "--color", "never", "--max-filesize", "2M"]
        if not case_sensitive:
            cmd.append("-i")
        if not use_regex:
            cmd.append("-F")
        cmd.append(query)
        cmd.extend(str(r) for r in search_roots)
        try:
            proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True, errors="replace")
            assert proc.stdout is not None
            for line in proc.stdout:
                parts = line.rstrip("\r\n").split(":", 2)
                if len(parts) < 3:
                    continue
                fpath, lineno, snippet = parts
                try:
                    rel = str(Path(fpath).resolve().relative_to(project_dir.resolve())).replace("\\", "/")
                except ValueError:
                    continue
                results.append({
                    "path": rel,
                    "name": Path(rel).name,
                    "line": int(lineno) if lineno.isdigit() else 1,
                    "snippet": snippet.strip()[:220],
                })
                if len(results) >= limit:
                    truncated = True
                    proc.terminate()
                    break
            proc.wait(timeout=3)
            return {"results": results, "truncated": truncated}
        except Exception:
            pass

    # Fallback pure-Python content search
    for root in search_roots:
        for dirpath, _, filenames in os.walk(root):
            for fn in filenames:
                ext = Path(fn).suffix.lower()
                if ext not in TEXT_EXTS:
                    continue
                full = Path(dirpath) / fn
                try:
                    if full.stat().st_size > 2 * 1024 * 1024:
                        continue
                    with full.open("r", encoding="utf-8", errors="replace") as f:
                        for idx, line in enumerate(f, 1):
                            if pattern.search(line):
                                rel = str(full.relative_to(project_dir)).replace("\\", "/")
                                results.append({
                                    "path": rel,
                                    "name": fn,
                                    "line": idx,
                                    "snippet": line.strip()[:220],
                                })
                                if len(results) >= limit:
                                    truncated = True
                                    return {"results": results, "truncated": truncated}
                except OSError:
                    continue
    return {"results": results, "truncated": truncated}


def ensure_dex_patcher() -> tuple:
    """Compile DexPatcher.java once into __pycache__/dexpatcher and return (classes_dir, classpath)."""
    libs_dir = BASE_DIR / "apk" / "libs"
    jars = sorted(str(p) for p in libs_dir.glob("*.jar")) if libs_dir.is_dir() else []
    if not jars:
        raise RuntimeError("Не найдены библиотеки smali/dexlib2 в apk/libs (выполните bash apk/fetch-deps.sh)")
    cp = ":".join(jars)
    src = BASE_DIR / "DexPatcher.java"
    if not src.is_file():
        raise RuntimeError(f"Не найден {src}")
    out_dir = BASE_DIR / "__pycache__" / "dexpatcher"
    out_dir.mkdir(parents=True, exist_ok=True)
    cls = out_dir / "DexPatcher.class"
    if not cls.is_file() or cls.stat().st_mtime < src.stat().st_mtime:
        res = subprocess.run(
            ["javac", "-encoding", "UTF-8", "--release", "11", "-cp", cp, "-d", str(out_dir), str(src)],
            capture_output=True, text=True
        )
        if res.returncode != 0:
            raise RuntimeError("Ошибка компиляции DexPatcher: " + (res.stderr or res.stdout))
    return out_dir, f"{out_dir}:{cp}"


def update_project_meta(project_dir: Path, updater):
    meta_file = project_dir / "project.json"
    if meta_file.is_file():
        try:
            meta = json.loads(meta_file.read_text(encoding="utf-8"))
        except Exception:
            meta = {"id": project_dir.name, "name": project_dir.name}
    else:
        meta = {"id": project_dir.name, "name": project_dir.name}
    updater(meta)
    meta_file.write_text(json.dumps(meta, ensure_ascii=False, indent=2), encoding="utf-8")
    return meta


def run_rebuild_job(job_id: str, project_id: str):
    pdir = PROJECTS_DIR / project_id
    meta_file = pdir / "project.json"
    start_ts = time.time()

    def log(msg: str, progress=None):
        with JOBS_LOCK:
            JOBS[job_id]["logs"].append(msg)
            if len(JOBS[job_id]["logs"]) > 400:
                JOBS[job_id]["logs"] = JOBS[job_id]["logs"][-400:]
            if progress is not None:
                JOBS[job_id]["progress"] = progress

    with JOBS_LOCK:
        JOBS[job_id]["status"] = "running"

    work_dir = pdir / ".rebuild_tmp"
    shutil.rmtree(work_dir, ignore_errors=True)
    work_dir.mkdir(parents=True, exist_ok=True)

    try:
        meta = json.loads(meta_file.read_text(encoding="utf-8")) if meta_file.is_file() else {}
        orig_apk = Path(meta.get("source_path", ""))
        if not orig_apk.is_file():
            raise RuntimeError(f"Исходный APK не найден: {orig_apk}")

        modified = list(dict.fromkeys(meta.get("modified_files", [])))
        # Also include any .smali files under smali/
        smali_root = pdir / "smali"
        if smali_root.is_dir():
            for fp in smali_root.rglob("*.smali"):
                rel = str(fp.relative_to(pdir)).replace("\\", "/")
                if rel not in modified:
                    modified.append(rel)

        log(f"Исходный APK: {orig_apk.name}", 10)
        log(f"Изменённых файлов: {len(modified)}")
        if not modified:
            log("Изменений не обнаружено — переподписываем копию исходного APK.")

        java_files = [pdir / m for m in modified if m.startswith("sources/") and m.endswith(".java") and (pdir / m).is_file()]
        smali_files = [pdir / m for m in modified if m.startswith("smali/") and m.endswith(".smali") and (pdir / m).is_file()]
        asset_files = [m for m in modified if m.startswith("resources/assets/") and (pdir / m).is_file()]
        raw_res_files = [m for m in modified if (m.startswith("resources/lib/") or m.startswith("resources/kotlin/")) and (pdir / m).is_file()]
        xml_res_files = [m for m in modified if (m.startswith("resources/res/") or m == "resources/AndroidManifest.xml") and (pdir / m).is_file()]

        if xml_res_files:
            log(f"Внимание: {len(xml_res_files)} XML/res файлов изменено (без apktool двоичный AXML/resources.arsc не перепаковывается; патчатся код и assets/).")

        _, patcher_cp = ensure_dex_patcher()
        patch_dexes = []

        # 1. Compile modified .smali files (100% reliable)
        if smali_files:
            log(f"Компиляция {len(smali_files)} .smali файлов...", 25)
            smali_stage = work_dir / "smali_stage"
            for sf in smali_files:
                rel = sf.relative_to(smali_root)
                dst = smali_stage / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(sf, dst)
            smali_dex = work_dir / "smali_patch.dex"
            res = subprocess.run(
                ["java", "-Xmx1024m", "-cp", patcher_cp, "DexPatcher", "compile-smali", str(smali_stage), str(smali_dex)],
                capture_output=True, text=True
            )
            if res.returncode != 0:
                raise RuntimeError("Ошибка сборки Smali:\n" + (res.stderr or res.stdout).strip())
            patch_dexes.append(smali_dex)
            log("Smali успешно скомпилирован в DEX ✓", 40)

        # 2. Compile modified .java files via javac + D8
        if java_files:
            log(f"Компиляция {len(java_files)} .java файлов (javac + D8)...", 45)
            android_jar = BASE_DIR / "apk" / "tools" / "android-34.jar"
            r8_jar = BASE_DIR / "apk" / "tools" / "r8.jar"
            if not android_jar.is_file():
                cand = Path("/usr/lib/android-sdk/platforms/android-23/android.jar")
                android_jar = cand if cand.is_file() else android_jar
            if not android_jar.is_file() or not r8_jar.is_file():
                raise RuntimeError("Не найдены apk/tools/android-34.jar или r8.jar — выполните bash apk/fetch-deps.sh")
            cls_out = work_dir / "java_obj"
            cls_out.mkdir(parents=True, exist_ok=True)
            jcmd = [
                "javac", "-encoding", "UTF-8", "--release", "11",
                "-cp", str(android_jar),
                "-sourcepath", str(pdir / "sources"),
                "-d", str(cls_out),
            ] + [str(f) for f in java_files]
            jres = subprocess.run(jcmd, capture_output=True, text=True)
            if jres.returncode != 0:
                err_txt = (jres.stderr or jres.stdout).strip()
                raise RuntimeError(
                    "Не удалось скомпилировать .java (декомпилированный код может зависеть от скрытых/обфусцированных классов).\n"
                    "Совет: откройте нужный класс и нажмите кнопку «Smali» — Smali собирается обратно на 100%.\n\n"
                    + err_txt[:1500]
                )
            java_jar = work_dir / "java_patch.jar"
            subprocess.run(["jar", "cf", str(java_jar), "-C", str(cls_out), "."], check=True)
            d8_out = work_dir / "java_dex"
            d8_out.mkdir(parents=True, exist_ok=True)
            dres = subprocess.run(
                ["java", "-Xmx1536m", "-cp", str(r8_jar), "com.android.tools.r8.D8",
                 "--release", "--min-api", "26", "--lib", str(android_jar),
                 "--output", str(d8_out), str(java_jar)],
                capture_output=True, text=True
            )
            if dres.returncode != 0:
                raise RuntimeError("Ошибка D8:\n" + (dres.stderr or dres.stdout).strip())
            for df in sorted(d8_out.glob("classes*.dex")):
                patch_dexes.append(df)
            log("Java успешно скомпилирован в DEX ✓", 60)

        # 3. Merge DEX patches into APK copy (also strips old META-INF signatures)
        merged_apk = work_dir / "merged.apk"
        log("Патчинг DEX и очистка старой подписи APK...", 70)
        mcmd = ["java", "-Xmx1536m", "-cp", patcher_cp, "DexPatcher", "merge-dex", str(orig_apk), str(merged_apk)] + [str(d) for d in patch_dexes]
        mres = subprocess.run(mcmd, capture_output=True, text=True)
        if mres.returncode != 0:
            raise RuntimeError("Ошибка патчинга DEX:\n" + (mres.stderr or mres.stdout).strip())
        for ln in (mres.stdout or "").splitlines():
            if ln.strip():
                log("  " + ln.strip())

        # 4. Patch modified assets/ or raw files directly into merged_apk
        raw_patches = asset_files + raw_res_files
        if raw_patches:
            log(f"Обновление {len(raw_patches)} файлов в assets/...", 80)
            patched_apk = work_dir / "patched_assets.apk"
            patch_map = {}
            for rel in raw_patches:
                apk_entry = rel[len("resources/"):]
                patch_map[apk_entry] = (pdir / rel).read_bytes()
            with zipfile.ZipFile(merged_apk, "r") as zin, zipfile.ZipFile(patched_apk, "w", zipfile.ZIP_DEFLATED) as zout:
                seen = set()
                for info in zin.infolist():
                    if info.filename in patch_map:
                        zout.writestr(info.filename, patch_map[info.filename])
                        seen.add(info.filename)
                    else:
                        zout.writestr(info, zin.read(info.filename))
                for k, data in patch_map.items():
                    if k not in seen:
                        zout.writestr(k, data)
            merged_apk = patched_apk

        # 5. zipalign
        aligned_apk = work_dir / "aligned.apk"
        if shutil.which("zipalign"):
            log("Выравнивание APK (zipalign)...", 86)
            zres = subprocess.run(["zipalign", "-f", "4", str(merged_apk), str(aligned_apk)], capture_output=True, text=True)
            if zres.returncode != 0:
                raise RuntimeError("Ошибка zipalign: " + (zres.stderr or zres.stdout))
        else:
            shutil.copy2(merged_apk, aligned_apk)

        # 6. Sign APK with apksigner
        keystore = BASE_DIR / "apk" / "debug.keystore"
        if not keystore.is_file():
            keystore.parent.mkdir(parents=True, exist_ok=True)
            subprocess.run([
                "keytool", "-genkeypair", "-keystore", str(keystore),
                "-alias", "androiddebugkey", "-keyalg", "RSA", "-keysize", "2048", "-validity", "10000",
                "-storepass", "android", "-keypass", "android",
                "-dname", "CN=JadxMobile,O=JadxMobile,C=US"
            ], check=True, capture_output=True)

        rebuilt_dir = pdir / "rebuilt"
        rebuilt_dir.mkdir(parents=True, exist_ok=True)
        out_name = f"{project_id}_rebuilt.apk"
        signed_apk = rebuilt_dir / out_name
        log("Подпись APK (apksigner v2/v3)...", 92)
        sres = subprocess.run([
            "apksigner", "sign",
            "--ks", str(keystore),
            "--ks-key-alias", "androiddebugkey",
            "--ks-pass", "pass:android",
            "--key-pass", "pass:android",
            "--out", str(signed_apk),
            str(aligned_apk),
        ], capture_output=True, text=True)
        if sres.returncode != 0:
            raise RuntimeError("Ошибка apksigner:\n" + (sres.stderr or sres.stdout))

        public_path = str(signed_apk)
        dl_dir = Path("/sdcard/Download")
        if dl_dir.is_dir() and os.access(dl_dir, os.W_OK):
            dst_pub = dl_dir / out_name
            shutil.copy2(signed_apk, dst_pub)
            public_path = str(dst_pub)

        elapsed = round(time.time() - start_ts, 2)
        log(f"Готово! Подписанный APK: {public_path}", 100)
        with JOBS_LOCK:
            JOBS[job_id]["status"] = "done"
            JOBS[job_id]["elapsed"] = elapsed
            JOBS[job_id]["rebuilt_path"] = public_path
            JOBS[job_id]["rebuilt_name"] = out_name
            JOBS[job_id]["rebuilt_url"] = f"/api/project/{urllib.parse.quote(project_id)}/rebuilt"
    except Exception as e:
        elapsed = round(time.time() - start_ts, 2)
        log(f"ERROR: {e}")
        with JOBS_LOCK:
            JOBS[job_id]["status"] = "error"
            JOBS[job_id]["elapsed"] = elapsed
            JOBS[job_id]["error"] = str(e)
    finally:
        shutil.rmtree(work_dir, ignore_errors=True)


class JadxHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        try:
            sys.stderr.write(f"[jadx-web] {self.address_string()} - {fmt % args}\n")
            sys.stderr.flush()
        except OSError:
            pass

    def send_json(self, data, status=200):
        body = json.dumps(data, ensure_ascii=False).encode("utf-8")
        try:
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(body)
        except (BrokenPipeError, ConnectionResetError, OSError):
            pass

    def send_bytes(self, data: bytes, content_type: str, status=200, extra_headers=None):
        try:
            self.send_response(status)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(data)))
            if extra_headers:
                for k, v in extra_headers.items():
                    self.send_header(k, v)
            self.end_headers()
            self.wfile.write(data)
        except (BrokenPipeError, ConnectionResetError, OSError):
            pass

    def read_json_body(self) -> dict:
        length = int(self.headers.get("Content-Length", "0"))
        if length <= 0:
            return {}
        raw = self.rfile.read(length)
        return json.loads(raw.decode("utf-8"))

    def do_GET(self):
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path
        qs = urllib.parse.parse_qs(parsed.query)

        if path == "/" or path == "/index.html":
            index_file = STATIC_DIR / "index.html"
            if not index_file.is_file():
                self.send_json({"error": "index.html missing"}, 404)
                return
            self.send_bytes(index_file.read_bytes(), "text/html; charset=utf-8")
            return

        if path == "/api/status":
            self.send_json({
                "jadx_version": get_jadx_version(),
                "jadx_installed": JADX_BIN.exists(),
                "standalone": False,
                "can_rebuild": True,
                "projects_dir": str(PROJECTS_DIR),
                "default_browse": "/sdcard/Download" if Path("/sdcard/Download").exists() else str(Path.home()),
                "home": "/data/data/com.termux/files/home" if Path("/data/data/com.termux/files/home").exists() else str(Path.home()),
                "cpu_count": os.cpu_count() or 4,
            })
            return

        if path == "/api/apps":
            include_sys = qs.get("system", ["0"])[0] == "1"
            self.send_json({"apps": list_installed_apps(include_system=include_sys)})
            return

        if path == "/api/browse":
            raw_dir = qs.get("path", ["/sdcard/Download"])[0]
            target = Path(raw_dir)
            if not target.exists() or not target.is_dir():
                target = Path.home()
            dirs = []
            files = []
            try:
                for entry in target.iterdir():
                    try:
                        if entry.is_dir():
                            dirs.append({
                                "name": entry.name,
                                "path": str(entry),
                                "type": "dir",
                            })
                        elif entry.is_file() and entry.suffix.lower() in ALLOWED_INPUT_EXTS:
                            st = entry.stat()
                            files.append({
                                "name": entry.name,
                                "path": str(entry),
                                "type": "file",
                                "size": st.st_size,
                                "mtime": int(st.st_mtime),
                            })
                    except OSError:
                        continue
            except PermissionError:
                self.send_json({"error": f"Нет доступа к папке: {target}", "path": str(target)}, 403)
                return

            dirs.sort(key=lambda x: x["name"].lower())
            files.sort(key=lambda x: x["mtime"], reverse=True)
            parent = str(target.parent) if target.parent != target else None
            self.send_json({
                "path": str(target),
                "parent": parent,
                "items": dirs + files,
            })
            return

        if path == "/api/projects":
            self.send_json({"projects": list_projects()})
            return

        if path.startswith("/api/jobs/"):
            job_id = path[len("/api/jobs/"):]
            with JOBS_LOCK:
                job = JOBS.get(job_id)
                if not job:
                    self.send_json({"error": "Job not found"}, 404)
                    return
                payload = {k: v for k, v in job.items() if k != "proc"}
            self.send_json(payload)
            return

        m_tree = re.fullmatch(r"/api/project/([^/]+)/tree", path)
        if m_tree:
            pid = urllib.parse.unquote(m_tree.group(1))
            pdir = resolve_inside(PROJECTS_DIR, pid)
            if not pdir.is_dir():
                self.send_json({"error": "Project not found"}, 404)
                return
            rel = qs.get("path", [""])[0]
            collapse = qs.get("collapse", ["1"])[0] != "0"
            try:
                nodes = build_tree_nodes(pdir, rel, collapse_packages=collapse)
            except PermissionError:
                self.send_json({"error": "Invalid path"}, 403)
                return
            self.send_json({"path": rel, "nodes": nodes})
            return

        m_file = re.fullmatch(r"/api/project/([^/]+)/file", path)
        if m_file:
            pid = urllib.parse.unquote(m_file.group(1))
            pdir = resolve_inside(PROJECTS_DIR, pid)
            rel = qs.get("path", [""])[0]
            raw_mode = qs.get("raw", ["0"])[0] == "1"
            try:
                fpath = resolve_inside(pdir, rel)
            except PermissionError:
                self.send_json({"error": "Invalid path"}, 403)
                return
            if not fpath.is_file():
                self.send_json({"error": "File not found"}, 404)
                return

            ext = fpath.suffix.lower()
            if raw_mode:
                mime, _ = mimetypes.guess_type(str(fpath))
                data = fpath.read_bytes()
                self.send_bytes(
                    data,
                    mime or "application/octet-stream",
                    extra_headers={"Content-Disposition": f'inline; filename="{fpath.name}"'},
                )
                return

            size = fpath.stat().st_size
            if ext in IMAGE_EXTS:
                self.send_json({
                    "path": rel,
                    "name": fpath.name,
                    "kind": "image",
                    "size": size,
                    "raw_url": f"/api/project/{urllib.parse.quote(pid)}/file?path={urllib.parse.quote(rel)}&raw=1",
                })
                return

            max_bytes = 2 * 1024 * 1024
            truncated = size > max_bytes
            with fpath.open("rb") as f:
                chunk = f.read(max_bytes)

            # Detect binary file
            if b"\x00" in chunk[:4096]:
                self.send_json({
                    "path": rel,
                    "name": fpath.name,
                    "kind": "binary",
                    "size": size,
                    "raw_url": f"/api/project/{urllib.parse.quote(pid)}/file?path={urllib.parse.quote(rel)}&raw=1",
                })
                return

            text = chunk.decode("utf-8", errors="replace")
            self.send_json({
                "path": rel,
                "name": fpath.name,
                "ext": ext,
                "kind": "text",
                "size": size,
                "truncated": truncated,
                "content": text,
            })
            return

        m_search = re.fullmatch(r"/api/project/([^/]+)/search", path)
        if m_search:
            pid = urllib.parse.unquote(m_search.group(1))
            pdir = resolve_inside(PROJECTS_DIR, pid)
            if not pdir.is_dir():
                self.send_json({"error": "Project not found"}, 404)
                return
            q = qs.get("q", [""])[0]
            mode = qs.get("mode", ["code"])[0]
            use_regex = qs.get("regex", ["0"])[0] == "1"
            case_sensitive = qs.get("case", ["0"])[0] == "1"
            res = search_project(pdir, q, mode=mode, use_regex=use_regex, case_sensitive=case_sensitive)
            self.send_json(res)
            return

        m_rebuilt = re.fullmatch(r"/api/project/([^/]+)/rebuilt", path)
        if m_rebuilt:
            pid = urllib.parse.unquote(m_rebuilt.group(1))
            pdir = resolve_inside(PROJECTS_DIR, pid)
            rebuilt_apk = pdir / "rebuilt" / f"{pid}_rebuilt.apk"
            if not rebuilt_apk.is_file():
                self.send_json({"error": "Собранный APK не найден"}, 404)
                return
            data = rebuilt_apk.read_bytes()
            self.send_bytes(
                data,
                "application/vnd.android.package-archive",
                extra_headers={"Content-Disposition": f'attachment; filename="{rebuilt_apk.name}"'},
            )
            return

        m_export = re.fullmatch(r"/api/project/([^/]+)/export", path)
        if m_export:
            pid = urllib.parse.unquote(m_export.group(1))
            pdir = resolve_inside(PROJECTS_DIR, pid)
            if not pdir.is_dir():
                self.send_json({"error": "Project not found"}, 404)
                return
            zip_tmp = BASE_DIR / f"{pid}.zip"
            with zipfile.ZipFile(zip_tmp, "w", zipfile.ZIP_DEFLATED) as zf:
                for root, _, files in os.walk(pdir):
                    for fn in files:
                        fp = Path(root) / fn
                        zf.write(fp, fp.relative_to(pdir))
            data = zip_tmp.read_bytes()
            zip_tmp.unlink(missing_ok=True)
            self.send_bytes(
                data,
                "application/zip",
                extra_headers={"Content-Disposition": f'attachment; filename="{pid}.zip"'},
            )
            return

        self.send_json({"error": "Not found"}, 404)

    def do_POST(self):
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path
        qs = urllib.parse.parse_qs(parsed.query)

        if path == "/api/upload":
            filename = qs.get("filename", ["uploaded.apk"])[0]
            filename = re.sub(r"[^a-zA-Z0-9._-]+", "_", Path(filename).name)
            if not filename:
                filename = "uploaded.apk"
            length = int(self.headers.get("Content-Length", "0"))
            if length <= 0:
                self.send_json({"error": "Empty upload"}, 400)
                return
            dest = UPLOADS_DIR / f"{int(time.time())}_{filename}"
            remaining = length
            with dest.open("wb") as f:
                while remaining > 0:
                    chunk = self.rfile.read(min(remaining, 1024 * 1024))
                    if not chunk:
                        break
                    f.write(chunk)
                    remaining -= len(chunk)
            self.send_json({"path": str(dest), "name": filename, "size": dest.stat().st_size})
            return

        if path == "/api/decompile":
            try:
                body = self.read_json_body()
            except Exception as e:
                self.send_json({"error": f"Invalid JSON: {e}"}, 400)
                return

            raw_path = body.get("path", "")
            input_path = Path(raw_path)
            if not raw_path or not input_path.is_file():
                self.send_json({"error": f"Файл не найден: {raw_path}"}, 404)
                return
            if not JADX_BIN.exists():
                self.send_json({"error": "JADX CLI не установлен"}, 500)
                return

            display_name = str(body.get("display_name") or "").strip() or input_path.name
            project_id = safe_slug(display_name)
            job_id = uuid.uuid4().hex[:12]
            options = {
                "threads": int(body.get("threads", min(4, os.cpu_count() or 4))),
                "max_mem_mb": int(body.get("max_mem_mb", 2048)),
                "deobf": bool(body.get("deobf", False)),
                "no_res": bool(body.get("no_res", False)),
                "show_bad_code": bool(body.get("show_bad_code", True)),
                "display_name": display_name,
            }

            with JOBS_LOCK:
                JOBS[job_id] = {
                    "id": job_id,
                    "project_id": project_id,
                    "input_name": display_name,
                    "status": "queued",
                    "progress": 0,
                    "logs": [f"Запуск JADX для {display_name}..."],
                    "cancelled": False,
                }

            t = threading.Thread(
                target=run_decompile_job,
                args=(job_id, input_path, project_id, options),
                daemon=True,
            )
            t.start()
            self.send_json({"job_id": job_id, "project_id": project_id})
            return

        m_smali = re.fullmatch(r"/api/project/([^/]+)/smali", path)
        if m_smali:
            pid = urllib.parse.unquote(m_smali.group(1))
            pdir = resolve_inside(PROJECTS_DIR, pid)
            if not pdir.is_dir():
                self.send_json({"error": "Project not found"}, 404)
                return
            try:
                body = self.read_json_body()
                java_rel = str(body.get("java_path", "")).strip()
                if not java_rel.startswith("sources/") or not java_rel.endswith(".java"):
                    self.send_json({"error": "Выберите .java файл из sources/"}, 400)
                    return
                meta = json.loads((pdir / "project.json").read_text(encoding="utf-8"))
                orig_apk = Path(meta.get("source_path", ""))
                if not orig_apk.is_file():
                    self.send_json({"error": f"Исходный APK не найден: {orig_apk}"}, 404)
                    return
                cls_rel = java_rel[len("sources/"):-len(".java")]
                descriptor = f"L{cls_rel};"
                smali_out = pdir / "smali"
                _, cp = ensure_dex_patcher()
                res = subprocess.run(
                    ["java", "-Xmx1024m", "-cp", cp, "DexPatcher", "extract-smali", str(orig_apk), descriptor, str(smali_out)],
                    capture_output=True, text=True
                )
                if res.returncode != 0:
                    self.send_json({"error": (res.stderr or res.stdout).strip() or "Не удалось извлечь Smali"}, 500)
                    return
                target_smali = f"smali/{cls_rel}.smali"
                self.send_json({"smali_path": target_smali, "ok": True})
            except Exception as e:
                self.send_json({"error": str(e)}, 500)
            return

        m_rebuild = re.fullmatch(r"/api/project/([^/]+)/rebuild", path)
        if m_rebuild:
            pid = urllib.parse.unquote(m_rebuild.group(1))
            pdir = resolve_inside(PROJECTS_DIR, pid)
            if not pdir.is_dir():
                self.send_json({"error": "Project not found"}, 404)
                return
            job_id = uuid.uuid4().hex[:12]
            with JOBS_LOCK:
                JOBS[job_id] = {
                    "id": job_id,
                    "project_id": pid,
                    "input_name": f"{pid}_rebuilt.apk",
                    "status": "queued",
                    "progress": 5,
                    "logs": ["Запуск пересборки APK..."],
                    "cancelled": False,
                }
            t = threading.Thread(target=run_rebuild_job, args=(job_id, pid), daemon=True)
            t.start()
            self.send_json({"job_id": job_id, "project_id": pid})
            return

        m_cancel = re.fullmatch(r"/api/jobs/([^/]+)/cancel", path)
        if m_cancel:
            job_id = m_cancel.group(1)
            with JOBS_LOCK:
                job = JOBS.get(job_id)
                if not job:
                    self.send_json({"error": "Job not found"}, 404)
                    return
                job["cancelled"] = True
                proc = job.get("proc")
            if proc and proc.poll() is None:
                proc.terminate()
            self.send_json({"ok": True})
            return

        self.send_json({"error": "Not found"}, 404)

    def do_PUT(self):
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path
        qs = urllib.parse.parse_qs(parsed.query)

        m_file = re.fullmatch(r"/api/project/([^/]+)/file", path)
        if m_file:
            pid = urllib.parse.unquote(m_file.group(1))
            pdir = resolve_inside(PROJECTS_DIR, pid)
            rel = qs.get("path", [""])[0]
            try:
                fpath = resolve_inside(pdir, rel)
            except PermissionError:
                self.send_json({"error": "Invalid path"}, 403)
                return
            try:
                body = self.read_json_body()
                content = body.get("content")
                if content is None:
                    self.send_json({"error": "Missing content"}, 400)
                    return
                fpath.parent.mkdir(parents=True, exist_ok=True)
                fpath.write_text(str(content), encoding="utf-8")

                def add_mod(meta):
                    mods = list(meta.get("modified_files", []))
                    if rel not in mods:
                        mods.append(rel)
                    meta["modified_files"] = mods

                meta = update_project_meta(pdir, add_mod)
                self.send_json({
                    "ok": True,
                    "path": rel,
                    "size": fpath.stat().st_size,
                    "modified_files": meta.get("modified_files", []),
                })
            except Exception as e:
                self.send_json({"error": str(e)}, 500)
            return

        self.send_json({"error": "Not found"}, 404)

    def do_DELETE(self):
        parsed = urllib.parse.urlparse(self.path)
        m_del = re.fullmatch(r"/api/project/([^/]+)", parsed.path)
        if m_del:
            pid = urllib.parse.unquote(m_del.group(1))
            try:
                pdir = resolve_inside(PROJECTS_DIR, pid)
            except PermissionError:
                self.send_json({"error": "Invalid path"}, 403)
                return
            if pdir.is_dir():
                shutil.rmtree(pdir, ignore_errors=True)
                self.send_json({"ok": True})
                return
            self.send_json({"error": "Project not found"}, 404)
            return
        self.send_json({"error": "Not found"}, 404)


def main():
    parser = argparse.ArgumentParser(description="JADX Mobile Web GUI")
    parser.add_argument("--host", default="127.0.0.1", help="Bind host (default 127.0.0.1)")
    parser.add_argument("--port", type=int, default=int(os.environ.get("JADX_PORT", "8765")), help="Port (default 8765)")
    args = parser.parse_args()

    server = ThreadingHTTPServer((args.host, args.port), JadxHandler)
    try:
        print(f"JADX Mobile Web GUI запущен: http://{args.host}:{args.port}", flush=True)
        print(f"JADX CLI: {JADX_BIN} ({get_jadx_version()})", flush=True)
    except OSError:
        pass
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        try:
            print("\nОстановка сервера...")
        except OSError:
            pass
        server.server_close()


if __name__ == "__main__":
    main()
