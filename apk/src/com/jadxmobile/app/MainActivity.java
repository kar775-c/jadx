package com.jadxmobile.app;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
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

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

public class MainActivity extends Activity {
    private static final int INSTALL_VERSION = 3;
    private static final String PREFS_NAME = "jadx_mobile_installer";
    private static final String KEY_INSTALLED_VER = "installed_version";
    private static final int REQ_FILE_CHOOSER = 1001;
    private static final int REQ_STORAGE_PERM = 1002;

    private WebView webView;
    private LinearLayout installerOverlay;
    private TextView statusText;
    private TextView logText;
    private ProgressBar progressBar;
    private Button btnInstallStart;
    private Button btnStoragePerm;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private volatile boolean pageLoaded = false;
    private volatile boolean installing = false;
    private volatile int activePort = 8765;
    private long lastBackPress = 0L;

    private ValueCallback<Uri[]> filePathCallback;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#14171c"));

        // Full-screen WebView for embedded JADX GUI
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
                    installerOverlay.setVisibility(View.GONE);
                }
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                super.onReceivedError(view, request, error);
                if (request != null && request.isForMainFrame()) {
                    pageLoaded = false;
                    installerOverlay.setVisibility(View.VISIBLE);
                    statusText.setText("Перезапуск локального движка JADX...");
                    runInstallAndLaunch(false);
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

        installerOverlay = buildInstallerOverlay();
        root.addView(installerOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));

        setContentView(root);

        if (isWorkspaceInstalled()) {
            // Already installed: fast-boot embedded server and load UI inside APK
            btnInstallStart.setVisibility(View.GONE);
            runInstallAndLaunch(false);
        } else {
            // First launch: show installer screen (ready for 1-tap install & launch)
            updateStorageButtonState();
            appendLog("Готово к установке локальной среды JADX Mobile.");
            appendLog("Движок: JADX " + JadxEngine.getVersion() + " (встроен в APK, без Termux)");
            appendLog("Плагины: DEX, Smali, Java, XAPK, APKM, AAB, Mappings");
            appendLog("Доступно памяти ART (largeHeap): " + (Runtime.getRuntime().maxMemory() / (1024 * 1024)) + " MB");
        }
    }

    private LinearLayout buildInstallerOverlay() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setBackgroundColor(Color.parseColor("#14171c"));
        int pad = dp(22);
        box.setPadding(pad, dp(42), pad, pad);

        TextView title = new TextView(this);
        title.setText("JADX Mobile");
        title.setTextColor(Color.parseColor("#38bdf8"));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 28);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setGravity(Gravity.CENTER);
        box.addView(title);

        TextView subtitle = new TextView(this);
        subtitle.setText("Автономный установщик и декомпилятор v" + JadxEngine.getVersion() + "\nРаботает полностью внутри APK (без Termux)");
        subtitle.setTextColor(Color.parseColor("#94a3b8"));
        subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        subtitle.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = dp(6);
        subLp.bottomMargin = dp(20);
        box.addView(subtitle, subLp);

        statusText = new TextView(this);
        statusText.setText("Нажмите кнопку ниже для установки и запуска");
        statusText.setTextColor(Color.parseColor("#e2e8f0"));
        statusText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        statusText.setGravity(Gravity.CENTER);
        box.addView(statusText);

        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        progressBar.setProgress(0);
        LinearLayout.LayoutParams pbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(10));
        pbLp.topMargin = dp(12);
        pbLp.bottomMargin = dp(14);
        box.addView(progressBar, pbLp);

        // Installer log box
        ScrollView logScroll = new ScrollView(this);
        GradientDrawable logBg = new GradientDrawable();
        logBg.setColor(Color.parseColor("#0d1015"));
        logBg.setCornerRadius(dp(10));
        logBg.setStroke(dp(1), Color.parseColor("#2f3646"));
        logScroll.setBackground(logBg);
        logScroll.setPadding(dp(12), dp(10), dp(12), dp(10));

        logText = new TextView(this);
        logText.setTextColor(Color.parseColor("#cbd5e1"));
        logText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        logText.setTypeface(Typeface.MONOSPACE);
        logScroll.addView(logText);

        LinearLayout.LayoutParams logLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        logLp.bottomMargin = dp(16);
        box.addView(logScroll, logLp);

        btnInstallStart = makeButton("Установить и открыть JADX", "#38bdf8", "#082032");
        btnInstallStart.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                runInstallAndLaunch(true);
            }
        });
        box.addView(btnInstallStart, buttonLp());

        btnStoragePerm = makeButton("Разрешить доступ к файлам (/sdcard)", "#232834", "#e2e8f0");
        btnStoragePerm.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                requestStorageAccess();
            }
        });
        box.addView(btnStoragePerm, buttonLp());

        return box;
    }

    private boolean isWorkspaceInstalled() {
        SharedPreferences sp = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        int ver = sp.getInt(KEY_INSTALLED_VER, 0);
        File idx = new File(new File(getFilesDir(), "www"), "index.html");
        return ver >= INSTALL_VERSION && idx.isFile();
    }

    private void runInstallAndLaunch(final boolean showSteps) {
        if (installing) return;
        installing = true;
        handler.post(new Runnable() {
            @Override
            public void run() {
                btnInstallStart.setEnabled(false);
                progressBar.setProgress(10);
                statusText.setText(showSteps ? "Установка компонентов JADX Mobile..." : "Запуск встроенного движка JADX...");
            }
        });

        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    // Step 1: Unpack UI assets into app private storage
                    setStep(25, "Распаковка интерфейса в память приложения...");
                    File wwwDir = new File(getFilesDir(), "www");
                    wwwDir.mkdirs();
                    unpackAsset("www/index.html", new File(wwwDir, "index.html"));

                    // Step 2: Create workspace directories
                    setStep(45, "Инициализация рабочих каталогов...");
                    new File(getFilesDir(), "projects").mkdirs();
                    new File(getFilesDir(), "uploads").mkdirs();
                    new File(getFilesDir(), "jadx-config").mkdirs();
                    new File(getCacheDir(), "jadx-cache").mkdirs();
                    new File(getCacheDir(), "jadx-tmp").mkdirs();
                    JadxEngine.configureSystemProperties(MainActivity.this);

                    // Step 3: Verify embedded JADX engine and plugins
                    setStep(65, "Проверка встроенного движка JADX " + JadxEngine.getVersion() + "...");
                    int pluginCount = JadxEngine.createBundledPlugins().size();
                    appendLog("Загружено встроенных плагинов JADX: " + pluginCount);

                    SharedPreferences sp = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
                    sp.edit().putInt(KEY_INSTALLED_VER, INSTALL_VERSION).apply();

                    // Step 4: Start dedicated :engine Foreground Service and wait for local HTTP server
                    setStep(85, "Запуск изолированного процесса движка JADX...");
                    startForegroundServerService();
                    int port = waitForEngineServer(10000);
                    if (port <= 0) {
                        // Fallback: start in-process if OS blocked background service start
                        appendLog("Фоновый процесс не ответил, запуск встроенного сервера напрямую...");
                        port = JadxServerService.ensureStarted(MainActivity.this);
                    }
                    activePort = port;
                    appendLog("Локальный сервер запущен на http://127.0.0.1:" + port);

                    // Step 5: Open embedded WebView UI
                    setStep(100, "Открытие интерфейса JADX...");
                    final String url = "http://127.0.0.1:" + port + "/";
                    handler.post(new Runnable() {
                        @Override
                        public void run() {
                            installing = false;
                            webView.loadUrl(url);
                        }
                    });
                } catch (final Throwable t) {
                    installing = false;
                    handler.post(new Runnable() {
                        @Override
                        public void run() {
                            statusText.setText("Ошибка запуска: " + t.getMessage());
                            appendLog("ERROR: " + t.getClass().getSimpleName() + ": " + t.getMessage());
                            btnInstallStart.setVisibility(View.VISIBLE);
                            btnInstallStart.setEnabled(true);
                            btnInstallStart.setText("Повторить установку и запуск");
                        }
                    });
                }
            }
        }, "JadxInstaller").start();
    }

    private void startForegroundServerService() {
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

    private int readSavedPort() {
        try {
            File f = new File(getFilesDir(), "server_port.txt");
            if (f.isFile()) {
                byte[] buf = new byte[32];
                try (java.io.FileInputStream fis = new java.io.FileInputStream(f)) {
                    int n = fis.read(buf);
                    if (n > 0) {
                        int p = Integer.parseInt(new String(buf, 0, n, java.nio.charset.StandardCharsets.UTF_8).trim());
                        if (p >= 1024 && p <= 65535) return p;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return 8765;
    }

    private boolean probeServerPort(int port) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/api/status").openConnection();
            conn.setConnectTimeout(400);
            conn.setReadTimeout(400);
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
            int p = readSavedPort();
            if (probeServerPort(p)) return p;
            if (p != 8765 && probeServerPort(8765)) return 8765;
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
                logText.setText(cur.isEmpty() ? line : (cur + "\n" + line));
            }
        });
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
            btnStoragePerm.setText("Доступ к файлам (/sdcard) разрешён ✓");
            btnStoragePerm.setEnabled(false);
        } else {
            btnStoragePerm.setText("Разрешить доступ к файлам (/sdcard)");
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
                Toast.makeText(this, "Откройте настройки приложения и выдайте доступ к файлам", Toast.LENGTH_LONG).show();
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
                    ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(ClipData.newPlainText("jadx", text));
                    }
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
        public void restartEngine() {
            handler.post(new Runnable() {
                @Override
                public void run() {
                    startForegroundServerService();
                    Toast.makeText(MainActivity.this, "Перезапуск движка JADX...", Toast.LENGTH_SHORT).show();
                }
            });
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
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(Color.parseColor(bgHex));
        gd.setCornerRadius(dp(10));
        gd.setStroke(dp(1), Color.parseColor("#2f3646"));
        b.setBackground(gd);
        b.setPadding(dp(16), dp(12), dp(16), dp(12));
        return b;
    }

    private LinearLayout.LayoutParams buttonLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(10);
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
