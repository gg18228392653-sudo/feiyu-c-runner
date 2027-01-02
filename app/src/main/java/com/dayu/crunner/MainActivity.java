package com.dayu.crunner;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.pm.PackageManager;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.UriPermission;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.content.res.ColorStateList;
import android.widget.ImageButton;
import android.net.Uri;
import android.os.Bundle;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.OpenableColumns;
import android.util.AtomicFile;
import android.text.Editable;
import android.text.InputFilter;
import android.text.TextWatcher;
import android.view.ContextThemeWrapper;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

public final class MainActivity extends Activity {
    private static final int OPEN_DOCUMENT = 100, CREATE_DOCUMENT = 101, NOTIFICATION_PERMISSION = 102;
    private static final int MAX_RECENT = 32;
    private static final int MAX_SOURCE_BYTES = 2 * 1024 * 1024, MAX_OUTPUT = 65536, MAX_DIAGNOSTICS = 200;

    private enum RunState { IDLE, STARTING, RUNNING, STOPPING, STOPPED, DONE, COMPILE_ERROR, FAILED }
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final ExecutorService inputWorker = Executors.newSingleThreadExecutor();
    private final ExecutorService historyWorker = Executors.newSingleThreadExecutor();
    private final ArrayList<RecentDocument> recentDocuments = new ArrayList<>();
    private final StringBuilder output = new StringBuilder(), pendingDiagnostic = new StringBuilder();
    private final ConsoleColors consoleColors = new ConsoleColors();
    private String outputFooter = "";
    private final ArrayList<CompilerDiagnostic> diagnostics = new ArrayList<>();
    private final Map<Integer, CompilerDiagnostic.Severity> marks = new HashMap<>();
    private final Runnable saveTask = this::saveDraft;
    private final Runnable highlightTask = this::highlight;
    private final Runnable timer = new Runnable() {
        @Override public void run() {
            updateElapsed();
            if (isActive()) main.postDelayed(this, 1000);
        }
    };
    private SharedPreferences prefs;
    private WorkspaceTheme colors;
    private FrameLayout root;
    private LinearLayout workspace, drawer, settings, problemList;
    private View drawerScrim, settingsScrim, inputRow;
    private SourceEditor editor;
    private SourceEditor diffEditor;
    private EditorGutter diffGutter;
    private LinearLayout editorRow;
    private LinearLayout diffRow;
    private Button applyButton;
    private AgentPreview agentPreview;
    private EditorGutter gutter;
    private AiPanel ai;
    private WorkbenchSplit panes;
    private TextView fileLabel, consoleText, runState, elapsed, problemsEmpty;
    private TextView updateStatus;
    private TextView updateProgressPhase, updateProgressPercent, updateProgressDetail;
    private ProgressBar updateProgressBar;
    private AlertDialog updateDialog;
    private ImageButton run, send, fileButton, settingsButton, undoButton, redoButton;
    private Button outputTab, problemsTab;
    private EditText terminalInput;
    private ScrollView consoleScroll, problemsScroll;
    private String currentName = "main.c", localName, runSource;
    private Uri document;
    private int fontSize, themeMode, exitCode;
    private boolean dirty, replacing, problemPanel, pendingOverflow, settingsOpen;
    private boolean symbolsEnabled;
    private boolean runExpectsInput;
    private boolean updateDownloading;
    private boolean compactChrome;
    private String updateProgressStage = "";
    private long updateProgressSampleAt, updateProgressSampleBytes, updateProgressSpeed;
    private NativeCompiler.Session session;
    private RunState state = RunState.IDLE;
    private long started, duration;
    private volatile boolean destroyed;
    private volatile long runGeneration;
    private long sourceRevision;

    private static final class AgentPreview {
        final String source, updated;
        final long revision;
        final AgentDiff diff;

        AgentPreview(String source, long revision, String updated) {
            this.source = source;
            this.revision = revision;
            this.updated = updated;
            diff = new AgentDiff(source, updated);
        }
    }

    @Override public void onCreate(Bundle bundle) {
        super.onCreate(bundle);
        prefs = getSharedPreferences("state", MODE_PRIVATE);
        compactChrome = getResources().getConfiguration().screenHeightDp < 480;
        themeMode = prefs.getInt("theme_mode", prefs.contains("light") ? (prefs.getBoolean("light", false) ? 1 : 2) : 0);
        fontSize = Math.max(12, Math.min(24, prefs.getInt("font", 16)));
        symbolsEnabled = prefs.getBoolean("symbols", false);
        currentName = prefs.getString("name", "main.c");
        localName = prefs.getString("local_file", null);
        if (localName == null && !prefs.contains("document") && isLocalSource(currentName)) localName = currentName;
        String uri = prefs.getString("document", "");
        if (!uri.isEmpty()) document = Uri.parse(uri);
        dirty = prefs.getBoolean("dirty", false);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        buildWorkspace(readDraft(), prefs.getInt("caret", 0), prefs.getInt("caret_end", 0),
                prefs.getInt("scroll_x", 0), prefs.getInt("scroll_y", 0), "", false);
        restoreRecentDocuments();
        boolean fromUpdate = handleUpdateIntent(getIntent());
        if (prefs.getBoolean("auto_update", true)) {
            UpdateCheckJob.schedule(this);
            requestUpdateNotificationPermission();
            if (!fromUpdate) checkForUpdates(false);
        } else UpdateCheckJob.cancel(this);
    }

    @Override protected void onResume() {
        super.onResume();
        AppUpdater.resumePendingInstall(this);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleUpdateIntent(intent);
    }

    @Override protected void onPause() {
        main.removeCallbacks(saveTask);
        saveDraft();
        super.onPause();
    }

    @Override protected void onDestroy() {
        destroyed = true;
        if (updateDialog != null) updateDialog.dismiss();
        if (ai != null) ai.dispose();
        main.removeCallbacksAndMessages(null);
        if (session != null) session.stop();
        inputWorker.shutdownNow();
        historyWorker.shutdownNow();
        worker.shutdown();
        super.onDestroy();
    }

    @Override public void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config);
        if (themeMode == 0 && colors.light != isLight()) refreshTheme();
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getKeyCode() == KeyEvent.KEYCODE_ESCAPE && event.hasNoModifiers()
                && (settingsOpen || drawer != null || ai != null && ai.isOpen() || agentPreview != null)) {
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) onBackPressed();
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    @Override public void onBackPressed() {
        if (settingsOpen) closeSettings();
        else if (drawer != null) closeDrawer();
        else if (ai != null && ai.isOpen()) ai.back();
        else if (agentPreview != null) cancelAgentPreview();
        else super.onBackPressed();
    }

    private boolean isLight() {
        return themeMode == 1 || themeMode == 0 &&
                (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) != Configuration.UI_MODE_NIGHT_YES;
    }

    private String text(String zh, String en) {
        return getResources().getConfiguration().getLocales().get(0).getLanguage().equals("zh") ? zh : en;
    }

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
    private Context themed() { return new ContextThemeWrapper(this, colors.light ? R.style.AppThemeLight : R.style.AppThemeDark); }

    private void refreshTheme() {
        boolean reopen = settingsOpen;
        boolean reopenAi = ai != null && ai.isOpen();
        SourceEditor oldEditor = editor;
        boolean consoleFocus = terminalInput.hasFocus();
        boolean editorFocus = editor.hasFocus();
        String input = terminalInput.getText().toString();
        long revision = sourceRevision;
        buildWorkspace(editor.getText().toString(), editor.getSelectionStart(), editor.getSelectionEnd(),
                editor.getScrollX(), editor.getScrollY(), input, editorFocus);
        sourceRevision = revision;
        editor.inheritHistory(oldEditor);
        showAgentDiff();
        if (reopen) showSettings();
        else if (reopenAi) ai.show();
        else if (consoleFocus && terminalInput.isEnabled()) terminalInput.requestFocus();
    }

    private void buildWorkspace(String code, int start, int end, int x, int y, String input, boolean focusEditor) {
        if (ai != null) ai.dispose();
        colors = new WorkspaceTheme(isLight());
        drawer = null;
        drawerScrim = null;
        settingsScrim = null;
        settings = null;
        settingsOpen = false;
        getWindow().setStatusBarColor(colors.chrome);
        getWindow().setNavigationBarColor(colors.panel);
        getWindow().getDecorView().setSystemUiVisibility(colors.light
                ? View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR : 0);
        root = new FrameLayout(this);
        root.setBackgroundColor(colors.chrome);
        root.setPointerIcon(android.view.PointerIcon.getSystemIcon(this, android.view.PointerIcon.TYPE_DEFAULT));
        workspace = column();
        workspace.setFocusableInTouchMode(true);
        workspace.setDefaultFocusHighlightEnabled(false);
        root.addView(workspace, new FrameLayout.LayoutParams(-1, -1));
        setContentView(root);
        ai = new AiPanel(this, root, colors, new AiPanel.AgentCodeAccess() {
            @Override public String currentSource() { return editor == null ? "" : editor.getText().toString(); }
            @Override public String fileName() { return currentName; }
            @Override public long revision() { return sourceRevision; }
            @Override public boolean apply(String expectedSource, long expectedRevision, String updatedSource) {
                if (editor == null || expectedRevision != sourceRevision
                        || !expectedSource.equals(editor.getText().toString())) return false;
                cancelAgentPreview();
                editor.replaceCode(updatedSource);
                return true;
            }
            @Override public boolean stage(String expectedSource, long expectedRevision, String updatedSource) {
                return stageAgentCode(expectedSource, expectedRevision, updatedSource);
            }
            @Override public void insert(String code) { insertAiCode(code); }
        });
        buildToolbar();
        boolean landscape = getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
        float defaultEditorFraction = landscape ? .76f : .68f;
        panes = new WorkbenchSplit(this, colors, prefs.getFloat("editor_fraction", defaultEditorFraction),
                f -> prefs.edit().putFloat("editor_fraction", f).apply(), text("调整面板高度", "Resize panes"));
        panes.mount(buildEditor(), buildOutput());
        workspace.addView(panes, new LinearLayout.LayoutParams(-1, 0, 1));
        replacing = true;
        editor.loadCode(code);
        sourceRevision++;
        editor.setSelection(Math.max(0, Math.min(start, code.length())), Math.max(0, Math.min(end, code.length())));
        terminalInput.setText(input);
        replacing = false;
        updateFileUi();
        highlight();
        updateRunUi();
        renderOutput();
        rebuildProblems();
        selectPanel(problemPanel);
        workspace.requestFocus();
        if (focusEditor) editor.requestFocus();
        SourceEditor installed = editor;
        installed.post(() -> { if (editor == installed) { installed.scrollTo(x, y); updateGutter(); } });
    }

    private void insertAiCode(String code) {
        if (code.isEmpty()) return;
        cancelAgentPreview();
        if (editor.getSelectionStart() < 0 || editor.getSelectionEnd() < 0) editor.setSelection(editor.length());
        editor.insert(code);
    }

    private boolean stageAgentCode(String expectedSource, long expectedRevision, String updatedSource) {
        if (editor == null || expectedSource == null || updatedSource == null
                || expectedRevision != sourceRevision || !expectedSource.contentEquals(editor.getText())) return false;
        if (expectedSource.equals(updatedSource)) {
            cancelAgentPreview();
            return true;
        }
        editor.clearComposingText();
        editor.finishPendingInput();
        agentPreview = new AgentPreview(expectedSource, expectedRevision, updatedSource);
        showAgentDiff();
        return true;
    }

    private void showAgentDiff() {
        if (diffRow == null) return;
        if (agentPreview != null && (agentPreview.revision != sourceRevision
                || !agentPreview.source.contentEquals(editor.getText()))) agentPreview = null;
        boolean pending = agentPreview != null;
        editorRow.setVisibility(pending ? View.GONE : View.VISIBLE);
        diffRow.setVisibility(pending ? View.VISIBLE : View.GONE);
        if (pending) {
            diffEditor.showDiff(agentPreview.diff, this::cancelAgentPreview);
            editor.clearFocus();
            InputMethodManager keyboard = getSystemService(InputMethodManager.class);
            if (keyboard != null) keyboard.hideSoftInputFromWindow(editor.getWindowToken(), 0);
            diffEditor.requestFocus();
        }
        updateEditorHistoryUi();
    }

    private void cancelAgentPreview() {
        if (agentPreview == null) return;
        agentPreview = null;
        showAgentDiff();
    }

    private void applyAgentPreview() {
        AgentPreview pending = agentPreview;
        if (pending == null) return;
        boolean current = pending.revision == sourceRevision && pending.source.contentEquals(editor.getText());
        cancelAgentPreview();
        if (current) editor.replaceCode(pending.updated);
    }

    private boolean handleUpdateIntent(Intent intent) {
        if (intent == null) return false;
        if (AppUpdater.ACTION_INSTALL_UPDATE.equals(intent.getAction())) {
            String error = AppUpdater.installCached(this);
            if (error != null) toast(error);
            return true;
        }
        AppUpdater.Release release = AppUpdater.releaseFromIntent(intent);
        if (release != null) {
            showUpdateDialog(release);
            return true;
        }
        return false;
    }

    private void requestUpdateNotificationPermission() {
        if (Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED || prefs.getBoolean("notification_permission_asked", false)) return;
        prefs.edit().putBoolean("notification_permission_asked", true).apply();
        requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, NOTIFICATION_PERMISSION);
    }

    private void setUpdateStatus(String value) {
        if (updateStatus != null) updateStatus.setText(value);
    }

    private void checkForUpdates(boolean manual) {
        if (manual) setUpdateStatus(text("正在检查更新…", "Checking for updates…"));
        AppUpdater.check((release, error) -> {
            if (destroyed) return;
            if (error != null) {
                String message = text("检查更新失败：", "Update check failed: ") + error;
                setUpdateStatus(message);
                if (manual) toast(message);
                return;
            }
            if (release.code > AppUpdater.currentVersionCode(this)) {
                setUpdateStatus(text("发现新版本 ", "Update available: ") + release.version);
                showUpdateDialog(release);
            } else {
                AppUpdater.cancelAvailableNotification(this);
                String current = text("已是最新版本", "Up to date") + " · "
                        + AppUpdater.currentVersionName(this) + " (" + AppUpdater.currentVersionCode(this) + ")";
                setUpdateStatus(current);
                if (manual) toast(text("已是最新版本", "You're up to date"));
            }
        });
    }

    private void showUpdateDialog(AppUpdater.Release release) {
        if (destroyed || updateDownloading) return;
        if (updateDialog != null && updateDialog.isShowing()) updateDialog.dismiss();
        String current = AppUpdater.currentVersionName(this) + " (" + AppUpdater.currentVersionCode(this) + ")";
        String detail = text("当前版本：", "Installed: ") + current + "\n"
                + text("最新版本：", "Available: ") + release.version + " (" + release.code + ")";
        if (release.bytes > 0) detail += "\n" + text("更新包大小：", "Download size: ")
                + String.format(Locale.ROOT, "%.2f MB", release.bytes / 1048576d);
        detail += "\n\n" + text("下载完成后会打开系统安装器。更新会保留应用内已保存的代码、对话和设置。",
                "The system installer opens after download. Saved code, conversations and settings are kept in an in-place update.");
        AlertDialog dialog = new AlertDialog.Builder(themed()).setTitle(text("发现新版本 ", "Update available: ") + release.version)
                .setMessage(detail)
                .setNegativeButton(text("稍后", "Later"), null)
                .setPositiveButton(text("下载并安装", "Download and install"), (d, which) -> beginUpdateDownload(release))
                .create();
        updateDialog = dialog;
        dialog.setOnDismissListener(d -> { if (updateDialog == dialog) updateDialog = null; });
        dialog.show();
    }

    private void beginUpdateDownload(AppUpdater.Release release) {
        if (destroyed || updateDownloading) return;
        updateDownloading = true;
        requestUpdateNotificationPermission();
        setUpdateStatus(text("正在下载更新…", "Downloading update…"));
        AlertDialog dialog = createUpdateProgressDialog(release);
        updateDialog = dialog;
        dialog.setOnDismissListener(d -> { if (updateDialog == dialog) updateDialog = null; });
        dialog.show();
        handleUpdateProgress(AppUpdater.PHASE_CONNECTING, 0, release.bytes, 1);
        AppUpdater.downloadAndInstall(this, release, this::handleUpdateProgress, (result, error) -> {
            updateDownloading = false;
            if (updateDialog != null) updateDialog.dismiss();
            clearUpdateProgressViews();
            if (destroyed) return;
            if (error != null) {
                setUpdateStatus(text("更新失败：", "Update failed: ") + error);
                if (!isFinishing()) new AlertDialog.Builder(themed()).setTitle(text("更新未完成", "Update not completed"))
                        .setMessage(error).setPositiveButton(text("知道了", "OK"), null).show();
            } else {
                setUpdateStatus(text("更新已下载，请按系统提示确认安装", "Update downloaded. Confirm installation in the system installer."));
                toast(text("更新已下载，请按系统提示确认安装", "Update downloaded. Confirm installation in the system installer."));
            }
        });
    }

    private AlertDialog createUpdateProgressDialog(AppUpdater.Release release) {
        LinearLayout panel = column();
        panel.setPadding(dp(24), dp(4), dp(24), dp(12));
        TextView version = label("肥鱼C " + release.version, 16, colors.text);
        version.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        panel.addView(version, new LinearLayout.LayoutParams(-1, -2));
        TextView size = label(text("更新包大小：", "Package size: ") + formatBytes(release.bytes),
                12, colors.muted);
        size.setPadding(0, dp(3), 0, 0);
        panel.addView(size, new LinearLayout.LayoutParams(-1, -2));
        ProgressBar bar = new ProgressBar(themed(), null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        bar.setIndeterminate(true);
        bar.setIndeterminateTintList(ColorStateList.valueOf(colors.accent));
        bar.setProgressTintList(ColorStateList.valueOf(colors.accent));
        bar.setProgressBackgroundTintList(ColorStateList.valueOf(colors.hairline));
        bar.setContentDescription(text("更新下载进度", "Update download progress"));
        LinearLayout.LayoutParams barSize = new LinearLayout.LayoutParams(-1, dp(28));
        barSize.topMargin = dp(14);
        barSize.bottomMargin = dp(4);
        panel.addView(bar, barSize);
        LinearLayout stateRow = row();
        TextView phase = label("", 14, colors.text);
        phase.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        TextView percent = label("", 14, colors.accent);
        percent.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        percent.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        stateRow.addView(phase, new LinearLayout.LayoutParams(0, -2, 1));
        stateRow.addView(percent, new LinearLayout.LayoutParams(-2, -2));
        panel.addView(stateRow, new LinearLayout.LayoutParams(-1, -2));
        TextView detail = label("", 12, colors.muted);
        detail.setPadding(0, dp(5), 0, 0);
        panel.addView(detail, new LinearLayout.LayoutParams(-1, -2));
        updateProgressBar = bar;
        updateProgressPhase = phase;
        updateProgressPercent = percent;
        updateProgressDetail = detail;
        updateProgressStage = "";
        updateProgressSampleAt = 0;
        updateProgressSampleBytes = 0;
        updateProgressSpeed = 0;
        return new AlertDialog.Builder(themed())
                .setTitle(text("正在下载更新", "Downloading update"))
                .setView(panel).setCancelable(false).create();
    }

    private void clearUpdateProgressViews() {
        updateProgressBar = null;
        updateProgressPhase = null;
        updateProgressPercent = null;
        updateProgressDetail = null;
        updateProgressStage = "";
        updateProgressSpeed = 0;
    }

    private void handleUpdateProgress(String phase, long downloaded, long total, int attempt) {
        if (destroyed || updateProgressBar == null) return;
        long now = SystemClock.elapsedRealtime();
        boolean stageChanged = !phase.equals(updateProgressStage);
        if (stageChanged) {
            updateProgressStage = phase;
            updateProgressSampleAt = now;
            updateProgressSampleBytes = downloaded;
            updateProgressSpeed = 0;
        }
        String phaseLabel;
        String percentLabel = "";
        String detail;
        String status;
        if (AppUpdater.PHASE_DOWNLOADING.equals(phase)) {
            int progress = total > 0 ? (int) Math.min(1000, Math.max(0, downloaded * 1000 / total)) : 0;
            if (updateProgressBar.isIndeterminate()) {
                updateProgressBar.setIndeterminate(false);
                updateProgressBar.setMax(1000);
            }
            updateProgressBar.setProgress(progress, true);
            phaseLabel = text("正在下载新版本…", "Downloading update…");
            if (total > 0) percentLabel = Math.min(100, downloaded * 100 / total) + "%";
            long elapsed = now - updateProgressSampleAt;
            if (elapsed >= 250 && downloaded >= updateProgressSampleBytes) {
                long instant = (downloaded - updateProgressSampleBytes) * 1000L / elapsed;
                updateProgressSpeed = updateProgressSpeed == 0 ? instant : (updateProgressSpeed + instant) / 2;
                updateProgressSampleAt = now;
                updateProgressSampleBytes = downloaded;
            }
            detail = text("已下载 ", "Downloaded ") + formatBytes(downloaded) + " / " + formatBytes(total);
            if (updateProgressSpeed > 0) detail += " · " + formatRate(updateProgressSpeed);
            status = phaseLabel + (percentLabel.isEmpty() ? "" : " " + percentLabel);
        } else if (AppUpdater.PHASE_RETRYING.equals(phase)) {
            updateProgressBar.setIndeterminate(true);
            phaseLabel = text("连接中断，正在重新连接…", "Connection interrupted, retrying…");
            if (attempt > 1) {
                phaseLabel = text("正在重新连接（第 " + attempt + " 次）…",
                        "Reconnecting (attempt " + attempt + ")…");
            }
            detail = text("已保存 ", "Saved ") + formatBytes(downloaded) + " / " + formatBytes(total);
            status = phaseLabel;
        } else if (AppUpdater.PHASE_VERIFYING.equals(phase)) {
            if (updateProgressBar.isIndeterminate()) {
                updateProgressBar.setIndeterminate(false);
                updateProgressBar.setMax(1000);
            }
            updateProgressBar.setProgress(1000, true);
            phaseLabel = text("下载完成，正在校验安装包…", "Download complete, verifying package…");
            percentLabel = "100%";
            detail = text("已下载 ", "Downloaded ") + formatBytes(downloaded) + " / " + formatBytes(total);
            status = phaseLabel;
        } else {
            updateProgressBar.setIndeterminate(true);
            phaseLabel = text("正在连接更新服务器…", "Connecting to update server…");
            detail = text("正在建立安全连接…", "Establishing a secure connection…");
            status = phaseLabel;
        }
        updateProgressPhase.setText(phaseLabel);
        updateProgressPercent.setText(percentLabel);
        updateProgressDetail.setText(detail);
        setUpdateStatus(status);
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1048576) return String.format(Locale.ROOT, "%.0f KB", bytes / 1024d);
        return String.format(Locale.ROOT, "%.2f MB", bytes / 1048576d);
    }

    private static String formatRate(long bytesPerSecond) {
        if (bytesPerSecond < 1024) return bytesPerSecond + " B/s";
        if (bytesPerSecond < 1048576) return String.format(Locale.ROOT, "%.0f KB/s", bytesPerSecond / 1024d);
        return String.format(Locale.ROOT, "%.2f MB/s", bytesPerSecond / 1048576d);
    }

    private void buildToolbar() {
        LinearLayout bar = row();
        int edge = dp(compactChrome ? 6 : 8);
        int control = dp(compactChrome ? 42 : 48);
        bar.setPadding(edge, 0, edge, 0);
        bar.setBackgroundColor(colors.chrome);
        workspace.addView(bar, new LinearLayout.LayoutParams(-1, dp(compactChrome ? 44 : 56)));
        fileButton = iconAction(text("文件", "Files"), Icon.MENU, false, v -> toggleDrawer());
        insetIconBackground(fileButton, actionSurface(fileButton, false));
        bar.addView(fileButton, new LinearLayout.LayoutParams(control, control));
        fileLabel = label("", 13, colors.text);
        fileLabel.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        fileLabel.setTypeface(Typeface.MONOSPACE);
        fileLabel.setSingleLine(true);
        fileLabel.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        fileLabel.setCompoundDrawablesRelativeWithIntrinsicBounds(new Glyph(Icon.FILE, colors.accent, dp(15)), null, null, null);
        fileLabel.setCompoundDrawablePadding(dp(6));
        fileLabel.setPadding(dp(8), 0, dp(8), 0);
        bar.addView(fileLabel, new LinearLayout.LayoutParams(0, -1, 1));
        applyButton = button(text("应用", "Apply"), null, true, v -> applyAgentPreview());
        applyButton.setVisibility(View.GONE);
        int applyHeight = dp(compactChrome ? 40 : 48);
        applyButton.setMinHeight(applyHeight);
        applyButton.setMinimumHeight(applyHeight);
        bar.addView(applyButton, new LinearLayout.LayoutParams(-2, applyHeight));
        undoButton = iconAction(text("撤销", "Undo"), Icon.UNDO, false, v -> {
            if (agentPreview != null) cancelAgentPreview(); else editor.undoEdit();
        });
        redoButton = iconAction(text("重做", "Redo"), Icon.REDO, false, v -> editor.redoEdit());
        bar.addView(undoButton, new LinearLayout.LayoutParams(control, control));
        bar.addView(redoButton, new LinearLayout.LayoutParams(control, control));
        run = iconAction(text("运行", "Run"), Icon.PLAY, true, v -> {
            if (isActive()) stopCode(); else runCode();
        });
        settingsButton = iconAction(text("设置", "Settings"), Icon.SETTINGS, false, v -> showSettings());
        insetIconBackground(run, colors.interactive(run, colors.runAccent, 0, 12));
        insetIconBackground(settingsButton, actionSurface(settingsButton, false));
        bar.addView(run, new LinearLayout.LayoutParams(dp(42), dp(42)));
        bar.addView(settingsButton, new LinearLayout.LayoutParams(control, control));

        FrameLayout installedRoot = root;
        LinearLayout installedWorkspace = workspace;
        root.getViewTreeObserver().addOnGlobalLayoutListener(() -> {
            if (installedRoot != root) return;
            Rect visible = new Rect();
            int[] location = new int[2];
            installedRoot.getWindowVisibleDisplayFrame(visible);
            installedRoot.getLocationOnScreen(location);
            int height = Math.min(installedRoot.getHeight(), visible.bottom - location[1]);
            if (height <= 0) return;
            int barVisibility = height < dp(152) ? View.GONE : View.VISIBLE;
            int workspaceHeight = height < installedRoot.getHeight() ? height : -1;
            if (bar.getVisibility() != barVisibility
                    || installedWorkspace.getLayoutParams().height != workspaceHeight) {
                installedWorkspace.post(() -> {
                    if (installedRoot != root) return;
                    bar.setVisibility(barVisibility);
                    if (installedWorkspace.getLayoutParams().height != workspaceHeight) {
                        ViewGroup.LayoutParams params = installedWorkspace.getLayoutParams();
                        params.height = workspaceHeight;
                        installedWorkspace.setLayoutParams(params);
                    }
                });
            }
            if (settingsOpen && settings != null) {
                int drawerWidth = Math.max(1, Math.min(dp(420), installedRoot.getWidth() - dp(32)));
                FrameLayout.LayoutParams settingsParams =
                        (FrameLayout.LayoutParams) settings.getLayoutParams();
                if (settingsParams.width != drawerWidth) {
                    settingsParams.width = drawerWidth;
                    settings.setLayoutParams(settingsParams);
                }
            }
        });
    }

    private void updateEditorHistoryUi() {
        if (editor == null || undoButton == null || redoButton == null) return;
        enable(undoButton, agentPreview != null || editor.canUndoEdit());
        enable(redoButton, agentPreview == null && editor.canRedoEdit());
        applyButton.setVisibility(agentPreview == null ? View.GONE : View.VISIBLE);
    }

    private View buildEditor() {
        LinearLayout section = column();
        section.setBackgroundColor(colors.editor);
        editorRow = new LinearLayout(this);
        editorRow.setOrientation(LinearLayout.HORIZONTAL);
        editorRow.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        editorRow.setClipChildren(true);
        section.addView(editorRow, new LinearLayout.LayoutParams(-1, 0, 1));
        editor = new SourceEditor(themed());
        editor.configure(colors, fontSize, marks::get);
        editor.onHistoryChanged(this::updateEditorHistoryUi);
        SelectionActions.bind(editor, colors, (action, selection) -> {
            closeDrawer();
            ai.openBranch(action, selection);
        });
        editor.setContentDescription(text("C 代码编辑器", "C code editor"));
        gutter = new EditorGutter(this, editor, marks::get);
        gutter.colors(colors.gutter, colors.muted, colors.activeLineNumber, colors.currentLine,
                colors.hairline, colors.error, colors.warning);
        editorRow.addView(gutter, new LinearLayout.LayoutParams(gutter.preferredWidth(), -1));
        editorRow.addView(editor, new LinearLayout.LayoutParams(0, -1, 1));
        diffRow = new LinearLayout(this);
        diffRow.setOrientation(LinearLayout.HORIZONTAL);
        diffRow.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        diffRow.setClipChildren(true);
        diffRow.setVisibility(View.GONE);
        section.addView(diffRow, new LinearLayout.LayoutParams(-1, 0, 1));
        diffEditor = new SourceEditor(themed());
        diffEditor.configure(colors, fontSize, line -> null);
        diffEditor.setContentDescription(text("C 代码修改预览", "C code changes"));
        diffGutter = new EditorGutter(this, diffEditor, line -> null);
        diffGutter.colors(colors.gutter, colors.muted, colors.activeLineNumber, colors.currentLine,
                colors.hairline, colors.error, colors.warning);
        diffRow.addView(diffGutter, new LinearLayout.LayoutParams(diffGutter.preferredWidth(), -1));
        diffRow.addView(diffEditor, new LinearLayout.LayoutParams(0, -1, 1));
        diffEditor.onViewportChanged(() -> {
            ViewGroup.LayoutParams params = diffGutter.getLayoutParams();
            if (params != null && params.width != diffGutter.preferredWidth()) {
                params.width = diffGutter.preferredWidth();
                diffGutter.setLayoutParams(params);
            }
            diffGutter.invalidate();
        });
        editor.onViewportChanged(this::updateGutter);
        editor.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                if (replacing) return;
                cancelAgentPreview();
                sourceRevision++;
                dirty = true;
                updateFileUi();
                if (runSource != null && !marks.isEmpty() && !Objects.equals(runSource, s.toString())) {
                    marks.clear();
                    if (problemPanel) rebuildProblems();
                }
                updateGutter();
                main.removeCallbacks(saveTask);
                main.postDelayed(saveTask, 350);
                main.removeCallbacks(highlightTask);
                main.postDelayed(highlightTask, 120);
            }
            @Override public void afterTextChanged(Editable s) {}
        });
        if (symbolsEnabled) buildSymbols(section);
        return section;
    }

    private void buildSymbols(LinearLayout section) {
        line(section, colors.line, 1);
        HorizontalScrollView scroll = new HorizontalScrollView(this);
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.setBackgroundColor(colors.panel);
        LinearLayout labels = row();
        labels.setPadding(dp(4), 0, dp(4), 0);
        for (String value : new String[]{"{", "}", "(", ")", "[", "]", ";", "\"", "#", "<", ">", "=", "+", "-", "*", "/", "&", "|", "Tab"}) {
            Button b = button(value, null, false, v -> {
                cancelAgentPreview();
                editor.requestFocus();
                if (value.equals("Tab")) editor.insertTab();
                else if (value.equals("}")) editor.insertClosingBrace();
                else editor.insert(value);
            });
            addAction(labels, b);
        }
        scroll.addView(labels);
        section.addView(scroll, new LinearLayout.LayoutParams(-1, -2));
    }

    private View buildOutput() {
        LinearLayout panel = column();
        panel.setBackgroundColor(colors.panel);
        LinearLayout bar = row();
        bar.setBackgroundColor(colors.panel);
        int barHeight = dp(compactChrome ? 40 : 48);
        int side = dp(compactChrome ? 38 : 48);
        bar.setPadding(dp(compactChrome ? 3 : 4), 0, dp(compactChrome ? 3 : 4), 0);
        panel.addView(bar, new LinearLayout.LayoutParams(-1, barHeight));
        outputTab = compactText(text("输出", "Output"), v -> selectPanel(false));
        problemsTab = compactText(text("问题", "Problems"), v -> selectPanel(true));
        bar.addView(outputTab, new LinearLayout.LayoutParams(-2, barHeight));
        bar.addView(problemsTab, new LinearLayout.LayoutParams(-2, barHeight));
        runState = label("", 12, colors.muted);
        runState.setSingleLine(true);
        runState.setEllipsize(android.text.TextUtils.TruncateAt.END);
        runState.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        bar.addView(runState, new LinearLayout.LayoutParams(0, -2, 1));
        elapsed = label("", 13, colors.text);
        elapsed.setTypeface(Typeface.MONOSPACE);
        elapsed.setPadding(dp(8), 0, dp(8), 0);
        elapsed.setContentDescription(text("运行耗时", "Elapsed time"));
        bar.addView(elapsed);
        ImageButton clear = iconAction(text("清空输出与问题", "Clear output and problems"), Icon.CLEAR, false, v -> {
            output.setLength(0);
            consoleColors.clear();
            outputFooter = "";
            pendingDiagnostic.setLength(0);
            pendingOverflow = false;
            diagnostics.clear();
            marks.clear();
            runSource = null;
            renderOutput();
            rebuildProblems();
            updateGutter();
        });
        bar.addView(clear, new LinearLayout.LayoutParams(side, side));
        Button aiButton = compactText("AI", v -> {
            if (ai.isOpen()) ai.close();
            else { closeDrawer(); ai.show(); }
        });
        aiButton.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        aiButton.setTextColor(colors.onAccentSoft);
        aiButton.setBackground(new android.graphics.drawable.InsetDrawable(
                colors.interactive(aiButton, colors.accentSoft, 0, 8), dp(4), dp(4), dp(4), dp(4)));
        aiButton.setPadding(dp(12), 0, dp(12), 0);
        aiButton.setTooltipText(text("AI 对话", "AI chat"));
        bar.addView(aiButton, new LinearLayout.LayoutParams(compactChrome ? dp(44) : dp(48), side));
        line(panel, colors.hairline, 1);
        FrameLayout body = new FrameLayout(this);
        panel.addView(body, new LinearLayout.LayoutParams(-1, 0, 1));
        consoleScroll = new ScrollView(this);
        consoleScroll.setFillViewport(true);
        consoleText = label("", 13, colors.text);
        consoleText.setTextDirection(View.TEXT_DIRECTION_LTR);
        consoleText.setTypeface(Typeface.MONOSPACE);
        consoleText.setTextIsSelectable(true);
        consoleText.setPadding(dp(16), dp(5), dp(14), dp(5));
        consoleText.setIncludeFontPadding(false);
        consoleScroll.addView(consoleText, new ScrollView.LayoutParams(-1, -2));
        body.addView(consoleScroll, new FrameLayout.LayoutParams(-1, -1));
        problemsScroll = new ScrollView(this);
        problemList = column();
        problemsScroll.addView(problemList, new ScrollView.LayoutParams(-1, -2));
        body.addView(problemsScroll, new FrameLayout.LayoutParams(-1, -1));
        problemsEmpty = label(text("没有编译问题", "No compiler diagnostics"), 13, colors.muted);
        problemsEmpty.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout inputBar = row();
        inputRow = inputBar;
        inputBar.setPadding(dp(compactChrome ? 12 : 16), 0, dp(compactChrome ? 6 : 8), 0);
        inputBar.setBackgroundColor(colors.panel);
        TextView stdin = label("stdin", 11, colors.muted);
        stdin.setTypeface(Typeface.MONOSPACE);
        stdin.setCompoundDrawablesRelativeWithIntrinsicBounds(new Glyph(Icon.PROMPT, colors.muted, dp(14)), null, null, null);
        stdin.setCompoundDrawablePadding(dp(3));
        stdin.setPadding(0, 0, dp(10), 0);
        stdin.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        if (getResources().getConfiguration().screenWidthDp >= 600) inputBar.addView(stdin);
        panel.addView(inputBar, new LinearLayout.LayoutParams(-1, dp(compactChrome ? 44 : 56)));
        terminalInput = new EditText(themed());
        terminalInput.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_NORMAL);
        terminalInput.setTextSize(13);
        terminalInput.setSingleLine(true);
        terminalInput.setTypeface(Typeface.MONOSPACE);
        terminalInput.setTextColor(colors.text);
        terminalInput.setHintTextColor(colors.muted);
        terminalInput.setContentDescription(text("程序输入", "Program input"));
        terminalInput.setBackground(colors.surface(terminalInput, colors.editor, colors.line, 3));
        terminalInput.setPadding(dp(compactChrome ? 12 : 16), 0, dp(compactChrome ? 12 : 16), 0);
        terminalInput.setOnFocusChangeListener((view, focused) -> updateInputFrame());
        terminalInput.setFilters(new InputFilter[]{new InputFilter.LengthFilter(1024)});
        terminalInput.setSaveEnabled(false);
        terminalInput.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        terminalInput.setImeOptions(EditorInfo.IME_ACTION_SEND | EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        terminalInput.setOnEditorActionListener((v, action, event) -> {
            if (event == null || event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) sendInput();
            return true;
        });
        int inputHeight = dp(compactChrome ? 38 : 48);
        LinearLayout.LayoutParams inputSize = new LinearLayout.LayoutParams(0, inputHeight, 1);
        inputSize.setMarginEnd(dp(8));
        inputBar.addView(terminalInput, inputSize);
        send = iconAction(text("发送输入", "Send input"), Icon.SEND, true, v -> sendInput());
        send.setBackground(colors.interactive(send, colors.accentSoft, 0, 12));
        inputBar.addView(send, new LinearLayout.LayoutParams(inputHeight, inputHeight));
        return panel;
    }

    private void selectPanel(boolean problems) {
        problemPanel = problems;
        consoleScroll.setVisibility(problems ? View.GONE : View.VISIBLE);
        problemsScroll.setVisibility(problems ? View.VISIBLE : View.GONE);
        updateInputVisibility();
        tintTab(outputTab, !problems);
        tintTab(problemsTab, problems);
        outputTab.setSelected(!problems);
        problemsTab.setSelected(problems);
        if (!problems) scrollOutputEnd();
    }

    private void updateGutter() {
        if (gutter == null || editor == null) return;
        int width = gutter.preferredWidth();
        ViewGroup.LayoutParams lp = gutter.getLayoutParams();
        if (lp != null && lp.width != width) {
            lp.width = width;
            gutter.setLayoutParams(lp);
        }
        gutter.invalidate();
        editor.invalidate();
    }

    private void highlight() {
        CSyntax.refresh(editor.getText(), colors);
    }

    private boolean isActive() { return state == RunState.STARTING || state == RunState.RUNNING || state == RunState.STOPPING; }

    private void runCode() {
        if (isActive()) return;
        String source = editor.getText().toString();
        if (source.trim().isEmpty()) {
            selectPanel(false);
            appendOutput(text("没有可运行的代码。\n", "No source code to run.\n"));
            return;
        }
        runSource = source;
        runExpectsInput = source.matches("(?s).*\\b(?:scanf|getchar|getchar_unlocked|gets)\\s*\\(.*")
                || source.matches("(?s).*\\bfscanf\\s*\\(\\s*stdin\\s*,.*")
                || source.matches("(?s).*\\bfgets\\s*\\([^,]+,\\s*[^,]+,\\s*stdin\\s*\\).*" );
        output.setLength(0);
        consoleColors.reset();
        outputFooter = "";
        pendingDiagnostic.setLength(0);
        pendingOverflow = false;
        diagnostics.clear();
        marks.clear();
        rebuildProblems();
        updateGutter();
        terminalInput.setText("");
        started = SystemClock.elapsedRealtime();
        state = RunState.STARTING;
        long generation = ++runGeneration;
        renderOutput();
        selectPanel(false);
        main.removeCallbacks(timer);
        updateRunUi();
        main.postDelayed(timer, 1000);
        Context context = getApplicationContext();
        worker.execute(() -> execute(context, source, generation));
    }

    private void execute(Context context, String source, long generation) {
        try {
            NativeCompiler.Session child = NativeCompiler.start(context, source);
            main.post(() -> {
                if (destroyed || generation != runGeneration || state == RunState.STOPPING) child.stop();
                if (!destroyed && generation == runGeneration) {
                    session = child;
                    if (state == RunState.STARTING) state = RunState.RUNNING;
                    updateRunUi();
                    if (state == RunState.RUNNING && runExpectsInput) focusTerminalInput();
                }
            });
            if (destroyed || generation != runGeneration) child.stop();
            FutureTask<Integer> exit = new FutureTask<>(child::await);
            new Thread(exit, "tcc-wait").start();
            Semaphore queued = new Semaphore(1);
            try (Reader reader = new InputStreamReader(child.output, StandardCharsets.UTF_8)) {
                char[] buffer = new char[16384];
                for (int count; !destroyed && generation == runGeneration
                        && (count = reader.read(buffer)) != -1;) {
                    while (!destroyed && generation == runGeneration
                            && !queued.tryAcquire(200, TimeUnit.MILLISECONDS)) { }
                    if (destroyed || generation != runGeneration) break;
                    String chunk = new String(buffer, 0, count).replace("\r", "");
                    main.postDelayed(() -> {
                        try { if (!destroyed && generation == runGeneration) receive(chunk); }
                        finally { queued.release(); }
                    }, 24);
                }
                while (!destroyed && generation == runGeneration
                        && !queued.tryAcquire(200, TimeUnit.MILLISECONDS)) { }
            } catch (IOException error) {
                child.stop();
                main.post(() -> { if (!destroyed && generation == runGeneration && state != RunState.STOPPING) appendOutput(
                        "\n" + text("读取输出失败：", "Could not read output: ") + error.getMessage() + "\n"); });
            }
            int result = exit.get();
            main.post(() -> { if (!destroyed && generation == runGeneration) finishRun(result); });
        } catch (Exception problem) {
            main.post(() -> {
                if (destroyed || generation != runGeneration) return;
                boolean stopped = state == RunState.STOPPING;
                finishClock(stopped ? RunState.STOPPED : RunState.FAILED);
                if (!stopped) appendOutput(text("启动失败：", "Could not start: ") + problem.getMessage() + "\n");
            });
        }
    }

    private void stopCode() {
        if (!isActive() || state == RunState.STOPPING) return;
        state = RunState.STOPPING;
        if (session != null) session.stop();
        updateRunUi();
    }

    private void finishClock(RunState next) {
        duration = SystemClock.elapsedRealtime() - started;
        state = next;
        session = null;
        main.removeCallbacks(timer);
        updateRunUi();
    }

    private void finishRun(int result) {
        receiveText(consoleColors.finish());
        if (!pendingOverflow && pendingDiagnostic.length() != 0) addDiagnostic(pendingDiagnostic.toString());
        pendingDiagnostic.setLength(0);
        exitCode = result;
        boolean stopped = state == RunState.STOPPING;
        boolean compilationFailed = !stopped && result != 0 && diagnostics.stream().anyMatch(d -> d.severity == CompilerDiagnostic.Severity.ERROR);
        finishClock(stopped ? RunState.STOPPED : compilationFailed ? RunState.COMPILE_ERROR : RunState.DONE);
        outputFooter = (output.length() == 0 || output.charAt(output.length() - 1) == '\n' ? "" : "\n")
                + "[" + (stopped ? text("已停止 · ", "Stopped · ") : "")
                + text("退出码：", "Exit code: ") + result + "]";
        appendOutput(outputFooter);
        if (compilationFailed) selectPanel(true);
    }

    private void updateRunUi() {
        if (run == null || runState == null || terminalInput == null) return;
        String label;
        switch (state) {
            case STARTING: label = text("启动中", "Starting"); break;
            case RUNNING: label = text("编译并运行中", "Compiling / running"); break;
            case STOPPING: label = text("正在停止", "Stopping"); break;
            case STOPPED: label = text("已停止", "Stopped"); break;
            case DONE: label = exitCode == 0 ? text("已结束", "Finished") : text("退出码 ", "Exit ") + exitCode; break;
            case COMPILE_ERROR: label = text("编译失败", "Compile error"); break;
            case FAILED: label = text("启动失败", "Launch failed"); break;
            default: label = text("本地 · TinyCC", "Local · TinyCC");
        }
        runState.setText(label);
        runState.setVisibility(state == RunState.IDLE ? View.INVISIBLE : View.VISIBLE);
        elapsed.setVisibility(state == RunState.IDLE ? View.GONE : View.VISIBLE);
        int statusInk = state == RunState.COMPILE_ERROR || state == RunState.FAILED
                || state == RunState.DONE && exitCode != 0 ? colors.error
                : state == RunState.STOPPING || state == RunState.STOPPED ? colors.warning
                : isActive() ? colors.accent : colors.muted;
        runState.setTextColor(statusInk);
        runState.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        updateElapsed();
        boolean showingStop = isActive();
        boolean canStop = state == RunState.STARTING || state == RunState.RUNNING;
        run.setImageDrawable(new Glyph(showingStop ? Icon.STOP : Icon.PLAY,
                showingStop ? colors.warning : colors.onRun, dp(26)));
        String action = showingStop ? text("停止", "Stop") : text("运行", "Run");
        run.setContentDescription(action);
        run.setTooltipText(action);
        enable(run, !showingStop || canStop);
        boolean canInput = session != null && state == RunState.RUNNING;
        terminalInput.setEnabled(canInput);
        updateInputVisibility();
        terminalInput.setHint(canInput ? text("输入给程序 · Enter 发送", "Program input · Enter to send")
                : text("程序运行时可输入", "Available while running"));
        updateInputFrame();
        enable(send, canInput);
        if (canInput && runExpectsInput) focusTerminalInput();
    }

    private void updateInputVisibility() {
        boolean usable = !problemPanel && terminalInput.isEnabled();
        if (!usable && terminalInput.hasFocus()) {
            hideIme();
            terminalInput.clearFocus();
        }
        inputRow.setVisibility(View.VISIBLE);
    }

    private void focusTerminalInput() {
        if (terminalInput == null || !terminalInput.isEnabled() || problemPanel) return;
        terminalInput.requestFocus();
        terminalInput.setSelection(terminalInput.length());
        terminalInput.post(() -> {
            if (!terminalInput.isEnabled() || !terminalInput.hasFocus()) return;
            InputMethodManager ime = getSystemService(InputMethodManager.class);
            if (ime != null) ime.showSoftInput(terminalInput, InputMethodManager.SHOW_IMPLICIT);
        });
    }

    private void updateInputFrame() {
        if (terminalInput == null) return;
        boolean active = terminalInput.isEnabled();
        int stroke = terminalInput.hasFocus() ? colors.accent : active ? colors.line : colors.hairline;
        terminalInput.setBackground(colors.surface(terminalInput, active ? colors.editor : colors.control, stroke, 8));
    }

    private void updateElapsed() {
        if (elapsed == null) return;
        long ms = isActive() ? SystemClock.elapsedRealtime() - started : duration;
        String value = state == RunState.IDLE ? "–:––" : isActive()
                ? String.format(Locale.ROOT, "%d:%02d", ms / 60000, ms / 1000 % 60)
                : String.format(Locale.ROOT, "%d:%02d.%d", ms / 60000, ms / 1000 % 60, ms / 100 % 10);
        if (!value.contentEquals(elapsed.getText())) elapsed.setText(value);
    }

    private void sendInput() {
        NativeCompiler.Session child = session;
        if (child == null || state != RunState.RUNNING) return;
        String value = terminalInput.getText().toString();
        terminalInput.setText("");
        if (!child.usesPty()) appendOutput("> " + value + "\n");
        inputWorker.execute(() -> {
            try { child.send(value); }
            catch (IOException error) {
                main.post(() -> { if (!destroyed && session == child && state == RunState.RUNNING) appendOutput(
                        "\n" + text("发送失败：", "Could not send input: ") + error.getMessage() + "\n"); });
            }
        });
    }

    private void receive(String chunk) {
        int previous = consoleColors.attribute();
        String text = consoleColors.read(chunk);
        if (previous != consoleColors.attribute()) applyConsoleColors();
        receiveText(text);
    }

    private void receiveText(String chunk) {
        if (chunk.isEmpty()) return;
        appendOutput(chunk);
        int from = 0;
        for (int i = 0; i <= chunk.length(); i++) {
            if (i < chunk.length() && chunk.charAt(i) != '\n') continue;
            if (pendingDiagnostic.length() + i - from > 8192) pendingOverflow = true;
            if (!pendingOverflow) pendingDiagnostic.append(chunk, from, i);
            if (i < chunk.length()) {
                if (!pendingOverflow) addDiagnostic(pendingDiagnostic.toString());
                pendingDiagnostic.setLength(0);
                pendingOverflow = false;
            }
            from = i + 1;
        }
    }

    private void addDiagnostic(String line) {
        if (diagnostics.size() >= MAX_DIAGNOSTICS) return;
        CompilerDiagnostic diagnostic = CompilerDiagnostic.parse(line);
        if (diagnostic == null) return;
        diagnostics.add(diagnostic);
        if (diagnostic.line > 0 && currentCodeMatchesRun()) {
            CompilerDiagnostic.Severity old = marks.get(diagnostic.line);
            if (old == null || diagnostic.severity == CompilerDiagnostic.Severity.ERROR) marks.put(diagnostic.line, diagnostic.severity);
            updateGutter();
        }
        if (diagnostics.size() == 1) problemList.removeAllViews();
        addProblemRow(diagnostic);
        updateProblemsTitle();
    }

    private boolean currentCodeMatchesRun() { return runSource != null && runSource.equals(editor.getText().toString()); }

    private void rebuildProblems() {
        problemList.removeAllViews();
        if (diagnostics.isEmpty()) problemList.addView(problemsEmpty);
        for (CompilerDiagnostic item : diagnostics) addProblemRow(item);
        updateProblemsTitle();
    }

    private void updateProblemsTitle() {
        problemsTab.setText(text("问题", "Problems") + (diagnostics.isEmpty() ? "" : " " + diagnostics.size()));
    }

    private void addProblemRow(CompilerDiagnostic item) {
        LinearLayout entry = column();
        entry.setPadding(dp(12), dp(7), dp(12), dp(7));
        boolean error = item.severity == CompilerDiagnostic.Severity.ERROR;
        String header = error ? text("错误", "Error") : text("警告", "Warning");
        boolean canJump = item.line > 0 && currentCodeMatchesRun();
        if (item.line > 0) header += text(" · 第 ", " · Line ") + item.line + text(" 行", "");
        TextView at = label(header, 13, error ? colors.error : colors.warning);
        at.setTypeface(null, Typeface.BOLD);
        entry.addView(at);
        TextView english = label(item.original, 12, colors.text);
        english.setTypeface(Typeface.MONOSPACE);
        entry.addView(english);
        entry.addView(label(item.explanationZh(), 13, colors.muted));
        if (canJump) {
            colors.styleAction(entry, false);
            entry.setFocusable(true);
            entry.setOnClickListener(v -> {
                if (currentCodeMatchesRun()) editor.jumpTo(item.line, item.column);
                else toast(text("代码已修改，请重新运行。", "Code changed. Run again to locate this issue."));
            });
        }
        problemList.addView(entry, new LinearLayout.LayoutParams(-1, -2));
        line(problemList, colors.line, 1);
    }

    private void appendOutput(String chunk) {
        boolean atEnd = consoleText.getHeight() - consoleScroll.getHeight() - consoleScroll.getScrollY() < dp(24);
        boolean empty = output.length() == 0;
        output.append(chunk);
        int excess = output.length() - MAX_OUTPUT;
        if (excess > 0) output.delete(0, excess);
        if (empty || excess > 0 || !outputFooter.isEmpty()) renderOutput();
        else consoleText.append(chunk);
        if (atEnd && !problemPanel) scrollOutputEnd();
    }

    private void applyConsoleColors() {
        consoleText.setTextColor(consoleColors.foreground(colors.text));
        consoleScroll.setBackgroundColor(consoleColors.background(colors.panel));
    }

    private void renderOutput() {
        applyConsoleColors();
        String transcript = output.toString();
        if (outputFooter.isEmpty() || !transcript.endsWith(outputFooter)) {
            consoleText.setText(transcript);
            return;
        }
        android.text.SpannableString styled = new android.text.SpannableString(transcript);
        int ink = state == RunState.STOPPED ? colors.warning : exitCode == 0 ? colors.muted : colors.error;
        styled.setSpan(new android.text.style.ForegroundColorSpan(ink), transcript.length() - outputFooter.length(),
                transcript.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        consoleText.setText(styled);
    }

    private void scrollOutputEnd() {
        ScrollView scroll = consoleScroll;
        scroll.post(() -> { if (scroll == consoleScroll && !problemPanel) scroll.scrollTo(0, consoleText.getHeight()); });
    }

    private void toggleDrawer() { if (drawer == null) openDrawer(); else closeDrawer(); }

    private void openDrawer() {
        if (drawer != null || settingsOpen) return;
        if (ai.isOpen()) ai.close();
        hideIme();
        workspace.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        drawerScrim = new View(this);
        drawerScrim.setBackgroundColor(colors.light ? 0x4025231f : 0x700a0908);
        drawerScrim.setOnClickListener(v -> closeDrawer());
        drawerScrim.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        root.addView(drawerScrim, new FrameLayout.LayoutParams(-1, -1));
        drawer = column();
        drawer.setBackgroundColor(colors.floating);
        drawer.setElevation(dp(10));
        drawer.setClickable(true);
        int width = Math.min(dp(372), Math.max(dp(260), root.getWidth() - dp(48)));
        FrameLayout.LayoutParams drawerSize = new FrameLayout.LayoutParams(width, -1, Gravity.LEFT);
        drawerSize.setMargins(dp(8), dp(8), dp(8), dp(8));
        drawer.setBackground(colors.surface(drawer, colors.floating, colors.hairline, 24));
        drawer.setClipToOutline(true);
        root.addView(drawer, drawerSize);
        LinearLayout bar = row();
        bar.setBackgroundColor(colors.floatingBar);
        bar.setPadding(dp(24), dp(8), dp(8), dp(8));
        drawer.addView(bar, new LinearLayout.LayoutParams(-1, dp(64)));
        TextView header = label(text("文件", "Files"), 20, colors.text);
        header.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        bar.addView(header, new LinearLayout.LayoutParams(0, -2, 1));
        ImageButton close = iconAction(text("关闭", "Close"), Icon.CLOSE, false, v -> closeDrawer());
        bar.addView(close, new LinearLayout.LayoutParams(dp(48), dp(48)));
        ScrollView scroll = new ScrollView(this);
        LinearLayout items = column();
        items.setPadding(dp(16), 0, dp(16), dp(16));
        scroll.addView(items);
        drawer.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        drawerHeading(items, text("当前文件", "Current file"));
        LinearLayout current = row();
        current.setPadding(dp(8), dp(4), 0, dp(4));
        items.addView(current, new LinearLayout.LayoutParams(-1, dp(56)));
        TextView currentFile = label(currentName, 14, colors.text);
        currentFile.setTypeface(Typeface.MONOSPACE);
        currentFile.setSingleLine(true);
        currentFile.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        currentFile.setCompoundDrawablePadding(dp(7));
        currentFile.setCompoundDrawablesRelativeWithIntrinsicBounds(new Glyph(Icon.FILE, colors.accent, dp(15)), null, null, null);
        current.addView(currentFile, new LinearLayout.LayoutParams(0, -2, 1));
        ImageButton actions = iconAction(text("文件操作", "File actions"), Icon.MORE, false, null);
        actions.setOnClickListener(v -> showFileActions(actions));
        current.addView(actions, new LinearLayout.LayoutParams(dp(48), -1));
        TextView fileState = label(dirty ? text("更改尚未保存", "Unsaved changes")
                : document != null || localName != null ? text("已保存", "Saved") : text("新草稿", "New draft"), 12, colors.muted);
        fileState.setPadding(dp(8), 0, dp(8), dp(16));
        items.addView(fileState);
        Button save = button(text("保存当前文件", "Save current file"), null, true, v -> {
            closeDrawer();
            saveFile();
        });
        items.addView(save, new LinearLayout.LayoutParams(-1, dp(48)));
        LinearLayout commands = row();
        commands.setPadding(0, dp(12), 0, dp(8));
        items.addView(commands);
        Button fresh = drawerButton(text("新建", "New"), Icon.ADD, false,
                () -> switchFile(() -> installCode("main.c", null, null, "", false)));
        LinearLayout.LayoutParams newSize = new LinearLayout.LayoutParams(0, dp(48), 1);
        newSize.setMarginEnd(dp(8));
        commands.addView(fresh, newSize);
        Button device = drawerButton(text("打开", "Open"), Icon.FOLDER, false,
                () -> switchFile(this::pickFile));
        commands.addView(device, new LinearLayout.LayoutParams(0, dp(48), 1));
        drawerHeading(items, text("已保存程序", "Saved programs"));
        String[] files = fileList();
        Arrays.sort(files, String.CASE_INSENSITIVE_ORDER);
        boolean any = false;
        for (String name : files) if (isLocalSource(name)) {
            any = true;
            drawerAction(items, name, Objects.equals(name, localName), () -> {
                if (!Objects.equals(name, localName)) switchFile(() -> openLocal(name));
            });
        }
        if (!any) {
            TextView empty = label(text("暂无已保存程序", "No saved programs"), 13, colors.muted);
            empty.setPadding(dp(8), dp(8), dp(8), dp(8));
            items.addView(empty);
        }
        if (!recentDocuments.isEmpty()) {
            drawerHeading(items, text("最近打开", "Recent documents"));
            for (RecentDocument recent : recentDocuments) {
                drawerAction(items, recent.name, recent.uri.equals(document), () -> {
                    if (!recent.uri.equals(document)) switchFile(() -> openRecent(recent));
                });
            }
        }
        line(items, colors.hairline, 1);
        Button examples = drawerButton(text("示例", "Examples"), Icon.BOOK, false,
                () -> switchFile(this::examplesDialog));
        examples.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        examples.setBackground(colors.interactive(examples, Color.TRANSPARENT, 0));
        items.addView(examples, new LinearLayout.LayoutParams(-1, dp(48)));
        drawer.setFocusableInTouchMode(true);
        drawer.setDefaultFocusHighlightEnabled(false);
        drawer.requestFocus();
        Motion.enter(drawerScrim, 0, 0);
        Motion.enter(drawer, -dp(40), 0);
    }

    private void drawerHeading(LinearLayout host, String value) {
        TextView heading = label(value, 12, colors.muted);
        heading.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        heading.setPadding(dp(4), dp(16), dp(4), dp(7));
        if (android.os.Build.VERSION.SDK_INT >= 28) heading.setAccessibilityHeading(true);
        host.addView(heading);
    }

    private void showFileActions(View anchor) {
        android.widget.PopupMenu menu = new android.widget.PopupMenu(themed(), anchor, Gravity.END);
        menu.getMenu().add(0, 1, 0, text("保存", "Save"));
        menu.getMenu().add(0, 2, 1, text("另存到设备", "Save to device"));
        if (localName != null) menu.getMenu().add(0, 3, 2, text("删除本地文件", "Delete local file"));
        menu.setOnMenuItemClickListener(item -> {
            closeDrawer();
            if (item.getItemId() == 1) saveFile();
            else if (item.getItemId() == 2) saveAs();
            else confirmDelete();
            return true;
        });
        menu.show();
    }

    private Button drawerButton(String name, Icon icon, boolean primary, Runnable action) {
        Button b = compactText(name, v -> { closeDrawer(); action.run(); });
        b.setTextSize(13);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        b.setTextColor(primary ? colors.onAccentSoft : colors.text);
        b.setBackground(colors.interactive(b, primary ? colors.accentSoft : Color.TRANSPARENT, primary ? 0 : colors.hairline));
        b.setCompoundDrawablesRelativeWithIntrinsicBounds(new Glyph(icon, primary ? colors.onAccentSoft : colors.muted, dp(18)), null, null, null);
        b.setCompoundDrawablePadding(dp(8));
        b.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        b.setPadding(dp(12), 0, dp(12), 0);
        return b;
    }

    private void drawerAction(LinearLayout host, String name, boolean selected, Runnable action) {
        Button b = drawerButton(name, Icon.FILE, false, action);
        b.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        b.setTypeface(Typeface.MONOSPACE);
        b.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        b.setSelected(selected);
        b.setBackground(colors.interactive(b, selected ? colors.accentSoft : Color.TRANSPARENT, 0));
        host.addView(b, new LinearLayout.LayoutParams(-1, dp(48)));
    }

    private void closeDrawer() {
        if (drawer == null) return;
        LinearLayout closing = drawer;
        View shade = drawerScrim;
        FrameLayout parent = root;
        drawer = null;
        drawerScrim = null;
        closing.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        if (shade != null) Motion.exit(shade, 0, 0, () -> parent.removeView(shade));
        Motion.exit(closing, -dp(40), 0, () -> parent.removeView(closing));
        workspace.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
        fileButton.requestFocus();
    }

    private boolean isLocalSource(String name) {
        return isCName(name) && new File(getFilesDir(), name).isFile();
    }

    private static boolean isCName(String name) {
        return name != null && name.toLowerCase(Locale.ROOT).endsWith(".c");
    }

    private void switchFile(Runnable action) {
        if (!dirty) { action.run(); return; }
        new AlertDialog.Builder(themed()).setTitle(text("当前代码尚未保存成文件", "Current code has not been saved to a file"))
                .setMessage(text("自动草稿只保留当前文件。切换前可以先保存。", "The draft saves the current file only. Save it before switching to keep it."))
                .setNegativeButton(text("取消", "Cancel"), null)
                .setNeutralButton(text("先保存", "Save first"), (dialog, which) -> saveFile())
                .setPositiveButton(text("继续切换", "Switch anyway"), (dialog, which) -> action.run()).show();
    }

    private void pickFile() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        launchPicker(i, OPEN_DOCUMENT);
    }

    private void saveAs() {
        String name = currentName.endsWith(".c") ? currentName : currentName + ".c";
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT).setType("application/octet-stream")
                .addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_TITLE, name)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        launchPicker(i, CREATE_DOCUMENT);
    }

    private void launchPicker(Intent intent, int request) {
        try { startActivityForResult(intent, request); }
        catch (android.content.ActivityNotFoundException error) { toast(text("系统文件选择器不可用", "System file picker unavailable")); }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (result != RESULT_OK || data == null || data.getData() == null) return;
        if (request != OPEN_DOCUMENT && request != CREATE_DOCUMENT) return;
        Uri uri = data.getData();
        ContentResolver resolver = getContentResolver();
        int flags = data.getFlags() & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        if (flags != 0) try { resolver.takePersistableUriPermission(uri, flags); }
        catch (SecurityException ignored) {}
        if (request == CREATE_DOCUMENT) {
            if (writeDocument(uri)) {
                document = uri;
                localName = null;
                currentName = nameOf(uri);
                saved();
            }
        } else {
            String name = nameOf(uri);
            if (!isCName(name)) {
                toast(text("请选择 .c 文件", "Choose a .c file"));
                return;
            }
            try {
                openDocument(name, uri);
            } catch (IOException | RuntimeException error) {
                toast(text("无法打开文件：", "Could not open file: ") + error.getMessage());
            }
        }
    }

    private String nameOf(Uri uri) {
        String name = queryName(uri);
        return name == null || name.isEmpty() ? "main.c" : name;
    }

    private String queryName(Uri uri) {
        try (Cursor cursor = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) return cursor.getString(0);
        } catch (RuntimeException ignored) {}
        return null;
    }

    private void openDocument(String name, Uri uri) throws IOException {
        try (InputStream input = getContentResolver().openInputStream(uri)) {
            installCode(name, null, uri, readCode(input), false);
        }
        rememberDocument(name, uri);
    }

    private void openRecent(RecentDocument recent) {
        try {
            String name = queryName(recent.uri);
            openDocument(isCName(name) ? name : recent.name, recent.uri);
        } catch (java.io.FileNotFoundException | SecurityException error) {
            new AlertDialog.Builder(themed()).setTitle(text("无法打开原文件", "Original file unavailable"))
                    .setMessage(text("文件可能已移动、删除，或访问权限已失效。", "The file may have moved, been deleted, or lost its permission."))
                    .setNegativeButton(text("取消", "Cancel"), null)
                    .setNeutralButton(text("移除记录", "Remove entry"), (dialog, which) -> {
                        recentDocuments.removeIf(item -> item.uri.equals(recent.uri));
                        saveRecentDocuments();
                        openDrawer();
                    })
                    .setPositiveButton(text("从设备打开", "Open from device"), (dialog, which) -> pickFile())
                    .show();
        } catch (IOException | RuntimeException error) {
            toast(text("无法打开文件：", "Could not open file: ") + error.getMessage());
        }
    }

    private static final class RecentDocument {
        final String name;
        final Uri uri;

        RecentDocument(String name, Uri uri) { this.name = name; this.uri = uri; }
    }

    private void restoreRecentDocuments() {
        try {
            JSONArray entries = new JSONArray(prefs.getString("recent_documents", "[]"));
            for (int i = 0; i < entries.length() && recentDocuments.size() < MAX_RECENT; i++) {
                JSONObject item = entries.optJSONObject(i);
                if (item == null) continue;
                String name = item.optString("name");
                Uri uri = Uri.parse(item.optString("uri"));
                if (isCName(name) && "content".equals(uri.getScheme())) recentDocuments.add(new RecentDocument(name, uri));
            }
        } catch (JSONException ignored) {}
        if (prefs.getBoolean("recent_documents_migrated", false)) return;
        if (document != null) rememberDocument(currentName, document);
        historyWorker.execute(() -> {
            ArrayList<RecentDocument> recovered = new ArrayList<>();
            try {
                ArrayList<UriPermission> grants = new ArrayList<>(getContentResolver().getPersistedUriPermissions());
                grants.sort((a, b) -> Long.compare(b.getPersistedTime(), a.getPersistedTime()));
                for (UriPermission grant : grants) {
                    if (Thread.currentThread().isInterrupted() || recovered.size() >= MAX_RECENT) break;
                    if (!grant.isReadPermission()) continue;
                    String name = queryName(grant.getUri());
                    if (isCName(name)) recovered.add(new RecentDocument(name, grant.getUri()));
                }
            } catch (RuntimeException ignored) {}
            main.post(() -> {
                if (destroyed) return;
                for (RecentDocument entry : recovered) {
                    if (recentDocuments.size() >= MAX_RECENT) break;
                    if (!hasRecentDocument(entry.uri)) recentDocuments.add(entry);
                }
                saveRecentDocuments();
                prefs.edit().putBoolean("recent_documents_migrated", true).apply();
                if (!recovered.isEmpty() && drawer != null) {
                    closeDrawer();
                    openDrawer();
                }
            });
        });
    }

    private boolean hasRecentDocument(Uri uri) {
        for (RecentDocument entry : recentDocuments) if (uri.equals(entry.uri)) return true;
        return false;
    }

    private void rememberDocument(String name, Uri uri) {
        if (!isCName(name) || !"content".equals(uri.getScheme())) return;
        recentDocuments.removeIf(item -> uri.equals(item.uri));
        recentDocuments.add(0, new RecentDocument(name, uri));
        while (recentDocuments.size() > MAX_RECENT) recentDocuments.remove(recentDocuments.size() - 1);
        saveRecentDocuments();
    }

    private void saveRecentDocuments() {
        JSONArray data = new JSONArray();
        for (RecentDocument entry : recentDocuments) {
            try { data.put(new JSONObject().put("name", entry.name).put("uri", entry.uri.toString())); }
            catch (JSONException ignored) {}
        }
        prefs.edit().putString("recent_documents", data.toString()).apply();
    }

    private void openLocal(String name) {
        try (InputStream input = new AtomicFile(new File(getFilesDir(), name)).openRead()) {
            installCode(name, name, null, readCode(input), false);
        }
        catch (IOException error) { toast(text("无法打开文件：", "Could not open file: ") + error.getMessage()); }
    }

    private void installCode(String name, String local, Uri uri, String code, boolean changed) {
        cancelAgentPreview();
        runGeneration++;
        main.removeCallbacks(timer);
        NativeCompiler.Session previous = session;
        session = null;
        if (previous != null) previous.stop();
        state = RunState.IDLE;
        started = 0;
        duration = 0;
        exitCode = 0;
        runSource = null;
        output.setLength(0);
        consoleColors.reset();
        outputFooter = "";
        pendingDiagnostic.setLength(0);
        pendingOverflow = false;
        diagnostics.clear();
        marks.clear();
        terminalInput.setText("");
        replacing = true;
        currentName = name;
        localName = local;
        document = uri;
        dirty = changed;
        editor.loadCode(code);
        sourceRevision++;
        editor.setSelection(0);
        editor.scrollTo(0, 0);
        replacing = false;
        renderOutput();
        rebuildProblems();
        highlight();
        updateGutter();
        updateFileUi();
        updateRunUi();
        selectPanel(false);
        saveDraft();
    }

    private void saveFile() {
        if (document != null) {
            if (writeDocument(document)) saved();
            else saveAs();
        } else if (localName != null) {
            if (writeLocal(localName)) saved();
        } else saveProgramDialog();
    }

    private void saveProgramDialog() {
        EditText name = new EditText(themed());
        name.setSingleLine(true);
        name.setHint(text("文件名", "File name"));
        name.setContentDescription(text("文件名", "File name"));
        name.setFilters(new InputFilter[] { new InputFilter.LengthFilter(80) });
        name.setText(currentName);
        name.setSelectAllOnFocus(true);
        name.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | EditorInfo.IME_FLAG_NO_FULLSCREEN);
        Dialog dialog = new Dialog(themed());
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        LinearLayout form = column();
        form.setPadding(dp(24), dp(24), dp(24), dp(24));
        form.setBackground(colors.surface(form, colors.floating, colors.hairline, 24));
        TextView title = label(text("保存程序", "Save program"), 20, colors.text);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        LinearLayout.LayoutParams titleSize = new LinearLayout.LayoutParams(-1, -2);
        titleSize.bottomMargin = dp(20);
        form.addView(title, titleSize);
        name.setTextSize(15);
        name.setTextColor(colors.text);
        name.setHintTextColor(colors.muted);
        name.setBackground(colors.surface(name, colors.control, colors.line, 12));
        name.setPadding(dp(16), 0, dp(16), 0);
        form.addView(name, new LinearLayout.LayoutParams(-1, dp(56)));
        Button dismiss = button(text("取消", "Cancel"), null, false, v -> dialog.dismiss());
        Button commit = button(text("保存", "Save"), null, true, null);
        LinearLayout actions = row();
        actions.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        actions.setPadding(0, dp(24), 0, 0);
        form.addView(actions, new LinearLayout.LayoutParams(-1, -2));
        for (Button action : new Button[]{dismiss, commit}) {
            LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(-2, dp(48));
            size.setMarginStart(dp(8));
            actions.addView(action, size);
        }
        dialog.setContentView(form);
        if (android.os.Build.VERSION.SDK_INT >= 28) form.setAccessibilityPaneTitle(text("保存程序", "Save program"));
        android.view.Window saveWindow = dialog.getWindow();
        if (saveWindow != null) {
            saveWindow.setBackgroundDrawableResource(android.R.color.transparent);
            saveWindow.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            saveWindow.setLayout(Math.min(dp(448), root.getWidth() - dp(24)), -2);
        }
        dialog.setOnShowListener(unused -> {
            commit.setOnClickListener(v -> {
                String chosen = name.getText().toString().trim();
                if (chosen.isEmpty() || chosen.startsWith(".") || chosen.indexOf('/') >= 0
                        || chosen.indexOf('\\') >= 0 || chosen.indexOf(':') >= 0
                        || chosen.getBytes(StandardCharsets.UTF_8).length > 240) {
                    name.setError(text("请输入有效的文件名", "Enter a valid file name"));
                    return;
                }
                if (!isCName(chosen)) chosen += ".c";
                if (new File(getFilesDir(), chosen).exists()) {
                    name.setError(text("同名程序已存在", "A program with this name exists"));
                    return;
                }
                if (!writeLocal(chosen)) return;
                document = null;
                localName = chosen;
                currentName = chosen;
                dialog.dismiss();
                saved();
            });
            name.setOnEditorActionListener((view, action, event) -> {
                if (event != null && (event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                        || event.getKeyCode() == KeyEvent.KEYCODE_NUMPAD_ENTER) && event.hasNoModifiers()) {
                    if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) commit.performClick();
                    return true;
                }
                if (action == EditorInfo.IME_ACTION_DONE) { commit.performClick(); return true; }
                return false;
            });
            name.requestFocus();
        });
        dialog.show();
        if (saveWindow != null) saveWindow.setLayout(Math.min(dp(448), root.getWidth() - dp(32)), -2);
        Motion.enter(form, 0, dp(12));
    }

    private boolean writeLocal(String name) {
        AtomicFile target = new AtomicFile(new File(getFilesDir(), name));
        FileOutputStream stream = null;
        try {
            stream = target.startWrite();
            stream.write(editor.getText().toString().getBytes(StandardCharsets.UTF_8));
            target.finishWrite(stream);
            return true;
        } catch (IOException | RuntimeException error) {
            if (stream != null) target.failWrite(stream);
            toast(text("保存失败：", "Save failed: ") + error.getMessage());
            return false;
        }
    }

    private boolean writeDocument(Uri uri) {
        try (OutputStream stream = getContentResolver().openOutputStream(uri, "wt")) {
            if (stream == null) throw new IOException(text("无法写入文件", "File is not writable"));
            stream.write(editor.getText().toString().getBytes(StandardCharsets.UTF_8));
            return true;
        } catch (IOException | RuntimeException error) {
            toast(text("保存失败：", "Save failed: ") + error.getMessage());
            return false;
        }
    }

    private void confirmDelete() {
        String name = localName;
        if (!isLocalSource(name)) return;
        new AlertDialog.Builder(themed()).setTitle(text("删除 ", "Delete ") + name + "?")
                .setNegativeButton(text("取消", "Cancel"), null)
                .setPositiveButton(text("删除", "Delete"), (dialog, which) -> {
                    if (deleteFile(name)) installCode("main.c", null, null, "", false);
                    else toast(text("删除失败", "Delete failed"));
                }).show();
    }

    private void saved() {
        dirty = false;
        if (document != null) rememberDocument(currentName, document);
        saveDraft();
        updateFileUi();
        toast(text("已保存", "Saved"));
    }

    private String readDraft() {
        String encoded = prefs.getString("code_b64", null);
        if (encoded != null) {
            try {
                return new String(android.util.Base64.decode(encoded, android.util.Base64.NO_WRAP),
                        StandardCharsets.UTF_8);
            } catch (IllegalArgumentException ignored) {}
        }
        return prefs.getString("code", "");
    }

    private void saveDraft() {
        if (editor == null) return;
        String encoded = android.util.Base64.encodeToString(editor.getText().toString().getBytes(StandardCharsets.UTF_8),
                android.util.Base64.NO_WRAP);
        prefs.edit().putString("code_b64", encoded).remove("code").putString("name", currentName)
                .putString("local_file", localName).putString("document", document == null ? "" : document.toString())
                .putInt("caret", editor.getSelectionStart()).putInt("caret_end", editor.getSelectionEnd())
                .putInt("scroll_x", editor.getScrollX()).putInt("scroll_y", editor.getScrollY())
                .putBoolean("dirty", dirty).apply();
    }

    private void updateFileUi() {
        fileLabel.setText(currentName);
        int iconColor = dirty ? colors.warning : colors.accent;
        fileLabel.setCompoundDrawablesRelativeWithIntrinsicBounds(
                new Glyph(Icon.FILE, iconColor, dp(15)), null, null, null);
        fileLabel.setContentDescription(currentName + (dirty
                ? text("，有未保存更改", ", unsaved changes")
                : document != null || localName != null ? text("，已保存", ", saved")
                : text("，未命名草稿", ", new draft")));
    }

    private String readCode(InputStream stream) throws IOException {
        if (stream == null) throw new IOException(text("文件不可读", "File is not readable"));
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        for (int count; (count = stream.read(buffer)) != -1;) {
            if (bytes.size() + count > MAX_SOURCE_BYTES) throw new IOException(text("文件超过 2 MB", "File exceeds 2 MB"));
            bytes.write(buffer, 0, count);
        }
        String code = SourceText.decode(bytes.toByteArray());
        return code.replace("\r\n", "\n").replace('\r', '\n');
    }

    private void examplesDialog() {
        String[] names = {text("你好，世界", "Hello World"), text("结构体与数组", "Structs and arrays"),
                text("连续输入", "Repeated scanf"), text("指针", "Pointers"), text("数学函数", "Math"),
                "DeepSeek API · HTTPS"};
        String[] sources = {
            "#include <stdio.h>\n\nint main(void) {\n    printf(\"Hello, world!\\n\");\n    return 0;\n}\n",
            "#include <stdio.h>\nstruct Point { int x, y; };\n\nint main(void) {\n    int a[3] = {1, 2, 3};\n    struct Point p = {4, 5};\n    printf(\"%d %d\\n\", a[0], p.x);\n    return 0;\n}\n",
            "#include <stdio.h>\n\nint main(void) {\n    int a, b;\n    printf(\"First: \");\n    if (scanf(\"%d\", &a) != 1) return 1;\n    printf(\"Second: \");\n    if (scanf(\"%d\", &b) != 1) return 1;\n    printf(\"Sum=%d\\n\", a + b);\n    return 0;\n}\n",
            "#include <stdio.h>\n\nint main(void) {\n    int n = 7;\n    int *p = &n;\n    printf(\"%d\\n\", *p);\n    return 0;\n}\n",
            "#include <stdio.h>\n#include <math.h>\n\nint main(void) {\n    printf(\"%.2f\\n\", sqrt(81.0));\n    return 0;\n}\n"
        };
        new AlertDialog.Builder(themed()).setTitle(text("示例", "Examples"))
                .setItems(names, (dialog, which) -> {
                    if (which < sources.length) installCode("main.c", null, null, sources[which], true);
                    else loadDeepSeekExample();
                }).show();
    }

    private void loadDeepSeekExample() {
        try (InputStream input = getAssets().open("examples/deepseek.c")) {
            installCode("deepseek.c", null, null, readCode(input), true);
        } catch (IOException error) {
            toast(text("无法打开 HTTPS 示例", "Could not open HTTPS example"));
        }
    }

    private void showSettings() {
        if (settingsOpen) return;
        if (ai != null && ai.isOpen()) ai.close();
        closeDrawer();
        hideIme();
        settingsOpen = true;
        workspace.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        settingsScrim = new View(this);
        settingsScrim.setBackgroundColor(colors.light ? 0x4025231f : 0x700a0908);
        settingsScrim.setOnClickListener(v -> closeSettings());
        settingsScrim.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        root.addView(settingsScrim, new FrameLayout.LayoutParams(-1, -1));
        settings = column();
        settings.setBackground(colors.surface(settings, colors.floating, colors.hairline, 24));
        settings.setClipToOutline(true);
        settings.setElevation(dp(10));
        settings.setClickable(true);
        int availableWidth = root.getWidth() > 0 ? root.getWidth() : dp(getResources().getConfiguration().screenWidthDp);
        int drawerWidth = Math.max(1, Math.min(dp(420), availableWidth - dp(32)));
        FrameLayout.LayoutParams settingsSize = new FrameLayout.LayoutParams(drawerWidth, -1, Gravity.RIGHT);
        settingsSize.setMargins(dp(8), dp(8), dp(8), dp(8));
        root.addView(settings, settingsSize);
        LinearLayout bar = row();
        bar.setPadding(dp(24), dp(8), dp(8), dp(8));
        settings.addView(bar, new LinearLayout.LayoutParams(-1, dp(64)));
        TextView title = label(text("设置", "Settings"), 20, colors.text);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        bar.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        ImageButton back = iconAction(text("关闭设置", "Close settings"), Icon.CLOSE, false, v -> closeSettings());
        bar.addView(back, new LinearLayout.LayoutParams(dp(48), dp(48)));
        ScrollView scroll = new ScrollView(this);
        settings.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        LinearLayout body = column();
        body.setPadding(dp(24), dp(8), dp(24), dp(24));
        ScrollView.LayoutParams bodyLp = new ScrollView.LayoutParams(-1, -2);
        scroll.addView(body, bodyLp);
        LinearLayout appearance = settingsGroup(body, text("外观", "Appearance"));
        TextView themeLabel = label(text("主题", "Theme"), 13, colors.muted);
        themeLabel.setPadding(0, 0, 0, dp(6));
        appearance.addView(themeLabel);
        RadioGroup themes = new RadioGroup(themed());
        themes.setOrientation(RadioGroup.VERTICAL);
        int[] ids = { View.generateViewId(), View.generateViewId(), View.generateViewId() };
        String[] names = {text("跟随系统", "System"), text("浅色", "Light"), text("深色", "Dark")};
        Icon[] icons = {Icon.MONITOR, Icon.SUN, Icon.MOON};
        for (int i = 0; i < names.length; i++) {
            RadioButton radio = new RadioButton(themed());
            radio.setId(ids[i]);
            radio.setText(names[i]);
            radio.setButtonDrawable((Drawable) null);
            radio.setTextSize(13);
            radio.setSingleLine(true);
            radio.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
            radio.setCompoundDrawablePadding(dp(6));
            radio.setPadding(dp(12), 0, dp(12), 0);
            RadioGroup.LayoutParams lp = new RadioGroup.LayoutParams(-1, dp(48));
            if (i < 2) lp.bottomMargin = dp(8);
            themes.addView(radio, lp);
        }
        themes.check(ids[Math.max(0, Math.min(2, themeMode))]);
        paintThemeChoices(themes, icons);
        themes.setOnCheckedChangeListener((group, checked) -> {
            int mode = checked == ids[1] ? 1 : checked == ids[2] ? 2 : 0;
            if (mode == themeMode) return;
            themeMode = mode;
            prefs.edit().putInt("theme_mode", themeMode).apply();
            if (isLight() != colors.light) refreshTheme();
            else paintThemeChoices(themes, icons);
        });
        appearance.addView(themes);
        LinearLayout edit = settingsGroup(body, text("编辑器", "Editor"));
        LinearLayout fontLine = row();
        TextView fontName = label(text("代码字号", "Code font size"), 14, colors.text);
        fontLine.addView(fontName, new LinearLayout.LayoutParams(0, -2, 1));
        TextView size = label(fontLabel(), 13, colors.onAccentSoft);
        size.setTypeface(Typeface.MONOSPACE);
        size.setPadding(dp(8), dp(4), dp(8), dp(4));
        size.setBackground(colors.surface(size, colors.accentSoft, 0, 4));
        fontLine.addView(size);
        edit.addView(fontLine);
        TextView preview = label("printf(\"Hello, C!\\n\");", fontSize, colors.text);
        preview.setTypeface(Typeface.MONOSPACE);
        preview.setSingleLine(true);
        preview.setEllipsize(android.text.TextUtils.TruncateAt.END);
        preview.setText(CSyntax.highlight("printf(\"Hello, C!\\n\");", colors));
        preview.setPadding(dp(12), dp(8), dp(12), dp(8));
        preview.setBackground(colors.surface(preview, colors.codeSurface, colors.hairline, 5));
        SeekBar scale = new SeekBar(themed());
        scale.setContentDescription(text("编辑器字号", "Editor font size"));
        scale.setMax(12);
        scale.setProgress(fontSize - 12);
        scale.setMinimumHeight(dp(48));
        scale.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                fontSize = 12 + progress;
                prefs.edit().putInt("font", fontSize).apply();
                size.setText(fontLabel());
                preview.setTextSize(fontSize);
                editor.setTextSize(fontSize);
                diffEditor.setTextSize(fontSize);
                diffGutter.requestLayout();
                diffGutter.invalidate();
                updateGutter();
            }
            @Override public void onStartTrackingTouch(SeekBar bar) {}
            @Override public void onStopTrackingTouch(SeekBar bar) {}
        });
        edit.addView(scale, new LinearLayout.LayoutParams(-1, dp(48)));
        edit.addView(preview, new LinearLayout.LayoutParams(-1, -2));
        View gap = new View(this);
        edit.addView(gap, new LinearLayout.LayoutParams(1, dp(8)));
        line(edit, colors.hairline, 1);
        android.widget.Switch symbols = new android.widget.Switch(themed());
        symbols.setText(text("屏幕符号按键", "On-screen symbol keys"));
        symbols.setTextColor(colors.text);
        symbols.setMinHeight(dp(48));
        symbols.setChecked(symbolsEnabled);
        symbols.setOnCheckedChangeListener((button, checked) -> {
            symbolsEnabled = checked;
            prefs.edit().putBoolean("symbols", checked).apply();
            refreshTheme();
        });
        edit.addView(symbols, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout updates = settingsGroup(body, text("更新", "Updates"));
        TextView installed = label(text("当前版本 ", "Installed version ") + AppUpdater.currentVersionName(this)
                + " (" + AppUpdater.currentVersionCode(this) + ")", 13, colors.muted);
        updates.addView(installed);
        updateStatus = label(text("从 GitHub Releases 获取新版本", "Updates are delivered from GitHub Releases"), 13, colors.text);
        updateStatus.setPadding(0, dp(8), 0, dp(8));
        updates.addView(updateStatus);
        Button checkUpdate = button(text("检查更新", "Check for updates"), null, false, v -> checkForUpdates(true));
        updates.addView(checkUpdate, new LinearLayout.LayoutParams(-1, dp(48)));
        if (AppUpdater.hasPendingDownload(this)) {
            Button installUpdate = button(text("安装已下载的更新", "Install downloaded update"), null, true, v -> {
                String error = AppUpdater.installCached(this);
                if (error != null) toast(error);
            });
            LinearLayout.LayoutParams installParams = new LinearLayout.LayoutParams(-1, dp(48));
            installParams.topMargin = dp(8);
            updates.addView(installUpdate, installParams);
        }
        android.widget.Switch autoUpdate = new android.widget.Switch(themed());
        autoUpdate.setText(text("自动检查更新", "Check for updates automatically"));
        autoUpdate.setTextColor(colors.text);
        autoUpdate.setMinHeight(dp(48));
        autoUpdate.setChecked(prefs.getBoolean("auto_update", true));
        autoUpdate.setOnCheckedChangeListener((button, checked) -> {
            prefs.edit().putBoolean("auto_update", checked).apply();
            if (checked) {
                UpdateCheckJob.schedule(this);
                requestUpdateNotificationPermission();
                checkForUpdates(false);
            } else UpdateCheckJob.cancel(this);
        });
        updates.addView(autoUpdate, new LinearLayout.LayoutParams(-1, -2));
        settings.setFocusableInTouchMode(true);
        settings.setDefaultFocusHighlightEnabled(false);
        settings.requestFocus();
        Motion.enter(settingsScrim, 0, 0);
        Motion.enter(settings, dp(48), 0);
    }

    private void paintThemeChoices(RadioGroup themes, Icon[] icons) {
        for (int i = 0; i < themes.getChildCount(); i++) {
            RadioButton chip = (RadioButton) themes.getChildAt(i);
            boolean checked = chip.isChecked();
            int ink = checked ? colors.onAccentSoft : colors.text;
            chip.setTextColor(ink);
            chip.setTypeface(Typeface.create(checked ? "sans-serif-medium" : "sans-serif", Typeface.NORMAL));
            chip.setCompoundDrawablesRelativeWithIntrinsicBounds(new Glyph(icons[i], ink, dp(16)), null, null, null);
            chip.setBackground(colors.interactive(chip, checked ? colors.accentSoft : colors.control,
                    checked ? colors.accent : colors.hairline));
        }
    }

    private String fontLabel() { return fontSize + " sp"; }

    private LinearLayout settingsGroup(LinearLayout body, String name) {
        LinearLayout group = column();
        group.setPadding(0, dp(8), 0, dp(16));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = dp(16);
        body.addView(group, lp);
        TextView title = label(name, 16, colors.text);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setPadding(0, 0, 0, dp(12));
        if (android.os.Build.VERSION.SDK_INT >= 28) title.setAccessibilityHeading(true);
        group.addView(title);
        return group;
    }

    private void closeSettings() {
        if (!settingsOpen) return;
        LinearLayout closing = settings;
        View shade = settingsScrim;
        FrameLayout parent = root;
        settings = null;
        settingsScrim = null;
        settingsOpen = false;
        closing.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        if (shade != null) Motion.exit(shade, 0, 0, () -> parent.removeView(shade));
        Motion.exit(closing, dp(48), 0, () -> parent.removeView(closing));
        workspace.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
        settingsButton.requestFocus();
    }

    private void hideIme() {
        InputMethodManager ime = getSystemService(InputMethodManager.class);
        if (ime != null) ime.hideSoftInputFromWindow(root.getWindowToken(), 0);
    }

    private LinearLayout row() {
        LinearLayout host = new LinearLayout(this);
        host.setGravity(Gravity.CENTER_VERTICAL);
        return host;
    }

    private LinearLayout column() {
        LinearLayout host = new LinearLayout(this);
        host.setOrientation(LinearLayout.VERTICAL);
        return host;
    }

    private void line(LinearLayout host, int color, int size) {
        View v = new View(this);
        v.setBackgroundColor(color);
        host.addView(v, new LinearLayout.LayoutParams(-1, dp(size)));
    }

    private TextView label(String value, int size, int color) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        return view;
    }

    private Button button(String value, Icon icon, boolean primary, View.OnClickListener action) {
        Button button = new Button(themed());
        button.setText(value);
        button.setTextSize(13);
        button.setAllCaps(false);
        button.setSingleLine(true);
        button.setMinWidth(dp(48));
        button.setMinimumWidth(dp(48));
        button.setMinHeight(dp(48));
        button.setMinimumHeight(dp(48));
        button.setPadding(dp(8), 0, dp(8), 0);
        button.setStateListAnimator(null);
        if (icon != null) {
            Drawable glyph = new Glyph(icon, primary ? colors.onAccent : colors.text, dp(17));
            button.setCompoundDrawablesRelativeWithIntrinsicBounds(glyph, null, null, null);
            button.setCompoundDrawablePadding(dp(5));
        }
        restyle(button, primary);
        button.setOnClickListener(action);
        return button;
    }

    private void restyle(Button button, boolean primary) {
        button.setTextColor(primary ? colors.onAccent : colors.text);
        colors.styleAction(button, primary);
    }

    private Button compactText(String value, View.OnClickListener action) {
        Button control = new Button(themed());
        control.setText(value);
        control.setTextSize(11);
        control.setAllCaps(false);
        control.setSingleLine(true);
        control.setMinWidth(dp(48));
        control.setMinimumWidth(dp(48));
        control.setMinHeight(dp(48));
        control.setMinimumHeight(dp(48));
        control.setPadding(dp(8), 0, dp(8), 0);
        control.setStateListAnimator(null);
        control.setTextColor(colors.muted);
        control.setBackground(actionSurface(control, false));
        control.setOnClickListener(action);
        return control;
    }

    private ImageButton iconAction(String description, Icon icon, boolean accent, View.OnClickListener action) {
        ImageButton control = new ImageButton(themed());
        control.setMinimumWidth(dp(48));
        control.setMinimumHeight(dp(48));
        control.setPadding(0, 0, 0, 0);
        control.setScaleType(android.widget.ImageView.ScaleType.CENTER);
        int ink = icon == Icon.PLAY ? colors.onRun : accent ? colors.accent : colors.text;
        control.setImageDrawable(new Glyph(icon, ink, dp(icon == Icon.PLAY ? 26 : 20)));
        control.setBackground(actionSurface(control, false));
        control.setContentDescription(description);
        control.setTooltipText(description);
        control.setOnClickListener(action);
        control.setDefaultFocusHighlightEnabled(false);
        control.setPointerIcon(android.view.PointerIcon.getSystemIcon(this, android.view.PointerIcon.TYPE_HAND));
        return control;
    }

    private Drawable toolSurface(View view, int fill, int border) {
        return colors.interactive(view, fill, border);
    }

    private Drawable actionSurface(View view, boolean selected) {
        return toolSurface(view, selected ? colors.accentSoft : Color.TRANSPARENT, 0);
    }

    private void insetIconBackground(ImageButton button, Drawable background) {
        int inset = dp(4);
        button.setBackground(new android.graphics.drawable.InsetDrawable(background, inset, inset, inset, inset));
    }

    private void toolbarSeparator(LinearLayout bar) {
        View rule = new View(this);
        rule.setBackgroundColor(colors.hairline);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(1), dp(15));
        lp.setMargins(dp(2), 0, dp(6), 0);
        bar.addView(rule, lp);
    }

    private void tintTab(Button button, boolean selected) {
        button.setTextColor(selected ? colors.onAccentSoft : colors.muted);
        button.setTypeface(Typeface.create(selected ? "sans-serif-medium" : "sans-serif", Typeface.NORMAL));
        button.setSelected(selected);
        button.setBackground(new android.graphics.drawable.InsetDrawable(
                colors.interactive(button, selected ? colors.accentSoft : Color.TRANSPARENT, 0, 7),
                dp(4), dp(4), dp(4), dp(4)));
        button.setPadding(dp(12), 0, dp(12), 0);
    }

    private void addAction(LinearLayout bar, View button) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.setMarginEnd(dp(4));
        bar.addView(button, lp);
    }

    private void enable(View view, boolean enabled) {
        if (view.isEnabled() != enabled) view.setEnabled(enabled);
        view.setAlpha(enabled ? 1 : .53f);
    }

    private void toast(String message) { Toast.makeText(this, message, Toast.LENGTH_SHORT).show(); }

    private enum Icon { MENU, PLAY, STOP, MORE, BACK, CLEAR, SEND, CLOSE, ADD, FOLDER, FILE, PROMPT, BOOK, MONITOR, SUN, MOON, SETTINGS, UNDO, REDO, API, REGENERATE, UP, DOWN }

    private final class Glyph extends Drawable {
        private final Drawable delegate;
        private final int size;

        Glyph(Icon icon, int color, int size) {
            this.size = size;
            delegate = AppIcons.of(MainActivity.this, icon.name(), color, size);
        }

        @Override public int getIntrinsicWidth() { return size; }
        @Override public int getIntrinsicHeight() { return size; }
        @Override protected void onBoundsChange(Rect bounds) { delegate.setBounds(bounds); }
        @Override public void setAlpha(int alpha) { delegate.setAlpha(alpha); }
        @Override public void setColorFilter(ColorFilter filter) { delegate.setColorFilter(filter); }
        @Override public int getOpacity() { return delegate.getOpacity() == PixelFormat.UNKNOWN ? PixelFormat.TRANSLUCENT : delegate.getOpacity(); }
        @Override public void draw(Canvas canvas) { delegate.setBounds(getBounds()); delegate.draw(canvas); }
    }
}
