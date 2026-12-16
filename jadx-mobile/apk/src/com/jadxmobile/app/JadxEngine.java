package com.jadxmobile.app;

import android.content.Context;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import jadx.api.JadxArgs;
import jadx.api.JadxDecompiler;
import jadx.api.impl.NoOpCodeCache;
import jadx.api.plugins.JadxPlugin;
import jadx.api.plugins.loader.JadxPluginLoader;
import jadx.api.utils.tasks.ITaskExecutor;
import jadx.core.plugins.files.IJadxFilesGetter;
import jadx.plugins.input.aab.AabInputPlugin;
import jadx.plugins.input.apkm.ApkmInputPlugin;
import jadx.plugins.input.dex.DexInputPlugin;
import jadx.plugins.input.java.JavaInputPlugin;
import jadx.plugins.input.smali.SmaliInputPlugin;
import jadx.plugins.input.xapk.XApkInputPlugin;
import jadx.plugins.mappings.RenameMappingsPlugin;

public class JadxEngine {

    public interface Callback {
        void onLog(String line);
        void onProgress(int percent);
    }

    public static class Options {
        public int threads = 2;
        public boolean deobf = false;
        public boolean noRes = false;
        public boolean showBadCode = true;
    }

    public static class RunHandle {
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private volatile ITaskExecutor executor;
        private volatile Thread workerThread;

        public void setWorkerThread(Thread t) {
            this.workerThread = t;
        }

        public void setExecutor(ITaskExecutor exec) {
            this.executor = exec;
            if (cancelled.get() && exec != null) {
                try {
                    exec.terminate();
                } catch (Throwable ignored) {
                }
            }
        }

        public boolean isCancelled() {
            return cancelled.get();
        }

        public void cancel() {
            cancelled.set(true);
            ITaskExecutor exec = this.executor;
            if (exec != null) {
                try {
                    exec.terminate();
                } catch (Throwable ignored) {
                }
            }
            Thread t = this.workerThread;
            if (t != null) {
                t.interrupt();
            }
        }
    }

    public static class Result {
        public boolean success;
        public boolean cancelled;
        public int errorsCount;
        public int warnsCount;
        public int classesCount;
        public int resourcesCount;
        public String errorMessage;
    }

    public static String getVersion() {
        try {
            String v = JadxDecompiler.getVersion();
            if (v != null && !v.trim().isEmpty() && !"dev".equalsIgnoreCase(v.trim())) {
                return v.trim();
            }
        } catch (Throwable ignored) {
        }
        return "1.5.6";
    }

    public static void configureSystemProperties(Context ctx) {
        File filesDir = ctx.getFilesDir();
        File cacheDir = ctx.getCacheDir();
        File tmpDir = new File(cacheDir, "jadx-tmp");
        tmpDir.mkdirs();
        System.setProperty("user.home", filesDir.getAbsolutePath());
        System.setProperty("java.io.tmpdir", tmpDir.getAbsolutePath());
        System.setProperty("org.slf4j.simpleLogger.defaultLogLevel", "warn");
    }

    public static List<JadxPlugin> createBundledPlugins() {
        return Arrays.<JadxPlugin>asList(
                new DexInputPlugin(),
                new SmaliInputPlugin(),
                new JavaInputPlugin(),
                new XApkInputPlugin(),
                new ApkmInputPlugin(),
                new AabInputPlugin(),
                new RenameMappingsPlugin()
        );
    }

    public static Result decompile(Context ctx, File inputFile, File outDir, Options opts, RunHandle handle, Callback cb) {
        Result res = new Result();
        configureSystemProperties(ctx);

        final File cfgDir = new File(ctx.getFilesDir(), "jadx-config");
        final File cacheDir = new File(ctx.getCacheDir(), "jadx-cache");
        final File tmpDir = new File(ctx.getCacheDir(), "jadx-tmp");
        cfgDir.mkdirs();
        cacheDir.mkdirs();
        tmpDir.mkdirs();
        outDir.mkdirs();

        JadxArgs args = new JadxArgs();
        args.setInputFile(inputFile);
        args.setOutDir(outDir);
        int threads = Math.max(1, Math.min(opts != null ? opts.threads : 2, 6));
        args.setThreadsCount(threads);
        args.setShowInconsistentCode(opts == null || opts.showBadCode);
        args.setDeobfuscationOn(opts != null && opts.deobf);
        args.setSkipResources(opts != null && opts.noRes);
        args.setUseImports(true);
        args.setCodeCache(NoOpCodeCache.INSTANCE);
        args.setFilesGetter(new IJadxFilesGetter() {
            @Override
            public Path getConfigDir() {
                return cfgDir.toPath();
            }

            @Override
            public Path getCacheDir() {
                return cacheDir.toPath();
            }

            @Override
            public Path getTempDir() {
                return tmpDir.toPath();
            }
        });
        args.setPluginLoader(new JadxPluginLoader() {
            @Override
            public List<JadxPlugin> load() {
                return createBundledPlugins();
            }

            @Override
            public void close() throws IOException {
            }
        });

        cb.onLog("Движок: JADX " + getVersion() + " (встроенный ART, потоков: " + threads + ")");
        cb.onLog("Файл: " + inputFile.getName() + " (" + (inputFile.length() / 1024) + " KB)");
        cb.onProgress(5);

        try (JadxDecompiler jadx = new JadxDecompiler(args)) {
            if (handle.isCancelled()) {
                res.cancelled = true;
                return res;
            }
            cb.onLog("Загрузка DEX/классов и ресурсов...");
            jadx.load();
            if (handle.isCancelled()) {
                res.cancelled = true;
                return res;
            }

            res.classesCount = jadx.getClasses().size();
            res.resourcesCount = jadx.getResources().size();
            cb.onLog("Загружено классов: " + res.classesCount + ", ресурсов: " + res.resourcesCount);
            cb.onProgress(15);

            ITaskExecutor executor = jadx.getSaveTaskExecutor();
            handle.setExecutor(executor);
            int totalTasks = Math.max(1, executor.getTasksCount());
            cb.onLog("Запуск декомпиляции (" + totalTasks + " задач)...");

            executor.execute();

            int lastLoggedPct = -1;
            while (executor.isRunning()) {
                if (handle.isCancelled()) {
                    executor.terminate();
                    break;
                }
                int done = executor.getProgress();
                int pct = 15 + (int) Math.min(84L, (done * 84L) / totalTasks);
                cb.onProgress(pct);
                if (pct - lastLoggedPct >= 10) {
                    lastLoggedPct = pct;
                    cb.onLog("Прогресс: " + pct + "% (" + done + "/" + totalTasks + ")");
                }
                try {
                    Thread.sleep(250);
                } catch (InterruptedException ie) {
                    if (handle.isCancelled()) {
                        executor.terminate();
                        break;
                    }
                }
            }
            executor.awaitTermination();

            if (handle.isCancelled()) {
                res.cancelled = true;
                cb.onLog("Декомпиляция отменена пользователем.");
                return res;
            }

            res.errorsCount = jadx.getErrorsCount();
            res.warnsCount = jadx.getWarnsCount();
            cb.onProgress(100);
            cb.onLog("Завершено! Ошибок: " + res.errorsCount + ", предупреждений: " + res.warnsCount);
            res.success = true;
            return res;
        } catch (OutOfMemoryError oom) {
            System.gc();
            res.errorMessage = "Недостаточно памяти (OOM). Попробуйте 1 поток и/или опцию «Только код (без res)».";
            cb.onLog("ERROR: " + res.errorMessage);
            return res;
        } catch (Throwable t) {
            if (handle.isCancelled()) {
                res.cancelled = true;
                cb.onLog("Декомпиляция отменена.");
                return res;
            }
            String msg = t.getClass().getSimpleName() + ": " + (t.getMessage() != null ? t.getMessage() : "неизвестная ошибка");
            res.errorMessage = msg;
            cb.onLog("ERROR: " + msg);
            return res;
        } finally {
            handle.setExecutor(null);
        }
    }
}
