package com.jadxmobile.app;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.DownloadListener;
import android.webkit.JavascriptInterface;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

public class MainActivity extends Activity {
    private static final int INSTALL_VERSION = 4;
    private static final String PREFS_NAME = "jadx_mobile_installer";
    private static final String KEY_INSTALLED_VER = "installed_version";
    private static final String KEY_MODE = "engine_mode"; // "termux" | "standalone"
    private static final String MODE_TERMUX = "termux";
    private static final String MODE_STANDALONE = "standalone";

    private static final int TERMUX_PORT = 8765;
    private static final int STANDALONE_DEFAULT_PORT = 8766;
    private static final String PERM_RUN_COMMAND = "com.termux.permission.RUN_COMMAND";
    private static final int REQ_FILE_CHOOSER = 1001;
    private static final int REQ_STORAGE_PERM = 1002;
    private static final int REQ_PERM_TERMUX = 1003;

    private WebView webView;
    private LinearLayout launcherOverlay;
    private TextView statusText;
    private TextView logText;
    private ProgressBar progressBar;
    private Button btnTermuxMode;
    private Button btnTermuxInstall;
    private Button btnStandaloneMode;
    private Button btnStoragePerm;
    private Button btnOpenTermuxApp;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private volatile boolean pageLoaded = false;
    private volatile boolean busy = false;
    private volatile int activePort = TERMUX_PORT;
    private volatile String pendingTermuxAction = null; // "start" | "install"
    private long lastBackPress = 0L;

    private ValueCallback<Uri[]> filePathCallback;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#14171c"));

        webView = new WebView(this);
        webView.setBackgroundColor(Color.parseColor("#14171c"));
        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setDatabaseEnabled(true);
        ws.setAllowFileAccess(true);
        ws.setSupportZoom(false);
        ws.setBuiltInZoomControls(false);
        ws.setLoadWithOverviewMode(true);
        ws.setUseWideViewPort(true);

        webView.addJavascriptInterface(new AndroidBridge(), "AndroidBridge");

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                if (url != null && url.startsWith("http://127.0.0.1:")) {
                    pageLoaded = true;
                    launcherOverlay.setVisibility(View.GONE);
                }
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                super.onReceivedError(view, request, error);
                if (request != null && request.isForMainFrame()) {
                    pageLoaded = false;
                    launcherOverlay.setVisibility(View.VISIBLE);
                    statusText.setText("Потеряно соединение с локальным сервером — выберите режим ниже");
                    setButtonsEnabled(true);
                }
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> cb, FileChooserParams params) {
                if (filePathCallback != null) {
                    filePathCallback.onReceiveValue(null);
                }
                filePathCallback = cb;
                try {
                    Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType("*/*");
                    startActivityForResult(Intent.createChooser(intent, "Выберите APK / DEX / JAR"), REQ_FILE_CHOOSER);
                    return true;
                } catch (Exception e) {
                    filePathCallback = null;
                    Toast.makeText(MainActivity.this, "Ошибка выбора файла: " + e.getMessage(), Toast.LENGTH_SHORT).show();
                    return false;
                }
            }
        });

        webView.setDownloadListener(new DownloadListener() {
            @Override
            public void onDownloadStart(final String url, String userAgent, String contentDisposition, String mimetype, long contentLength) {
                final String fileName = URLUtil.guessFileName(url, contentDisposition, mimetype);
                downloadUrlToPublicDownloads(url, fileName);
            }
        });

        root.addView(webView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));

        launcherOverlay = buildLauncherOverlay();
        root.addView(launcherOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));

        setContentView(root);
        updateStorageButtonState();

        // Check saved mode or already running server
        SharedPreferences sp = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        String savedMode = sp.getString(KEY_MODE, "");
        showInitialDiagnostics(savedMode);

        if (MODE_TERMUX.equals(savedMode)) {
            launchTermuxMode(false);
        } else if (MODE_STANDALONE.equals(savedMode)) {
            launchStandaloneMode();
        }
    }

    private LinearLayout buildLauncherOverlay() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setBackgroundColor(Color.parseColor("#14171c"));
        int pad = dp(20);
        box.setPadding(pad, dp(34), pad, pad);

        TextView title = new TextView(this);
        title.setText("JADX Mobile");
        title.setTextColor(Color.parseColor("#38bdf8"));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setGravity(Gravity.CENTER);
        box.addView(title);

        TextView subtitle = new TextView(this);
        subtitle.setText("v1.5.7 Hybrid · Termux OpenJDK или автономный ART");
        subtitle.setTextColor(Color.parseColor("#94a3b8"));
        subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        subtitle.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = dp(4);
        subLp.bottomMargin = dp(14);
        box.addView(subtitle, subLp);

        statusText = new TextView(this);
        statusText.setText("Выберите режим работы движка JADX");
        statusText.setTextColor(Color.parseColor("#e2e8f0"));
        statusText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        statusText.setGravity(Gravity.CENTER);
        box.addView(statusText);

        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        progressBar.setProgress(0);
        LinearLayout.LayoutParams pbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(8));
        pbLp.topMargin = dp(10);
        pbLp.bottomMargin = dp(12);
        box.addView(progressBar, pbLp);

        ScrollView logScroll = new ScrollView(this);
        GradientDrawable logBg = new GradientDrawable();
        logBg.setColor(Color.parseColor("#0d1015"));
        logBg.setCornerRadius(dp(10));
        logBg.setStroke(dp(1), Color.parseColor("#2f3646"));
        logScroll.setBackground(logBg);
        logScroll.setPadding(dp(10), dp(8), dp(10), dp(8));

        logText = new TextView(this);
        logText.setTextColor(Color.parseColor("#cbd5e1"));
        logText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        logText.setTypeface(Typeface.MONOSPACE);
        logScroll.addView(logText);

        LinearLayout.LayoutParams logLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        logLp.bottomMargin = dp(12);
        box.addView(logScroll, logLp);

        btnTermuxMode = makeButton("▶ Termux / OpenJDK (Рекомендуется · полный JADX)", "#38bdf8", "#082032");
        btnTermuxMode.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                saveMode(MODE_TERMUX);
                launchTermuxMode(false);
            }
        });
        box.addView(btnTermuxMode, buttonLp());

        btnTermuxInstall = makeButton("⬇ Установить / Обновить JADX в Termux (1 тап)", "#1e3a5f", "#e0f2fe");
        btnTermuxInstall.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                saveMode(MODE_TERMUX);
                launchTermuxMode(true);
            }
        });
        box.addView(btnTermuxInstall, buttonLp());

        btnStandaloneMode = makeButton("⚡ Автономный режим (встроенный ART, без Termux)", "#232834", "#e2e8f0");
        btnStandaloneMode.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                saveMode(MODE_STANDALONE);
                launchStandaloneMode();
            }
        });
        box.addView(btnStandaloneMode, buttonLp());

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rowLp = buttonLp();

        btnStoragePerm = makeButton("Доступ к /sdcard", "#1b1f27", "#94a3b8");
        btnStoragePerm.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                requestStorageAccess();
            }
        });
        LinearLayout.LayoutParams half1 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        half1.rightMargin = dp(6);
        row.addView(btnStoragePerm, half1);

        btnOpenTermuxApp = makeButton("Открыть Termux", "#1b1f27", "#94a3b8");
        btnOpenTermuxApp.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                copyToClipboard("jadx-web");
                Toast.makeText(MainActivity.this, "Команда jadx-web скопирована", Toast.LENGTH_SHORT).show();
                Intent launch = getPackageManager().getLaunchIntentForPackage("com.termux");
                if (launch != null) {
                    startActivity(launch);
                } else {
                    Toast.makeText(MainActivity.this, "Termux не установлен", Toast.LENGTH_SHORT).show();
                }
            }
        });
        LinearLayout.LayoutParams half2 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        row.addView(btnOpenTermuxApp, half2);

        box.addView(row, rowLp);

        return box;
    }

    private void showInitialDiagnostics(String savedMode) {
        boolean termuxInstalled = isPackageInstalled("com.termux");
        appendLog("Режим Termux (OpenJDK): " + (termuxInstalled ? "Termux обнаружен ✓ (полная RAM, деобфускация без вылетов)" : "Termux не найден"));
        appendLog("Автономный режим (ART): встроенный JADX " + JadxEngine.getVersion() + " (heap " + (Runtime.getRuntime().maxMemory() / (1024 * 1024)) + " MB)");
        if (!savedMode.isEmpty()) {
            appendLog("Последний режим: " + (MODE_TERMUX.equals(savedMode) ? "Termux" : "Автономный ART"));
        }
        File crash = new File(getFilesDir(), "last_crash.txt");
        if (crash.isFile() && crash.length() > 0) {
            String snippet = readTextFile(crash, 500);
            if (!snippet.isEmpty()) {
                appendLog("--- Последняя ошибка автономного режима ---\n" + snippet);
            }
        }
    }

    private void saveMode(String mode) {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit().putString(KEY_MODE, mode).apply();
    }

    private void setButtonsEnabled(final boolean enabled) {
        handler.post(new Runnable() {
            @Override
            public void run() {
                btnTermuxMode.setEnabled(enabled);
                btnTermuxInstall.setEnabled(enabled);
                btnStandaloneMode.setEnabled(enabled);
            }
        });
    }

    private boolean isPackageInstalled(String pkg) {
        try {
            getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean hasTermuxPermission() {
        return Build.VERSION.SDK_INT < 23
                || checkSelfPermission(PERM_RUN_COMMAND) == PackageManager.PERMISSION_GRANTED;
    }

    private void launchTermuxMode(final boolean forceInstall) {
        if (busy) return;
        if (!isPackageInstalled("com.termux")) {
            statusText.setText("Termux не установлен — используйте автономный режим или установите Termux");
            appendLog("ERROR: Приложение com.termux не найдено.");
            return;
        }

        busy = true;
        setButtonsEnabled(false);
        handler.post(new Runnable() {
            @Override
            public void run() {
                progressBar.setProgress(10);
                statusText.setText(forceInstall ? "Подготовка установщика JADX для Termux..." : "Проверка сервера Termux (127.0.0.1:8765)...");
            }
        });

        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    // 1. If not forceInstall and Termux server is already running, connect immediately!
                    if (!forceInstall && probeServerPort(TERMUX_PORT)) {
                        setStep(100, "Сервер Termux активен! Открытие интерфейса...");
                        openUrlInWebView(TERMUX_PORT);
                        return;
                    }

                    // 2. Need Termux RUN_COMMAND permission
                    if (!hasTermuxPermission()) {
                        busy = false;
                        pendingTermuxAction = forceInstall ? "install" : "start";
                        handler.post(new Runnable() {
                            @Override
                            public void run() {
                                setButtonsEnabled(true);
                                statusText.setText("Разрешите доступ к Termux для автоматического запуска");
                                if (Build.VERSION.SDK_INT >= 23) {
                                    requestPermissions(new String[]{PERM_RUN_COMMAND}, REQ_PERM_TERMUX);
                                }
                            }
                        });
                        return;
                    }

                    // 3. Unpack Termux installer payload from APK assets into shared staging dir
                    File stageDir = getTermuxStageDir();
                    if (forceInstall || stageDir != null) {
                        setStep(25, "Распаковка файлов сервера и установщика из APK...");
                        unpackTermuxPayload(stageDir);
                    }

                    String stagePath = stageDir.getAbsolutePath();
                    File installLog = new File(stageDir, "install.log");
                    if (installLog.exists()) installLog.delete();

                    String bashCmd;
                    if (forceInstall) {
                        setStep(40, "Запуск автоустановщика JADX в Termux...");
                        bashCmd = "nohup bash '" + stagePath + "/install-termux.sh' '" + stagePath + "' " + TERMUX_PORT
                                + " > '" + installLog.getAbsolutePath() + "' 2>&1 < /dev/null &";
                    } else {
                        setStep(40, "Запуск JADX сервера в Termux...");
                        // Smart command: if start.sh exists, sync latest index.html/server.py if needed and run; otherwise auto-install!
                        bashCmd = "if [ -x /data/data/com.termux/files/home/jadx-mobile/start.sh ] && [ -x /data/data/com.termux/files/home/jadx-mobile/jadx/bin/jadx ]; then "
                                + "cp -f '" + stagePath + "/index.html' /data/data/com.termux/files/home/jadx-mobile/static/index.html 2>/dev/null || true; "
                                + "cp -f '" + stagePath + "/server.py' /data/data/com.termux/files/home/jadx-mobile/server.py 2>/dev/null || true; "
                                + "JADX_NO_OPEN=1 nohup bash /data/data/com.termux/files/home/jadx-mobile/start.sh " + TERMUX_PORT
                                + " > /data/data/com.termux/files/home/jadx-mobile/server.log 2>&1 < /dev/null & "
                                + "else "
                                + "nohup bash '" + stagePath + "/install-termux.sh' '" + stagePath + "' " + TERMUX_PORT
                                + " > '" + installLog.getAbsolutePath() + "' 2>&1 < /dev/null & "
                                + "fi";
                    }

                    sendTermuxRunCommand(bashCmd);
                    appendLog("Команда отправлена в Termux (allow-external-apps=true). Ожидание запуска 127.0.0.1:" + TERMUX_PORT + "...");

                    // 4. Wait for server on 127.0.0.1:8765 (longer timeout when installing)
                    long timeoutMs = forceInstall ? 240000L : 45000L;
                    long deadline = System.currentTimeMillis() + timeoutMs;
                    int lastLogLen = 0;
                    int tick = 0;
                    while (System.currentTimeMillis() < deadline) {
                        if (probeServerPort(TERMUX_PORT)) {
                            setStep(100, "Termux JADX сервер запущен! Открытие интерфейса...");
                            openUrlInWebView(TERMUX_PORT);
                            return;
                        }
                        if (installLog.isFile() && installLog.length() > lastLogLen) {
                            String txt = readTextFile(installLog, 4000);
                            if (txt.length() > lastLogLen) {
                                String delta = txt.substring(lastLogLen).trim();
                                lastLogLen = txt.length();
                                if (!delta.isEmpty()) appendLog(delta);
                            }
                        }
                        tick++;
                        int pct = Math.min(92, 45 + tick * 2);
                        handler.post(new Runnable() {
                            @Override
                            public void run() {
                                progressBar.setProgress(pct);
                            }
                        });
                        Thread.sleep(1000);
                    }

                    busy = false;
                    setButtonsEnabled(true);
                    handler.post(new Runnable() {
                        @Override
                        public void run() {
                            statusText.setText("Termux не ответил за отведённое время. Проверьте allow-external-apps=true или нажмите «Открыть Termux» и введите jadx-web.");
                            appendLog("Подсказка: в Termux выполните:\n  echo 'allow-external-apps = true' >> ~/.termux/termux.properties\n  jadx-web");
                        }
                    });
                } catch (final Throwable t) {
                    busy = false;
                    setButtonsEnabled(true);
                    handler.post(new Runnable() {
                        @Override
                        public void run() {
                            statusText.setText("Ошибка запуска Termux: " + t.getMessage());
                            appendLog("ERROR: " + t.getClass().getSimpleName() + ": " + t.getMessage());
                        }
                    });
                }
            }
        }, "JadxTermuxLauncher").start();
    }

    private File getTermuxStageDir() {
        File dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        if (dl != null && (dl.exists() || dl.mkdirs()) && dl.canWrite()) {
            File stage = new File(dl, ".jadx-mobile-setup");
            stage.mkdirs();
            return stage;
        }
        File ext = getExternalFilesDir(null);
        if (ext != null) {
            File stage = new File(ext, "termux-setup");
            stage.mkdirs();
            return stage;
        }
        File fallback = new File(getFilesDir(), "termux-setup");
        fallback.mkdirs();
        return fallback;
    }

    private void unpackTermuxPayload(File stageDir) throws Exception {
        String[] files = {"server.py", "DexPatcher.java", "start.sh", "jadx-cli.sh", "install-termux.sh", "index.html"};
        for (String name : files) {
            unpackAsset("termux/" + name, new File(stageDir, name));
        }
    }

    private void sendTermuxRunCommand(String bashCmd) throws Exception {
        Intent intent = new Intent("com.termux.RUN_COMMAND");
        intent.setClassName("com.termux", "com.termux.app.RunCommandService");
        intent.putExtra("com.termux.RUN_COMMAND_PATH", "/data/data/com.termux/files/usr/bin/bash");
        intent.putExtra("com.termux.RUN_COMMAND_ARGUMENTS", new String[]{"-lc", bashCmd});
        intent.putExtra("com.termux.RUN_COMMAND_BACKGROUND", true);
        if (Build.VERSION.SDK_INT >= 26) {
            try {
                startForegroundService(intent);
                return;
            } catch (Throwable ignored) {
            }
        }
        startService(intent);
    }

    private void launchStandaloneMode() {
        if (busy) return;
        busy = true;
        setButtonsEnabled(false);
        handler.post(new Runnable() {
            @Override
            public void run() {
                progressBar.setProgress(10);
                statusText.setText("Запуск встроенного автономного движка JADX...");
            }
        });

        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    setStep(25, "Распаковка интерфейса во внутреннюю память...");
                    File wwwDir = new File(getFilesDir(), "www");
                    wwwDir.mkdirs();
                    unpackAsset("www/index.html", new File(wwwDir, "index.html"));

                    setStep(50, "Инициализация каталогов и встроенных плагинов...");
                    new File(getFilesDir(), "projects").mkdirs();
                    new File(getFilesDir(), "uploads").mkdirs();
                    new File(getFilesDir(), "jadx-config").mkdirs();
                    new File(getCacheDir(), "jadx-cache").mkdirs();
                    new File(getCacheDir(), "jadx-tmp").mkdirs();
                    JadxEngine.configureSystemProperties(MainActivity.this);
                    getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                            .putInt(KEY_INSTALLED_VER, INSTALL_VERSION).apply();

                    setStep(75, "Запуск изолированного процесса :engine (порт 8766)...");
                    startForegroundEngineService();
                    int port = waitForEngineServer(10000);
                    if (port <= 0) {
                        appendLog("Фоновый процесс не ответил, запуск встроенного сервера напрямую...");
                        port = JadxServerService.ensureStarted(MainActivity.this);
                    }
                    setStep(100, "Автономный сервер запущен на 127.0.0.1:" + port);
                    openUrlInWebView(port);
                } catch (final Throwable t) {
                    busy = false;
                    setButtonsEnabled(true);
                    handler.post(new Runnable() {
                        @Override
                        public void run() {
                            statusText.setText("Ошибка автономного запуска: " + t.getMessage());
                            appendLog("ERROR: " + t.getClass().getSimpleName() + ": " + t.getMessage());
                        }
                    });
                }
            }
        }, "JadxStandaloneLauncher").start();
    }

    private void openUrlInWebView(final int port) {
        activePort = port;
        final String url = "http://127.0.0.1:" + port + "/";
        handler.post(new Runnable() {
            @Override
            public void run() {
                busy = false;
                setButtonsEnabled(true);
                webView.loadUrl(url);
            }
        });
    }

    private void startForegroundEngineService() {
        try {
            Intent svc = new Intent(this, JadxServerService.class);
            svc.setAction(JadxServerService.ACTION_START);
            if (Build.VERSION.SDK_INT >= 26) {
                startForegroundService(svc);
            } else {
                startService(svc);
            }
        } catch (Throwable t) {
            try {
                Intent svc = new Intent(this, JadxServerService.class);
                svc.setAction(JadxServerService.ACTION_START);
                startService(svc);
            } catch (Throwable ignored) {
            }
        }
    }

    private int readSavedEnginePort() {
        try {
            File f = new File(getFilesDir(), "server_port.txt");
            if (f.isFile()) {
                String s = readTextFile(f, 32).trim();
                int p = Integer.parseInt(s);
                if (p >= 1024 && p <= 65535) return p;
            }
        } catch (Throwable ignored) {
        }
        return STANDALONE_DEFAULT_PORT;
    }

    private boolean probeServerPort(int port) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/api/status").openConnection();
            conn.setConnectTimeout(450);
            conn.setReadTimeout(450);
            conn.setRequestMethod("GET");
            return conn.getResponseCode() == 200;
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private int waitForEngineServer(long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            int p = readSavedEnginePort();
            if (probeServerPort(p)) return p;
            if (p != STANDALONE_DEFAULT_PORT && probeServerPort(STANDALONE_DEFAULT_PORT)) return STANDALONE_DEFAULT_PORT;
            try {
                Thread.sleep(200);
            } catch (InterruptedException ie) {
                break;
            }
        }
        return -1;
    }

    private void unpackAsset(String assetPath, File destFile) throws Exception {
        File parent = destFile.getParentFile();
        if (parent != null) parent.mkdirs();
        try (InputStream is = getAssets().open(assetPath);
             FileOutputStream fos = new FileOutputStream(destFile)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = is.read(buf)) > 0) {
                fos.write(buf, 0, n);
            }
        }
    }

    private static String readTextFile(File f, int maxChars) {
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] buf = new byte[Math.min((int) f.length(), maxChars * 2)];
            int n = fis.read(buf);
            if (n <= 0) return "";
            String s = new String(buf, 0, n, StandardCharsets.UTF_8);
            return s.length() > maxChars ? s.substring(s.length() - maxChars) : s;
        } catch (Throwable ignored) {
            return "";
        }
    }

    private void setStep(final int progress, final String message) {
        handler.post(new Runnable() {
            @Override
            public void run() {
                progressBar.setProgress(progress);
                statusText.setText(message);
                appendLog("[" + progress + "%] " + message);
            }
        });
    }

    private void appendLog(final String line) {
        handler.post(new Runnable() {
            @Override
            public void run() {
                String cur = logText.getText().toString();
                String next = cur.isEmpty() ? line : (cur + "\n" + line);
                if (next.length() > 8000) next = next.substring(next.length() - 8000);
                logText.setText(next);
            }
        });
    }

    private void copyToClipboard(String text) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("jadx", text));
        }
    }

    private boolean hasStorageAccess() {
        if (Build.VERSION.SDK_INT >= 30) {
            return Environment.isExternalStorageManager();
        }
        return checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    private void updateStorageButtonState() {
        if (btnStoragePerm == null) return;
        if (hasStorageAccess()) {
            btnStoragePerm.setText("/sdcard ✓");
            btnStoragePerm.setEnabled(false);
        } else {
            btnStoragePerm.setText("Доступ к /sdcard");
            btnStoragePerm.setEnabled(true);
        }
    }

    private void requestStorageAccess() {
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                Intent i = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                i.setData(Uri.parse("package:" + getPackageName()));
                startActivity(i);
            } else {
                requestPermissions(new String[]{
                        Manifest.permission.READ_EXTERNAL_STORAGE,
                        Manifest.permission.WRITE_EXTERNAL_STORAGE
                }, REQ_STORAGE_PERM);
            }
        } catch (Exception e) {
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
            } catch (Exception ignored) {
                Toast.makeText(this, "Выдайте доступ к файлам в настройках приложения", Toast.LENGTH_LONG).show();
            }
        }
    }

    private void downloadUrlToPublicDownloads(final String urlStr, final String fileName) {
        Toast.makeText(this, "Сохранение " + fileName + "...", Toast.LENGTH_SHORT).show();
        new Thread(new Runnable() {
            @Override
            public void run() {
                HttpURLConnection conn = null;
                try {
                    File outDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                    if (outDir == null || (!outDir.exists() && !outDir.mkdirs()) || !outDir.canWrite()) {
                        outDir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
                    }
                    if (outDir == null) outDir = getFilesDir();
                    outDir.mkdirs();
                    final File dest = new File(outDir, fileName);

                    conn = (HttpURLConnection) new URL(urlStr).openConnection();
                    conn.setConnectTimeout(5000);
                    conn.setReadTimeout(30000);
                    try (InputStream is = conn.getInputStream();
                         FileOutputStream fos = new FileOutputStream(dest)) {
                        byte[] buf = new byte[32768];
                        int n;
                        while ((n = is.read(buf)) > 0) fos.write(buf, 0, n);
                    }
                    handler.post(new Runnable() {
                        @Override
                        public void run() {
                            Toast.makeText(MainActivity.this, "Сохранено: " + dest.getAbsolutePath(), Toast.LENGTH_LONG).show();
                        }
                    });
                } catch (final Exception e) {
                    handler.post(new Runnable() {
                        @Override
                        public void run() {
                            Toast.makeText(MainActivity.this, "Ошибка сохранения: " + e.getMessage(), Toast.LENGTH_LONG).show();
                        }
                    });
                } finally {
                    if (conn != null) conn.disconnect();
                }
            }
        }, "JadxDownload").start();
    }

    private class AndroidBridge {
        @JavascriptInterface
        public void copyText(final String text) {
            handler.post(new Runnable() {
                @Override
                public void run() {
                    copyToClipboard(text);
                }
            });
        }

        @JavascriptInterface
        public void requestStoragePermission() {
            handler.post(new Runnable() {
                @Override
                public void run() {
                    requestStorageAccess();
                }
            });
        }

        @JavascriptInterface
        public void openModeScreen() {
            handler.post(new Runnable() {
                @Override
                public void run() {
                    pageLoaded = false;
                    launcherOverlay.setVisibility(View.VISIBLE);
                    statusText.setText("Переключение режима работы JADX Mobile");
                    setButtonsEnabled(true);
                }
            });
        }

        @JavascriptInterface
        public void restartEngine() {
            handler.post(new Runnable() {
                @Override
                public void run() {
                    if (activePort == TERMUX_PORT) {
                        launchTermuxMode(false);
                    } else {
                        startForegroundEngineService();
                        Toast.makeText(MainActivity.this, "Перезапуск встроенного движка JADX...", Toast.LENGTH_SHORT).show();
                    }
                }
            });
        }

        @JavascriptInterface
        public String getInstalledApps(boolean includeSystem) {
            try {
                PackageManager pm = getPackageManager();
                List<ApplicationInfo> apps = pm.getInstalledApplications(0);
                List<JSONObject> items = new ArrayList<>();
                for (ApplicationInfo ai : apps) {
                    boolean isSys = (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
                    if (isSys && !includeSystem) continue;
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
                return resp.toString();
            } catch (Throwable t) {
                return "{\"apps\":[]}";
            }
        }

        @JavascriptInterface
        public void exportProject(final String projectId) {
            handler.post(new Runnable() {
                @Override
                public void run() {
                    try {
                        String enc = java.net.URLEncoder.encode(projectId, "UTF-8").replace("+", "%20");
                        String url = "http://127.0.0.1:" + activePort + "/api/project/" + enc + "/export";
                        downloadUrlToPublicDownloads(url, projectId + ".zip");
                    } catch (Exception e) {
                        Toast.makeText(MainActivity.this, "Ошибка экспорта: " + e.getMessage(), Toast.LENGTH_LONG).show();
                    }
                }
            });
        }
    }

    private Button makeButton(String text, String bgHex, String fgHex) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.parseColor(fgHex));
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(Color.parseColor(bgHex));
        gd.setCornerRadius(dp(10));
        gd.setStroke(dp(1), Color.parseColor("#2f3646"));
        b.setBackground(gd);
        b.setPadding(dp(14), dp(11), dp(14), dp(11));
        return b;
    }

    private LinearLayout.LayoutParams buttonLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(8);
        return lp;
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateStorageButtonState();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PERM_TERMUX) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                boolean forceInstall = "install".equals(pendingTermuxAction);
                pendingTermuxAction = null;
                launchTermuxMode(forceInstall);
            } else {
                pendingTermuxAction = null;
                Toast.makeText(this, "Нет разрешения Termux. Можно запустить jadx-web вручную в Termux или выбрать автономный режим.", Toast.LENGTH_LONG).show();
            }
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_FILE_CHOOSER) {
            if (filePathCallback == null) return;
            Uri[] results = null;
            if (resultCode == Activity.RESULT_OK && data != null) {
                Uri uri = data.getData();
                if (uri != null) {
                    results = new Uri[]{uri};
                }
            }
            filePathCallback.onReceiveValue(results);
            filePathCallback = null;
        }
    }

    @Override
    public void onBackPressed() {
        if (pageLoaded && webView.canGoBack()) {
            webView.goBack();
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastBackPress < 1800) {
            super.onBackPressed();
        } else {
            lastBackPress = now;
            Toast.makeText(this, "Нажмите «Назад» ещё раз для выхода", Toast.LENGTH_SHORT).show();
        }
    }
}
