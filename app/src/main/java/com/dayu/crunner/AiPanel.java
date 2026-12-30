package com.dayu.crunner;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.StateListDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.method.PasswordTransformationMethod;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.PointerIcon;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;

import com.dayu.crunner.AiChatStore.Conversation;
import com.dayu.crunner.AiChatStore.Settings;
import com.dayu.crunner.AiChatStore.Turn;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.security.GeneralSecurityException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

public final class AiPanel {
    private static final Executor WORKERS = Executors.newCachedThreadPool();
    private static final Executor SETTINGS_IO = Executors.newSingleThreadExecutor();
    private static final int MAX_CONTEXT = 400_000;
    private static final int WINDOW_GAP_DP = 8;
    private static final int TOOLBAR_DP = 49;
    private static final int STDIN_DP = 64;
    private static final int MIN_WIDTH_DP = 360;
    private static final int MIN_HEIGHT_DP = 214;
    private static final int ACTION_DP = 40;
    private static final int MAX_TITLE_CODE_POINTS = 24;
    private static final int MAX_SUMMARY_CODE_POINTS = 140;
    private static final int MAX_TITLE_INPUT = 16_000;
    private static final String TITLE_SYSTEM_PROMPT = "FEIYU_TITLE_SUMMARY_V1\n你是对话标题编辑器。阅读整段对话，先总结当前核心主题与最新变化，再据此生成标题。\n"
            + "要求：\n"
            + "1. summary 是简洁的主题总结，概括当前讨论内容，不照抄用户原句，不粘贴代码；\n"
            + "2. title 根据 summary 提炼，简洁具体，优先使用4到12个汉字，英文不超过6个词；\n"
            + "3. 标题不要引号、书名号、Markdown、序号、句号，不要以“关于”“对话”等空词开头；\n"
            + "4. 话题已经变化时以最新内容为准，不沿用旧标题；\n"
            + "5. 只输出一个 JSON 对象，格式为 {\"summary\":\"主题总结\",\"title\":\"标题\"}，不要输出其他内容。";
    private final Activity host;
    private final FrameLayout root;
    private final WorkspaceTheme theme;
    private final AiChatStore store;
    private final SharedPreferences geometry;
    private final AgentCodeAccess codeAccess;
    private final String agentPrompt;
    private final AiPanel windowOwner;
    private final boolean branchWindow;
    private final ArrayList<AiPanel> branchWindows;
    private final String geometryPrefix;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ViewTreeObserver.OnGlobalLayoutListener rootLayout = this::place;
    private final Rect visibleFrame = new Rect();
    private final Rect bounds = new Rect();
    private final int[] rootPosition = new int[2];
    private final Runnable saveDraft = this::saveCurrent;
    private final Runnable saveStream = this::checkpoint;
    private final Runnable tailScroll = this::scrollToTail;
    private final int touchSlop;

    private ResizeFrame window;
    private View titleBar, composerRow;
    private Conversation selected;
    private boolean closing;
    private FrameLayout historyOverlay;
    private LinearLayout body, chat, config, greetingPanel;
    private TextView status, conversation, branchBadge;
    private Button history, newConversation, manage, send;
    private Mark more;
    private Button reasoningButton, agentToggle;
    private Mark previousQuestion, latestQuestion;
    private View historyDrawer;
    private LinearLayout historyEntries;
    private int[] historyGeneration;
    private String historyQuery = "";
    private ListView list;
    private TurnAdapter adapter;
    private EditText composer, endpointInput, modelInput, keyInput;
    private EditText modelsUrlInput;
    private EditText effortOptionsInput;
    private LinearLayout modeRow;
    private String selectedEffort = "off";
    private TextView settingsStatus;
    private TextView greeting;
    private AiChatClient.Request modelsRequest, testRequest;
    private long settingsGeneration;
    private View restoreFocus;
    private AlertDialog dialog;
    private Pending active;
    private boolean listening, disposed, loadingDraft, loaded, configuring, savingSettings;
    private float xFraction, yFraction;
    private int windowWidth, windowHeight, desiredWidth, desiredHeight;
    private boolean resizing;
    private int resizeLeft, resizeTop;
    private boolean resizeFromLeft, resizeFromRight, resizeFromTop, resizeFromBottom;
    private boolean followTail = true;
    private boolean agentMode;
    private boolean adjustingTail;
    private boolean navigating;
    private int navigationTarget = -1;
    private int navigationTop;
    private boolean navigationToTail;
    private int navigationIdleFrames;
    private final Runnable finishNavigation = this::advanceNavigation;
    private int questionCursor;
    private float touchDownY;
    private boolean touchMoved;

    private static final class TitleResult {
        final String title;
        final String summary;

        TitleResult(String title, String summary) {
            this.title = title;
            this.summary = summary;
        }
    }

    interface AgentCodeAccess {
        String currentSource();
        String fileName();
        long revision();
        boolean apply(String expectedSource, long expectedRevision, String updatedSource);
        boolean stage(String expectedSource, long expectedRevision, String updatedSource);
        void insert(String code);
    }

    private static final class SourceSnapshot {
        final String fileName, source;
        final long revision;

        SourceSnapshot(AgentCodeAccess access) {
            fileName = access.fileName();
            source = access.currentSource();
            revision = access.revision();
        }
    }

    public AiPanel(Activity host, FrameLayout root, WorkspaceTheme theme, AgentCodeAccess codeAccess) {
        this(host, root, theme, codeAccess, new AiChatStore(host), null, null, false);
    }

    private AiPanel(Activity host, FrameLayout root, WorkspaceTheme theme, AgentCodeAccess codeAccess,
                    AiChatStore store, Conversation initialConversation, AiPanel owner, boolean branchWindow) {
        this.host = host;
        this.root = root;
        this.theme = theme;
        this.store = store;
        this.selected = initialConversation == null ? store.selected : initialConversation;
        this.branchWindow = branchWindow;
        this.windowOwner = owner == null ? this : owner.windowOwner;
        this.branchWindows = owner == null ? new ArrayList<>() : owner.windowOwner.branchWindows;
        this.geometryPrefix = branchWindow && initialConversation != null
                ? "branch_" + initialConversation.id + "_" : "";
        geometry = host.getSharedPreferences("ai_geometry", Context.MODE_PRIVATE);
        this.codeAccess = codeAccess;
        this.agentPrompt = loadAgentPrompt(host);
        desiredWidth = branchWindow ? dp(360) : dp(geometry.getInt("width_dp", 0));
        desiredHeight = branchWindow ? dp(320) : dp(geometry.getInt("height_dp", 0));
        int branchOffset = owner == null ? 0 : owner.windowOwner.branchWindows.size() + 1;
        xFraction = owner == null ? store.position("x")
                : geometry.getFloat(geometryPrefix + "x", clamp(owner.windowOwner.xFraction + .045f * branchOffset));
        yFraction = owner == null ? store.position("y")
                : geometry.getFloat(geometryPrefix + "y", clamp(owner.windowOwner.yFraction + .05f * branchOffset));
        if (branchWindow) {
            desiredWidth = dp(geometry.getInt(geometryPrefix + "width_dp", 360));
            desiredHeight = dp(geometry.getInt(geometryPrefix + "height_dp", 320));
        }
        touchSlop = ViewConfiguration.get(host).getScaledTouchSlop();
    }

    public void show() {
        if (disposed || isOpen()) return;
        if (closing) {
            window.animate().setListener(null).cancel();
            root.removeView(window);
            window.setEnabled(true);
            closing = false;
        }
        restoreFocus = root.findFocus();
        hideKeyboard(restoreFocus);
        if (window == null) build();
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(dp(360), dp(360),
                Gravity.TOP | Gravity.LEFT);
        root.addView(window, params);
        root.getViewTreeObserver().addOnGlobalLayoutListener(rootLayout);
        listening = true;
        place();
        window.requestFocus();
        bindConversation(true);
        if (branchWindow) main.post(this::focusComposer);
        Motion.enter(window, 0, -dp(12));
    }

    private void focusComposer() {
        if (!isOpen() || composer == null || !composer.isEnabled()) return;
        composer.requestFocus();
        android.view.inputmethod.InputMethodManager inputMethodManager =
                host.getSystemService(android.view.inputmethod.InputMethodManager.class);
        if (inputMethodManager != null) inputMethodManager.showSoftInput(composer,
                android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
    }

    private AiPanel openBranchWindow(Conversation branch) {
        if (branch == null) return null;
        for (AiPanel panel : branchWindows) {
            if (!panel.disposed && panel.selected == branch) {
                if (panel.isOpen()) {
                    panel.window.bringToFront();
                    panel.focusComposer();
                } else panel.show();
                return panel;
            }
        }
        AiPanel panel = new AiPanel(host, root, theme, codeAccess, store, branch, this, true);
        branchWindows.add(panel);
        panel.show();
        return panel;
    }

    public boolean isOpen() { return !closing && window != null && window.getParent() == root; }

    public void back() {
        if (this == windowOwner) {
            for (int i = branchWindows.size() - 1; i >= 0; i--) {
                AiPanel panel = branchWindows.get(i);
                if (panel.isOpen()) {
                    panel.back();
                    return;
                }
            }
        }
        if (historyOverlay != null) closeHistory();
        else if (configuring) leaveSettings();
        else close();
    }

    public void close() {
        if (!isOpen()) return;
        if (this == windowOwner) {
            for (AiPanel panel : new ArrayList<>(branchWindows)) panel.close();
        }
        cancelSettingsRequests();
        navigating = false;
        main.removeCallbacks(finishNavigation);
        if (list != null) list.removeCallbacks(finishNavigation);
        finishActive("已停止", false);
        saveCurrent();
        main.removeCallbacks(saveDraft);
        if (dialog != null) dialog.dismiss();
        closeHistory();
        if (configuring) leaveSettings();
        hideKeyboard(window.findFocus());
        unlisten();
        closing = true;
        Motion.exit(window, 0, -dp(12), () -> {
            root.removeView(window);
            closing = false;
            if (branchWindow) windowOwner.branchWindows.remove(this);
        });
        if (restoreFocus != null && restoreFocus.isShown()) restoreFocus.requestFocus();
        restoreFocus = null;
    }

    public void dispose() {
        if (disposed) return;
        if (this == windowOwner) {
            for (AiPanel panel : new ArrayList<>(branchWindows)) panel.dispose();
            branchWindows.clear();
        }
        cancelSettingsRequests();
        if (isOpen()) {
            finishActive("已中断", false);
            close();
        }
        disposed = true;
        unlisten();
        main.removeCallbacksAndMessages(null);
    }

    private void unlisten() {
        ViewTreeObserver observer = root.getViewTreeObserver();
        if (listening && observer.isAlive()) observer.removeOnGlobalLayoutListener(rootLayout);
        listening = false;
    }

    private void build() {
        window = new ResizeFrame(host);
        window.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        window.setBackground(theme.surface(window, theme.floating, theme.line, 20));
        window.setElevation(dp(8));
        window.setClipToOutline(true);
        window.setPadding(dp(1), dp(1), dp(1), dp(1));
        window.setPointerIcon(defaultPointer());
        window.setClickable(true);
        window.setFocusableInTouchMode(true);
        window.setDescendantFocusability(ViewGroup.FOCUS_BEFORE_DESCENDANTS);

        body = column();
        body.setPointerIcon(defaultPointer());
        window.addView(body, new FrameLayout.LayoutParams(-1, -1));
        LinearLayout bar = row();
        bar.setPadding(dp(5), 0, dp(5), 0);
        titleBar = bar;
        bar.setBackgroundColor(theme.floatingBar);
        body.addView(bar, full(dp(44)));
        divider(body);
        if (!branchWindow) {
            history = icon(Mark.Icon.HISTORY, "选择对话", v -> showHistory());
            bar.addView(history, new LinearLayout.LayoutParams(dp(ACTION_DP), -1));
        }
        LinearLayout handle = row();
        handle.setPadding(dp(2), 0, dp(4), 0);
        handle.setContentDescription(branchWindow ? "移动旁聊窗口" : "移动窗口");
        handle.setOnTouchListener(new Drag());
        attachConversationContext(handle, () -> selected);
        handle.setPointerIcon(PointerIcon.getSystemIcon(host, PointerIcon.TYPE_ALL_SCROLL));
        bar.addView(handle, new LinearLayout.LayoutParams(0, -1, 1));
        branchBadge = label("", 11, theme.onAccentSoft);
        branchBadge.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        branchBadge.setGravity(Gravity.CENTER);
        branchBadge.setPadding(dp(9), 0, dp(9), 0);
        branchBadge.setMinHeight(dp(26));
        branchBadge.setBackground(theme.surface(branchBadge, theme.accentSoft, theme.accent, 13));
        branchBadge.setVisibility(View.GONE);
        branchBadge.setOnTouchListener(new Drag());
        attachConversationContext(branchBadge, () -> selected);
        branchBadge.setPointerIcon(PointerIcon.getSystemIcon(host, PointerIcon.TYPE_ALL_SCROLL));
        LinearLayout.LayoutParams badgeSize = new LinearLayout.LayoutParams(-2, dp(28));
        badgeSize.setMarginEnd(dp(8));
        handle.addView(branchBadge, badgeSize);
        conversation = label("大肥鱼", 14, theme.text);
        conversation.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        conversation.setSingleLine(true);
        conversation.setEllipsize(TextUtils.TruncateAt.END);
        conversation.setGravity(Gravity.CENTER_VERTICAL);
        conversation.setOnTouchListener(new Drag());
        attachConversationContext(conversation, () -> selected);
        conversation.setPointerIcon(PointerIcon.getSystemIcon(host, PointerIcon.TYPE_ALL_SCROLL));
        handle.addView(conversation, new LinearLayout.LayoutParams(0, -1, 1));
        if (!branchWindow) {
            newConversation = icon(Mark.Icon.ADD, "新建对话", v -> addConversation());
            bar.addView(newConversation, new LinearLayout.LayoutParams(dp(ACTION_DP), -1));
            more = icon(Mark.Icon.MORE, "更多操作", v -> showMoreMenu(more));
            bar.addView(more, new LinearLayout.LayoutParams(dp(ACTION_DP), -1));
        }
        Mark close = icon(Mark.Icon.CLOSE, branchWindow ? "关闭旁聊" : "关闭 AI 对话", v -> close());
        bar.addView(close, new LinearLayout.LayoutParams(dp(ACTION_DP), -1));
        if (!branchWindow) bar.addOnLayoutChangeListener((v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> updateToolbarActions(right - left));
        chat = column();
        chat.setPointerIcon(defaultPointer());
        body.addView(chat, new LinearLayout.LayoutParams(-1, 0, 1));

        FrameLayout reading = new FrameLayout(host);
        reading.setPointerIcon(defaultPointer());
        chat.addView(reading, new LinearLayout.LayoutParams(-1, 0, 1));
        list = new ListView(host);
        list.setPointerIcon(defaultPointer());
        list.setDivider(null);
        list.setClipToPadding(false);
        list.setPadding(dp(12), dp(6), dp(56), dp(4));
        list.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        list.setSelector(android.R.color.transparent);
        adapter = new TurnAdapter();
        list.setAdapter(adapter);
        list.setItemsCanFocus(true);
        list.setOnScrollListener(new android.widget.AbsListView.OnScrollListener() {
            @Override public void onScrollStateChanged(android.widget.AbsListView view, int state) {}
            @Override public void onScroll(android.widget.AbsListView view, int first, int visible, int total) {
                if (!adjustingTail && !navigating && visible > 0) {
                    View last = list.getChildAt(visible - 1);
                    followTail = first + visible == total && last != null
                            && last.getBottom() <= list.getHeight() - list.getPaddingBottom() + dp(2);
                    if (!followTail) main.removeCallbacks(tailScroll);
                    refreshQuestionNav();
                }
            }
        });
        list.addOnLayoutChangeListener((v, l, t, r, b, oldL, oldT, oldR, oldB) -> {
            if (followTail && (b - t != oldB - oldT || r - l != oldR - oldL)) {
                list.removeCallbacks(tailScroll);
                list.post(tailScroll);
            }
        });
        list.setOnTouchListener((v, event) -> {
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                navigating = false;
                main.removeCallbacks(finishNavigation);
                list.removeCallbacks(finishNavigation);
                touchDownY = event.getY();
                touchMoved = false;
            } else if (event.getActionMasked() == MotionEvent.ACTION_MOVE
                    && Math.abs(event.getY() - touchDownY) > touchSlop) {
                touchMoved = true;
                adjustingTail = false;
                pauseTail();
            }
            return false;
        });
        list.setOnGenericMotionListener((v, event) -> {
            if ((event.getSource() & android.view.InputDevice.SOURCE_CLASS_POINTER) != 0
                    && event.getActionMasked() == MotionEvent.ACTION_SCROLL
                    && event.getAxisValue(MotionEvent.AXIS_VSCROLL) != 0f) {
                pauseTail();
            }
            return false;
        });
        list.setOnKeyListener((v, code, event) -> {
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0
                    && (code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN
                    || code == KeyEvent.KEYCODE_PAGE_UP || code == KeyEvent.KEYCODE_PAGE_DOWN
                    || code == KeyEvent.KEYCODE_MOVE_HOME || code == KeyEvent.KEYCODE_MOVE_END)) {
                pauseTail();
            }
            return false;
        });
        window.setOnKeyListener((v, code, event) -> {
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0
                    && (code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN
                    || code == KeyEvent.KEYCODE_PAGE_UP || code == KeyEvent.KEYCODE_PAGE_DOWN
                    || code == KeyEvent.KEYCODE_MOVE_HOME || code == KeyEvent.KEYCODE_MOVE_END)) {
                pauseTail();
            }
            return false;
        });
        reading.addView(list, new FrameLayout.LayoutParams(-1, -1));
        greetingPanel = column();
        greetingPanel.setGravity(Gravity.CENTER);
        greetingPanel.setPadding(dp(24), dp(16), dp(24), dp(20));
        greetingPanel.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        View fishMark = new EmptyMark();
        greetingPanel.addView(fishMark, new LinearLayout.LayoutParams(dp(72), dp(54)));
        greeting = label("", 15, theme.muted);
        greeting.setGravity(Gravity.CENTER);
        greeting.setLineSpacing(dp(3), 1f);
        LinearLayout.LayoutParams greetingText = new LinearLayout.LayoutParams(-1, -2);
        greetingText.topMargin = dp(12);
        greetingPanel.addView(greeting, greetingText);
        FrameLayout.LayoutParams greetingPosition = new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER);
        greetingPosition.setMargins(dp(8), dp(8), dp(8), dp(8));
        reading.addView(greetingPanel, greetingPosition);

        status = label("", 12, theme.muted);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        status.setPadding(dp(12), dp(4), dp(12), dp(4));
        status.setVisibility(View.GONE);
        chat.addView(status, full(-2));
        LinearLayout inputRow = column();
        composerRow = inputRow;
        inputRow.setPadding(dp(8), dp(6), dp(8), dp(6));
        inputRow.setBackground(theme.surface(inputRow, theme.control, theme.hairline, 22));
        LinearLayout.LayoutParams inputParams = full(-2);
        inputParams.setMargins(dp(8), dp(3), dp(8), dp(8));
        chat.addView(inputRow, inputParams);
        latestQuestion = icon(Mark.Icon.DOWN, "回到底部", v -> resumeTail());
        latestQuestion.setBackground(theme.interactive(latestQuestion, theme.floating, theme.line, 24));
        latestQuestion.setElevation(dp(2));
        latestQuestion.setVisibility(View.GONE);
        FrameLayout.LayoutParams questionNavParams = new FrameLayout.LayoutParams(dp(40), dp(40), Gravity.RIGHT | Gravity.BOTTOM);
        questionNavParams.setMargins(0, 0, dp(8), dp(8));
        reading.addView(latestQuestion, questionNavParams);
        previousQuestion = icon(Mark.Icon.UP, "上一条", v -> navigatePreviousQuestion());
        previousQuestion.setBackground(theme.interactive(previousQuestion, theme.floating, theme.line, 24));
        previousQuestion.setVisibility(View.GONE);
        FrameLayout.LayoutParams previousParams = new FrameLayout.LayoutParams(dp(40), dp(40), Gravity.RIGHT | Gravity.TOP);
        previousParams.setMargins(0, dp(8), dp(8), 0);
        reading.addView(previousQuestion, previousParams);
        composer = field(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES, AiChatStore.MAX_INPUT);
        composer.setGravity(Gravity.TOP | Gravity.LEFT);
        composer.setHint("输入消息");
        composer.setContentDescription("输入消息");
        composer.setTextSize(14);
        composer.setMinHeight(dp(44));
        composer.setMinimumHeight(dp(44));
        composer.setBackground(null);
        composer.setPadding(dp(6), dp(5), dp(6), dp(7));
        composer.setMaxLines(5);
        composer.setVerticalScrollBarEnabled(true);
        composer.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        composer.setImeOptions(composer.getImeOptions() | EditorInfo.IME_ACTION_SEND);
        composer.setHorizontallyScrolling(false);
        LinearLayout.LayoutParams composerSize = full(-2);
        inputRow.addView(composer, composerSize);
        composer.addTextChangedListener(new DraftWatcher());
        composer.setOnKeyListener((v, code, event) -> onComposerKey(code, event));
        composer.setOnEditorActionListener((v, action, event) -> {
            if (event != null) return onComposerKey(event.getKeyCode(), event);
            if (action != EditorInfo.IME_ACTION_SEND) return false;
            if (active == null) start(null);
            return true;
        });
        modeRow = row();
        modeRow.setGravity(Gravity.CENTER_VERTICAL);
        modeRow.setPadding(0, 0, 0, 0);
        LinearLayout.LayoutParams modeParams = full(dp(40));
        inputRow.addView(modeRow, modeParams);
        agentToggle = button("Agent模式", false, v -> {
            agentMode = !agentMode;
            updateModeButtons();
            refreshActions();
        });
        agentToggle.setContentDescription("切换 Agent 模式");
        agentToggle.setTextSize(12);
        agentToggle.setMinHeight(0);
        agentToggle.setMinimumHeight(0);
        agentToggle.setMinWidth(dp(132));
        agentToggle.setMaxWidth(dp(146));
        agentToggle.setEllipsize(TextUtils.TruncateAt.END);
        agentToggle.setPadding(dp(11), 0, dp(11), 0);
        LinearLayout.LayoutParams agentSize = new LinearLayout.LayoutParams(dp(140), dp(34));
        agentSize.setMarginEnd(dp(6));
        reasoningButton = button("思考 off", false, v -> chooseReasoningEffort(reasoningButton));
        reasoningButton.setContentDescription("选择思考强度");
        reasoningButton.setTextSize(12);
        reasoningButton.setMinHeight(0);
        reasoningButton.setMinimumHeight(0);
        reasoningButton.setMinWidth(dp(112));
        reasoningButton.setMaxWidth(dp(124));
        reasoningButton.setEllipsize(TextUtils.TruncateAt.END);
        reasoningButton.setPadding(dp(11), 0, dp(11), 0);
        reasoningButton.setBackground(new InsetDrawable(theme.interactive(reasoningButton,
                theme.floatingBar, theme.hairline, 17), 0, dp(3), 0, dp(3)));
        modeRow.addView(reasoningButton, new LinearLayout.LayoutParams(dp(118), dp(34)));
        LinearLayout.LayoutParams thinkingSize = (LinearLayout.LayoutParams) reasoningButton.getLayoutParams();
        thinkingSize.setMarginEnd(dp(6));
        agentSize.setMarginEnd(0);
        modeRow.addView(agentToggle, agentSize);
        modeRow.addView(new View(host), new LinearLayout.LayoutParams(0, 1, 1));
        Settings currentSettings = store.settings();
        selectedEffort = currentSettings.reasoningEffort;
        agentMode = host.getSharedPreferences("ai_chat", Context.MODE_PRIVATE).getBoolean("agent_mode", false);
        updateModeButtons();
        send = icon(Mark.Icon.SEND, "发送", v -> {
            if (active == null) start(null);
            else finishActive("已停止", false);
        });
        send.setBackground(theme.interactive(send, theme.accent, 0, 20));
        LinearLayout.LayoutParams sendSize = new LinearLayout.LayoutParams(dp(40), dp(40));
        sendSize.setMarginStart(dp(6));
        modeRow.addView(send, sendSize);
        modeRow.addOnLayoutChangeListener((v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            int available = right - left;
            if (available != oldRight - oldLeft || available > 0) fitModeRow(available);
        });
        if (!branchWindow) updateToolbarActions(0);
    }

    private void fitModeRow(int width) {
        if (width <= 0 || reasoningButton == null || agentToggle == null || send == null) return;
        LinearLayout.LayoutParams thought = (LinearLayout.LayoutParams) reasoningButton.getLayoutParams();
        LinearLayout.LayoutParams agent = (LinearLayout.LayoutParams) agentToggle.getLayoutParams();
        LinearLayout.LayoutParams delivery = (LinearLayout.LayoutParams) send.getLayoutParams();
        int sendWidth = delivery.width > 0 ? delivery.width : dp(40);
        int gapsAndSend = thought.getMarginEnd() + agent.getMarginStart() + agent.getMarginEnd()
                + delivery.getMarginStart() + delivery.getMarginEnd() + sendWidth;
        int available = Math.max(0, width - gapsAndSend);
        int preferredThought = dp(118);
        int preferredAgent = dp(140);
        int thoughtWidth = preferredThought;
        int agentWidth = preferredAgent;
        if (available < preferredThought + preferredAgent) {
            long total = preferredThought + preferredAgent;
            thoughtWidth = (int) ((long) available * preferredThought / total);
            agentWidth = Math.max(0, available - thoughtWidth);
        }
        if (thought.width != thoughtWidth) {
            thought.width = thoughtWidth;
            reasoningButton.setLayoutParams(thought);
        }
        if (agent.width != agentWidth) {
            agent.width = agentWidth;
            agentToggle.setLayoutParams(agent);
        }
    }

    private void updateToolbarActions(int width) {
        if (branchWindow || newConversation == null) return;
        history.setVisibility(View.VISIBLE);
        newConversation.setVisibility(View.VISIBLE);
        more.setVisibility(View.VISIBLE);
        if (configuring) {
            history.setVisibility(View.GONE);
            newConversation.setVisibility(View.GONE);
            more.setVisibility(View.GONE);
            setIcon((Mark) history, Mark.Icon.BACK, "退出 API 设置");
            history.setVisibility(View.VISIBLE);
            history.setOnClickListener(v -> leaveSettings());
        } else {
            setIcon((Mark) history, Mark.Icon.HISTORY, "选择对话");
            history.setOnClickListener(v -> showHistory());
            newConversation.setVisibility(View.VISIBLE);
        }
    }

    private void showMoreMenu(View anchor) {
        android.widget.PopupMenu menu = new android.widget.PopupMenu(host, anchor);
        if (configuring) {
            menu.getMenu().add("返回对话").setOnMenuItemClickListener(item -> { leaveSettings(); return true; });
        } else {
            menu.getMenu().add("API 设置").setOnMenuItemClickListener(item -> { settings(); return true; });
            menu.getMenu().add("重命名对话").setOnMenuItemClickListener(item -> { renameSelected(); return true; });
            menu.getMenu().add("窗口大小").setOnMenuItemClickListener(item -> { resizeOptions(); return true; });
            menu.getMenu().add("窗口位置").setOnMenuItemClickListener(item -> { placement(); return true; });
        }
        menu.show();
    }

    private void place() {
        if (!isOpen() || root.getWidth() == 0 || root.getHeight() == 0) return;
        root.getWindowVisibleDisplayFrame(visibleFrame);
        root.getLocationOnScreen(rootPosition);
        int margin = dp(WINDOW_GAP_DP);
        int left = Math.max(0, visibleFrame.left - rootPosition[0]);
        int top = Math.max(0, visibleFrame.top - rootPosition[1]);
        int right = Math.min(root.getWidth(), visibleFrame.right - rootPosition[0]);
        int bottom = Math.min(root.getHeight(), visibleFrame.bottom - rootPosition[1]);
        if (right <= left || bottom <= top) {
            left = top = 0;
            right = root.getWidth();
            bottom = root.getHeight();
        }
        int gapX = Math.min(margin, (right - left - 1) / 2);
        int gapY = Math.min(margin, (bottom - top - 1) / 2);
        bounds.set(left + gapX, top + gapY, right - gapX, bottom - gapY);

        boolean compactHost = root.getResources().getConfiguration().screenHeightDp < 480;
        int toolbarBottom = Math.max(bounds.top, dp(compactHost ? 37 : TOOLBAR_DP) + margin);
        int stdinTop = Math.min(bounds.bottom, root.getHeight() - dp(compactHost ? 52 : STDIN_DP) - margin);
        int defaultTop = toolbarBottom;
        int defaultBottom = stdinTop;
        if (defaultBottom - defaultTop < dp(MIN_HEIGHT_DP) || keyboardVisible()) defaultBottom = bounds.bottom;
        if (defaultBottom - defaultTop < dp(MIN_HEIGHT_DP)) defaultTop = bounds.top;

        int width = clampSize(desiredWidth > 0 ? desiredWidth : defaultWidth(right - left),
                MIN_WIDTH_DP, bounds.width());
        int comfortableHeight = Math.min(dp(460), Math.max(defaultBottom - defaultTop, bounds.height() - dp(48)));
        int height = desiredHeight > 0 ? clampSize(desiredHeight, MIN_HEIGHT_DP, bounds.height())
                : clampSize(comfortableHeight, MIN_HEIGHT_DP, bounds.height());
        int xRoom = bounds.width() - width;
        int yRoom = bounds.height() - height;
        int x = resizing ? Math.max(bounds.left, Math.min(bounds.left + xRoom, resizeLeft))
                : bounds.left + Math.round((xFraction < 0 ? 1f : xFraction) * xRoom);
        int y = resizing ? Math.max(bounds.top, Math.min(bounds.top + yRoom, resizeTop))
                : yFraction < 0 ? Math.min(defaultTop, bounds.top + yRoom)
                : bounds.top + Math.round(yFraction * yRoom);
        FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) window.getLayoutParams();
        if (params.width != width || params.height != height || params.leftMargin != x || params.topMargin != y) {
            params.width = width;
            params.height = height;
            params.leftMargin = x;
            params.topMargin = y;
            window.setLayoutParams(params);
        }
        if (windowHeight != height || windowWidth != width) {
            boolean compact = height < dp(330) || root.getHeight() < dp(480);
            titleBar.getLayoutParams().height = dp(compact ? 40 : 44);
            int vertical = dp(compact ? 3 : 6);
            int horizontal = dp(compact ? 7 : 8);
            composerRow.setPadding(horizontal, vertical, horizontal, vertical);
            composer.setPadding(dp(6), dp(compact ? 3 : 5), dp(6), dp(compact ? 5 : 7));
            int composerHeight = dp(compact ? 36 : 44);
            composer.setMinHeight(composerHeight);
            composer.setMinimumHeight(composerHeight);
            composer.setMaxLines(height < dp(280) ? 2 : height < dp(380) ? 3 : 5);
            LinearLayout.LayoutParams inputLayout = (LinearLayout.LayoutParams) composerRow.getLayoutParams();
            int side = dp(compact ? 6 : 8);
            int above = dp(compact ? 1 : 3);
            int below = dp(compact ? 4 : 8);
            if (inputLayout.leftMargin != side || inputLayout.rightMargin != side
                    || inputLayout.topMargin != above || inputLayout.bottomMargin != below) {
                inputLayout.setMargins(side, above, side, below);
                composerRow.setLayoutParams(inputLayout);
            }
            int rightGutter = dp(compact ? 48 : 56);
            if (list.getPaddingRight() != rightGutter) {
                list.setPadding(dp(12), dp(6), rightGutter, dp(4));
            }
            fitModeRow(width - dp(2) - 2 * side - 2 * horizontal);
            updateToolbarActions(width - dp(2));
            if (historyDrawer != null) updateHistoryWidth(width);
            windowHeight = height;
            windowWidth = width;
        }
    }

    private int defaultWidth(int workspaceWidth) {
        int wideStart = dp(730);
        if (workspaceWidth >= wideStart) return Math.round(workspaceWidth * .42f);
        int narrowEnd = dp(480);
        float blend = clamp((workspaceWidth - narrowEnd) / (float) Math.max(1, wideStart - narrowEnd));
        return Math.round(dp(456) * (1f - blend) + wideStart * .42f * blend);
    }

    private boolean keyboardVisible() {
        if (android.os.Build.VERSION.SDK_INT < 30) return false;
        android.view.WindowInsets insets = root.getRootWindowInsets();
        return insets != null && insets.isVisible(android.view.WindowInsets.Type.ime());
    }

    private final class Drag implements View.OnTouchListener {
        private float downX, downY;
        private int startX, startY;
        private boolean moving;

        @Override public boolean onTouch(View view, MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    if (event.getButtonState() != 0 && (event.getButtonState() & MotionEvent.BUTTON_PRIMARY) == 0) return false;
                    downX = event.getRawX();
                    downY = event.getRawY();
                    FrameLayout.LayoutParams p = (FrameLayout.LayoutParams) window.getLayoutParams();
                    startX = p.leftMargin;
                    startY = p.topMargin;
                    moving = false;
                    view.setPressed(true);
                    return true;
                case MotionEvent.ACTION_MOVE:
                    float dx = event.getRawX() - downX;
                    float dy = event.getRawY() - downY;
                    if (Math.hypot(dx, dy) > touchSlop) moving = true;
                    if (moving) {
                        view.setPressed(false);
                        int xRoom = bounds.width() - windowWidth;
                        int yRoom = bounds.height() - windowHeight;
                        if (xRoom > 0) xFraction = clamp((startX + dx - bounds.left) / xRoom);
                        if (yRoom > 0) yFraction = clamp((startY + dy - bounds.top) / yRoom);
                        place();
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    view.setPressed(false);
                    if (moving) savePosition();
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    view.setPressed(false);
                    if (moving) savePosition();
                    return true;
                default:
                    return true;
            }
        }
    }

    private final class ResizeFrame extends FrameLayout {
        private float downX, downY;
        private int startWidth, startHeight;
        private int startLeft, startTop;
        private boolean candidate;

        ResizeFrame(Context context) {
            super(context);
            setContentDescription("AI 对话窗口，可从边缘调整大小");
        }

        @Override protected void dispatchDraw(Canvas canvas) {
            super.dispatchDraw(canvas);
            Paint border = new Paint(Paint.ANTI_ALIAS_FLAG);
            float stroke = Math.max(1, dp(1));
            border.setColor(theme.line);
            border.setStrokeWidth(stroke);
            border.setStyle(Paint.Style.STROKE);
            float inset = stroke * .5f;
            canvas.drawRoundRect(inset, inset, getWidth() - inset, getHeight() - inset,
                    dp(20) - inset, dp(20) - inset, border);
        }

        private void edge(float x, float y) {
            float edge = dp(9);
            float corner = dp(18);
            resizeFromLeft = x <= edge;
            resizeFromRight = x >= getWidth() - edge;
            resizeFromTop = y <= edge;
            resizeFromBottom = y >= getHeight() - edge;
            if (x <= corner && y <= corner) {
                resizeFromLeft = resizeFromTop = true;
            } else if (x >= getWidth() - corner && y <= corner) {
                resizeFromRight = resizeFromTop = true;
            } else if (x <= corner && y >= getHeight() - corner) {
                resizeFromLeft = resizeFromBottom = true;
            } else if (x >= getWidth() - corner && y >= getHeight() - corner) {
                resizeFromRight = resizeFromBottom = true;
            }
            candidate = resizeFromLeft || resizeFromRight || resizeFromTop || resizeFromBottom;
        }

        @Override public boolean dispatchTouchEvent(MotionEvent event) {
            if (closing) return true;
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    candidate = resizing = false;
                    if (event.getButtonState() != 0 && (event.getButtonState() & MotionEvent.BUTTON_PRIMARY) == 0) break;
                    downX = event.getRawX();
                    downY = event.getRawY();
                    edge(event.getX(), event.getY());
                    startWidth = windowWidth;
                    startHeight = windowHeight;
                    FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) getLayoutParams();
                    startLeft = params == null ? 0 : params.leftMargin;
                    startTop = params == null ? 0 : params.topMargin;
                    break;
                case MotionEvent.ACTION_MOVE:
                    if (!resizing && candidate && Math.hypot(event.getRawX() - downX, event.getRawY() - downY) > touchSlop) {
                        MotionEvent cancel = MotionEvent.obtain(event);
                        cancel.setAction(MotionEvent.ACTION_CANCEL);
                        super.dispatchTouchEvent(cancel);
                        cancel.recycle();
                        resizing = true;
                    }
                case MotionEvent.ACTION_UP:
                    if (resizing) {
                        float dx = event.getRawX() - downX;
                        float dy = event.getRawY() - downY;
                        int nextLeft = startLeft;
                        int nextTop = startTop;
                        int nextRight = startLeft + startWidth;
                        int nextBottom = startTop + startHeight;
                        if (resizeFromLeft) nextLeft = Math.min(startLeft + Math.round(dx), nextRight - dp(MIN_WIDTH_DP));
                        if (resizeFromRight) nextRight = Math.max(startLeft + dp(MIN_WIDTH_DP), startLeft + startWidth + Math.round(dx));
                        if (resizeFromTop) nextTop = Math.min(startTop + Math.round(dy), nextBottom - dp(MIN_HEIGHT_DP));
                        if (resizeFromBottom) nextBottom = Math.max(startTop + dp(MIN_HEIGHT_DP), startTop + startHeight + Math.round(dy));
                        nextLeft = Math.max(bounds.left, nextLeft);
                        nextTop = Math.max(bounds.top, nextTop);
                        nextRight = Math.min(bounds.right, nextRight);
                        nextBottom = Math.min(bounds.bottom, nextBottom);
                        desiredWidth = clampSize(nextRight - nextLeft, MIN_WIDTH_DP, bounds.width());
                        desiredHeight = clampSize(nextBottom - nextTop, MIN_HEIGHT_DP, bounds.height());
                        resizeLeft = nextLeft;
                        resizeTop = nextTop;
                        place();
                        if (event.getActionMasked() == MotionEvent.ACTION_UP) {
                            saveGeometry();
                            resizing = candidate = false;
                        }
                        return true;
                    }
                    break;
                case MotionEvent.ACTION_CANCEL:
                    candidate = false;
                    if (resizing) {
                        saveGeometry();
                        resizing = false;
                        return true;
                    }
                    break;
            }
            return resizing || super.dispatchTouchEvent(event);
        }

    }

    private int clampSize(int size, int minimumDp, int maximum) {
        return Math.max(1, Math.min(maximum, Math.max(dp(minimumDp), size)));
    }

    private void saveGeometry() {
        FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) window.getLayoutParams();
        int xRoom = bounds.width() - windowWidth;
        int yRoom = bounds.height() - windowHeight;
        if (xRoom > 0) xFraction = clamp((params.leftMargin - bounds.left) / (float) xRoom);
        if (yRoom > 0) yFraction = clamp((params.topMargin - bounds.top) / (float) yRoom);
        savePosition();
        float density = root.getResources().getDisplayMetrics().density;
        geometry.edit().putInt(geometryPrefix + "width_dp", Math.round(desiredWidth / density))
                .putInt(geometryPrefix + "height_dp", Math.round(desiredHeight / density)).apply();
    }

    private void savePosition() {
        if (branchWindow) geometry.edit().putFloat(geometryPrefix + "x", xFraction)
                .putFloat(geometryPrefix + "y", yFraction).apply();
        else store.savePosition(xFraction, yFraction);
    }

    private void resizeOptions() {
        showDialog(new AlertDialog.Builder(themed()).setTitle("窗口大小")
                .setItems(new String[]{"紧凑", "标准", "最大"}, (d, which) -> {
                    desiredWidth = which == 2 ? bounds.width() : dp(which == 0 ? 360 : 456);
                    desiredHeight = which == 2 ? bounds.height() : dp(which == 0 ? 290 : 460);
                    place();
                    saveGeometry();
                }).setNegativeButton("取消", null));
    }

    private void placement() {
        showDialog(new AlertDialog.Builder(themed()).setTitle("窗口位置")
                .setItems(new String[]{"左上", "右上", "居中", "左下", "右下"}, (d, which) -> {
                    xFraction = which == 2 ? .5f : (which == 1 || which == 4 ? 1f : 0f);
                    yFraction = which == 2 ? .5f : (which >= 3 ? 1f : 0f);
                    savePosition();
                    place();
                }).setNegativeButton("取消", null));
    }

    private void bindConversation(boolean tail) {
        loaded = store.load(selected);
        loadingDraft = true;
        composer.setText(loaded ? selected.draft : "");
        composer.setSelection(composer.length());
        loadingDraft = false;
        composer.setEnabled(loaded);
        updateTitle();
        updateGreeting();
        requestAiTitleIfNeeded(selected);
        refreshTurns(tail);
        showStatus(loaded ? "" : "对话读取失败", true);
        refreshActions();
    }

    private void updateTitle() {
        if (configuring) {
            branchBadge.setVisibility(View.GONE);
            conversation.setText("API 设置");
            conversation.setContentDescription("API 设置");
            conversation.setTooltipText(null);
            return;
        }
        String title = selected.title == null || selected.title.trim().isEmpty() ? "新对话" : selected.title;
        boolean branch = store.isBranch(selected);
        String path = branch ? branchPath(selected) : "";
        branchBadge.setVisibility(View.GONE);
        conversation.setText(title);
        conversation.setContentDescription(branch ? "旁聊 " + path + "：" + title : title);
        conversation.setTooltipText(selected.titleSummary == null || selected.titleSummary.isEmpty()
                ? null : selected.titleSummary);
    }

    private void updateGreeting() {
        if (greeting == null || selected == null) return;
        boolean empty = loaded && selected.turns.isEmpty() && selected.draft.trim().isEmpty();
        greeting.setText(branchWindow
                ? "接着聊聊这段代码吧。"
                : "嗨，我是大肥鱼。\n今天想一起写点什么？");
        greetingPanel.setVisibility(empty ? View.VISIBLE : View.GONE);
    }

    private String branchPath(Conversation branch) {
        return branchPath(branch, 0);
    }

    private String branchPath(Conversation branch, int depth) {
        if (branch == null || branch.parentId == null || branch.parentId.isEmpty()) return "";
        if (depth >= 16) return "…";
        store.assignBranchIndex(branch);
        Conversation parent = store.find(branch.parentId);
        String prefix = parent == null ? "" : branchPath(parent, depth + 1);
        return (prefix.isEmpty() ? "" : prefix + ".") + Math.max(1, branch.branchIndex);
    }

    private int directBranchCount(Conversation conversation) {
        int count = 0;
        for (Conversation item : store.conversations) {
            if (conversation.id.equals(item.parentId)) count++;
        }
        return count;
    }

    /** Asks the configured model for a fresh summary and title; nothing is copied from the first prompt. */
    private void requestAiTitleIfNeeded(Conversation convo) {
        if (disposed || convo == null || !store.load(convo)) return;
        if (!store.needsAiTitle(convo)) return;
        final String fingerprint = store.titleFingerprint(convo);
        if (fingerprint.isEmpty() || fingerprint.equals(convo.titlePendingFingerprint)) return;
        Settings settings = store.settings();
        if (settings.endpoint.isEmpty() || settings.model.isEmpty() || !settings.hasKey) return;
        if (!convo.endpoint.isEmpty() && !settings.endpoint.equals(convo.endpoint)) return;
        final JSONArray prompt = titleRequestMessages(convo);
        if (prompt == null) return;
        final AiChatClient.Request request = new AiChatClient.Request();
        final int generation = ++convo.titleRequestGeneration;
        convo.titleRequest = request;
        convo.titlePendingFingerprint = fingerprint;
        final String endpoint = settings.endpoint;
        final String model = settings.model;
        WORKERS.execute(() -> {
            final StringBuilder answer = new StringBuilder();
            String failure = null;
            try {
                String key = store.key(settings);
                AiChatClient.complete(endpoint, model, key, prompt, false, request, new AiChatClient.Sink() {
                    @Override public void text(String delta) throws IOException {
                        if (answer.length() + delta.length() > 12_000) throw new IOException("标题响应过长");
                        answer.append(delta);
                    }
                });
            } catch (Exception error) {
                failure = error.getMessage();
            }
            final String raw = answer.toString();
            final boolean succeeded = failure == null;
            main.post(() -> {
                if (disposed) return;
                if (convo.titleRequest == request) {
                    convo.titleRequest = null;
                    convo.titlePendingFingerprint = "";
                }
                if (!succeeded) {
                    return;
                }
                TitleResult result = parseTitleResult(raw);
                if (result == null) {
                    return;
                }
                if (convo.manuallyNamed || convo.titleRequestGeneration != generation
                        || !fingerprint.equals(store.titleFingerprint(convo))) return;
                if (store.applyAiTitle(convo, result.title, result.summary, generation, fingerprint)) {
                    if (selected == convo) updateTitle();
                    refreshVisibleHistory();
                } else {
                    if (selected == convo) showStatus("对话标题保存失败", true);
                }
            });
        });
    }

    private JSONArray titleRequestMessages(Conversation convo) {
        if (convo.turns == null || convo.turns.isEmpty()) return null;
        ArrayList<String> blocks = new ArrayList<>();
        for (Turn turn : convo.turns) {
            StringBuilder block = new StringBuilder();
            block.append("用户：").append(clip(turn.prompt, 900));
            if (turn.reply != null && !turn.reply.isEmpty()) {
                block.append("\n助手：").append(clip(turn.reply, 1800));
                if (!turn.complete) block.append("（回复未完成）");
            }
            blocks.add(block.toString());
        }
        StringBuilder transcript = new StringBuilder();
        if (!convo.branchAction.isEmpty()) transcript.append("旁聊动作：").append(convo.branchAction).append('\n');
        if (!convo.branchSelection.isEmpty()) {
            transcript.append("旁聊选区：").append(clip(convo.branchSelection, 500)).append('\n');
        }
        transcript.append("对话记录（按时间顺序）：\n");
        ArrayList<String> chosen = new ArrayList<>();
        int used = 0;
        for (int i = blocks.size() - 1; i >= 0; i--) {
            String block = blocks.get(i);
            int remaining = MAX_TITLE_INPUT - used;
            if (remaining < 160) break;
            if (block.length() > remaining - 8) block = clip(block, Math.max(120, remaining - 8));
            chosen.add(0, block);
            used += block.length() + 2;
        }
        if (chosen.isEmpty()) chosen.add(clip(blocks.get(blocks.size() - 1), 1200));
        for (String block : chosen) transcript.append(block).append("\n\n");
        transcript.append("请先总结当前主题，再给出标题，只返回规定的 JSON。");
        try {
            JSONArray messages = new JSONArray();
            messages.put(message("system", TITLE_SYSTEM_PROMPT));
            messages.put(message("user", transcript.toString()));
            return messages;
        } catch (JSONException impossible) {
            return null;
        }
    }

    private static String clip(String value, int maxChars) {
        if (value == null) return "";
        if (value.length() <= maxChars) return value;
        int end = Math.max(0, maxChars);
        if (end > 0 && Character.isHighSurrogate(value.charAt(end - 1))) end--;
        return value.substring(0, end);
    }

    private static TitleResult parseTitleResult(String raw) {
        if (raw == null) return null;
        String text = raw.trim();
        if (text.isEmpty()) return null;
        JSONObject json = null;
        int open = text.indexOf('{'), close = text.lastIndexOf('}');
        if (open >= 0 && close > open) {
            try { json = new JSONObject(text.substring(open, close + 1)); }
            catch (JSONException ignored) {}
        }
        String title = "";
        String summary = "";
        if (json != null) {
            title = json.optString("title", json.optString("标题", ""));
            summary = json.optString("summary", json.optString("总结", json.optString("摘要", "")));
        } else if (text.indexOf('{') >= 0) {
            title = quotedJsonField(text, "title");
            if (title.isEmpty()) title = quotedJsonField(text, "标题");
            summary = quotedJsonField(text, "summary");
            if (summary.isEmpty()) summary = quotedJsonField(text, "总结");
            if (summary.isEmpty()) summary = quotedJsonField(text, "摘要");
        }
        if (title.isEmpty() || summary.isEmpty()) {
            for (String rawLine : text.split("\\r?\\n")) {
                String line = rawLine.trim().replaceFirst("^[-*•]\\s*", "").replace("**", "").trim();
                if (line.regionMatches(true, 0, "摘要", 0, 2)) {
                    String value = line.substring(2).replaceFirst("^\\s*[:：]?\\s*", "");
                    if (!value.isEmpty() && summary.isEmpty()) summary = value;
                } else if (line.regionMatches(true, 0, "总结", 0, 2)) {
                    String value = line.substring(2).replaceFirst("^\\s*[:：]?\\s*", "");
                    if (!value.isEmpty() && summary.isEmpty()) summary = value;
                } else if (line.regionMatches(true, 0, "标题", 0, 2)) {
                    String value = line.substring(2).replaceFirst("^\\s*[:：]?\\s*", "");
                    if (!value.isEmpty() && title.isEmpty()) title = value;
                } else if (line.regionMatches(true, 0, "summary", 0, 7)) {
                    String value = line.substring(7).replaceFirst("^\\s*[:：]?\\s*", "");
                    if (!value.isEmpty() && summary.isEmpty()) summary = value;
                } else if (line.regionMatches(true, 0, "title", 0, 5)) {
                    String value = line.substring(5).replaceFirst("^\\s*[:：]?\\s*", "");
                    if (!value.isEmpty() && title.isEmpty()) title = value;
                } else if (title.isEmpty() && !line.isEmpty() && !line.startsWith("```")
                        && !line.startsWith("{") && !line.startsWith("}")) {
                    title = line;
                }
            }
        }
        title = cleanModelText(title, MAX_TITLE_CODE_POINTS, true);
        summary = cleanModelText(summary, MAX_SUMMARY_CODE_POINTS, false);
        if (title.isEmpty() && !summary.isEmpty()) title = cleanModelText(summary, MAX_TITLE_CODE_POINTS, true);
        if (title.isEmpty()) return null;
        if (summary.isEmpty()) summary = title;
        return new TitleResult(title, summary);
    }

    private static String quotedJsonField(String text, String name) {
        java.util.regex.Matcher matcher = java.util.regex.Pattern
                .compile("\"" + java.util.regex.Pattern.quote(name) + "\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
                .matcher(text);
        if (!matcher.find()) return "";
        try {
            return new JSONObject("{\"value\":\"" + matcher.group(1) + "\"}").optString("value");
        } catch (JSONException invalid) {
            return "";
        }
    }

    private static String cleanModelText(String raw, int maxCodePoints, boolean title) {
        if (raw == null) return "";
        String value = raw.trim();
        if (value.startsWith("```")) {
            int firstBreak = value.indexOf('\n');
            value = firstBreak >= 0 ? value.substring(firstBreak + 1) : "";
            if (value.endsWith("```")) value = value.substring(0, value.length() - 3);
        }
        value = value.replaceAll("[\\r\\n\\t]+", " ").replaceAll("\\s+", " ").trim();
        if (title) value = value.replaceFirst("^(?:标题|title)\\s*[:：]\\s*", "");
        if (value.startsWith("\"") || value.startsWith("“") || value.startsWith("「") || value.startsWith("《")) {
            value = value.substring(1).trim();
        }
        if (value.endsWith("\"") || value.endsWith("”") || value.endsWith("」") || value.endsWith("》")) {
            value = value.substring(0, value.length() - 1).trim();
        }
        value = value.replace("**", "").replace("`", "").trim();
        if (title) value = value.replaceAll("[。.!！?？;；:：]+$", "").trim();
        if (value.codePointCount(0, value.length()) > maxCodePoints) {
            value = value.substring(0, value.offsetByCodePoints(0, maxCodePoints)).trim();
        }
        return value;
    }

    private void renameSelected() {
        if (configuring || selected == null) return;
        Conversation target = selected;
        nameDialog("重命名对话", target.title, name -> {
            if (store.rename(target, name)) updateTitle();
            else showStatus("对话名称保存失败", true);
        });
    }

    /** Opens a persistent side conversation in its own compact window. */
    public void openBranch(String action, String selection) {
        if (disposed) return;
        if (!isOpen()) show();
        if (configuring || !loaded) return;
        String cleanAction = action == null ? "旁聊" : action.trim();
        if (cleanAction.isEmpty()) cleanAction = "旁聊";
        String cleanSelection = selection == null ? "" : selection.trim();
        if (cleanSelection.length() > AiChatStore.MAX_INPUT) cleanSelection = cleanSelection.substring(0, AiChatStore.MAX_INPUT);
        Conversation source = selected;
        saveCurrent();
        if (store.conversations.size() >= AiChatStore.MAX_CONVERSATIONS) {
            showStatus("对话数量已达上限", true);
            return;
        }
        Conversation branch = store.createBranch(source, cleanAction, cleanSelection);
        store.selected = windowOwner.selected;
        branch.draft = branchPrompt(cleanAction, cleanSelection);
        if (!store.saveActivity(branch)) {
            store.conversations.remove(branch);
            selected = source;
            store.deleteContent(branch);
            store.saveIndex();
            showStatus("旁聊保存失败", true);
            return;
        }
        store.selected = windowOwner.selected;
        windowOwner.openBranchWindow(branch);
    }

    private String branchPrompt(String action, String selection) {
        String target = selection.isEmpty() ? "这段内容" : "以下选区\n\n" + selection;
        switch (action) {
            case "解释一下": return "请解释一下" + target;
            case "这样对吗": return "请检查" + target + "是否正确，并指出问题。";
            case "换思路": return "请针对" + target + "换一种实现思路。";
            case "变简单": return "请把" + target + "改得更简单。";
            case "变复杂": return "请把" + target + "扩展得更完整。";
            default: return selection.isEmpty() ? "继续讨论当前对话。" : "围绕以下选区继续讨论\n\n" + selection;
        }
    }

    private void returnToParent() {
        if (configuring || savingSettings) return;
        Conversation branch = selected;
        if (!store.isBranch(branch)) return;
        Conversation parent = store.find(branch.parentId);
        if (parent == null) return;
        switchToConversation(parent);
    }

    private void showHistory() {
        if (branchWindow || configuring || historyOverlay != null) return;
        hideKeyboard(window.findFocus());
        body.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        historyOverlay = new FrameLayout(host);
        window.addView(historyOverlay, new FrameLayout.LayoutParams(-1, -1));
        View shade = new View(host);
        shade.setBackgroundColor(0x61000000);
        shade.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        shade.setOnClickListener(v -> closeHistory());
        historyOverlay.addView(shade, new FrameLayout.LayoutParams(-1, -1));
        LinearLayout drawer = column();
        historyDrawer = drawer;
        drawer.setBackgroundColor(theme.floating);
        drawer.setElevation(dp(7));
        drawer.setClickable(true);
        historyOverlay.addView(drawer, new FrameLayout.LayoutParams(dp(240), -1, Gravity.LEFT));
        updateHistoryWidth(windowWidth);
        LinearLayout top = row();
        top.setBackgroundColor(theme.floatingBar);
        top.setPadding(dp(12), 0, 0, 0);
        drawer.addView(top, full(dp(ACTION_DP)));
        TextView title = label("对话", 16, theme.text);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        top.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        Mark close = icon(Mark.Icon.CLOSE, "关闭对话列表", v -> closeHistory());
        top.addView(close, new LinearLayout.LayoutParams(dp(ACTION_DP), -1));
        EditText search = field(InputType.TYPE_CLASS_TEXT, 256);
        search.setSingleLine(true);
        search.setHint("搜索对话内容");
        search.setImeOptions(search.getImeOptions() | EditorInfo.IME_ACTION_SEARCH);
        search.setBackground(theme.surface(search, theme.control, theme.hairline, 18));
        search.setPadding(dp(14), 0, dp(14), 0);
        LinearLayout.LayoutParams searchParams = full(dp(44));
        searchParams.setMargins(dp(12), dp(10), dp(12), dp(10));
        drawer.addView(search, searchParams);
        divider(drawer);
        ScrollView scroll = new ScrollView(host);
        scroll.setFillViewport(true);
        drawer.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        LinearLayout entries = column();
        entries.setPadding(dp(8), dp(4), dp(8), dp(8));
        scroll.addView(entries, new ScrollView.LayoutParams(-1, -2));
        int[] generation = {0};
        historyEntries = entries;
        historyGeneration = generation;
        historyQuery = "";
        Runnable[] searchTask = {null};
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                if (searchTask[0] != null) main.removeCallbacks(searchTask[0]);
                String query = s.toString();
                searchTask[0] = () -> filterHistory(store.historyOrder(), query, entries, generation);
                main.postDelayed(searchTask[0], 180);
            }
            @Override public void afterTextChanged(Editable e) {}
        });
        filterHistory(store.historyOrder(), "", entries, generation);
        Motion.enter(drawer, -dp(48), 0);
        close.requestFocus();
    }

    private void filterHistory(ArrayList<Conversation> candidates, String query, LinearLayout entries,
                               int[] generation) {
        historyQuery = query == null ? "" : query;
        int request = ++generation[0];
        entries.removeAllViews();
        TextView loading = label("搜索中…", 13, theme.muted);
        loading.setPadding(dp(12), dp(12), dp(12), dp(12));
        entries.addView(loading, full(-2));
        WORKERS.execute(() -> {
            ArrayList<Conversation> matches = new ArrayList<>();
            for (Conversation convo : candidates) {
                if (store.historyMatches(convo, query)) matches.add(convo);
            }
            main.post(() -> {
                if (historyOverlay == null || generation[0] != request) return;
                renderHistory(entries, matches, query, generation);
            });
        });
    }

    private final class HistoryTreeRow {
        final Conversation entry;
        final View view;
        final HistoryTreeRow parent;
        final int depth;

        HistoryTreeRow(Conversation entry, View view, HistoryTreeRow parent) {
            this.entry = entry;
            this.view = view;
            this.parent = parent;
            depth = parent == null ? 0 : parent.depth + 1;
        }
    }

    private final class HistoryTreeLayout extends LinearLayout {
        final ArrayList<HistoryTreeRow> rows = new ArrayList<>();
        final Paint connector = new Paint(Paint.ANTI_ALIAS_FLAG);
        int maxDepth;

        HistoryTreeLayout() {
            super(host);
            setOrientation(VERTICAL);
            setWillNotDraw(false);
            connector.setStyle(Paint.Style.STROKE);
            connector.setStrokeWidth(dp(1.25f));
            connector.setStrokeCap(Paint.Cap.ROUND);
            connector.setStrokeJoin(Paint.Join.ROUND);
        }

        void addEntry(Conversation entry, View view) {
            HistoryTreeRow parent = null;
            for (HistoryTreeRow row : rows) {
                if (row.entry.id.equals(entry.parentId)) {
                    parent = row;
                    break;
                }
            }
            HistoryTreeRow row = new HistoryTreeRow(entry, view, parent);
            rows.add(row);
            maxDepth = Math.max(maxDepth, row.depth);
            addView(view, full(-2));
        }

        float anchor(int depth) {
            float available = Math.min(dp(104), getMeasuredWidth() * .42f);
            float step = maxDepth == 0 ? dp(16) : Math.min(dp(16), available / maxDepth);
            return dp(6) + depth * step;
        }

        @Override protected void onMeasure(int widthSpec, int heightSpec) {
            super.onMeasure(widthSpec, heightSpec);
            boolean changed = false;
            for (HistoryTreeRow row : rows) {
                int left = Math.round(anchor(row.depth)) + dp(9);
                if (row.view.getPaddingLeft() != left) {
                    row.view.setPadding(left, dp(9), dp(8), dp(9));
                    changed = true;
                }
            }
            if (changed) super.onMeasure(widthSpec, heightSpec);
        }

        @Override protected void dispatchDraw(Canvas canvas) {
            super.dispatchDraw(canvas);
            connector.setColor(theme.muted);
            connector.setAlpha(170);
            for (HistoryTreeRow parent : rows) {
                HistoryTreeRow last = null;
                for (HistoryTreeRow child : rows) {
                    if (child.parent == parent) last = child;
                }
                if (last == null) continue;
                float parentX = anchor(parent.depth);
                float childX = anchor(parent.depth + 1);
                float spineX = (parentX + childX) / 2f;
                float parentY = (parent.view.getTop() + parent.view.getBottom()) / 2f;
                float lastY = (last.view.getTop() + last.view.getBottom()) / 2f;
                Path bracket = new Path();
                bracket.moveTo(parentX, parentY);
                bracket.lineTo(spineX, parentY);
                bracket.lineTo(spineX, lastY);
                bracket.lineTo(childX, lastY);
                canvas.drawPath(bracket, connector);
                for (HistoryTreeRow child : rows) {
                    if (child.parent != parent || child == last) continue;
                    float childY = (child.view.getTop() + child.view.getBottom()) / 2f;
                    canvas.drawLine(spineX, childY, childX, childY, connector);
                }
            }
        }
    }

    private void renderHistory(LinearLayout entries, ArrayList<Conversation> matches, String query,
                               int[] generation) {
        entries.removeAllViews();
        if (matches.isEmpty()) {
            TextView empty = label("没有匹配的对话", 13, theme.muted);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(dp(12), dp(28), dp(12), dp(28));
            entries.addView(empty, full(-2));
            return;
        }
        java.util.HashSet<Conversation> visible = new java.util.HashSet<>(matches);
        for (Conversation entry : matches) {
            java.util.HashSet<Conversation> ancestry = new java.util.HashSet<>();
            Conversation ancestor = entry;
            while (ancestor != null && ancestry.add(ancestor)) {
                visible.add(ancestor);
                ancestor = store.find(ancestor.parentId);
            }
        }
        java.util.LinkedHashMap<String, ArrayList<Conversation>> groups = new java.util.LinkedHashMap<>();
        for (Conversation entry : store.historyOrder()) {
            if (!visible.contains(entry)) continue;
            Conversation rootConversation = store.historyRoot(entry);
            String group = historyGroup(rootConversation);
            ArrayList<Conversation> items = groups.get(group);
            if (items == null) {
                items = new ArrayList<>();
                groups.put(group, items);
            }
            items.add(entry);
        }
        for (java.util.Map.Entry<String, ArrayList<Conversation>> group : groups.entrySet()) {
            TextView heading = label(group.getKey(), 12, theme.muted);
            heading.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            heading.setPadding(dp(10), dp(12), dp(8), dp(5));
            entries.addView(heading, full(-2));
            HistoryTreeLayout tree = new HistoryTreeLayout();
            entries.addView(tree, full(-2));
            for (Conversation entry : group.getValue()) addHistoryRow(tree, entry);
        }
    }

    private void addHistoryRow(HistoryTreeLayout entries, Conversation entry) {
        boolean isSelected = entry == selected;
        boolean isBranch = store.isBranch(entry);
        LinearLayout item = row();
        item.setPadding(dp(15), dp(9), dp(8), dp(9));
        item.setMinimumHeight(dp(56));
        item.setBackground(theme.interactive(item, isSelected ? theme.accentSoft : theme.floating, 0, 14));
        item.setFocusable(true);
        item.setSelected(isSelected);
        hand(item);
        LinearLayout text = column();
        text.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        TextView name = label((entry.pinned ? "已置顶 · " : "") + entry.title, 14,
                isSelected ? theme.onAccentSoft : theme.text);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        text.addView(name, full(-2));
        String stamp = historyStamp(entry.updatedAt);
        String detail = isBranch && !entry.branchAction.isEmpty() ? entry.branchAction + " · " + stamp : stamp;
        TextView date = label(detail, 12, isSelected ? theme.onAccentSoft : theme.muted);
        date.setSingleLine(true);
        date.setEllipsize(TextUtils.TruncateAt.END);
        text.addView(date, full(-2));
        String branchLabel = isBranch ? "旁聊" : "主对话";
        Conversation parent = isBranch ? store.find(entry.parentId) : null;
        item.setContentDescription(branchLabel + "，" + entry.title + "，" + (isBranch ? detail : stamp)
                + (parent == null ? "" : "，上级对话，" + parent.title)
                + (entry.pinned ? "，已置顶" : ""));
        item.addView(text, new LinearLayout.LayoutParams(0, -2, 1));
        item.setOnClickListener(v -> switchToConversation(entry));
        item.setOnLongClickListener(v -> {
            showHistoryEntryMenu(entry, v, true);
            return true;
        });
        attachEntryContext(item, entry);
        entries.addEntry(entry, item);
    }

    private void attachEntryContext(View view, Conversation entry) {
        view.setOnContextClickListener(v -> {
            showHistoryEntryMenu(entry, v, false);
            return true;
        });
        hand(view);
    }

    private void attachConversationContext(View view, java.util.function.Supplier<Conversation> target) {
        view.setOnContextClickListener(v -> {
            Conversation entry = target.get();
            if (entry == null || configuring) return false;
            showCurrentContextMenu(entry, v);
            return true;
        });
    }

    private void showCurrentContextMenu(Conversation entry, View anchor) {
        showHistoryEntryMenu(entry, anchor, true);
    }

    private void showHistoryEntryMenu(Conversation entry, View anchor, boolean manage) {
        android.widget.PopupMenu menu = new android.widget.PopupMenu(host, anchor);
        menu.getMenu().add("重命名").setOnMenuItemClickListener(action -> {
            renameEntry(entry);
            return true;
        });
        menu.getMenu().add(entry.pinned ? "取消置顶" : "置顶").setOnMenuItemClickListener(action -> {
            togglePinned(entry);
            return true;
        });
        if (store.isBranch(entry)) {
            menu.getMenu().add("在新窗口中打开").setOnMenuItemClickListener(action -> {
                openBranchInNewWindow(entry);
                return true;
            });
        }
        menu.getMenu().add("删除对话").setOnMenuItemClickListener(action -> {
            deleteHistoryConversation(entry, historyQuery, historyEntries, historyGeneration);
            return true;
        });
        menu.show();
    }

    private void renameEntry(Conversation entry) {
        nameDialog("重命名", entry.title, value -> {
            if (!store.rename(entry, value)) {
                showStatus("对话名称保存失败", true);
                return;
            }
            refreshPanelTitles(entry);
            refreshVisibleHistory();
        });
    }

    private void togglePinned(Conversation entry) {
        if (!store.setPinned(entry, !entry.pinned)) showStatus("置顶状态保存失败", true);
        else refreshVisibleHistory();
    }

    private void openBranchInNewWindow(Conversation entry) {
        if (!store.isBranch(entry)) return;
        saveCurrent();
        closeHistory();
        windowOwner.openBranchWindow(entry);
    }

    private void refreshPanelTitles(Conversation entry) {
        if (selected == entry) updateTitle();
        for (AiPanel panel : windowOwner.branchWindows) {
            if (!panel.disposed && panel.selected == entry) panel.updateTitle();
        }
    }

    private void refreshVisibleHistory() {
        if (historyOverlay == null || historyEntries == null || historyGeneration == null) return;
        filterHistory(store.historyOrder(), historyQuery, historyEntries, historyGeneration);
    }

    private String historyGroup(Conversation convo) {
        boolean pinned = store.historyFamilyPinned(convo);
        long activity = store.historyActivity(convo);
        if (pinned) return "置顶";
        if (activity <= 0) return "更早";
        java.util.Calendar event = java.util.Calendar.getInstance();
        event.setTimeInMillis(activity);
        event.set(java.util.Calendar.HOUR_OF_DAY, 0);
        event.set(java.util.Calendar.MINUTE, 0);
        event.set(java.util.Calendar.SECOND, 0);
        event.set(java.util.Calendar.MILLISECOND, 0);
        java.util.Calendar today = (java.util.Calendar) event.clone();
        today.setTimeInMillis(System.currentTimeMillis());
        today.set(java.util.Calendar.HOUR_OF_DAY, 0);
        today.set(java.util.Calendar.MINUTE, 0);
        today.set(java.util.Calendar.SECOND, 0);
        today.set(java.util.Calendar.MILLISECOND, 0);
        if (event.get(java.util.Calendar.YEAR) == today.get(java.util.Calendar.YEAR)
                && event.get(java.util.Calendar.DAY_OF_YEAR) == today.get(java.util.Calendar.DAY_OF_YEAR)) return "今天";
        java.util.Calendar yesterday = (java.util.Calendar) today.clone();
        yesterday.add(java.util.Calendar.DAY_OF_YEAR, -1);
        if (event.get(java.util.Calendar.YEAR) == yesterday.get(java.util.Calendar.YEAR)
                && event.get(java.util.Calendar.DAY_OF_YEAR) == yesterday.get(java.util.Calendar.DAY_OF_YEAR)) return "昨天";
        java.util.Calendar lastWeek = (java.util.Calendar) today.clone();
        lastWeek.add(java.util.Calendar.DAY_OF_YEAR, -7);
        if (!event.before(lastWeek)) return "7天内";
        java.util.Calendar lastMonth = (java.util.Calendar) today.clone();
        lastMonth.add(java.util.Calendar.DAY_OF_YEAR, -30);
        if (!event.before(lastMonth)) return "30天内";
        return "更早 · " + new java.text.SimpleDateFormat("yyyy年M月", java.util.Locale.CHINA).format(new Date(activity));
    }

    private String historyStamp(long updatedAt) {
        if (updatedAt <= 0) return "时间未知";
        java.util.Calendar event = java.util.Calendar.getInstance();
        event.setTimeInMillis(updatedAt);
        java.util.Calendar today = java.util.Calendar.getInstance();
        if (event.get(java.util.Calendar.YEAR) == today.get(java.util.Calendar.YEAR)
                && event.get(java.util.Calendar.DAY_OF_YEAR) == today.get(java.util.Calendar.DAY_OF_YEAR)) {
            return "今天 " + DateFormat.getTimeInstance(DateFormat.SHORT).format(new Date(updatedAt));
        }
        java.util.Calendar yesterday = (java.util.Calendar) today.clone();
        yesterday.add(java.util.Calendar.DAY_OF_YEAR, -1);
        if (event.get(java.util.Calendar.YEAR) == yesterday.get(java.util.Calendar.YEAR)
                && event.get(java.util.Calendar.DAY_OF_YEAR) == yesterday.get(java.util.Calendar.DAY_OF_YEAR)) {
            return "昨天 " + DateFormat.getTimeInstance(DateFormat.SHORT).format(new Date(updatedAt));
        }
        return DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(new Date(updatedAt));
    }

    private void updateHistoryWidth(int width) {
        ViewGroup.LayoutParams params = historyDrawer.getLayoutParams();
        int size = Math.min(width, Math.min(dp(260), Math.max(dp(156), width * 7 / 10)));
        if (params.width != size) { params.width = size; historyDrawer.setLayoutParams(params); }
    }

    private void switchToConversation(Conversation target) {
        if (target == null || target == selected) {
            closeHistory();
            return;
        }
        saveCurrent();
        selected = target;
        if (!branchWindow) store.selected = target;
        bindConversation(true);
        saveIndex();
        closeHistory();
    }

    private void deleteHistoryConversation(Conversation target, String query, LinearLayout entries,
                                           int[] generation) {
        if (active != null && active.convo == target) {
            showStatus("正在生成的对话不能删除", true);
            return;
        }
        showDialog(new AlertDialog.Builder(themed()).setTitle("删除对话？").setMessage(target.title)
                .setNegativeButton("取消", null).setPositiveButton("删除", (d, w) -> {
                    boolean wasSelected = target == selected;
                    Conversation previousSelection = selected;
                    int oldIndex = store.conversations.indexOf(target);
                    if (oldIndex < 0) return;
                    store.conversations.remove(oldIndex);
                    Conversation replacement = null;
                    if (wasSelected) {
                        if (store.conversations.isEmpty()) {
                            replacement = store.add();
                            selected = replacement;
                        } else selected = store.orderedConversations().get(0);
                        if (!branchWindow) store.selected = selected;
                    }
                    if (!store.saveIndex()) {
                        if (replacement != null) store.conversations.remove(replacement);
                        store.conversations.add(Math.min(oldIndex, store.conversations.size()), target);
                        selected = previousSelection;
                        if (!branchWindow) store.selected = previousSelection;
                        showStatus("对话索引保存失败", true);
                        return;
                    }
                    store.deleteContent(target);
                    if (wasSelected) {
                        main.removeCallbacks(saveDraft);
                        bindConversation(true);
                    }
                    refreshVisibleHistory();
                }));
    }

    private void closeHistory() {
        if (historyOverlay == null) return;
        window.removeView(historyOverlay);
        historyOverlay = null;
        historyDrawer = null;
        historyEntries = null;
        historyGeneration = null;
        historyQuery = "";
        manage = null;
        body.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
        history.requestFocus();
    }

    private void addConversation() {
        if (branchWindow) return;
        if (store.conversations.size() >= AiChatStore.MAX_CONVERSATIONS) {
            showStatus("对话数量已达上限", true);
            return;
        }
        if (loaded && selected.turns.isEmpty() && selected.draft.trim().isEmpty()
                && !selected.manuallyNamed) return;
        Conversation existingEmpty = store.findEmptyConversation();
        if (existingEmpty != null) {
            selected = existingEmpty;
            store.selected = existingEmpty;
            bindConversation(true);
            closeHistory();
            return;
        }
        saveCurrent();
        selected = store.add();
        store.removeDuplicateEmptyConversations(selected);
        if (!branchWindow) store.selected = selected;
        bindConversation(true);
        saveIndex();
    }

    private void manageConversation() {
        closeHistory();
        showDialog(new AlertDialog.Builder(themed()).setTitle(selected.title)
                .setItems(new String[]{"重命名", "删除对话"}, (d, which) -> {
                    if (which == 0) nameDialog("重命名", selected.title, name -> {
                        if (store.rename(selected, name)) updateTitle();
                        else showStatus("对话名称保存失败", true);
                    });
                    else confirmDelete();
                }).setNegativeButton("取消", null));
    }

    private void confirmDelete() {
        showDialog(new AlertDialog.Builder(themed()).setTitle("删除对话？").setMessage(selected.title)
                .setNegativeButton("取消", null).setPositiveButton("删除", (d, w) -> {
                    Conversation old = selected;
                    int oldIndex = store.conversations.indexOf(old);
                    store.conversations.remove(oldIndex);
                    Conversation replacement = store.conversations.isEmpty() ? store.add() : null;
                    if (replacement != null) selected = replacement;
                    if (replacement == null) selected = store.orderedConversations().get(0);
                    if (!branchWindow) store.selected = selected;
                    if (!store.saveIndex()) {
                        if (replacement != null) store.conversations.remove(replacement);
                        store.conversations.add(oldIndex, old);
                        selected = old;
                        if (!branchWindow) store.selected = old;
                        showStatus("对话索引保存失败", true);
                        return;
                    }
                    main.removeCallbacks(saveDraft);
                    store.deleteContent(old);
                    bindConversation(true);
                }));
    }

    private interface NameAction { void apply(String name); }

    private void nameDialog(String title, String value, NameAction action) {
        EditText field = field(InputType.TYPE_CLASS_TEXT, 64);
        field.setSingleLine(true);
        field.setHint("名称");
        field.setText(value);
        field.selectAll();
        FrameLayout padding = new FrameLayout(host);
        padding.setPadding(dp(16), dp(4), dp(16), dp(4));
        padding.addView(field, new FrameLayout.LayoutParams(-1, -2));
        AlertDialog prompt = showDialog(new AlertDialog.Builder(themed()).setTitle(title).setView(padding)
                .setNegativeButton("取消", null).setPositiveButton("保存", null));
        prompt.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String name = field.getText().toString().trim();
            if (name.isEmpty()) field.setError("名称不能为空");
            else { prompt.dismiss(); action.apply(name); }
        });
    }

    private AlertDialog showDialog(AlertDialog.Builder builder) {
        AlertDialog next = builder.create();
        dialog = next;
        next.setOnDismissListener(d -> { if (dialog == next) dialog = null; });
        next.show();
        return next;
    }

    private void settings() {
        if (branchWindow || configuring) return;
        saveCurrent();
        closeHistory();
        configuring = true;
        showStatus("", false);
        hideKeyboard(window.findFocus());
        chat.setVisibility(View.GONE);
        updateToolbarActions(titleBar.getWidth());
        newConversation.setVisibility(View.GONE);
        more.setVisibility(View.GONE);
        updateTitle();
        Settings saved = store.settings();
        config = column();
        body.addView(config, new LinearLayout.LayoutParams(-1, 0, 1));
        refreshActions();
        config.setFocusableInTouchMode(true);
        ScrollView scroll = new ScrollView(host);
        scroll.setFillViewport(false);
        config.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        LinearLayout fields = column();
        fields.setPadding(dp(12), dp(4), dp(12), dp(8));
        scroll.addView(fields, new ScrollView.LayoutParams(-1, -2));
        endpointInput = settingField(fields, "HTTPS 地址", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI,
                2048, saved.endpoint, "https://api.example.com/v1");
        modelInput = settingField(fields, "模型", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS,
                256, saved.model, "模型 ID");
        keyInput = settingField(fields, "API 密钥", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD,
                4096, "", saved.hasKey ? "已保存" : "未设置");
        keyInput.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        keyInput.setSaveEnabled(false);
        keyInput.setTypeface(Typeface.DEFAULT);
        keyInput.setTransformationMethod(PasswordTransformationMethod.getInstance());
        String savedModelsUrl = host.getSharedPreferences("ai_chat", Context.MODE_PRIVATE)
                .getString("models_url", "");
        SharedPreferences apiPreferences = host.getSharedPreferences("ai_chat", Context.MODE_PRIVATE);
        final String previousDerivedModelsUrl = defaultModelsUrl(saved.endpoint);
        final boolean[] modelsUrlAuto = {apiPreferences.contains("models_url_auto")
                ? apiPreferences.getBoolean("models_url_auto", false)
                : savedModelsUrl == null || savedModelsUrl.isEmpty()
                        || savedModelsUrl.equals(previousDerivedModelsUrl)};
        if (savedModelsUrl == null || savedModelsUrl.isEmpty() || modelsUrlAuto[0]) {
            savedModelsUrl = defaultModelsUrl(saved.endpoint);
        }
        modelsUrlInput = field(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI, 2048);
        modelsUrlInput.setText(savedModelsUrl);
        modelsUrlInput.setTag(Boolean.valueOf(modelsUrlAuto[0]));
        final boolean[] updatingModelsUrl = {false};
        modelsUrlInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                if (updatingModelsUrl[0]) return;
                modelsUrlAuto[0] = s.length() == 0;
                modelsUrlInput.setTag(Boolean.valueOf(modelsUrlAuto[0]));
            }
            @Override public void afterTextChanged(Editable e) {}
        });
        endpointInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                String validEndpoint = validSettingsEndpoint(s == null ? null : s.toString());
                if (validEndpoint == null) return;
                if (!modelsUrlAuto[0] && validEndpoint.equals(saved.endpoint)) return;
                modelsUrlAuto[0] = true;
                modelsUrlInput.setTag(Boolean.TRUE);
                String derived = defaultModelsUrl(validEndpoint);
                if (derived.equals(modelsUrlInput.getText().toString())) return;
                updatingModelsUrl[0] = true;
                modelsUrlInput.setText(derived);
                updatingModelsUrl[0] = false;
            }
            @Override public void afterTextChanged(Editable e) {}
        });
        Settings effortSettings = store.settings();
        selectedEffort = effortSettings.reasoningEffort;
        if (!effortSettings.customEfforts) {
            ArrayList<String> defaults = new ArrayList<>();
            for (String value : new String[]{"off", "low", "medium", "high", "xhigh", "max"}) defaults.add(value);
            effortOptionsInput = settingField(fields, "思考强度选项（逗号分隔）", InputType.TYPE_CLASS_TEXT, 256,
                    String.join(", ", defaults), "off, low, medium, high, xhigh, max");
        } else {
            effortOptionsInput = settingField(fields, "思考强度选项（逗号分隔）", InputType.TYPE_CLASS_TEXT, 256,
                    String.join(", ", effortSettings.availableEfforts), "off, low, medium, high, xhigh, max");
        }
        effortOptionsInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                ArrayList<String> options = parseEffortOptions(s == null ? "" : s.toString());
                if (!options.contains(selectedEffort)) {
                    selectedEffort = options.get(0);
                    if (reasoningButton != null) reasoningButton.setText("思考 " + selectedEffort);
                }
            }
            @Override public void afterTextChanged(Editable e) {}
        });
        TextView configStatus = label("", 12, theme.muted);
        settingsStatus = configStatus;
        configStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        LinearLayout requestActions = row();
        requestActions.setPadding(0, dp(10), 0, dp(4));
        Button fetchModels = button("拉取模型", false, v -> fetchModels());
        Button testConnection = button("测试连接", false, v -> testConnection());
        requestActions.addView(fetchModels, new LinearLayout.LayoutParams(0, dp(44), 1));
        LinearLayout.LayoutParams testSize = new LinearLayout.LayoutParams(0, dp(44), 1);
        testSize.leftMargin = dp(8);
        requestActions.addView(testConnection, testSize);
        fields.addView(requestActions, full(-2));
        configStatus.setPadding(0, dp(2), 0, dp(4));
        divider(config);
        LinearLayout actions = row();
        actions.setBackgroundColor(theme.floatingBar);
        actions.setPadding(dp(8), dp(4), dp(8), dp(4));
        config.addView(actions, full(dp(56)));
        configStatus.setPadding(dp(8), 0, dp(4), 0);
        actions.addView(configStatus, new LinearLayout.LayoutParams(0, -2, 1));
        Button clear = button("清除密钥", false, v -> {
            if (savingSettings) return;
            if (active != null) {
                configStatus.setTextColor(theme.error);
                configStatus.setText("当前生成期间不能清除密钥");
                return;
            }
            if (store.clearKey()) {
                keyInput.setText("");
                keyInput.setHint("未设置");
                v.setEnabled(false);
                configStatus.setTextColor(theme.muted);
                configStatus.setText("密钥已清除");
            } else {
                configStatus.setTextColor(theme.error);
                configStatus.setText("清除失败");
            }
        });
        clear.setEnabled(saved.hasKey);
        actions.addView(clear, new LinearLayout.LayoutParams(-2, -1));
        Button save = button("保存", true, null);
        save.setOnClickListener(v -> saveSettings(save, clear, configStatus));
        LinearLayout.LayoutParams saveSize = new LinearLayout.LayoutParams(-2, -1);
        saveSize.leftMargin = dp(4);
        actions.addView(save, saveSize);
        config.requestFocus();
    }

    private EditText settingField(LinearLayout fields, String name, int type, int limit, String text, String hint) {
        EditText input = field(type, limit);
        input.setSingleLine(true);
        input.setId(View.generateViewId());
        input.setHint(hint);
        input.setText(text);
        TextView label = label(name, 13, theme.text);
        label.setLabelFor(input.getId());
        label.setPadding(0, dp(8), 0, dp(4));
        fields.addView(label, full(-2));
        fields.addView(input, full(-2));
        return input;
    }

    private void saveSettings(Button save, Button clear, TextView status) {
        if (savingSettings) return;
        if (active != null) {
            status.setTextColor(theme.error);
            status.setText("当前生成期间不能保存设置或更改密钥");
            return;
        }
        String endpoint;
        try {
            endpoint = AiChatClient.endpoint(endpointInput.getText().toString());
        } catch (IllegalArgumentException e) {
            endpointInput.setError("HTTPS 地址无效");
            endpointInput.requestFocus();
            return;
        }
        String model = modelInput.getText().toString().trim();
        if (model.isEmpty()) {
            modelInput.setError("模型不能为空");
            modelInput.requestFocus();
            return;
        }
        String key = keyInput.getText().toString().trim();
        String modelsUrl = modelsUrlInput.getText().toString();
        if (!modelsUrl.isEmpty()) {
            try { modelsUrl = AiChatClient.endpoint(modelsUrl); }
            catch (IllegalArgumentException e) {
                endpointInput.setError("模型列表地址推导失败，请检查 HTTPS 地址");
                endpointInput.requestFocus();
                return;
            }
        }
        Settings current = store.settings();
        if (key.isEmpty() && current.hasKey && !current.endpoint.equals(endpoint)) {
            keyInput.setError("更换地址需重新输入密钥");
            keyInput.requestFocus();
            return;
        }
        for (int i = 0; i < key.length(); i++) {
            if (key.charAt(i) < 33 || key.charAt(i) > 126) {
                keyInput.setError("密钥格式无效");
                keyInput.requestFocus();
                return;
            }
        }
        savingSettings = true;
        save.setEnabled(false);
        clear.setEnabled(false);
        endpointInput.setEnabled(false);
        modelInput.setEnabled(false);
        keyInput.setEnabled(false);
        modelsUrlInput.setEnabled(false);
        effortOptionsInput.setEnabled(false);
        status.setTextColor(theme.muted);
        status.setText("保存中");
        final boolean modelsUrlAuto = modelsUrl.isEmpty() || Boolean.TRUE.equals(modelsUrlInput.getTag());
        final String savedModelsUrl = modelsUrlAuto ? defaultModelsUrl(endpoint) : modelsUrl;
        final String savedEffort = selectedEffort;
        final ArrayList<String> savedEfforts = parseEffortOptions(effortOptionsInput.getText().toString());
        if (!savedEfforts.contains(savedEffort)) savedEfforts.add(savedEffort);
        SETTINGS_IO.execute(() -> {
            boolean success;
            try { success = store.saveSettings(endpoint, model, key, savedEffort, savedEfforts, true); }
            catch (GeneralSecurityException | IOException | RuntimeException e) { success = false; }
            final boolean persisted = success;
            if (persisted) {
                host.getSharedPreferences("ai_chat", Context.MODE_PRIVATE).edit()
                        .putString("models_url", savedModelsUrl)
                        .putBoolean("models_url_auto", modelsUrlAuto).apply();
            }
            main.post(() -> {
                savingSettings = false;
                if (disposed || !isOpen()) return;
                refreshActions();
                if (!configuring) return;
                if (persisted) {
                    leaveSettings();
                    showStatus("API 设置已保存", false);
                } else {
                    save.setEnabled(true);
                    clear.setEnabled(store.settings().hasKey);
                    endpointInput.setEnabled(true);
                    modelInput.setEnabled(true);
                    keyInput.setEnabled(true);
                    modelsUrlInput.setEnabled(true);
                    effortOptionsInput.setEnabled(true);
                    status.setTextColor(theme.error);
                    status.setText("设置保存失败");
                }
            });
        });
    }

    private void leaveSettings() {
        if (!configuring) return;
        cancelSettingsRequests();
        if (dialog != null) dialog.dismiss();
        configuring = false;
        hideKeyboard(window.findFocus());
        keyInput.setText("");
        body.removeView(config);
        config = null;
        endpointInput = modelInput = keyInput = null;
        modelsUrlInput = null;
        effortOptionsInput = null;
        settingsStatus = null;
        chat.setVisibility(View.VISIBLE);
        updateToolbarActions(titleBar.getWidth());
        more.setVisibility(View.VISIBLE);
        window.requestFocus();
        updateTitle();
        requestAiTitleIfNeeded(selected);
        refreshActions();
    }

    private String defaultModelsUrl(String endpoint) {
        try {
            URI uri = new URI(endpoint);
            if (uri.getScheme() == null || uri.getRawAuthority() == null || uri.getHost() == null) {
                return "https://api.example.com/v1/models";
            }
            String path = uri.getRawPath();
            if (path == null || path.isEmpty()) path = "/v1";
            while (path.endsWith("/")) path = path.substring(0, path.length() - 1);
            if (path.endsWith("/chat/completions")) path = path.substring(0, path.length() - "/chat/completions".length());
            else if (path.endsWith("/chat")) path = path.substring(0, path.length() - "/chat".length());
            String modelsPath = path + "/models";
            String result = uri.getScheme() + "://" + uri.getRawAuthority() + modelsPath;
            if (uri.getRawQuery() != null) result += "?" + uri.getRawQuery();
            return result;
        } catch (Exception ignored) {
            return "https://api.example.com/v1/models";
        }
    }

    private String settingsKey(String endpoint, EditText keyField) throws GeneralSecurityException, IOException {
        String entered = keyField.getText().toString().trim();
        if (!entered.isEmpty()) return entered;
        Settings saved = store.settings();
        if (saved.hasKey && saved.endpoint.equals(endpoint)) return store.key(saved);
        throw new GeneralSecurityException("API 密钥未设置");
    }

    private void fetchModels() {
        if (!configuring || modelsRequest != null) return;
        final String endpoint;
        final String modelsUrl;
        final String key;
        try {
            endpoint = AiChatClient.endpoint(endpointInput.getText().toString());
            String enteredModelsUrl = modelsUrlInput.getText().toString();
            modelsUrl = enteredModelsUrl.isEmpty() ? defaultModelsUrl(endpoint)
                    : AiChatClient.endpoint(enteredModelsUrl);
            key = settingsKey(endpoint, keyInput);
        } catch (IllegalArgumentException e) {
            endpointInput.setError("HTTPS 地址无效");
            endpointInput.requestFocus();
            return;
        } catch (GeneralSecurityException | IOException e) {
            keyInput.setError("输入密钥，或先保存当前地址的密钥");
            keyInput.requestFocus();
            return;
        }
        if (differentOrigin(endpoint, modelsUrl)) {
            String destination = maskedOrigin(modelsUrl);
            showDialog(new AlertDialog.Builder(themed()).setTitle("确认模型列表地址")
                    .setMessage("将向 " + destination + " 发送 API 密钥。继续吗？")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("继续", (dialog, which) -> startModelsFetch(endpoint, modelsUrl, key)));
            return;
        }
        startModelsFetch(endpoint, modelsUrl, key);
    }

    private void startModelsFetch(String endpoint, String modelsUrl, String key) {
        if (!configuring || disposed) return;
        cancelSettingsRequests();
        final AiChatClient.Request request = new AiChatClient.Request();
        modelsRequest = request;
        final long generation = ++settingsGeneration;
        final TextView status = settingsStatus;
        status.setTextColor(theme.muted);
        status.setText("正在拉取模型");
        WORKERS.execute(() -> {
            JSONArray result = null;
            String failure = null;
            try { result = AiChatClient.fetchModels(modelsUrl, key, request); }
            catch (AiChatClient.Failure e) { failure = requestFailure(e, modelsUrl, key); }
            catch (IOException | JSONException | RuntimeException e) { failure = requestFailure(e, modelsUrl, key); }
            final JSONArray models = result;
            final String error = failure;
            main.post(() -> {
                if (modelsRequest == request) modelsRequest = null;
                if (!settingsCallbackValid(generation, status)) return;
                if (request.isCancelled()) return;
                ArrayList<String> names = new ArrayList<>();
                if (models != null) for (int i = 0; i < models.length(); i++) {
                    Object item = models.opt(i);
                    String name = item instanceof JSONObject ? ((JSONObject) item).optString("id", "")
                            : item instanceof String ? (String) item : "";
                    if (!name.isEmpty() && !names.contains(name)) names.add(name);
                }
                if (error != null) {
                    status.setTextColor(theme.error);
                    status.setText("拉取失败：" + error);
                } else if (names.isEmpty()) {
                    status.setTextColor(theme.error);
                    status.setText("模型列表为空");
                } else {
                    status.setTextColor(theme.muted);
                    status.setText("已读取 " + names.size() + " 个模型");
                    String[] choices = names.toArray(new String[0]);
                    showDialog(new AlertDialog.Builder(themed()).setTitle("选择模型").setItems(choices, (dialog, which) -> {
                        if (configuring && modelInput != null) modelInput.setText(choices[which]);
                    }).setNegativeButton("关闭", null));
                }
            });
        });
    }

    private String validSettingsEndpoint(String value) {
        if (value == null || value.isEmpty()) return null;
        try { return AiChatClient.endpoint(value); }
        catch (IllegalArgumentException ignored) { return null; }
    }

    private boolean differentOrigin(String first, String second) {
        try {
            URI a = new URI(first);
            URI b = new URI(second);
            if (!validOriginUri(a) || !validOriginUri(b)) return true;
            int aPort = a.getPort() < 0 ? 443 : a.getPort();
            int bPort = b.getPort() < 0 ? 443 : b.getPort();
            return !a.getScheme().equalsIgnoreCase(b.getScheme())
                    || !a.getHost().equalsIgnoreCase(b.getHost()) || aPort != bPort;
        } catch (Exception ignored) {
            return true;
        }
    }

    private boolean validOriginUri(URI uri) {
        return uri != null && uri.getScheme() != null && uri.getHost() != null
                && uri.getRawUserInfo() == null && uri.getRawFragment() == null
                && (uri.getPort() < 0 || (uri.getPort() > 0 && uri.getPort() <= 65535));
    }

    private String maskedOrigin(String value) {
        try {
            URI uri = new URI(value);
            if (!validOriginUri(uri)) return "[无效目标地址]";
            String host = uri.getHost();
            String maskedHost;
            String[] labels = host.split("\\.", -1);
            if (host.indexOf(':') >= 0 || labels.length < 2) maskedHost = "***";
            else if (labels.length == 2) maskedHost = labels[0].substring(0, 1) + "***." + labels[1];
            else maskedHost = labels[0] + ".***." + labels[labels.length - 1];
            int port = uri.getPort();
            return uri.getScheme().toLowerCase(java.util.Locale.ROOT) + "://" + maskedHost
                    + (port < 0 ? "" : ":" + port);
        } catch (Exception ignored) {
            return "[无效目标地址]";
        }
    }

    private void testConnection() {
        if (!configuring || testRequest != null) return;
        final String endpoint;
        final String model;
        final String key;
        try {
            endpoint = AiChatClient.endpoint(endpointInput.getText().toString());
            model = modelInput.getText().toString().trim();
            if (model.isEmpty()) throw new IllegalArgumentException();
            key = settingsKey(endpoint, keyInput);
        } catch (IllegalArgumentException e) {
            endpointInput.setError("请填写有效 HTTPS 地址和模型");
            endpointInput.requestFocus();
            return;
        } catch (GeneralSecurityException | IOException e) {
            keyInput.setError("输入密钥，或先保存当前地址的密钥");
            keyInput.requestFocus();
            return;
        }
        final String effort = selectedEffort;
        cancelSettingsRequests();
        final AiChatClient.Request request = new AiChatClient.Request();
        testRequest = request;
        final long generation = ++settingsGeneration;
        final TextView status = settingsStatus;
        status.setTextColor(theme.muted);
        status.setText("正在测试连接");
        WORKERS.execute(() -> {
            String failure = null;
            try {
                JSONArray messages = new JSONArray().put(new JSONObject().put("role", "user").put("content", "hi"));
                AiChatClient.complete(endpoint, model, key, messages, effort, request, new AiChatClient.Sink() {
                    @Override public void text(String delta) {}
                });
            } catch (AiChatClient.Failure e) { failure = requestFailure(e, endpoint, key); }
            catch (IOException | JSONException | RuntimeException e) { failure = requestFailure(e, endpoint, key); }
            final String error = failure;
            main.post(() -> {
                if (testRequest == request) testRequest = null;
                if (!settingsCallbackValid(generation, status) || request.isCancelled()) return;
                if (error == null) {
                    status.setTextColor(theme.muted);
                    status.setText("连接成功");
                } else {
                    status.setTextColor(theme.error);
                    status.setText("测试失败：" + error);
                }
            });
        });
    }

    private String requestFailure(Exception error, String endpoint, String key) {
        String message = error.getMessage();
        if (message == null || message.isEmpty()) message = error.getClass().getSimpleName();
        if (key != null && !key.isEmpty()) message = message.replace(key, "[密钥]");
        if (endpoint != null && !endpoint.isEmpty()) {
            message = message.replace(endpoint, "[请求地址]");
            try {
                String query = new URI(endpoint).getRawQuery();
                if (query != null && !query.isEmpty()) message = message.replace(query, "[查询参数]");
            } catch (Exception ignored) {}
        }
        return message;
    }

    private boolean settingsCallbackValid(long generation, TextView status) {
        return configuring && !disposed && generation == settingsGeneration && settingsStatus == status;
    }

    private void cancelSettingsRequests() {
        settingsGeneration++;
        AiChatClient.Request models = modelsRequest;
        AiChatClient.Request test = testRequest;
        modelsRequest = null;
        testRequest = null;
        if (models != null) models.cancel(WORKERS);
        if (test != null) test.cancel(WORKERS);
    }

    private boolean onComposerKey(int code, KeyEvent event) {
        if (code != KeyEvent.KEYCODE_ENTER && code != KeyEvent.KEYCODE_NUMPAD_ENTER) return false;
        if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
            if (event.isShiftPressed()) {
                Editable editable = composer.getText();
                int first = Math.max(0, Math.min(composer.getSelectionStart(), composer.getSelectionEnd()));
                int last = Math.max(first, Math.max(composer.getSelectionStart(), composer.getSelectionEnd()));
                editable.replace(first, last, "\n");
                composer.setSelection(Math.min(first + 1, editable.length()));
            } else if (active == null) start(null);
        }
        return true;
    }

    private void start(Turn previous) {
        if (active != null || !loaded || configuring || savingSettings) return;
        Conversation convo = selected;
        int count = convo.turns.size();
        boolean resubmit = previous != null;
        int until = resubmit ? convo.turns.indexOf(previous) : count;
        if (until < 0) return;
        if (resubmit && until < count - 1) {
            new AlertDialog.Builder(themed()).setTitle("从此处重新生成？")
                    .setMessage("此回答之后的消息仍保留在原对话。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("新建分支", (dialog, which) -> sendTurn(previous, true)).show();
            return;
        }
        sendTurn(previous, false);
    }

    private void sendTurn(Turn previous, boolean branch) {
        if (active != null || !loaded || configuring || savingSettings) return;
        Conversation original = selected;
        int count = original.turns.size();
        boolean resubmit = previous != null;
        int until = resubmit ? original.turns.indexOf(previous) : count;
        if (until < 0) return;
        String prompt = !resubmit ? composer.getText().toString().trim() : previous.prompt;
        boolean agentRequest = agentMode && !resubmit && !branch;
        if (prompt.isEmpty()) return;
        if (!resubmit && count >= AiChatStore.MAX_TURNS) {
            showStatus("此对话的消息数量已达上限", true);
            return;
        }
        Settings settings = store.settings();
        if (settings.endpoint.isEmpty() || settings.model.isEmpty() || !settings.hasKey) {
            if (branchWindow) showStatus("请先在主对话设置 API", true);
            else settings();
            return;
        }
        if (count > 0 && !settings.endpoint.equals(original.endpoint)) {
            showStatus("对话与当前 API 地址不匹配", true);
            return;
        }
        SourceSnapshot snapshot = agentRequest ? new SourceSnapshot(codeAccess) : null;
        JSONArray history = new JSONArray();
        int from = until;
        int characters = prompt.length() + agentPrompt.length() + (snapshot == null ? 0 : snapshot.source.length());
        if (characters > MAX_CONTEXT) {
            showStatus("当前文件太大，无法随 Agent 请求发送", true);
            return;
        }
        while (from > 0) {
            Turn item = original.turns.get(from - 1);
            int length = item.prompt.length() + (item.complete ? item.reply.length() : 0);
            if (characters + length > MAX_CONTEXT) break;
            from--;
            characters += length;
        }
        try {
            String system = agentRequest ? AiAgentEdit.SYSTEM_PROMPT : agentPrompt;
            history.put(message("system", system));
            for (int i = from; i < until; i++) {
                Turn item = original.turns.get(i);
                if (!item.complete) continue;
                history.put(message("user", item.prompt));
                if (!item.reply.isEmpty()) history.put(message("assistant", item.reply));
            }
            history.put(message("user", agentRequest ? AiAgentEdit.userMessage(snapshot.fileName, snapshot.source, prompt) : prompt));
        } catch (JSONException e) {
            showStatus("消息格式无效", true);
            return;
        }
        if (branch && store.conversations.size() >= AiChatStore.MAX_CONVERSATIONS) {
            showStatus("对话数量已达上限", true);
            return;
        }
        if (branch) saveCurrent();
        Conversation convo = original;
        if (branch) {
            convo = store.add();
            store.selected = windowOwner.selected;
            convo.parentId = original.id;
            convo.branchAction = "重新生成";
            store.assignBranchIndex(convo);
            for (int i = 0; i < until; i++) {
                Turn source = original.turns.get(i);
                Turn copy = new Turn(source.prompt);
                copy.reply = source.reply;
                copy.reasoning = source.reasoning;
                copy.state = source.state;
                copy.complete = source.complete;
                convo.turns.add(copy);
            }
        }
        Turn turn = new Turn(prompt);
        String effort = selectedEffort;
        turn.state = "off".equals(effort) ? "生成中" : "思考中";
        if (resubmit && !branch) convo.turns.set(until, turn);
        else convo.turns.add(turn);
        String originalDraft = convo.draft;
        String originalEndpoint = convo.endpoint;
        convo.endpoint = settings.endpoint;
        if (!resubmit) convo.draft = "";
        main.removeCallbacks(saveDraft);
        if (!store.saveActivity(convo)) {
            if (branch) {
                store.conversations.remove(convo);
                store.deleteContent(convo);
                saveIndex();
            } else {
                if (resubmit) convo.turns.set(until, previous);
                else convo.turns.remove(until);
                convo.draft = originalDraft;
                convo.endpoint = originalEndpoint;
                store.save(convo);
            }
            showStatus("对话保存失败", true);
            return;
        }
        AiPanel targetPanel = this;
        if (branch) {
            store.selected = windowOwner.selected;
            targetPanel = windowOwner.openBranchWindow(convo);
            if (targetPanel == null) targetPanel = this;
        }
        if (!resubmit) {
            loadingDraft = true;
            composer.setText("");
            loadingDraft = false;
        }
        showStatus("", false);
        Pending pending = new Pending(convo, turn, resubmit && !branch ? previous : null, effort, snapshot);
        if (branch) {
            targetPanel.startPending(pending, settings, history);
        } else {
            active = pending;
            followTail = true;
            questionCursor = convo.turns.size() - 1;
            refreshTurns(true);
            refreshActions();
            main.postDelayed(saveStream, 2500);
            WORKERS.execute(() -> run(pending, settings, history));
        }
    }

    private void startPending(Pending pending, Settings settings, JSONArray history) {
        selected = pending.convo;
        active = pending;
        loaded = store.load(selected);
        followTail = true;
        questionCursor = selected.turns.size() - 1;
        loadingDraft = true;
        composer.setText(selected.draft);
        composer.setSelection(composer.length());
        loadingDraft = false;
        refreshTurns(true);
        refreshActions();
        main.postDelayed(saveStream, 2500);
        WORKERS.execute(() -> run(pending, settings, history));
    }

    private static String loadAgentPrompt(Context context) {
        try (InputStream input = context.getAssets().open("AGENTS.md");
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            for (int n; (n = input.read(buffer)) != -1; ) output.write(buffer, 0, n);
            return new String(output.toByteArray(), StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            return "你是肥鱼C里的大肥鱼。使用适用于内置 TinyCC 的单文件标准 C，把源码放在 c 代码围栏里。";
        }
    }

    private static JSONObject message(String role, String content) throws JSONException {
        return new JSONObject().put("role", role).put("content", content);
    }

    private void run(Pending pending, Settings settings, JSONArray history) {
        String failure = null;
        try {
            if (pending.request.isCancelled()) return;
            String key;
            try { key = store.key(settings); }
            catch (GeneralSecurityException | IOException | RuntimeException e) {
                throw new AiChatClient.Failure("密钥不可用，重新保存密钥");
            }
            AiChatClient.complete(settings.endpoint, settings.model, key, history, pending.effort,
                    pending.request, new AiChatClient.Sink() {
                        @Override public void text(String delta) { pending.append(delta); }
                        @Override public void reasoning(String delta) { pending.appendReasoning(delta); }
                    });
        } catch (AiChatClient.Failure e) {
            failure = e.getMessage();
        } catch (IOException | JSONException | RuntimeException e) {
            failure = "连接中断或无法连接";
        }
        String result = failure;
        if (!pending.request.isCancelled()) {
            main.post(() -> { if (active == pending) finishActive(result == null ? "" : result, result == null); });
        }
    }

    private final class Pending {
        final Conversation convo;
        final Turn turn;
        final Turn previous;
        final String effort;
        final SourceSnapshot snapshot;
        final StringBuilder patch = new StringBuilder();
        final AiChatClient.Request request = new AiChatClient.Request();
        final StringBuilder buffer = new StringBuilder();
        final StringBuilder reasoningBuffer = new StringBuilder();
        final Runnable flushUi = () -> flush(this, true);
        boolean queued, closed, dirty;

        Pending(Conversation convo, Turn turn, Turn previous, String effort, SourceSnapshot snapshot) {
            this.convo = convo;
            this.turn = turn;
            this.previous = previous;
            this.effort = effort;
            this.snapshot = snapshot;
        }

        synchronized void append(String text) {
            if (closed) return;
            buffer.append(text);
            if (!queued) {
                queued = true;
                main.postDelayed(flushUi, 45);
            }
        }

        synchronized void appendReasoning(String text) {
            if (closed) return;
            reasoningBuffer.append(text);
            if (!queued) {
                queued = true;
                main.postDelayed(flushUi, 45);
            }
        }

        synchronized String[] drain(boolean close) {
            if (close) closed = true;
            queued = false;
            String text = buffer.toString();
            String reasoning = reasoningBuffer.toString();
            buffer.setLength(0);
            reasoningBuffer.setLength(0);
            return new String[]{text, reasoning};
        }
    }

    private void flush(Pending pending, boolean update) {
        if (active != pending) return;
        String[] delta = pending.drain(false);
        if (delta[0].isEmpty() && delta[1].isEmpty()) return;
        if (pending.snapshot == null) pending.turn.reply += delta[0];
        else pending.patch.append(delta[0]);
        pending.turn.reasoning += delta[1];
        pending.turn.state = pending.turn.reply.isEmpty() && !pending.turn.reasoning.isEmpty() ? "思考中" : "生成中";
        pending.dirty = true;
        if (update && selected == pending.convo) updateLastTurn();
    }

    private void checkpoint() {
        Pending pending = active;
        if (pending == null) return;
        if (pending.dirty && store.save(pending.convo)) pending.dirty = false;
        main.postDelayed(saveStream, 2500);
    }

    private void finishActive(String state, boolean complete) {
        Pending pending = active;
        if (pending == null) return;
        String[] remaining = pending.drain(true);
        AiAgentEdit.Result plan = null;
        if (pending.snapshot == null) pending.turn.reply += remaining[0];
        else if (complete) {
            pending.patch.append(remaining[0]);
            try {
                plan = AiAgentEdit.parseAndApply(pending.patch.toString(), pending.snapshot.source);
                if (plan.patch) pending.turn.reply = plan.summary;
                else pending.turn.reply = plan.answer;
            } catch (IllegalArgumentException invalid) {
                state = "Agent 修改未生成：" + invalid.getMessage();
                complete = false;
            }
        }
        pending.turn.reasoning += remaining[1];
        pending.turn.state = state;
        pending.turn.complete = complete;
        active = null;
        main.removeCallbacks(pending.flushUi);
        main.removeCallbacks(saveStream);
        if (selected == pending.convo) main.removeCallbacks(saveDraft);
        if (!complete && pending.previous != null && !pending.previous.reply.isEmpty()) {
            int index = pending.convo.turns.indexOf(pending.turn);
            if (index >= 0) {
                pending.convo.turns.set(index, pending.previous);
                if (!pending.turn.reply.isEmpty() || !pending.turn.reasoning.isEmpty()) {
                    pending.convo.turns.add(index + 1, pending.turn);
                }
            }
            if (!state.isEmpty() && selected == pending.convo) showStatus(state, !"已停止".equals(state));
        }
        boolean saved = store.saveActivity(pending.convo);
        pending.request.cancel(WORKERS);
        refreshTurns(selected == pending.convo && followTail);
        refreshActions();
        if (!saved) showStatus("对话保存失败", true);
        else if (plan != null) {
            if (!plan.patch) {
                pending.turn.reply = plan.answer;
                boolean answerSaved = store.saveActivity(pending.convo);
                refreshTurns(selected == pending.convo && followTail);
                if (answerSaved) requestAiTitleIfNeeded(pending.convo);
                else showStatus("对话保存失败", true);
            } else {
                pending.turn.reply = plan.summary;
                store.saveActivity(pending.convo);
                refreshTurns(selected == pending.convo && followTail);
                requestAiTitleIfNeeded(pending.convo);
                if (selected == pending.convo && !configuring && isOpen()
                        && (!pending.snapshot.fileName.equals(codeAccess.fileName())
                        || !codeAccess.stage(pending.snapshot.source, pending.snapshot.revision, plan.source))) {
                    showStatus("代码已经变化，请重新发送修改请求", true);
                }
            }
        }
        else if (saved && pending.snapshot == null && !"已中断".equals(state)) requestAiTitleIfNeeded(pending.convo);
    }

    private void saveIndex() {
        if (!branchWindow) store.selected = selected;
        if (!store.saveIndex()) showStatus("对话索引保存失败", true);
    }

    private void saveCurrent() {
        if (!loaded) return;
        if (!store.save(selected)) showStatus("对话保存失败", true);
        else saveIndex();
    }

    private final class DraftWatcher implements TextWatcher {
        @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
        @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
            if (loadingDraft || !loaded) return;
            selected.draft = s.toString();
            updateGreeting();
            main.removeCallbacks(saveDraft);
            main.postDelayed(saveDraft, 350);
            refreshActions();
        }
        @Override public void afterTextChanged(Editable e) {}
    }

    private void refreshActions() {
        boolean busy = active != null;
        if (!branchWindow) updateToolbarActions(titleBar.getWidth());
        updateTitle();
        if (!branchWindow) {
            history.setEnabled(!savingSettings);
            newConversation.setEnabled(!savingSettings);
            more.setEnabled(!savingSettings);
        }
        setIcon(send, busy ? Mark.Icon.STOP : Mark.Icon.SEND,
                busy ? (selected == active.convo ? "停止生成" : "停止其他对话的生成") : "发送");
        send.setEnabled(busy || (loaded && !savingSettings && !TextUtils.isEmpty(composer.getText())
                && !composer.getText().toString().trim().isEmpty()));
        send.setAlpha(send.isEnabled() ? 1f : .48f);
    }

    private void showStatus(String text, boolean error) {
        status.setTextColor(error ? theme.error : theme.muted);
        status.setText(text);
        status.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private void updateModeButtons() {
        if (agentToggle != null) {
            agentToggle.setText("Agent模式");
            agentToggle.setSelected(agentMode);
            agentToggle.setTextColor(agentMode ? theme.onAccent : theme.text);
            agentToggle.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            agentToggle.setContentDescription(agentMode ? "Agent 模式已开启，点按关闭" : "Agent 模式已关闭，点按开启");
            agentToggle.setBackground(new InsetDrawable(theme.interactive(agentToggle,
                    agentMode ? theme.accent : theme.floatingBar, agentMode ? theme.accent : theme.hairline, 17),
                    0, dp(3), 0, dp(3)));
        }
        if (reasoningButton != null) {
            reasoningButton.setText("思考 " + selectedEffort);
            boolean activeEffort = !"off".equalsIgnoreCase(selectedEffort);
            reasoningButton.setTextColor(activeEffort ? theme.onAccent : theme.text);
            reasoningButton.setBackground(new InsetDrawable(theme.interactive(reasoningButton,
                    activeEffort ? theme.accent : theme.floatingBar,
                    activeEffort ? theme.accent : theme.hairline, 17), 0, dp(3), 0, dp(3)));
        }
        host.getSharedPreferences("ai_chat", Context.MODE_PRIVATE).edit()
                .putBoolean("agent_mode", agentMode).putString("reasoning_effort", selectedEffort).apply();
    }

    private ArrayList<String> parseEffortOptions(String text) {
        ArrayList<String> options = new ArrayList<>();
        if (text != null) {
            for (String part : text.split("[,，\\s]+")) {
                String value = part.trim().toLowerCase(java.util.Locale.ROOT);
                if (value.matches("[a-z][a-z0-9_-]{0,31}") && !options.contains(value)) options.add(value);
            }
        }
        if (options.isEmpty()) options.addAll(java.util.Arrays.asList("off", "low", "medium", "high", "xhigh", "max"));
        if (!options.contains("off")) options.add(0, "off");
        return options;
    }

    private void chooseReasoningEffort(View anchor) {
        Settings settings = store.settings();
        android.widget.PopupMenu menu = new android.widget.PopupMenu(host, anchor);
        for (String effort : settings.availableEfforts) {
            menu.getMenu().add(effort).setOnMenuItemClickListener(item -> {
                selectedEffort = effort;
                updateModeButtons();
                return true;
            });
        }
        menu.show();
    }

    private void refreshTurns(boolean tail) {
        navigating = false;
        main.removeCallbacks(finishNavigation);
        list.removeCallbacks(finishNavigation);
        if (tail) adjustingTail = true;
        adapter.notifyDataSetChanged();
        updateGreeting();
        if (tail) {
            followTail = true;
            questionCursor = adapter.getCount() - 1;
            list.removeCallbacks(tailScroll);
            list.post(() -> {
                tailScroll.run();
                list.post(() -> adjustingTail = false);
            });
        }
        refreshQuestionNav();
    }

    private void updateLastTurn() {
        int position = adapter.getCount() - 1;
        int index = position - list.getFirstVisiblePosition();
        View child = index < 0 ? null : list.getChildAt(index);
        if (!(child instanceof TurnRow)) return;
        ((TurnRow) child).bind(selected.turns.get(position));
        if (followTail && !navigating) list.post(tailScroll);
    }

    private void scrollToTail() {
        int position = adapter.getCount() - 1;
        if (!isOpen() || !followTail || navigating || position < 0 || list.getHeight() == 0 || list.getWidth() == 0) return;
        int index = position - list.getFirstVisiblePosition();
        View child = index < 0 ? null : list.getChildAt(index);
        if (child instanceof TurnRow && ((TurnRow) child).reply.hasFocus()) return;
        smoothNavigate(position, 0);
        navigationToTail = true;
    }

    private void pauseTail() {
        navigating = false;
        adjustingTail = false;
        main.removeCallbacks(finishNavigation);
        list.removeCallbacks(finishNavigation);
        main.removeCallbacks(tailScroll);
        list.removeCallbacks(tailScroll);
        if (followTail) questionCursor = Math.max(0, adapter.getCount() - 1);
        followTail = false;
        refreshQuestionNav();
    }

    private void resumeTail() {
        if (!isOpen() || list == null) return;
        int count = adapter.getCount();
        if (count == 0) return;
        smoothNavigate(count - 1, 0);
        navigationToTail = true;
    }

    private void navigatePreviousQuestion() {
        if (!isOpen() || adapter.getCount() == 0) return;
        int first = list.getFirstVisiblePosition();
        View child = list.getChildAt(0);
        int position = child != null && child.getTop() < list.getPaddingTop() - dp(2)
                ? first : Math.max(0, first - 1);
        smoothNavigate(position, list.getPaddingTop());
    }

    private void smoothNavigate(int position, int top) {
        followTail = false;
        navigating = true;
        navigationTarget = position;
        navigationTop = top;
        navigationToTail = false;
        navigationIdleFrames = 0;
        main.removeCallbacks(tailScroll);
        list.removeCallbacks(tailScroll);
        main.removeCallbacks(finishNavigation);
        list.removeCallbacks(finishNavigation);
        list.postOnAnimation(finishNavigation);
        refreshQuestionNav();
    }

    private void advanceNavigation() {
        if (!navigating || !isOpen() || list == null || adapter.getCount() == 0) return;
        int visible = list.getChildCount();
        if (visible == 0) {
            list.postOnAnimation(finishNavigation);
            return;
        }
        int first = list.getFirstVisiblePosition();
        View firstRow = list.getChildAt(0);
        View lastRow = list.getChildAt(visible - 1);
        int last = first + visible - 1;
        int distance;
        if (navigationToTail) {
            navigationTarget = adapter.getCount() - 1;
            distance = last == navigationTarget
                    ? Math.max(0, lastRow.getBottom() - (list.getHeight() - list.getPaddingBottom()))
                    : Math.max(list.getHeight(), lastRow.getBottom());
        } else {
            int index = navigationTarget - first;
            View target = index >= 0 && index < visible ? list.getChildAt(index) : null;
            distance = target == null ? (navigationTarget < first ? -list.getHeight() : list.getHeight())
                    : target.getTop() - navigationTop;
        }
        if (distance == 0) {
            finishNavigationAtCurrentPosition();
            return;
        }
        int minimum = dp(12);
        int maximum = Math.max(dp(48), Math.round(list.getHeight() * 1.5f));
        int amount = navigationToTail && last != navigationTarget ? Math.min(maximum, Math.abs(distance))
                : Math.min(Math.abs(distance), Math.max(minimum,
                        Math.min(maximum, Math.round(Math.abs(distance) * .32f))));
        int beforeTop = firstRow.getTop();
        adjustingTail = true;
        list.scrollListBy(distance < 0 ? -amount : amount);
        adjustingTail = false;
        View after = list.getChildAt(0);
        boolean moved = list.getFirstVisiblePosition() != first || (after != null && after.getTop() != beforeTop);
        navigationIdleFrames = moved ? 0 : navigationIdleFrames + 1;
        if (navigationIdleFrames < 3) list.postOnAnimation(finishNavigation);
        else finishNavigationAtCurrentPosition();
    }

    private void finishNavigationAtCurrentPosition() {
        navigating = false;
        navigationTarget = -1;
        int count = list.getChildCount();
        View last = count == 0 ? null : list.getChildAt(count - 1);
        followTail = last != null && list.getLastVisiblePosition() == adapter.getCount() - 1
                && last.getBottom() <= list.getHeight() - list.getPaddingBottom() + dp(2);
        refreshQuestionNav();
    }

    private void refreshQuestionNav() {
        if (previousQuestion == null || latestQuestion == null || list == null || adapter == null) return;
        int count = adapter.getCount();
        int visible = list.getChildCount();
        int first = list.getFirstVisiblePosition();
        int last = first + visible - 1;
        View firstChild = visible > 0 ? list.getChildAt(0) : null;
        View lastChild = visible > 0 ? list.getChildAt(visible - 1) : null;
        boolean canUp = visible > 0 && (first > 0 || firstChild.getTop() < list.getPaddingTop() - dp(2));
        boolean canDown = visible > 0 && (last < count - 1
                || lastChild.getBottom() > list.getHeight() - list.getPaddingBottom() + dp(2));
        previousQuestion.setEnabled(canUp);
        latestQuestion.setEnabled(canDown);
        previousQuestion.setVisibility(canUp ? View.VISIBLE : View.GONE);
        latestQuestion.setVisibility(canDown ? View.VISIBLE : View.GONE);
    }

    private final class TurnAdapter extends BaseAdapter {
        @Override public int getCount() { return loaded ? selected.turns.size() : 0; }
        @Override public Object getItem(int index) { return selected.turns.get(index); }
        @Override public long getItemId(int index) { return index; }
        @Override public View getView(int position, View reuse, ViewGroup parent) {
            TurnRow item = reuse instanceof TurnRow ? (TurnRow) reuse : new TurnRow();
            item.bind(selected.turns.get(position));
            return item;
        }
    }

    private final class TurnRow extends LinearLayout {
        final TextView prompt, state;
        final LinearLayout thinkingBox;
        final TextView thinkingToggle, reasoning;
        final AiReplyView reply;
        Turn bound;
        boolean reasoningExpanded;
        final AiReplyView.Actions replyActions = new AiReplyView.Actions() {
            @Override public void onCopy(String code) {
                ClipboardManager clipboard = (ClipboardManager) host.getSystemService(Context.CLIPBOARD_SERVICE);
                if (clipboard != null) {
                    clipboard.setPrimaryClip(ClipData.newPlainText("C", code));
                    if (android.os.Build.VERSION.SDK_INT < 33) android.widget.Toast.makeText(host, "已复制代码", android.widget.Toast.LENGTH_SHORT).show();
                }
            }
            @Override public void onInsert(String code) {
                codeAccess.insert(code);
                android.widget.Toast.makeText(host, "已插入代码", android.widget.Toast.LENGTH_SHORT).show();
            }
            @Override public void onRegenerate() { if (!branchWindow && bound != null) start(bound); }
            @Override public boolean canBranchFromReply() { return !branchWindow; }
            @Override public void onBranchFromReply() {
                if (branchWindow || bound == null || !bound.complete) return;
                openBranch("从回复分叉", bound.reply);
            }
            @Override public void onBranch(String action, String selection) {
                if (!branchWindow) openBranch(action, selection);
            }
        };

        TurnRow() {
            super(host);
            setOrientation(VERTICAL);
            setPadding(0, dp(4), 0, dp(5));
            prompt = label("", 14, theme.text);
            prompt.setContentDescription(null);
            prompt.setBackground(theme.surface(prompt, theme.bubble, 0, 5));
            prompt.setLineSpacing(dp(2), 1f);
            prompt.setTextIsSelectable(true);
            if (!branchWindow) SelectionActions.bind(prompt, theme,
                    (action, selection) -> openBranch(action, selection));
            prompt.setPadding(dp(11), dp(6), dp(11), dp(6));
            LinearLayout.LayoutParams bubble = new LinearLayout.LayoutParams(-2, -2);
            bubble.gravity = Gravity.RIGHT;
            bubble.leftMargin = dp(32);
            bubble.bottomMargin = dp(7);
            addView(prompt, bubble);
            thinkingBox = column();
            thinkingBox.setPadding(0, 0, 0, dp(7));
            thinkingToggle = label("思考过程", 12, theme.muted);
            thinkingToggle.setMinHeight(dp(44));
            thinkingToggle.setGravity(Gravity.CENTER_VERTICAL);
            thinkingToggle.setFocusable(true);
            ripple(thinkingToggle, Color.TRANSPARENT);
            hand(thinkingToggle);
            thinkingBox.addView(thinkingToggle, full(-2));
            reasoning = label("", 13, theme.muted);
            reasoning.setTextIsSelectable(true);
            reasoning.setLineSpacing(dp(2), 1f);
            thinkingBox.addView(reasoning, full(-2));
            thinkingToggle.setOnClickListener(v -> {
                reasoningExpanded = !reasoningExpanded;
                if (bound != null) bind(bound);
            });
            LinearLayout.LayoutParams thinkingSize = full(-2);
            thinkingSize.bottomMargin = dp(6);
            addView(thinkingBox, thinkingSize);
            reply = new AiReplyView(host, theme);
            addView(reply, full(-2));
            state = label("", 12, theme.muted);
            state.setPadding(0, dp(3), 0, 0);
            state.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            addView(state, full(-2));
        }

        void bind(Turn turn) {
            boolean generating = active != null && active.turn == turn;
            if (bound != turn) reasoningExpanded = false;
            bound = turn;
            if (!TextUtils.equals(prompt.getText(), turn.prompt)) prompt.setText(turn.prompt);
            thinkingBox.setVisibility(turn.reasoning.isEmpty() ? View.GONE : View.VISIBLE);
            if (!TextUtils.equals(reasoning.getText(), turn.reasoning)) reasoning.setText(turn.reasoning);
            reasoning.setVisibility(reasoningExpanded ? View.VISIBLE : View.GONE);
            thinkingToggle.setText((generating && turn.reply.isEmpty() ? "思考中" : "思考过程")
                    + (reasoningExpanded ? "  收起 ↑" : "  展开 ↓"));
            thinkingToggle.setContentDescription(reasoningExpanded ? "收起思考过程" : "展开思考过程");
            boolean finished = !generating && !"生成中".equals(turn.state) && !"思考中".equals(turn.state);
            reply.bind(turn.reply, finished, !branchWindow && active == null && finished, replyActions);
            reply.setVisibility(turn.reply.isEmpty() && (generating || !finished) ? View.GONE : View.VISIBLE);
            if (!TextUtils.equals(state.getText(), turn.state)) state.setText(turn.state);
            state.setVisibility(turn.state.isEmpty() ? View.GONE : View.VISIBLE);
            boolean error = !(turn.state.isEmpty() || "生成中".equals(turn.state)
                    || "思考中".equals(turn.state) || "已停止".equals(turn.state));
            state.setTextColor(error ? theme.error : theme.muted);
        }
    }

    private android.content.Context themed() {
        return new android.view.ContextThemeWrapper(host, theme.light ? R.style.AppThemeLight : R.style.AppThemeDark);
    }

    private Mark icon(Mark.Icon type, String description, View.OnClickListener action) {
        Mark control = new Mark();
        setIcon(control, type, description);
        ripple(control, Color.TRANSPARENT);
        control.setPointerIcon(PointerIcon.getSystemIcon(host, PointerIcon.TYPE_HAND));
        control.setOnClickListener(action);
        return control;
    }

    private void setIcon(Button button, Mark.Icon type, String description) {
        Mark control = (Mark) button;
        if (control.type == type && TextUtils.equals(control.getContentDescription(), description)) return;
        control.type = type;
        control.setContentDescription(description);
        control.setTooltipText(description);
        control.invalidate();
    }

    private final class EmptyMark extends View {
        private final Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path fish = new Path();

        EmptyMark() {
            super(host);
            ink.setColor(theme.muted);
            ink.setStrokeWidth(1.6f);
            ink.setStrokeCap(Paint.Cap.ROUND);
            ink.setStrokeJoin(Paint.Join.ROUND);
            fish.moveTo(12, 16);
            fish.cubicTo(16, 5, 33, 5, 39, 15);
            fish.cubicTo(42, 21, 36, 26, 29, 27);
            fish.lineTo(24, 31);
            fish.lineTo(24, 27);
            fish.quadTo(16, 26, 12, 21);
            fish.lineTo(6, 25);
            fish.lineTo(6, 12);
            fish.close();
        }

        @Override protected void onDraw(Canvas canvas) {
            int save = canvas.save();
            canvas.scale(getWidth() / 48f, getHeight() / 36f);
            ink.setStyle(Paint.Style.STROKE);
            canvas.drawPath(fish, ink);
            ink.setStyle(Paint.Style.FILL);
            canvas.drawCircle(32, 16, 1.5f, ink);
            canvas.restoreToCount(save);
        }
    }

    /** Rounded ancestry marker. */
    private final class BracketBadge extends View {
        private final String value;
        private final boolean branch;
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);

        BracketBadge(String value, boolean branch) {
            super(host);
            this.value = value;
            this.branch = branch;
            setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            fill.setStyle(Paint.Style.FILL);
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeCap(Paint.Cap.ROUND);
            stroke.setStrokeJoin(Paint.Join.ROUND);
            text.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            text.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 11,
                    getResources().getDisplayMetrics()));
            text.setTextAlign(Paint.Align.LEFT);
        }

        @Override protected void onMeasure(int widthSpec, int heightSpec) {
            int desired = Math.round(dp(19) + text.measureText(value) + dp(10));
            setMeasuredDimension(resolveSize(desired, widthSpec), resolveSize(dp(24), heightSpec));
        }

        @Override protected void onDraw(Canvas canvas) {
            float width = getWidth(), height = getHeight(), centerY = height / 2f;
            float radius = height / 2f;
            fill.setColor(branch ? theme.accentSoft : theme.control);
            stroke.setColor(branch ? theme.accent : theme.line);
            stroke.setStrokeWidth(Math.max(dp(1), 1));
            float inset = stroke.getStrokeWidth() / 2f;
            canvas.drawRoundRect(inset, inset, width - inset, height - inset, radius, radius, fill);
            canvas.drawRoundRect(inset, inset, width - inset, height - inset, radius, radius, stroke);
            stroke.setColor(branch ? theme.onAccentSoft : theme.muted);
            stroke.setStrokeWidth(dp(1.45f));
            Path bracket = new Path();
            bracket.moveTo(dp(10), dp(4));
            bracket.lineTo(dp(5), dp(4));
            bracket.quadTo(dp(3), dp(4), dp(3), dp(6));
            bracket.lineTo(dp(3), height - dp(6));
            bracket.quadTo(dp(3), height - dp(4), dp(5), height - dp(4));
            bracket.lineTo(width - dp(6), height - dp(4));
            bracket.quadTo(width - dp(3), height - dp(4), width - dp(3), height - dp(6));
            bracket.lineTo(width - dp(3), dp(6));
            bracket.quadTo(width - dp(3), dp(4), width - dp(6), dp(4));
            bracket.lineTo(width - dp(10), dp(4));
            canvas.drawPath(bracket, stroke);
            text.setColor(branch ? theme.onAccentSoft : theme.muted);
            Paint.FontMetrics metrics = text.getFontMetrics();
            canvas.drawText(value, dp(19), centerY - (metrics.ascent + metrics.descent) / 2f, text);
        }
    }

    private final class Mark extends Button {
        enum Icon { CLOSE, HISTORY, ADD, MORE, API, SEND, STOP, BACK, UP, DOWN }
        private Icon type;

        Mark() {
            super(host);
            setBackground(null);
            setPadding(0, 0, 0, 0);
            setMinimumHeight(0);
            setMinHeight(0);
            setMinimumWidth(0);
            setMinWidth(0);
            setStateListAnimator(null);
            setFocusable(true);
        }

        @Override public PointerIcon onResolvePointerIcon(MotionEvent event, int pointerIndex) {
            return isEnabled() ? handPointer() : defaultPointer();
        }

        @Override protected void onDraw(Canvas canvas) {
            if (type == null) return;
            int color = type == Icon.SEND || type == Icon.STOP ? theme.onAccent
                    : isEnabled() && (isFocused() || isHovered() || isPressed()) ? theme.onAccentSoft : theme.muted;
            int size = dp(type == Icon.SEND || type == Icon.STOP ? 25 : 23);
            Drawable glyph = AppIcons.of(host, type == Icon.SEND ? "UP" : type.name(), color, size);
            glyph.setAlpha(isEnabled() ? 255 : 112);
            int left = (getWidth() - size) / 2;
            int top = (getHeight() - size) / 2;
            glyph.setBounds(left, top, left + size, top + size);
            glyph.draw(canvas);
        }
    }

    private EditText field(int type, int limit) {
        EditText field = new EditText(host);
        field.setInputType(type);
        field.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        field.setTextColor(theme.text);
        field.setHintTextColor(theme.muted);
        field.setHighlightColor(theme.selection);
        StateListDrawable background = new StateListDrawable();
        background.addState(new int[]{android.R.attr.state_focused}, theme.surface(field, theme.control, theme.accent, 4));
        background.addState(new int[]{}, theme.surface(field, theme.control, theme.hairline, 4));
        field.setBackground(background);
        field.setPadding(dp(10), dp(10), dp(10), dp(10));
        field.setMinHeight(dp(48));
        field.setFilters(new InputFilter[]{new InputFilter.LengthFilter(limit)});
        field.setImeOptions(EditorInfo.IME_FLAG_NO_EXTRACT_UI | EditorInfo.IME_FLAG_NO_FULLSCREEN
                | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        return field;
    }

    private Button button(String text, boolean primary, View.OnClickListener action) {
        Button button = new Button(host);
        button.setText(text);
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        int enabled = primary ? theme.onAccent : theme.text;
        button.setTextColor(new ColorStateList(new int[][]{new int[]{-android.R.attr.state_enabled}, new int[]{}},
                new int[]{primary ? theme.onAccent : theme.muted, enabled}));
        button.setAllCaps(false);
        button.setSingleLine(true);
        button.setMinHeight(dp(48));
        button.setMinimumHeight(dp(48));
        button.setMinWidth(dp(48));
        button.setMinimumWidth(dp(48));
        button.setPadding(dp(9), 0, dp(9), 0);
        button.setStateListAnimator(null);
        if (primary) {
            theme.styleAction(button, true);
            button.setBackgroundTintList(new ColorStateList(new int[][]{new int[]{-android.R.attr.state_enabled}, new int[]{}},
                    new int[]{theme.muted, theme.accent}));
        } else ripple(button, Color.TRANSPARENT);
        hand(button);
        button.setOnClickListener(action);
        return button;
    }

    private void ripple(View view, int fill) {
        view.setBackground(theme.interactive(view, fill, 0));
    }

    private TextView label(String text, int size, int color) {
        TextView view = new TextView(host);
        view.setText(text);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, size);
        view.setTextColor(color);
        return view;
    }

    private LinearLayout row() {
        LinearLayout view = new LinearLayout(host);
        view.setOrientation(LinearLayout.HORIZONTAL);
        view.setGravity(Gravity.CENTER_VERTICAL);
        return view;
    }

    private LinearLayout column() {
        LinearLayout view = new LinearLayout(host);
        view.setOrientation(LinearLayout.VERTICAL);
        return view;
    }

    private void divider(LinearLayout parent) {
        View line = new View(host);
        line.setBackgroundColor(theme.hairline);
        parent.addView(line, full(Math.max(1, dp(1))));
    }

    private static LinearLayout.LayoutParams full(int height) { return new LinearLayout.LayoutParams(-1, height); }
    private static float clamp(float value) { return Math.min(1f, Math.max(0, value)); }
    private int dp(int value) { return theme.dp(root, value); }
    private float dp(float value) { return value * root.getResources().getDisplayMetrics().density; }
    private PointerIcon defaultPointer() { return PointerIcon.getSystemIcon(host, PointerIcon.TYPE_DEFAULT); }
    private PointerIcon handPointer() { return PointerIcon.getSystemIcon(host, PointerIcon.TYPE_HAND); }
    private <T extends View> T hand(T view) {
        view.setPointerIcon(handPointer());
        return view;
    }

    private void hideKeyboard(View focus) {
        if (!(focus instanceof EditText)) return;
        InputMethodManager manager = (InputMethodManager) host.getSystemService(Context.INPUT_METHOD_SERVICE);
        if (manager != null) manager.hideSoftInputFromWindow(focus.getWindowToken(), 0);
        focus.clearFocus();
    }
}
