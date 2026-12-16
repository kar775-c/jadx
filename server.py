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


def get_jadx_version() -> str:
    if not JADX_BIN.exists():
        return "not installed"
    try:
        res = subprocess.run([str(JADX_BIN), "--version"], capture_output=True, text=True, timeout=10)
        return (res.stdout or res.stderr).strip() or "unknown"
    except Exception as e:
        return f"error: {e}"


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
        cmd.append("--deobf")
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
                "name": input_path.name,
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
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def send_bytes(self, data: bytes, content_type: str, status=200, extra_headers=None):
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(data)))
        if extra_headers:
            for k, v in extra_headers.items():
                self.send_header(k, v)
        self.end_headers()
        self.wfile.write(data)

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
                "projects_dir": str(PROJECTS_DIR),
                "default_browse": "/sdcard/Download" if Path("/sdcard/Download").exists() else str(Path.home()),
                "home": "/data/data/com.termux/files/home" if Path("/data/data/com.termux/files/home").exists() else str(Path.home()),
                "cpu_count": os.cpu_count() or 4,
            })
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

            project_id = safe_slug(input_path.name)
            job_id = uuid.uuid4().hex[:12]
            options = {
                "threads": int(body.get("threads", min(4, os.cpu_count() or 4))),
                "max_mem_mb": int(body.get("max_mem_mb", 2048)),
                "deobf": bool(body.get("deobf", False)),
                "no_res": bool(body.get("no_res", False)),
                "show_bad_code": bool(body.get("show_bad_code", True)),
            }

            with JOBS_LOCK:
                JOBS[job_id] = {
                    "id": job_id,
                    "project_id": project_id,
                    "input_name": input_path.name,
                    "status": "queued",
                    "progress": 0,
                    "logs": [f"Запуск JADX для {input_path.name}..."],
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
