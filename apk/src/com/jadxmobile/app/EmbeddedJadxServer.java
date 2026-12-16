package com.jadxmobile.app;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Environment;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

public class EmbeddedJadxServer {

    private static final Set<String> ALLOWED_INPUT_EXTS = new HashSet<>(Arrays.asList(
            ".apk", ".dex", ".jar", ".class", ".smali", ".zip", ".aar", ".arsc", ".aab", ".xapk", ".apkm"
    ));
    private static final Set<String> IMAGE_EXTS = new HashSet<>(Arrays.asList(
            ".png", ".jpg", ".jpeg", ".gif", ".webp", ".svg", ".ico", ".bmp"
    ));
    private static final Set<String> TEXT_EXTS = new HashSet<>(Arrays.asList(
            ".java", ".kt", ".xml", ".json", ".txt", ".smali", ".properties",
            ".gradle", ".yml", ".yaml", ".md", ".html", ".css", ".js", ".c", ".cpp", ".h",
            ".mf", ".pro", ".cfg", ".conf", ".ini", ".sh", ".sql", ".csv", ".aidl", ".proto"
    ));

    private static final Pattern RE_TREE = Pattern.compile("^/api/project/([^/]+)/tree$");
    private static final Pattern RE_FILE = Pattern.compile("^/api/project/([^/]+)/file$");
    private static final Pattern RE_SEARCH = Pattern.compile("^/api/project/([^/]+)/search$");
    private static final Pattern RE_EXPORT = Pattern.compile("^/api/project/([^/]+)/export$");
    private static final Pattern RE_PROJECT = Pattern.compile("^/api/project/([^/]+)$");
    private static final Pattern RE_REBUILD = Pattern.compile("^/api/project/([^/]+)/rebuild$");
    private static final Pattern RE_CANCEL = Pattern.compile("^/api/jobs/([^/]+)/cancel$");

    private final Context appContext;
    private final File wwwDir;
    private final File projectsDir;
    private final File uploadsDir;

    private volatile ServerSocket serverSocket;
    private volatile int boundPort = -1;
    private volatile boolean running = false;
    private Thread acceptThread;
    private final ExecutorService httpPool = Executors.newCachedThreadPool();
    private final ExecutorService decompilePool = Executors.newSingleThreadExecutor();
    private final ConcurrentHashMap<String, JobState> jobs = new ConcurrentHashMap<>();

    private static class JobState {
        final String id;
        final String projectId;
        final String inputName;
        volatile String status = "queued";
        volatile int progress = 0;
        volatile double elapsed = 0.0;
        volatile String error = null;
        volatile JSONObject projectMeta = null;
        final JadxEngine.RunHandle handle = new JadxEngine.RunHandle();
        final List<String> logs = new ArrayList<>();

        JobState(String id, String projectId, String inputName) {
            this.id = id;
            this.projectId = projectId;
            this.inputName = inputName;
            this.logs.add("Запуск JADX для " + inputName + "...");
        }

        synchronized void addLog(String line) {
            logs.add(line);
            if (logs.size() > 350) {
                logs.remove(0);
            }
        }

        synchronized JSONObject toJson() throws Exception {
            JSONObject obj = new JSONObject();
            obj.put("id", id);
            obj.put("project_id", projectId);
            obj.put("input_name", inputName);
            obj.put("status", status);
            obj.put("progress", progress);
            obj.put("elapsed", elapsed);
            obj.put("cancelled", handle.isCancelled());
            if (error != null) {
                obj.put("error", error);
            }
            if (projectMeta != null) {
                obj.put("project", projectMeta);
            }
            JSONArray arr = new JSONArray();
            for (String l : logs) {
                arr.put(l);
            }
            obj.put("logs", arr);
            return obj;
        }
    }

    public EmbeddedJadxServer(Context ctx) {
        this.appContext = ctx.getApplicationContext();
        File root = appContext.getFilesDir();
        this.wwwDir = new File(root, "www");
        this.projectsDir = new File(root, "projects");
        this.uploadsDir = new File(root, "uploads");
        this.wwwDir.mkdirs();
        this.projectsDir.mkdirs();
        this.uploadsDir.mkdirs();
    }

    public int getPort() {
        return boundPort;
    }

    public boolean isRunning() {
        return running && serverSocket != null && !serverSocket.isClosed();
    }

    public File getProjectsDir() {
        return projectsDir;
    }

    public synchronized int start(int preferredPort) throws IOException {
        if (isRunning()) {
            return boundPort;
        }
        IOException lastErr = null;
        for (int p = preferredPort; p <= preferredPort + 20; p++) {
            try {
                ServerSocket ss = new ServerSocket(p, 50, InetAddress.getByName("127.0.0.1"));
                ss.setReuseAddress(true);
                this.serverSocket = ss;
                this.boundPort = p;
                this.running = true;
                this.acceptThread = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        acceptLoop();
                    }
                }, "JadxHttpAccept");
                this.acceptThread.setDaemon(true);
                this.acceptThread.start();
                return p;
            } catch (IOException e) {
                lastErr = e;
            }
        }
        throw lastErr != null ? lastErr : new IOException("Unable to bind local port");
    }

    public synchronized void stop() {
        running = false;
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {
            }
            serverSocket = null;
        }
        boundPort = -1;
    }

    private void acceptLoop() {
        while (running) {
            try {
                final Socket client = serverSocket.accept();
                client.setSoTimeout(30000);
                httpPool.execute(new Runnable() {
                    @Override
                    public void run() {
                        handleClient(client);
                    }
                });
            } catch (IOException e) {
                if (!running) break;
            }
        }
    }

    private void handleClient(Socket socket) {
        try (Socket s = socket) {
            BufferedInputStream in = new BufferedInputStream(s.getInputStream(), 16384);
            OutputStream out = new BufferedOutputStream(s.getOutputStream(), 16384);

            String requestLine = readLineCRLF(in);
            if (requestLine == null || requestLine.isEmpty()) {
                return;
            }
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) {
                sendJson(out, 400, errorJson("Bad Request"));
                return;
            }
            String method = parts[0].toUpperCase(Locale.US);
            String rawTarget = parts[1];

            Map<String, String> headers = new HashMap<>();
            String hLine;
            while ((hLine = readLineCRLF(in)) != null && !hLine.isEmpty()) {
                int idx = hLine.indexOf(':');
                if (idx > 0) {
                    headers.put(hLine.substring(0, idx).trim().toLowerCase(Locale.US),
                            hLine.substring(idx + 1).trim());
                }
            }

            String path = rawTarget;
            String query = "";
            int qIdx = rawTarget.indexOf('?');
            if (qIdx >= 0) {
                path = rawTarget.substring(0, qIdx);
                query = rawTarget.substring(qIdx + 1);
            }
            Map<String, String> qs = parseQuery(query);

            try {
                if ("GET".equals(method)) {
                    handleGet(path, qs, out);
                } else if ("POST".equals(method)) {
                    handlePost(path, qs, headers, in, out);
                } else if ("PUT".equals(method)) {
                    handlePut(path, qs, headers, in, out);
                } else if ("DELETE".equals(method)) {
                    handleDelete(path, out);
                } else if ("OPTIONS".equals(method)) {
                    sendBytes(out, 204, "text/plain", new byte[0], null);
                } else {
                    sendJson(out, 405, errorJson("Method not allowed"));
                }
            } catch (SecurityException se) {
                sendJson(out, 403, errorJson(se.getMessage() != null ? se.getMessage() : "Forbidden"));
            } catch (Throwable t) {
                sendJson(out, 500, errorJson(t.getClass().getSimpleName() + ": " + t.getMessage()));
            }
            out.flush();
        } catch (IOException ignored) {
        }
    }

    private void handleGet(String path, Map<String, String> qs, OutputStream out) throws Exception {
        if ("/".equals(path) || "/index.html".equals(path)) {
            byte[] htmlBytes = loadIndexHtml();
            if (htmlBytes == null) {
                sendJson(out, 404, errorJson("index.html missing"));
                return;
            }
            sendBytes(out, 200, "text/html; charset=utf-8", htmlBytes, null);
            return;
        }

        if ("/api/status".equals(path)) {
            JSONObject obj = new JSONObject();
            obj.put("jadx_version", JadxEngine.getVersion());
            obj.put("jadx_installed", true);
            obj.put("standalone", true);
            obj.put("can_rebuild", false);
            obj.put("projects_dir", projectsDir.getAbsolutePath());
            File dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            obj.put("default_browse", (dl != null && dl.exists()) ? dl.getAbsolutePath() : appContext.getFilesDir().getAbsolutePath());
            obj.put("home", appContext.getFilesDir().getAbsolutePath());
            obj.put("cpu_count", Runtime.getRuntime().availableProcessors());
            obj.put("max_heap_mb", Runtime.getRuntime().maxMemory() / (1024 * 1024));
            sendJson(out, 200, obj);
            return;
        }

        if ("/api/apps".equals(path)) {
            boolean includeSys = "1".equals(qs.get("system"));
            PackageManager pm = appContext.getPackageManager();
            List<ApplicationInfo> apps = pm.getInstalledApplications(0);
            List<JSONObject> items = new ArrayList<>();
            for (ApplicationInfo ai : apps) {
                boolean isSys = (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
                if (isSys && !includeSys) continue;
                if (ai.sourceDir == null) continue;
                File apk = new File(ai.sourceDir);
                if (!apk.isFile() || !apk.canRead()) continue;
                CharSequence labelCs = pm.getApplicationLabel(ai);
                String label = labelCs != null ? labelCs.toString() : ai.packageName;
                JSONObject it = new JSONObject();
                it.put("label", label);
                it.put("package", ai.packageName);
                it.put("apk_path", ai.sourceDir);
                it.put("size", apk.length());
                it.put("system", isSys);
                items.add(it);
            }
            Collections.sort(items, new Comparator<JSONObject>() {
                @Override
                public int compare(JSONObject a, JSONObject b) {
                    return a.optString("label").compareToIgnoreCase(b.optString("label"));
                }
            });
            JSONArray arr = new JSONArray();
            for (JSONObject it : items) arr.put(it);
            JSONObject resp = new JSONObject();
            resp.put("apps", arr);
            sendJson(out, 200, resp);
            return;
        }

        if ("/api/browse".equals(path)) {
            String rawDir = qs.containsKey("path") ? qs.get("path") : "/sdcard/Download";
            File target = new File(rawDir);
            if (!target.exists() || !target.isDirectory()) {
                target = appContext.getFilesDir();
            }
            File[] entries = target.listFiles();
            if (entries == null) {
                JSONObject err = errorJson("Нет доступа к папке: " + target.getAbsolutePath());
                err.put("path", target.getAbsolutePath());
                sendJson(out, 403, err);
                return;
            }
            List<JSONObject> dirs = new ArrayList<>();
            List<JSONObject> files = new ArrayList<>();
            for (File f : entries) {
                if (f.isDirectory()) {
                    JSONObject d = new JSONObject();
                    d.put("name", f.getName());
                    d.put("path", f.getAbsolutePath());
                    d.put("type", "dir");
                    dirs.add(d);
                } else if (f.isFile() && ALLOWED_INPUT_EXTS.contains(getExt(f.getName()))) {
                    JSONObject fl = new JSONObject();
                    fl.put("name", f.getName());
                    fl.put("path", f.getAbsolutePath());
                    fl.put("type", "file");
                    fl.put("size", f.length());
                    fl.put("mtime", f.lastModified() / 1000L);
                    files.add(fl);
                }
            }
            Collections.sort(dirs, new Comparator<JSONObject>() {
                @Override
                public int compare(JSONObject a, JSONObject b) {
                    return a.optString("name").compareToIgnoreCase(b.optString("name"));
                }
            });
            Collections.sort(files, new Comparator<JSONObject>() {
                @Override
                public int compare(JSONObject a, JSONObject b) {
                    return Long.compare(b.optLong("mtime"), a.optLong("mtime"));
                }
            });
            JSONArray combined = new JSONArray();
            for (JSONObject d : dirs) combined.put(d);
            for (JSONObject f : files) combined.put(f);

            JSONObject resp = new JSONObject();
            resp.put("path", target.getAbsolutePath());
            File parent = target.getParentFile();
            resp.put("parent", parent != null ? parent.getAbsolutePath() : JSONObject.NULL);
            resp.put("items", combined);
            sendJson(out, 200, resp);
            return;
        }

        if ("/api/projects".equals(path)) {
            JSONObject resp = new JSONObject();
            resp.put("projects", listProjects());
            sendJson(out, 200, resp);
            return;
        }

        if (path.startsWith("/api/jobs/")) {
            String jobId = path.substring("/api/jobs/".length());
            JobState job = jobs.get(jobId);
            if (job == null) {
                sendJson(out, 404, errorJson("Job not found"));
                return;
            }
            sendJson(out, 200, job.toJson());
            return;
        }

        Matcher mTree = RE_TREE.matcher(path);
        if (mTree.matches()) {
            String pid = urlDecode(mTree.group(1));
            File pdir = resolveInside(projectsDir, pid);
            if (!pdir.isDirectory()) {
                sendJson(out, 404, errorJson("Project not found"));
                return;
            }
            String rel = qs.containsKey("path") ? qs.get("path") : "";
            boolean collapse = !"0".equals(qs.get("collapse"));
            JSONObject resp = new JSONObject();
            resp.put("path", rel);
            resp.put("nodes", buildTreeNodes(pdir, rel, collapse));
            sendJson(out, 200, resp);
            return;
        }

        Matcher mFile = RE_FILE.matcher(path);
        if (mFile.matches()) {
            String pid = urlDecode(mFile.group(1));
            File pdir = resolveInside(projectsDir, pid);
            String rel = qs.containsKey("path") ? qs.get("path") : "";
            boolean raw = "1".equals(qs.get("raw"));
            File fpath = resolveInside(pdir, rel);
            if (!fpath.isFile()) {
                sendJson(out, 404, errorJson("File not found"));
                return;
            }
            String ext = getExt(fpath.getName());
            if (raw) {
                Map<String, String> extra = new HashMap<>();
                extra.put("Content-Disposition", "inline; filename=\"" + fpath.getName().replace("\"", "_") + "\"");
                sendFileStream(out, 200, guessMime(ext), fpath, extra);
                return;
            }
            long size = fpath.length();
            String rawUrl = "/api/project/" + urlEncode(pid) + "/file?path=" + urlEncode(rel) + "&raw=1";
            if (IMAGE_EXTS.contains(ext)) {
                JSONObject resp = new JSONObject();
                resp.put("path", rel);
                resp.put("name", fpath.getName());
                resp.put("kind", "image");
                resp.put("size", size);
                resp.put("raw_url", rawUrl);
                sendJson(out, 200, resp);
                return;
            }
            int maxBytes = 2 * 1024 * 1024;
            boolean truncated = size > maxBytes;
            byte[] chunk = readFileHead(fpath, maxBytes);
            int checkLen = Math.min(chunk.length, 4096);
            boolean isBinary = false;
            for (int i = 0; i < checkLen; i++) {
                if (chunk[i] == 0) {
                    isBinary = true;
                    break;
                }
            }
            if (isBinary) {
                JSONObject resp = new JSONObject();
                resp.put("path", rel);
                resp.put("name", fpath.getName());
                resp.put("kind", "binary");
                resp.put("size", size);
                resp.put("raw_url", rawUrl);
                sendJson(out, 200, resp);
                return;
            }
            JSONObject resp = new JSONObject();
            resp.put("path", rel);
            resp.put("name", fpath.getName());
            resp.put("ext", ext);
            resp.put("kind", "text");
            resp.put("size", size);
            resp.put("truncated", truncated);
            resp.put("content", new String(chunk, StandardCharsets.UTF_8));
            sendJson(out, 200, resp);
            return;
        }

        Matcher mSearch = RE_SEARCH.matcher(path);
        if (mSearch.matches()) {
            String pid = urlDecode(mSearch.group(1));
            File pdir = resolveInside(projectsDir, pid);
            if (!pdir.isDirectory()) {
                sendJson(out, 404, errorJson("Project not found"));
                return;
            }
            String q = qs.containsKey("q") ? qs.get("q") : "";
            String mode = qs.containsKey("mode") ? qs.get("mode") : "code";
            boolean useRegex = "1".equals(qs.get("regex"));
            boolean caseSensitive = "1".equals(qs.get("case"));
            sendJson(out, 200, searchProject(pdir, q, mode, useRegex, caseSensitive, 150));
            return;
        }

        Matcher mExport = RE_EXPORT.matcher(path);
        if (mExport.matches()) {
            String pid = urlDecode(mExport.group(1));
            File pdir = resolveInside(projectsDir, pid);
            if (!pdir.isDirectory()) {
                sendJson(out, 404, errorJson("Project not found"));
                return;
            }
            File zipTmp = new File(appContext.getCacheDir(), pid + ".zip");
            zipDirectory(pdir, zipTmp);
            try {
                Map<String, String> extra = new HashMap<>();
                extra.put("Content-Disposition", "attachment; filename=\"" + pid + ".zip\"");
                sendFileStream(out, 200, "application/zip", zipTmp, extra);
            } finally {
                zipTmp.delete();
            }
            return;
        }

        sendJson(out, 404, errorJson("Not found"));
    }

    private void handlePost(String path, Map<String, String> qs, Map<String, String> headers,
                            InputStream in, OutputStream out) throws Exception {
        if ("/api/upload".equals(path)) {
            String rawName = qs.containsKey("filename") ? qs.get("filename") : "uploaded.apk";
            String baseName = new File(rawName).getName().replaceAll("[^a-zA-Z0-9._-]+", "_");
            if (baseName.isEmpty()) baseName = "uploaded.apk";

            File dest = new File(uploadsDir, (System.currentTimeMillis() / 1000L) + "_" + baseName);
            String te = headers.get("transfer-encoding");
            if (te != null && te.toLowerCase(Locale.US).contains("chunked")) {
                copyChunkedToFile(in, dest);
            } else {
                long length = parseLong(headers.get("content-length"), -1L);
                if (length <= 0) {
                    sendJson(out, 400, errorJson("Empty upload"));
                    return;
                }
                copyExactToFile(in, dest, length);
            }
            JSONObject resp = new JSONObject();
            resp.put("path", dest.getAbsolutePath());
            resp.put("name", baseName);
            resp.put("size", dest.length());
            sendJson(out, 200, resp);
            return;
        }

        if ("/api/decompile".equals(path)) {
            byte[] bodyBytes = readRequestBody(in, headers);
            JSONObject body = new JSONObject(new String(bodyBytes, StandardCharsets.UTF_8));
            String rawPath = body.optString("path", "");
            final File inputFile = new File(rawPath);
            if (rawPath.isEmpty() || !inputFile.isFile()) {
                sendJson(out, 404, errorJson("Файл не найден: " + rawPath));
                return;
            }
            String displayName = body.optString("display_name", "");
            final String effectiveName = !displayName.isEmpty() ? displayName : inputFile.getName();
            final String projectId = safeSlug(effectiveName);
            final String jobId = UUID.randomUUID().toString().replace("-", "").substring(0, 12);

            final JadxEngine.Options opts = new JadxEngine.Options();
            opts.threads = body.optInt("threads", 2);
            opts.deobf = body.optBoolean("deobf", false);
            opts.noRes = body.optBoolean("no_res", false);
            opts.showBadCode = body.optBoolean("show_bad_code", true);

            final JobState job = new JobState(jobId, projectId, effectiveName);
            jobs.put(jobId, job);

            decompilePool.execute(new Runnable() {
                @Override
                public void run() {
                    runDecompileJob(job, inputFile, effectiveName, opts);
                }
            });

            JSONObject resp = new JSONObject();
            resp.put("job_id", jobId);
            resp.put("project_id", projectId);
            sendJson(out, 200, resp);
            return;
        }

        Matcher mRebuild = RE_REBUILD.matcher(path);
        if (mRebuild.matches()) {
            sendJson(out, 400, errorJson("Сборка и подпись APK (javac + D8 + smali + apksigner) работает в режиме Termux. Нажмите ⚙ вверху экрана и выберите «Termux / OpenJDK»."));
            return;
        }

        Matcher mCancel = RE_CANCEL.matcher(path);
        if (mCancel.matches()) {
            String jobId = mCancel.group(1);
            JobState job = jobs.get(jobId);
            if (job == null) {
                sendJson(out, 404, errorJson("Job not found"));
                return;
            }
            job.handle.cancel();
            JSONObject resp = new JSONObject();
            resp.put("ok", true);
            sendJson(out, 200, resp);
            return;
        }

        sendJson(out, 404, errorJson("Not found"));
    }

    private void handlePut(String path, Map<String, String> qs, Map<String, String> headers,
                           InputStream in, OutputStream out) throws Exception {
        Matcher mFile = RE_FILE.matcher(path);
        if (mFile.matches()) {
            String pid = urlDecode(mFile.group(1));
            File pdir = resolveInside(projectsDir, pid);
            String rel = qs.containsKey("path") ? qs.get("path") : "";
            File fpath = resolveInside(pdir, rel);
            byte[] bodyBytes = readRequestBody(in, headers);
            JSONObject body = new JSONObject(new String(bodyBytes, StandardCharsets.UTF_8));
            if (!body.has("content")) {
                sendJson(out, 400, errorJson("Missing content"));
                return;
            }
            String content = body.getString("content");
            File parent = fpath.getParentFile();
            if (parent != null) parent.mkdirs();
            writeString(fpath, content);

            // Track modified file in project.json
            File metaFile = new File(pdir, "project.json");
            JSONObject meta = new JSONObject();
            if (metaFile.isFile()) {
                try {
                    meta = new JSONObject(new String(readFileHead(metaFile, 256 * 1024), StandardCharsets.UTF_8));
                } catch (Exception ignored) {
                }
            }
            JSONArray mods = meta.optJSONArray("modified_files");
            if (mods == null) mods = new JSONArray();
            boolean exists = false;
            for (int i = 0; i < mods.length(); i++) {
                if (rel.equals(mods.optString(i))) {
                    exists = true;
                    break;
                }
            }
            if (!exists) mods.put(rel);
            meta.put("modified_files", mods);
            writeString(metaFile, meta.toString(2));

            JSONObject resp = new JSONObject();
            resp.put("ok", true);
            resp.put("path", rel);
            resp.put("size", fpath.length());
            resp.put("modified_files", mods);
            sendJson(out, 200, resp);
            return;
        }
        sendJson(out, 404, errorJson("Not found"));
    }

    private void handleDelete(String path, OutputStream out) throws Exception {
        Matcher mProj = RE_PROJECT.matcher(path);
        if (mProj.matches()) {
            String pid = urlDecode(mProj.group(1));
            File pdir = resolveInside(projectsDir, pid);
            if (pdir.isDirectory()) {
                deleteRecursive(pdir);
                JSONObject resp = new JSONObject();
                resp.put("ok", true);
                sendJson(out, 200, resp);
                return;
            }
            sendJson(out, 404, errorJson("Project not found"));
            return;
        }
        sendJson(out, 404, errorJson("Not found"));
    }

    private void runDecompileJob(final JobState job, File inputFile, String displayName, JadxEngine.Options opts) {
        File outDir = new File(projectsDir, job.projectId);
        outDir.mkdirs();
        job.status = "running";
        job.handle.setWorkerThread(Thread.currentThread());
        long t0 = System.currentTimeMillis();

        JadxEngine.Result r = JadxEngine.decompile(appContext, inputFile, outDir, opts, job.handle, new JadxEngine.Callback() {
            @Override
            public void onLog(String line) {
                job.addLog(line);
            }

            @Override
            public void onProgress(int percent) {
                job.progress = percent;
            }
        });

        double elapsed = Math.round((System.currentTimeMillis() - t0) / 10.0) / 100.0;
        job.elapsed = elapsed;

        if (r.cancelled || job.handle.isCancelled()) {
            deleteRecursive(outDir);
            job.status = "cancelled";
            return;
        }

        try {
            JSONObject stats = getDirStats(outDir);
            int totalOut = stats.optInt("source_files") + stats.optInt("resource_files");
            if (r.success || totalOut > 0) {
                JSONObject meta = new JSONObject();
                meta.put("id", job.projectId);
                meta.put("name", displayName);
                meta.put("source_path", inputFile.getAbsolutePath());
                meta.put("created_at", System.currentTimeMillis() / 1000L);
                meta.put("elapsed_sec", elapsed);
                meta.put("errors_count", r.errorsCount);
                meta.put("warns_count", r.warnsCount);
                meta.put("source_files", stats.optInt("source_files"));
                meta.put("resource_files", stats.optInt("resource_files"));
                meta.put("size_bytes", stats.optLong("size_bytes"));
                Object manifest = stats.opt("manifest_path");
                meta.put("manifest_path", manifest != null ? manifest : JSONObject.NULL);

                writeString(new File(outDir, "project.json"), meta.toString(2));
                job.projectMeta = meta;
                job.progress = 100;
                job.status = "done";
            } else {
                deleteRecursive(outDir);
                job.error = r.errorMessage != null ? r.errorMessage : "Декомпиляция не создала выходных файлов";
                job.status = "error";
            }
        } catch (Exception e) {
            job.error = e.getMessage();
            job.status = "error";
        }
    }

    public File exportProjectToFile(String projectId, File destZip) throws IOException {
        File pdir = resolveInside(projectsDir, projectId);
        if (!pdir.isDirectory()) {
            throw new IOException("Проект не найден");
        }
        zipDirectory(pdir, destZip);
        return destZip;
    }

    private JSONArray listProjects() {
        JSONArray arr = new JSONArray();
        File[] dirs = projectsDir.listFiles();
        if (dirs == null) return arr;
        Arrays.sort(dirs, new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                return Long.compare(b.lastModified(), a.lastModified());
            }
        });
        for (File d : dirs) {
            if (!d.isDirectory()) continue;
            File metaFile = new File(d, "project.json");
            JSONObject meta = null;
            if (metaFile.isFile()) {
                try {
                    meta = new JSONObject(new String(readFileHead(metaFile, 256 * 1024), StandardCharsets.UTF_8));
                } catch (Exception ignored) {
                }
            }
            if (meta == null) {
                meta = new JSONObject();
                try {
                    meta.put("name", d.getName());
                    meta.put("created_at", d.lastModified() / 1000L);
                } catch (Exception ignored) {
                }
            }
            try {
                meta.put("id", d.getName());
            } catch (Exception ignored) {
            }
            arr.put(meta);
        }
        return arr;
    }

    private JSONArray buildTreeNodes(File projectDir, String relPath, boolean collapsePackages) throws Exception {
        File target = resolveInside(projectDir, relPath);
        JSONArray arr = new JSONArray();
        if (!target.isDirectory()) return arr;
        File[] children = target.listFiles();
        if (children == null) return arr;

        String rootCanon = projectDir.getCanonicalPath();
        boolean isRoot = target.getCanonicalPath().equals(rootCanon);
        boolean isInSources = "sources".equals(relPath) || relPath.startsWith("sources/");

        List<JSONObject> dirs = new ArrayList<>();
        List<JSONObject> files = new ArrayList<>();

        for (File entry : children) {
            if (isRoot && "project.json".equals(entry.getName())) continue;
            if (entry.isDirectory()) {
                File cur = entry;
                List<String> parts = new ArrayList<>();
                parts.add(entry.getName());
                if (collapsePackages && isInSources) {
                    while (true) {
                        File[] sub = cur.listFiles();
                        if (sub != null && sub.length == 1 && sub[0].isDirectory()) {
                            cur = sub[0];
                            parts.add(cur.getName());
                        } else {
                            break;
                        }
                    }
                }
                String nodeRel = relativeTo(rootCanon, cur);
                String name = (isInSources && parts.size() > 1)
                        ? join(parts, ".")
                        : join(parts, "/");
                JSONObject o = new JSONObject();
                o.put("name", name);
                o.put("path", nodeRel);
                o.put("type", "dir");
                dirs.add(o);
            } else if (entry.isFile()) {
                String nodeRel = relativeTo(rootCanon, entry);
                JSONObject o = new JSONObject();
                o.put("name", entry.getName());
                o.put("path", nodeRel);
                o.put("type", "file");
                o.put("size", entry.length());
                o.put("ext", getExt(entry.getName()));
                files.add(o);
            }
        }
        Comparator<JSONObject> cmp = new Comparator<JSONObject>() {
            @Override
            public int compare(JSONObject a, JSONObject b) {
                return a.optString("name").compareToIgnoreCase(b.optString("name"));
            }
        };
        Collections.sort(dirs, cmp);
        Collections.sort(files, cmp);
        for (JSONObject d : dirs) arr.put(d);
        for (JSONObject f : files) arr.put(f);
        return arr;
    }

    private JSONObject searchProject(File projectDir, String query, String mode,
                                     boolean useRegex, boolean caseSensitive, int limit) throws Exception {
        JSONObject resp = new JSONObject();
        JSONArray results = new JSONArray();
        resp.put("results", results);
        resp.put("truncated", false);
        if (query == null || query.isEmpty()) return resp;

        Pattern pat;
        try {
            int flags = caseSensitive ? 0 : (Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
            pat = Pattern.compile(useRegex ? query : Pattern.quote(query), flags);
        } catch (Exception e) {
            resp.put("error", "Ошибка regex: " + e.getMessage());
            return resp;
        }

        String rootCanon = projectDir.getCanonicalPath();
        List<File> roots = new ArrayList<>();
        File src = new File(projectDir, "sources");
        File res = new File(projectDir, "resources");
        if ("code".equals(mode)) {
            if (src.isDirectory()) roots.add(src);
        } else if ("res".equals(mode)) {
            if (res.isDirectory()) roots.add(res);
        } else {
            if (src.isDirectory()) roots.add(src);
            if (res.isDirectory()) roots.add(res);
        }

        boolean classMode = "class".equals(mode);
        LinkedList<File> stack = new LinkedList<>(roots);
        while (!stack.isEmpty()) {
            File cur = stack.pop();
            File[] list = cur.listFiles();
            if (list == null) continue;
            for (File f : list) {
                if (f.isDirectory()) {
                    stack.push(f);
                } else if (f.isFile()) {
                    String rel = relativeTo(rootCanon, f);
                    if (classMode) {
                        if (pat.matcher(rel).find()) {
                            JSONObject hit = new JSONObject();
                            hit.put("path", rel);
                            hit.put("name", f.getName());
                            hit.put("line", 1);
                            hit.put("snippet", rel);
                            results.put(hit);
                            if (results.length() >= limit) {
                                resp.put("truncated", true);
                                return resp;
                            }
                        }
                    } else {
                        if (!TEXT_EXTS.contains(getExt(f.getName())) || f.length() > 2 * 1024 * 1024) {
                            continue;
                        }
                        try (BufferedReader br = new BufferedReader(
                                new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8), 8192)) {
                            String line;
                            int ln = 0;
                            while ((line = br.readLine()) != null) {
                                ln++;
                                if (pat.matcher(line).find()) {
                                    String snip = line.trim();
                                    if (snip.length() > 220) snip = snip.substring(0, 220);
                                    JSONObject hit = new JSONObject();
                                    hit.put("path", rel);
                                    hit.put("name", f.getName());
                                    hit.put("line", ln);
                                    hit.put("snippet", snip);
                                    results.put(hit);
                                    if (results.length() >= limit) {
                                        resp.put("truncated", true);
                                        return resp;
                                    }
                                }
                            }
                        } catch (IOException ignored) {
                        }
                    }
                }
            }
        }
        return resp;
    }

    private JSONObject getDirStats(File projectDir) throws Exception {
        int[] srcCount = {0};
        int[] resCount = {0};
        long[] totalSize = {0L};
        walkCount(new File(projectDir, "sources"), srcCount, totalSize);
        walkCount(new File(projectDir, "resources"), resCount, totalSize);
        String manifest = null;
        if (new File(projectDir, "resources/AndroidManifest.xml").isFile()) {
            manifest = "resources/AndroidManifest.xml";
        } else if (new File(projectDir, "AndroidManifest.xml").isFile()) {
            manifest = "AndroidManifest.xml";
        }
        JSONObject obj = new JSONObject();
        obj.put("source_files", srcCount[0]);
        obj.put("resource_files", resCount[0]);
        obj.put("size_bytes", totalSize[0]);
        obj.put("manifest_path", manifest != null ? manifest : JSONObject.NULL);
        return obj;
    }

    private static void walkCount(File dir, int[] count, long[] bytes) {
        if (!dir.isDirectory()) return;
        LinkedList<File> q = new LinkedList<>();
        q.add(dir);
        while (!q.isEmpty()) {
            File[] items = q.poll().listFiles();
            if (items == null) continue;
            for (File f : items) {
                if (f.isDirectory()) q.add(f);
                else if (f.isFile()) {
                    count[0]++;
                    bytes[0] += f.length();
                }
            }
        }
    }

    private byte[] loadIndexHtml() {
        File unpacked = new File(wwwDir, "index.html");
        if (unpacked.isFile()) {
            try {
                return readAllBytes(new FileInputStream(unpacked));
            } catch (IOException ignored) {
            }
        }
        try (InputStream is = appContext.getAssets().open("www/index.html")) {
            return readAllBytes(is);
        } catch (IOException e) {
            return null;
        }
    }

    private static File resolveInside(File root, String rel) throws IOException {
        File rootCanon = root.getCanonicalFile();
        String clean = (rel == null) ? "" : rel.replaceFirst("^/+", "");
        File target = clean.isEmpty() ? rootCanon : new File(rootCanon, clean).getCanonicalFile();
        String rPath = rootCanon.getPath();
        String tPath = target.getPath();
        if (!tPath.equals(rPath) && !tPath.startsWith(rPath + File.separator)) {
            throw new SecurityException("Path escapes root directory");
        }
        return target;
    }

    private static String relativeTo(String rootCanon, File f) throws IOException {
        String c = f.getCanonicalPath();
        if (c.equals(rootCanon)) return "";
        if (c.startsWith(rootCanon + File.separator)) {
            return c.substring(rootCanon.length() + 1).replace('\\', '/');
        }
        return f.getName();
    }

    private static String safeSlug(String name) {
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        String slug = stem.replaceAll("[^a-zA-Z0-9._-]+", "_").replaceAll("^[._-]+|[._-]+$", "");
        if (slug.isEmpty()) slug = "app";
        if (slug.length() > 48) slug = slug.substring(0, 48);
        return slug + "_" + (System.currentTimeMillis() / 1000L);
    }

    private static void zipDirectory(File sourceDir, File destZip) throws IOException {
        String rootCanon = sourceDir.getCanonicalPath();
        try (ZipOutputStream zos = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(destZip)))) {
            LinkedList<File> q = new LinkedList<>();
            q.add(sourceDir);
            byte[] buf = new byte[16384];
            while (!q.isEmpty()) {
                File[] list = q.poll().listFiles();
                if (list == null) continue;
                for (File f : list) {
                    if (f.isDirectory()) {
                        q.add(f);
                    } else if (f.isFile()) {
                        String entryName = relativeTo(rootCanon, f);
                        zos.putNextEntry(new ZipEntry(entryName));
                        try (FileInputStream fis = new FileInputStream(f)) {
                            int n;
                            while ((n = fis.read(buf)) > 0) {
                                zos.write(buf, 0, n);
                            }
                        }
                        zos.closeEntry();
                    }
                }
            }
        }
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) deleteRecursive(c);
            }
        }
        f.delete();
    }

    private static void sendJson(OutputStream out, int status, JSONObject obj) throws IOException {
        byte[] data = obj.toString().getBytes(StandardCharsets.UTF_8);
        Map<String, String> extra = new HashMap<>();
        extra.put("Cache-Control", "no-store");
        sendBytes(out, status, "application/json; charset=utf-8", data, extra);
    }

    private static void sendBytes(OutputStream out, int status, String contentType,
                                  byte[] body, Map<String, String> extra) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(status).append(' ').append(statusText(status)).append("\r\n");
        sb.append("Content-Type: ").append(contentType).append("\r\n");
        sb.append("Content-Length: ").append(body.length).append("\r\n");
        sb.append("Connection: close\r\n");
        if (extra != null) {
            for (Map.Entry<String, String> e : extra.entrySet()) {
                sb.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
            }
        }
        sb.append("\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
        if (body.length > 0) {
            out.write(body);
        }
        out.flush();
    }

    private static void sendFileStream(OutputStream out, int status, String contentType,
                                       File file, Map<String, String> extra) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(status).append(' ').append(statusText(status)).append("\r\n");
        sb.append("Content-Type: ").append(contentType).append("\r\n");
        sb.append("Content-Length: ").append(file.length()).append("\r\n");
        sb.append("Connection: close\r\n");
        if (extra != null) {
            for (Map.Entry<String, String> e : extra.entrySet()) {
                sb.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
            }
        }
        sb.append("\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
        byte[] buf = new byte[32768];
        try (FileInputStream fis = new FileInputStream(file)) {
            int n;
            while ((n = fis.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
        }
        out.flush();
    }

    private static String statusText(int code) {
        switch (code) {
            case 200: return "OK";
            case 204: return "No Content";
            case 400: return "Bad Request";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            case 405: return "Method Not Allowed";
            default: return "Internal Server Error";
        }
    }

    private static JSONObject errorJson(String msg) {
        JSONObject o = new JSONObject();
        try {
            o.put("error", msg != null ? msg : "Error");
        } catch (Exception ignored) {
        }
        return o;
    }

    private static String readLineCRLF(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(128);
        int b;
        boolean any = false;
        while ((b = in.read()) != -1) {
            any = true;
            if (b == '\n') break;
            if (b != '\r') baos.write(b);
        }
        if (!any) return null;
        return new String(baos.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    private static byte[] readRequestBody(InputStream in, Map<String, String> headers) throws IOException {
        String te = headers.get("transfer-encoding");
        if (te != null && te.toLowerCase(Locale.US).contains("chunked")) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            copyChunked(in, baos);
            return baos.toByteArray();
        }
        long len = parseLong(headers.get("content-length"), 0L);
        if (len <= 0) return new byte[0];
        ByteArrayOutputStream baos = new ByteArrayOutputStream((int) Math.min(len, 1024 * 1024));
        copyExact(in, baos, len);
        return baos.toByteArray();
    }

    private static void copyExactToFile(InputStream in, File dest, long length) throws IOException {
        try (OutputStream fos = new BufferedOutputStream(new FileOutputStream(dest), 65536)) {
            copyExact(in, fos, length);
        }
    }

    private static void copyExact(InputStream in, OutputStream out, long length) throws IOException {
        byte[] buf = new byte[65536];
        long rem = length;
        while (rem > 0) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, rem));
            if (n <= 0) break;
            out.write(buf, 0, n);
            rem -= n;
        }
    }

    private static void copyChunkedToFile(InputStream in, File dest) throws IOException {
        try (OutputStream fos = new BufferedOutputStream(new FileOutputStream(dest), 65536)) {
            copyChunked(in, fos);
        }
    }

    private static void copyChunked(InputStream in, OutputStream out) throws IOException {
        while (true) {
            String sizeLine = readLineCRLF(in);
            if (sizeLine == null) break;
            int semi = sizeLine.indexOf(';');
            if (semi >= 0) sizeLine = sizeLine.substring(0, semi);
            long chunkSize = Long.parseLong(sizeLine.trim(), 16);
            if (chunkSize <= 0) {
                readLineCRLF(in);
                break;
            }
            copyExact(in, out, chunkSize);
            readLineCRLF(in);
        }
    }

    private static byte[] readAllBytes(InputStream is) throws IOException {
        try (InputStream in = is) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) baos.write(buf, 0, n);
            return baos.toByteArray();
        }
    }

    private static byte[] readFileHead(File f, int maxBytes) throws IOException {
        int toRead = (int) Math.min(f.length(), maxBytes);
        byte[] data = new byte[toRead];
        try (FileInputStream fis = new FileInputStream(f)) {
            int off = 0;
            while (off < toRead) {
                int n = fis.read(data, off, toRead - off);
                if (n <= 0) break;
                off += n;
            }
            if (off < toRead) {
                return Arrays.copyOf(data, off);
            }
        }
        return data;
    }

    private static void writeString(File f, String content) throws IOException {
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(content.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static Map<String, String> parseQuery(String q) {
        Map<String, String> map = new HashMap<>();
        if (q == null || q.isEmpty()) return map;
        for (String pair : q.split("&")) {
            if (pair.isEmpty()) continue;
            int idx = pair.indexOf('=');
            if (idx >= 0) {
                map.put(urlDecode(pair.substring(0, idx)), urlDecode(pair.substring(idx + 1)));
            } else {
                map.put(urlDecode(pair), "");
            }
        }
        return map;
    }

    private static String urlDecode(String s) {
        try {
            return URLDecoder.decode(s, "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    private static String urlEncode(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8").replace("+", "%20");
        } catch (Exception e) {
            return s;
        }
    }

    private static String getExt(String name) {
        int dot = name.lastIndexOf('.');
        return dot >= 0 ? name.substring(dot).toLowerCase(Locale.US) : "";
    }

    private static String guessMime(String ext) {
        switch (ext) {
            case ".html": return "text/html; charset=utf-8";
            case ".xml": return "application/xml; charset=utf-8";
            case ".json": return "application/json; charset=utf-8";
            case ".java":
            case ".kt":
            case ".txt":
            case ".smali": return "text/plain; charset=utf-8";
            case ".png": return "image/png";
            case ".jpg":
            case ".jpeg": return "image/jpeg";
            case ".webp": return "image/webp";
            case ".gif": return "image/gif";
            case ".svg": return "image/svg+xml";
            case ".zip": return "application/zip";
            default: return "application/octet-stream";
        }
    }

    private static long parseLong(String s, long def) {
        if (s == null) return def;
        try {
            return Long.parseLong(s.trim());
        } catch (Exception e) {
            return def;
        }
    }

    private static String join(List<String> parts, String sep) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.size(); i++) {
            if (i > 0) sb.append(sep);
            sb.append(parts.get(i));
        }
        return sb.toString();
    }
}
