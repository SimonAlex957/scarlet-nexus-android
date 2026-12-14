package io.github.solberlight.scarletnexus;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.util.Locale;

/** Start screen: locates or imports Scarlet Nexus PC data and launches the game. */
public class Launcher extends Activity {
    private static final int PICK_FOLDER = 1, PICK_PACK = 2;
    static final String PREFS = "snport";
    static final String PREF_FULL_RES = "full_res";
    private TextView status;
    private ProgressBar bar;
    private Button play, importBtn, packBtn, clearJitBtn, steamBtn, downloadBtn;
    /** True once the executable in gameDir is a Steam build this port supports (see GameImporter.KNOWN_TEXT_SHA256). */
    private volatile boolean buildOk;
    private volatile AlertDialog qrDialog;
    private android.os.ParcelFileDescriptor packFd;
    private GameImporter importer;
    private volatile SteamAuthSession authSession;
    private volatile SteamDepotDownloader depotDownloader;
    private volatile boolean steamBusy;
    private volatile boolean steamCancelRequested;
    private final Handler ui = new Handler(Looper.getMainLooper());

    /** Where the game data is imported to (Launcher import, USB copy). */
    static File importDir(Activity a) { return new File(a.getExternalFilesDir(null), "game"); }
    /** Where Plum Hub's store puts the app's companion files (its OBB folder). */
    static File obbDir(Activity a) { return a.getObbDir(); }
    /**
     * The game data the game runs from: the imported copy in internal storage, else a copy in this app's
     * folder on an SD card (Android/data/&lt;package&gt;/files/game, e.g. pushed over USB), else the OBB download.
     */
    static File gameDir(Activity a) {
        File imp = importDir(a);
        if (GameImporter.installed(imp)) return imp;
        File[] ext = a.getExternalFilesDirs(null);
        for (int i = 1; ext != null && i < ext.length; i++) {
            if (ext[i] == null) continue;
            File sd = new File(ext[i], "game");
            if (GameImporter.installed(sd)) return sd;
        }
        File obb = obbDir(a);
        if (obb != null && GameImporter.installed(obb)) return obb;
        return imp;
    }
    static File userDir(Activity a) { return new File(a.getExternalFilesDir(null), "user"); }
    static File jitCacheDir(Activity a) { return new File(userDir(a), "jit_cache"); }

    /**
     * CPU features the native code is compiled for (tools/build_android_so.sh and jit/.cargo/config.toml:
     * ARMv8.2-A with FP16, RCpc and dot product), as /proc/cpuinfo names them. Without them the game
     * would crash with an illegal instruction, so the launcher won't start it.
     */
    private static final String[] CPU_FEATURES = { "atomics", "asimdrdm", "crc32", "fphp", "asimdhp", "lrcpc", "asimddp" };
    private static String missingCpu;

    /** The required CPU features this device lacks, space-separated; "" if none (or if /proc/cpuinfo can't be read). */
    static synchronized String missingCpuFeatures() {
        if (missingCpu != null) return missingCpu;
        java.util.Set<String> have = new java.util.HashSet<>();
        try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader("/proc/cpuinfo"))) {
            for (String line; (line = r.readLine()) != null; ) {
                int c = line.indexOf(':');
                if (!line.startsWith("Features") || c < 0) continue;
                for (String f : line.substring(c + 1).trim().split("\\s+")) have.add(f);
            }
        } catch (java.io.IOException | RuntimeException e) {
            have.clear();
        }
        StringBuilder miss = new StringBuilder();
        if (!have.isEmpty()) {
            for (String f : CPU_FEATURES) if (!have.contains(f)) miss.append(miss.length() > 0 ? " " : "").append(f);
        }
        return missingCpu = miss.toString();
    }

    private int dp(int v) { return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()); }

    private static long dirSize(File f) {
        if (f == null || !f.exists()) return 0L;
        if (f.isFile()) return f.length();
        File[] list = f.listFiles();
        if (list == null) return 0L;
        long s = 0L;
        for (File c : list) s += dirSize(c);
        return s;
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        File[] list = f.listFiles();
        if (list != null) for (File c : list) deleteRecursive(c);
        f.delete();
    }

    private void updateJitCacheButton() {
        if (clearJitBtn == null) return;
        long bytes = dirSize(jitCacheDir(this));
        String sz = bytes <= 0L
                ? getString(R.string.status_jit_cache_empty)
                : String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
        clearJitBtn.setText(getString(R.string.btn_clear_jit_cache, sz));
        clearJitBtn.setEnabled(bytes > 0L);
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        if (!isTaskRoot() && Intent.ACTION_MAIN.equals(getIntent().getAction())
                && getIntent().hasCategory(Intent.CATEGORY_LAUNCHER)) {
            finish();
            return;
        }
        importDir(this).mkdirs();
        userDir(this).mkdirs();
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(32), dp(28), dp(32), dp(28));
        col.setBackgroundColor(Color.rgb(18, 24, 20));

        TextView title = new TextView(this);
        title.setText(R.string.app_name);
        title.setTextColor(Color.rgb(232, 184, 109));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 34);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        col.addView(title);
        TextView sub = new TextView(this);
        sub.setText(getString(BuildConfig.LAZY_JIT ? R.string.subtitle_lazy : R.string.subtitle_aot, BuildConfig.VERSION_NAME));
        sub.setTextColor(Color.rgb(168, 184, 172));
        sub.setPadding(0, 0, 0, dp(20));
        col.addView(sub);

        status = new TextView(this);
        status.setTextColor(Color.rgb(232, 238, 232));
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        status.setPadding(0, 0, 0, dp(12));
        col.addView(status);
        bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        bar.setVisibility(View.GONE);
        col.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(14)));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(12), 0, 0);
        play = new Button(this);
        play.setText(R.string.btn_play);
        play.setOnClickListener(v -> startGame());
        importBtn = new Button(this);
        importBtn.setText(R.string.btn_import_folder);
        importBtn.setOnClickListener(v -> pickFolder());
        packBtn = new Button(this);
        packBtn.setText(R.string.btn_import_pack);
        packBtn.setOnClickListener(v -> pickPack());
        LinearLayout.LayoutParams wp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        row.addView(play, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.8f));
        row.addView(importBtn, wp);
        row.addView(packBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f));
        col.addView(row);

        steamBtn = new Button(this);
        steamBtn.setText(R.string.btn_steam_sign_in);
        steamBtn.setVisibility(View.GONE);
        steamBtn.setOnClickListener(v -> signInWithSteam());
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sp.topMargin = dp(8);
        col.addView(steamBtn, sp);

        downloadBtn = new Button(this);
        downloadBtn.setText(R.string.btn_download_steam);
        downloadBtn.setVisibility(View.GONE);
        downloadBtn.setOnClickListener(v -> {
            steamCancelRequested = true;
            if (depotDownloader != null) {
                depotDownloader.cancel();
                status.setText(R.string.status_download_cancelling);
            } else if (authSession != null) {
                new Thread(authSession::abort, "steam-auth-abort").start();
                status.setText(R.string.status_download_cancelling);
            } else if (steamBusy) {
                if (qrDialog != null) qrDialog.dismiss();
                finishSteamDownload(getString(R.string.imp_cancelled));
            } else {
                downloadFromSteam();
            }
        });
        col.addView(downloadBtn, sp);

        CheckBox fullRes = new CheckBox(this);
        fullRes.setText(getString(R.string.cb_full_res, GameActivity.RENDER_MAX));
        fullRes.setTextColor(Color.rgb(232, 238, 232));
        fullRes.setPadding(dp(4), dp(12), 0, 0);
        fullRes.setChecked(getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(PREF_FULL_RES, false));
        fullRes.setOnCheckedChangeListener((v, on) ->
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(PREF_FULL_RES, on).apply());
        col.addView(fullRes);

        if (BuildConfig.LAZY_JIT) {
            clearJitBtn = new Button(this);
            clearJitBtn.setOnClickListener(v -> {
                deleteRecursive(jitCacheDir(this));
                updateJitCacheButton();
                status.setText(R.string.status_jit_cache_cleared);
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(8);
            col.addView(clearJitBtn, lp);
            updateJitCacheButton();
        }

        TextView help = new TextView(this);
        help.setTextColor(Color.rgb(156, 172, 160));
        help.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        help.setPadding(0, dp(20), 0, 0);
        help.setText(getString(R.string.help_text,
                importDir(this).getAbsolutePath(),
                obbDir(this) != null ? obbDir(this).getAbsolutePath() : "Android/obb/io.github.solberlight.scarletnexus",
                userDir(this).getAbsolutePath()));
        col.addView(help);

        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        sv.setBackgroundColor(Color.rgb(18, 24, 20));
        sv.addView(col);
        setContentView(sv);
        refresh();
    }

    @Override protected void onResume() {
        super.onResume();
        updateJitCacheButton();
        if (play != null && importer == null && !steamBusy) refresh();
    }

    private void refresh() {
        String missing = missingCpuFeatures();
        if (!missing.isEmpty()) {
            play.setEnabled(false);
            steamBtn.setVisibility(View.GONE);
            status.setText(getString(R.string.status_cpu_unsupported, missing));
            return;
        }
        boolean ok = GameImporter.installed(gameDir(this));
        File pack = ok ? null : GameImporter.findPack(obbDir(this), GameImporter.HUB_FALLBACK);
        if (pack != null && importer == null) { unpack(pack, pack::delete); return; }
        play.setEnabled(false);
        if (!ok) {
            steamBtn.setVisibility(View.GONE);
            downloadBtn.setVisibility(View.VISIBLE);
            status.setText(R.string.status_no_data);
            return;
        }
        downloadBtn.setVisibility(View.GONE);
        status.setText(R.string.status_checking_files);
        File exe = new File(gameDir(this), GameImporter.MAIN_EXE);
        new Thread(() -> {
            boolean known = GameImporter.KNOWN_TEXT_SHA256.contains(cachedTextSha(exe));
            ui.post(() -> showReadiness(known));
        }, "build-check").start();
    }

    /** The .text hash of [exe], cached by path, size and modification time (hashing 58 MB takes a moment). */
    private String cachedTextSha(File exe) {
        SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
        String key = exe.getAbsolutePath() + "|" + exe.length() + "|" + exe.lastModified();
        if (key.equals(p.getString("text_sha_key", null))) return p.getString("text_sha", null);
        String sha = GameImporter.textSha256(exe);
        p.edit().putString("text_sha_key", key).putString("text_sha", sha).apply();
        return sha;
    }

    private void showReadiness(boolean known) {
        downloadBtn.setVisibility(View.GONE);
        buildOk = known;
        if (!known) {
            steamBtn.setVisibility(View.GONE);
            status.setText(R.string.status_build_unknown);
            return;
        }
        steamBtn.setVisibility(View.VISIBLE);
        if (SteamOwnership.verified(this)) {
            steamBtn.setText(R.string.btn_steam_sign_in_again);
            status.setText(getString(R.string.status_ready_owned, SteamOwnership.account(this)));
            play.setEnabled(true);
        } else {
            steamBtn.setText(R.string.btn_steam_sign_in);
            status.setText(R.string.status_need_steam);
        }
    }

    private void downloadFromSteam() {
        if (steamBusy) return;
        steamBusy = true;
        steamCancelRequested = false;
        play.setEnabled(false);
        importBtn.setEnabled(false);
        packBtn.setEnabled(false);
        steamBtn.setEnabled(false);
        downloadBtn.setEnabled(true);
        downloadBtn.setText(R.string.btn_cancel_download);
        bar.setVisibility(View.VISIBLE);
        bar.setProgress(0);

        new Thread(() -> {
            SteamTokenStore.Credentials credentials;
            try {
                credentials = SteamTokenStore.load(this);
            } catch (Exception e) {
                ui.post(() -> finishSteamDownload(getString(R.string.status_steam_session_error, e.getMessage())));
                return;
            }
            if (steamCancelRequested) {
                ui.post(() -> finishSteamDownload(getString(R.string.imp_cancelled)));
                return;
            }
            if (credentials == null) {
                ui.post(this::beginSteamLogin);
            } else {
                ui.post(() -> showSteamDownloadOptions(credentials));
            }
        }, "steam-download-start").start();
    }

    private void showSteamDownloadOptions(SteamTokenStore.Credentials credentials) {
        qrDialog = new AlertDialog.Builder(this)
                .setTitle(getString(R.string.steam_saved_account, credentials.account))
                .setItems(new CharSequence[] {
                        getString(R.string.btn_resume_download),
                        getString(R.string.btn_steam_switch_account)
                }, (dialog, which) -> {
                    if (which == 0) {
                        new Thread(() -> runSteamDownload(credentials), "steam-download").start();
                    } else {
                        SteamTokenStore.clear(this);
                        beginSteamLogin();
                    }
                })
                .setOnCancelListener(dialog -> finishSteamDownload(getString(R.string.imp_cancelled)))
                .show();
    }

    private void beginSteamLogin() {
        SteamAuthSession session = new SteamAuthSession();
        authSession = session;
        ImageView qr = new ImageView(this);
        TextView text = new TextView(this);
        text.setText(R.string.steam_download_qr_text);
        text.setPadding(0, dp(12), 0, 0);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(24), dp(16), dp(24), dp(8));
        box.addView(qr, new LinearLayout.LayoutParams(dp(220), dp(220)));
        box.addView(text);
        final boolean[] cancelled = { false };
        qrDialog = new AlertDialog.Builder(this)
                .setTitle(R.string.qr_title)
                .setView(box)
                .setNegativeButton(R.string.qr_cancel, (d, w) -> {
                    cancelled[0] = true;
                    new Thread(session::abort, "steam-auth-abort").start();
                })
                .setOnCancelListener(d -> {
                    cancelled[0] = true;
                    new Thread(session::abort, "steam-auth-abort").start();
                })
                .show();

        new Thread(() -> {
            SteamAuthSession.Result result = null;
            String failure = null;
            try {
                result = session.loginViaQr(new SteamAuthSession.Listener() {
                    @Override public void onQr(String url) {
                        ui.post(() -> qr.setImageBitmap(qrBitmap(url, dp(220))));
                    }
                    @Override public void onStatus(String message) {
                        ui.post(() -> text.setText(message));
                    }
                });
            } catch (Exception e) {
                if (!cancelled[0]) failure = String.valueOf(e.getMessage());
            } finally {
                authSession = null;
            }
            if (cancelled[0] || steamCancelRequested) {
                ui.post(() -> finishSteamDownload(getString(R.string.imp_cancelled)));
                return;
            }
            if (result == null) {
                final String message = failure == null ? "unknown error" : failure;
                ui.post(() -> finishSteamDownload(getString(R.string.status_steam_error, message)));
                return;
            }
            try {
                SteamTokenStore.save(this, result.getAccountName(), result.getRefreshToken());
                runSteamDownload(new SteamTokenStore.Credentials(result.getAccountName(), result.getRefreshToken()));
            } catch (Exception e) {
                ui.post(() -> finishSteamDownload(getString(R.string.status_steam_session_error, e.getMessage())));
            }
        }, "steam-qr-login").start();
    }

    private void runSteamDownload(SteamTokenStore.Credentials credentials) {
        SteamDepotDownloader downloader = new SteamDepotDownloader(credentials.account, credentials.refreshToken);
        depotDownloader = downloader;
        String message = null;
        SteamDepotDownloader.Result result = null;
        boolean connected = false;
        try {
            ui.post(() -> status.setText(getString(R.string.status_connecting_steam, credentials.account)));
            downloader.connect();
            connected = true;
            result = downloader.download(importDir(this), new SteamDepotDownloader.ProgressListener() {
                private final java.util.concurrent.atomic.AtomicInteger lastPercent =
                        new java.util.concurrent.atomic.AtomicInteger(-1);
                @Override public void onProgress(SteamDepotDownloader.Progress p) {
                    while (true) {
                        int previous = lastPercent.get();
                        if (p.getPercent() <= previous) return;
                        if (lastPercent.compareAndSet(previous, p.getPercent())) break;
                    }
                    ui.post(() -> {
                        bar.setProgress(p.getPercent() * 10);
                        status.setText(getString(R.string.progress_downloading_steam,
                                p.getPercent(), p.getCompletedFiles(), p.getTotalFiles(), p.getCurrentFile()));
                    });
                }
                @Override public void onStatus(String text) {
                    ui.post(() -> status.setText(text));
                }
            });
            if (!GameImporter.installed(importDir(this))) {
                throw new IllegalStateException(getString(R.string.status_download_incomplete));
            }
            File exe = new File(importDir(this), GameImporter.MAIN_EXE);
            if (!GameImporter.KNOWN_TEXT_SHA256.contains(cachedTextSha(exe))) {
                throw new IllegalStateException(getString(R.string.status_build_unknown));
            }
        } catch (Exception e) {
            message = String.valueOf(e.getMessage());
            if (!connected && message.contains("sign-in failed")) SteamTokenStore.clear(this);
        } finally {
            downloader.disconnect();
            depotDownloader = null;
        }
        final SteamDepotDownloader.Result downloaded = result;
        final String error = message;
        ui.post(() -> {
            if (error == null && downloaded != null) {
                SteamOwnership.remember(this,
                        new SteamOwnership.Outcome(true, downloaded.getSteamId(), downloaded.getAccountName()));
                finishSteamDownload(getString(R.string.status_download_complete));
                refresh();
            } else {
                finishSteamDownload(steamCancelRequested
                        ? getString(R.string.imp_cancelled)
                        : getString(R.string.status_steam_error, error));
            }
        });
    }

    private void finishSteamDownload(String message) {
        steamBusy = false;
        if (qrDialog != null) qrDialog.dismiss();
        qrDialog = null;
        bar.setVisibility(View.GONE);
        importBtn.setEnabled(true);
        packBtn.setEnabled(true);
        steamBtn.setEnabled(true);
        downloadBtn.setEnabled(true);
        downloadBtn.setText(R.string.btn_download_steam);
        status.setText(message);
    }

    /** Steam QR sign-in; keeps only whether the account owns the game (see SteamOwnership). */
    private void signInWithSteam() {
        ImageView qr = new ImageView(this);
        TextView text = new TextView(this);
        text.setText(R.string.qr_text);
        text.setPadding(0, dp(12), 0, 0);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(24), dp(16), dp(24), dp(8));
        box.addView(qr, new LinearLayout.LayoutParams(dp(220), dp(220)));
        box.addView(text);
        final boolean[] cancelled = { false };
        qrDialog = new AlertDialog.Builder(this)
                .setTitle(R.string.qr_title)
                .setView(box)
                .setNegativeButton(R.string.qr_cancel, (d, w) -> cancelled[0] = true)
                .setOnCancelListener(d -> cancelled[0] = true)
                .show();
        new Thread(() -> {
            String error = null;
            SteamOwnership.Outcome outcome = null;
            try {
                SteamOwnership.QrSession s = SteamOwnership.begin();
                final String firstUrl = s.url;
                ui.post(() -> qr.setImageBitmap(qrBitmap(firstUrl, dp(220))));
                long deadline = System.currentTimeMillis() + 5 * 60 * 1000L;
                while (!cancelled[0] && outcome == null && System.currentTimeMillis() < deadline) {
                    Thread.sleep(s.intervalSeconds * 1000L);
                    try {
                        outcome = SteamOwnership.poll(s);
                    } catch (SteamOwnership.ExpiredException e) {
                        s = SteamOwnership.begin();
                        final String url = s.url;
                        ui.post(() -> qr.setImageBitmap(qrBitmap(url, dp(220))));
                    }
                }
                if (outcome == null && !cancelled[0]) error = getString(R.string.qr_expired);
            } catch (java.io.IOException e) {
                error = String.valueOf(e.getMessage());
            } catch (InterruptedException e) {
                return;
            }
            final SteamOwnership.Outcome o = outcome;
            final String err = error;
            ui.post(() -> {
                if (qrDialog != null) qrDialog.dismiss();
                qrDialog = null;
                if (cancelled[0]) return;
                if (o != null && o.owned) {
                    SteamTokenStore.clear(this);
                    SteamOwnership.remember(this, o);
                    refresh();
                } else if (o != null) {
                    SteamTokenStore.clear(this);
                    SteamOwnership.forget(this);
                    status.setText(getString(R.string.status_not_owned, o.account));
                    play.setEnabled(false);
                } else {
                    status.setText(getString(R.string.status_steam_error, err));
                }
            });
        }, "steam-sign-in").start();
    }

    private static Bitmap qrBitmap(String text, int size) {
        try {
            com.google.zxing.common.BitMatrix m = new com.google.zxing.qrcode.QRCodeWriter()
                    .encode(text, com.google.zxing.BarcodeFormat.QR_CODE, size, size);
            Bitmap b = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            for (int y = 0; y < size; y++)
                for (int x = 0; x < size; x++) b.setPixel(x, y, m.get(x, y) ? Color.BLACK : Color.WHITE);
            return b;
        } catch (com.google.zxing.WriterException e) {
            return null;
        }
    }

    private void unpack(File pack, Runnable afterwards) {
        play.setEnabled(false);
        importBtn.setEnabled(false);
        packBtn.setEnabled(false);
        bar.setVisibility(View.VISIBLE);
        importer = new GameImporter(this, obbDir(this), (file, done, total, bps) -> ui.post(() -> {
            bar.setProgress(total > 0 ? (int) (done * 1000 / total) : 0);
            String rate = bps > 0 ? String.format(Locale.ROOT, " (%.0f MB/s)", bps / 1e6) : "";
            status.setText(getString(R.string.progress_extracting, file, done / 1e9, total / 1e9, rate));
        }));
        final GameImporter imp = importer;
        final android.os.ParcelFileDescriptor pfd = packFd;
        new Thread(() -> {
            GameImporter.Result r;
            if (pfd != null) {
                try (java.io.FileInputStream fis = new java.io.FileInputStream(pfd.getFileDescriptor())) {
                    r = imp.extractPack(fis.getChannel(), afterwards);
                } catch (Exception e) {
                    r = new GameImporter.Result(false, getString(R.string.imp_extract_failed, String.valueOf(e.getMessage())));
                }
            } else {
                r = imp.extractPack(pack, afterwards);
            }
            final GameImporter.Result res = r;
            ui.post(() -> {
                importer = null;
                if (packFd != null) { try { packFd.close(); } catch (Exception ignored) { } packFd = null; }
                bar.setVisibility(View.GONE);
                importBtn.setEnabled(true);
                packBtn.setEnabled(true);
                boolean ok = GameImporter.installed(gameDir(this));
                play.setEnabled(ok);
                status.setText(ok ? getString(R.string.status_ready_to_play, res.message) : res.message);
            });
        }, "unpack").start();
    }

    private void startGame() {
        if (!buildOk || !SteamOwnership.verified(this)) { refresh(); return; }
        startActivity(new Intent(this, GameActivity.class));
    }

    private void pickPack() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[] { "application/zip", "application/x-zip-compressed", "application/octet-stream" });
        startActivityForResult(i, PICK_PACK);
    }

    private void pickFolder() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        startActivityForResult(i, PICK_FOLDER);
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == PICK_PACK && res == RESULT_OK && data != null && data.getData() != null) {
            Uri doc = data.getData();
            try {
                packFd = getContentResolver().openFileDescriptor(doc, "r");
                if (packFd == null) { status.setText(R.string.status_pack_unreadable); return; }
                unpack(null, () -> {
                    try { android.provider.DocumentsContract.deleteDocument(getContentResolver(), doc); } catch (Exception ignored) { }
                });
            } catch (Exception e) {
                status.setText(getString(R.string.status_pack_unreadable_err, String.valueOf(e.getMessage())));
            }
            return;
        }
        if (req != PICK_FOLDER || res != RESULT_OK || data == null || data.getData() == null) return;
        Uri tree = data.getData();
        play.setEnabled(false);
        importBtn.setEnabled(false);
        packBtn.setEnabled(false);
        bar.setVisibility(View.VISIBLE);
        importer = new GameImporter(this, importDir(this), (file, done, total, bps) -> ui.post(() -> {
            bar.setProgress(total > 0 ? (int) (done * 1000 / total) : 0);
            String rate = bps > 0 ? String.format(Locale.ROOT, " (%.0f MB/s)", bps / 1e6) : "";
            status.setText(getString(R.string.progress_copying, file, done / 1e9, total / 1e9, rate));
        }));
        new Thread(() -> {
            GameImporter.Result r = importer.importTree(tree);
            ui.post(() -> {
                importer = null;
                bar.setVisibility(View.GONE);
                importBtn.setEnabled(true);
                packBtn.setEnabled(true);
                refresh();
                if (!r.ok || !GameImporter.installed(gameDir(this))) status.setText(r.message);
                else status.setText(getString(R.string.status_ready_to_play, r.message));
            });
        }, "import").start();
    }
}
