package com.dayu.crunner;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.text.Editable;
import android.text.InputType;
import android.text.Layout;
import android.text.InputFilter;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputConnectionWrapper;
import android.widget.EditText;

import android.text.TextWatcher;
import java.util.ArrayDeque;

final class SourceEditor extends EditText {
    private static final int MAX_HISTORY = 320;
    private static final long MAX_HISTORY_CHARS = 4_000_000L;

    private static final class EditRecord {
        final String before;
        final String after;
        final int beforeStart, beforeEnd;
        int afterStart, afterEnd;

        EditRecord(String before, int beforeStart, int beforeEnd, String after, int afterStart, int afterEnd) {
            this.before = before;
            this.beforeStart = beforeStart;
            this.beforeEnd = beforeEnd;
            this.after = after;
            this.afterStart = afterStart;
            this.afterEnd = afterEnd;
        }
    }

    private static final class PendingEdit {
        final String text;
        final int start, end;

        PendingEdit(String text, int start, int end) {
            this.text = text;
            this.start = start;
            this.end = end;
        }
    }

    private final Paint paint = new Paint();
    private final ArrayDeque<EditRecord> undo = new ArrayDeque<>();
    private final ArrayDeque<EditRecord> redo = new ArrayDeque<>();
    private EditorGutter.Marks marks;
    private WorkspaceTheme colors;
    private Runnable viewportListener;
    private Runnable historyListener;
    private PendingEdit pendingEdit;
    private int overrideStart = -1, overrideEnd = -1;
    private long historyChars;
    private boolean composing;
    private String compositionBefore;
    private int compositionBeforeStart, compositionBeforeEnd;
    private boolean applying, loading;
    private AgentDiff diff;
    private Runnable cancelPreview;

    SourceEditor(Context context) {
        super(context);
        setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_NORMAL
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        setGravity(Gravity.TOP | Gravity.LEFT);
        setImeOptions(android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | android.view.inputmethod.EditorInfo.IME_FLAG_NO_FULLSCREEN
                | android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        setTypeface(Typeface.MONOSPACE);
        setIncludeFontPadding(false);
        setLineSpacing(0, 1.07f);
        setHorizontallyScrolling(true);
        setHorizontalScrollBarEnabled(true);
        setVerticalScrollBarEnabled(true);
        setLayoutDirection(LAYOUT_DIRECTION_LTR);
        setTextDirection(TEXT_DIRECTION_LTR);
        setSaveEnabled(false);
        addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {
                if (applying || loading || composing) return;
                pendingEdit = new PendingEdit(s.toString(), getSelectionStart(), getSelectionEnd());
            }

            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}

            @Override public void afterTextChanged(Editable s) {
                if (applying || loading) return;
                PendingEdit pending = pendingEdit;
                pendingEdit = null;
                if (pending == null || pending.text.contentEquals(s)) {
                    overrideStart = overrideEnd = -1;
                    return;
                }
                int afterStart = overrideStart >= 0 ? overrideStart : getSelectionStart();
                int afterEnd = overrideEnd >= 0 ? overrideEnd : getSelectionEnd();
                overrideStart = overrideEnd = -1;
                int beforeStart = pending.start < 0 ? pending.text.length() : pending.start;
                int beforeEnd = pending.end < 0 ? beforeStart : pending.end;
                pushUndo(new EditRecord(pending.text, beforeStart, beforeEnd, s.toString(),
                        clampSelection(afterStart), clampSelection(afterEnd)));
            }
        });
    }

    void configure(WorkspaceTheme theme, int size, EditorGutter.Marks marks) {
        colors = theme;
        this.marks = marks;
        setBackgroundColor(theme.editor);
        setTextColor(theme.text);
        setHintTextColor(theme.muted);
        setHighlightColor(theme.selection);
        setTextSize(size);
        setPadding(theme.dp(this, 12), theme.dp(this, 10), theme.dp(this, 14), theme.dp(this, 10));
        invalidate();
    }

    void onViewportChanged(Runnable listener) { viewportListener = listener; }

    void onHistoryChanged(Runnable listener) { historyListener = listener; }

    void showDiff(AgentDiff value, Runnable cancel) {
        setFilters(new InputFilter[0]);
        diff = null;
        loadCode(value.display);
        diff = value;
        cancelPreview = cancel;
        setKeyListener(null);
        setTextIsSelectable(true);
        setCursorVisible(false);
        setShowSoftInputOnFocus(false);
        setFilters(new InputFilter[]{(source, start, end, dest, dstart, dend) -> dest.subSequence(dstart, dend)});
        int offset = 0;
        for (AgentDiff.Row row : value.rows) {
            int end = value.display.indexOf('\n', offset);
            if (end < 0) end = value.display.length();
            if (row.kind != AgentDiff.SAME && end > offset) getText().setSpan(
                    new ForegroundColorSpan(diffForeground(row.kind)), offset, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            offset = end + 1;
        }
        post(() -> {
            Layout layout = getLayout();
            if (layout != null) {
                int first = Math.min(value.firstChange(), layout.getLineCount() - 1);
                scrollTo(0, Math.max(0, layout.getLineTop(first) - getHeight() / 3));
            }
        });
        notifyViewport();
    }

    AgentDiff.Row diffRow(int index) { return diff == null ? null : diff.row(index); }

    void finishPendingInput() { finishCompositionHistory(); }

    int diffForeground(int kind) {
        return kind == AgentDiff.DELETED ? Color.parseColor(colors.light ? "#B42318" : "#FFAAA5")
                : Color.parseColor(colors.light ? "#176B36" : "#91E5AB");
    }

    int diffBackground(int kind) {
        return kind == AgentDiff.DELETED ? Color.parseColor(colors.light ? "#FDE8E7" : "#452B2E")
                : Color.parseColor(colors.light ? "#E1F3E5" : "#203D2D");
    }

    boolean canUndoEdit() { return !undo.isEmpty(); }

    boolean canRedoEdit() { return !redo.isEmpty(); }

    void undoEdit() {
        if (diff != null) { if (cancelPreview != null) cancelPreview.run(); return; }
        if (undo.isEmpty()) return;
        EditRecord record = undo.removeLast();
        applyRecord(record.before, record.beforeStart, record.beforeEnd);
        redo.addLast(record);
        notifyHistoryChanged();
    }

    void redoEdit() {
        if (diff != null) return;
        if (redo.isEmpty()) return;
        EditRecord record = redo.removeLast();
        applyRecord(record.after, record.afterStart, record.afterEnd);
        undo.addLast(record);
        notifyHistoryChanged();
    }

    void loadCode(String code) {
        composing = false;
        compositionBefore = null;
        loading = true;
        try {
            setText(code == null ? "" : code);
            setSelection(length());
        } finally {
            loading = false;
            pendingEdit = null;
            overrideStart = overrideEnd = -1;
            undo.clear();
            redo.clear();
            historyChars = 0;
            notifyHistoryChanged();
        }
    }

    void inheritHistory(SourceEditor old) {
        if (old == null || old == this) return;
        undo.clear();
        redo.clear();
        undo.addAll(old.undo);
        redo.addAll(old.redo);
        historyChars = old.historyChars;
        notifyHistoryChanged();
    }

    private void notifyViewport() {
        if (viewportListener != null) viewportListener.run();
    }

    @Override protected void onSelectionChanged(int start, int end) {
        super.onSelectionChanged(start, end);
        invalidate();
        notifyViewport();
    }

    @Override protected void onScrollChanged(int x, int y, int oldX, int oldY) {
        super.onScrollChanged(x, y, oldX, oldY);
        invalidate();
        notifyViewport();
    }

    @Override protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        super.onLayout(changed, left, top, right, bottom);
        notifyViewport();
    }

    int jumpTo(int line, int column) {
        Layout layout = getLayout();
        if (layout == null || line < 1 || line > layout.getLineCount()) return -1;
        int start = layout.getLineStart(line - 1);
        int end = layout.getLineEnd(line - 1);
        if (end > start && getText().charAt(end - 1) == '\n') end--;
        int offset = (int) Math.min((long) end, start + Math.max(0L, (long) column - 1));
        requestFocus();
        setSelection(offset);
        bringPointIntoView(offset);
        return offset;
    }

    void replaceCode(String value) {
        int caret = Math.min(Math.max(0, getSelectionStart()), value.length());
        replaceRange(0, length(), value, caret, caret);
    }

    void insert(String value) {
        String inserted = value == null ? "" : value;
        int a = getSelectionStart(), b = getSelectionEnd();
        Editable text = getText();
        int start = a < 0 || b < 0 ? text.length() : Math.min(a, b);
        int end = a < 0 || b < 0 ? start : Math.max(a, b);
        replaceRange(start, end, inserted, start + inserted.length(), start + inserted.length());
    }

    void insertTab() {
        int a = getSelectionStart(), b = getSelectionEnd();
        if (a < 0 || b < 0 || a == b) {
            insert(CodeIndent.indentUnit(getText().toString()));
            return;
        }
        int start = Math.min(a, b), end = Math.max(a, b);
        String source = getText().toString();
        int lineStart = start;
        while (lineStart > 0 && source.charAt(lineStart - 1) != '\n') lineStart--;
        String unit = CodeIndent.indentUnit(source);
        String selected = source.substring(lineStart, end);
        StringBuilder replacement = new StringBuilder(selected.length() + unit.length() * 4);
        replacement.append(unit);
        for (int i = 0; i < selected.length(); i++) {
            char c = selected.charAt(i);
            replacement.append(c);
            if (c == '\n' && i + 1 < selected.length()) replacement.append(unit);
        }
        replaceRange(lineStart, end, replacement.toString(), start + unit.length(), end + replacement.length() - selected.length());
    }

    private void replaceSelection(String value, int selectionStart, int selectionEnd) {
        int a = getSelectionStart(), b = getSelectionEnd();
        Editable text = getText();
        int start = a < 0 || b < 0 ? text.length() : Math.min(a, b);
        int end = a < 0 || b < 0 ? start : Math.max(a, b);
        replaceRange(start, end, value, selectionStart, selectionEnd);
    }

    private void replaceRange(int start, int end, String value, int selectionStart, int selectionEnd) {
        if (diff != null) return;
        if (selectionStart >= 0) {
            overrideStart = selectionStart;
            overrideEnd = selectionEnd < 0 ? selectionStart : selectionEnd;
        }
        getText().replace(Math.max(0, start), Math.max(start, end), value);
        if (selectionStart >= 0) {
            int selected = selectionEnd < 0 ? selectionStart : selectionEnd;
            setSelection(clampSelection(selectionStart), clampSelection(selected));
        }
    }

    private void insertIndentedNewline() {
        int a = getSelectionStart(), b = getSelectionEnd();
        Editable text = getText();
        int offset = a < 0 || b < 0 ? text.length() : Math.min(a, b);
        String source = text.toString();
        CodeIndent.Plan plan = CodeIndent.nextLine(source, offset);
        int start = Math.min(a < 0 ? offset : a, b < 0 ? offset : b);
        int end = Math.max(a < 0 ? offset : a, b < 0 ? offset : b);
        int closing = CodeIndent.matchingBlockClose(source, offset);
        int opening = CodeIndent.blockOpenAt(source, offset);
        String openingIndent = opening < 0 ? CodeIndent.currentIndent(source, offset)
                : CodeIndent.currentIndent(source, opening);
        String closingIndent = closing < 0 ? "" : CodeIndent.currentIndent(source, closing);
        boolean closeMatchesCurrent = closing >= 0 && openingIndent.equals(closingIndent)
                && (CodeIndent.blockDepth(source, offset) <= 1 || !openingIndent.isEmpty());
        int next = end;
        while (next < source.length() && (source.charAt(next) == ' ' || source.charAt(next) == '\t')) next++;
        boolean splitExisting = plan.pair && start == end && next < source.length()
                && source.charAt(next) == '}' && closing == next && closeMatchesCurrent;
        boolean pair = plan.pair && start == end && !closeMatchesCurrent
                && (next == source.length() || source.charAt(next) == '\n' || source.charAt(next) == '\r');
        if (splitExisting) {
            String insert = "\n" + plan.indentation + "\n" + removeOneIndent(plan.indentation, plan.unit);
            int cursor = start + 1 + plan.indentation.length();
            replaceRange(start, next, insert, cursor, cursor);
        } else if (pair) {
            String insert = "\n" + plan.indentation + "\n" + removeOneIndent(plan.indentation, plan.unit) + "}";
            int cursor = start + 1 + plan.indentation.length();
            replaceRange(start, end, insert, cursor, cursor);
        } else {
            replaceRange(start, end, "\n" + plan.indentation, start + 1 + plan.indentation.length(),
                    start + 1 + plan.indentation.length());
        }
    }

    void insertClosingBrace() {
        int a = getSelectionStart(), b = getSelectionEnd();
        if (a < 0 || b < 0 || a != b) {
            insert("}");
            return;
        }
        int offset = a;
        String source = getText().toString();
        if (!CodeIndent.isCodeAt(source, offset)) {
            insert("}");
            return;
        }
        if (offset < source.length() && source.charAt(offset) == '}'
                && CodeIndent.hasOpenBlock(source, offset)) {
            setSelection(offset + 1);
            return;
        }
        if (consumePairedClosing(source, offset, '}')) return;
        if (!CodeIndent.currentLineIsWhitespace(source, offset)) {
            insert("}");
            return;
        }
        String current = CodeIndent.currentIndent(source, offset);
        String unit = CodeIndent.indentUnit(source);
        String reduced = CodeIndent.closingIndent(source, offset, current, unit);
        if (reduced.equals(current)) {
            insert("}");
            return;
        }
        int lineStart = offset - current.length();
        replaceRange(lineStart, offset, reduced + "}", lineStart + reduced.length() + 1, lineStart + reduced.length() + 1);
    }

    private boolean consumePairedClosing(String source, int offset, char closing) {
        int close = CodeIndent.matchingBlockClose(source, offset);
        int open = CodeIndent.blockOpenAt(source, offset);
        if (close < 0 || open < 0 || source.charAt(close) != closing) return false;
        String openIndent = CodeIndent.currentIndent(source, open);
        String closeIndent = CodeIndent.currentIndent(source, close);
        if (!openIndent.equals(closeIndent)) return false;
        if (CodeIndent.blockDepth(source, offset) > 1 && openIndent.isEmpty()) return false;
        if (!CodeIndent.currentLineIsWhitespace(source, offset)) return false;
        int lineStart = offset;
        while (lineStart > 0 && source.charAt(lineStart - 1) != '\n') lineStart--;
        int lineEnd = offset;
        while (lineEnd < source.length() && source.charAt(lineEnd) != '\n'
                && source.charAt(lineEnd) != '\r') lineEnd++;
        if (lineEnd >= source.length()) return false;
        int closeLineStart = lineEnd + 1;
        if (source.charAt(lineEnd) == '\r' && closeLineStart < source.length()
                && source.charAt(closeLineStart) == '\n') closeLineStart++;
        if (closeLineStart > close) return false;
        for (int i = closeLineStart; i < close; i++) {
            if (source.charAt(i) != ' ' && source.charAt(i) != '\t') return false;
        }
        int cursor = lineStart + closeIndent.length() + 1;
        replaceRange(lineStart, close, closeIndent, cursor, cursor);
        return true;
    }

    @Override public boolean onKeyDown(int key, KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN && !event.isAltPressed()
                && (event.isCtrlPressed() || event.isMetaPressed())) {
            if (key == KeyEvent.KEYCODE_Z) {
                if (event.isShiftPressed()) redoEdit(); else undoEdit();
                return true;
            }
            if (key == KeyEvent.KEYCODE_Y) {
                redoEdit();
                return true;
            }
        }
        if (diff != null) return super.onKeyDown(key, event);
        if (event.hasNoModifiers()) {
            if (key == KeyEvent.KEYCODE_TAB) { insertTab(); return true; }
            if (key == KeyEvent.KEYCODE_ENTER || key == KeyEvent.KEYCODE_NUMPAD_ENTER) {
                insertIndentedNewline();
                return true;
            }
        }
        if (event.getAction() == KeyEvent.ACTION_DOWN && event.getUnicodeChar() == '}'
                && !event.isCtrlPressed() && !event.isAltPressed()) {
            insertClosingBrace();
            return true;
        }
        return super.onKeyDown(key, event);
    }

    @Override public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
        if (diff != null) return null;
        InputConnection base = super.onCreateInputConnection(outAttrs);
        if (base == null) return null;
        return new InputConnectionWrapper(base, false) {
            @Override public boolean setComposingText(CharSequence text, int newCursorPosition) {
                beginCompositionHistory();
                return super.setComposingText(text, newCursorPosition);
            }

            @Override public boolean commitText(CharSequence text, int newCursorPosition) {
                if (text != null && text.length() == 1) {
                    char c = text.charAt(0);
                    if (c == '\n' || c == '\r') {
                        insertIndentedNewline();
                        finishCompositionHistory();
                        return true;
                    }
                    if (c == '\t') {
                        insertTab();
                        finishCompositionHistory();
                        return true;
                    }
                    if (c == '}') {
                        insertClosingBrace();
                        finishCompositionHistory();
                        return true;
                    }
                }
                boolean result = super.commitText(text, newCursorPosition);
                finishCompositionHistory();
                return result;
            }

            @Override public boolean finishComposingText() {
                boolean result = super.finishComposingText();
                finishCompositionHistory();
                return result;
            }
        };
    }

    private void beginCompositionHistory() {
        if (composing || applying || loading) return;
        composing = true;
        compositionBefore = getText().toString();
        compositionBeforeStart = getSelectionStart();
        compositionBeforeEnd = getSelectionEnd();
        pendingEdit = null;
        overrideStart = overrideEnd = -1;
    }

    private void finishCompositionHistory() {
        if (!composing) return;
        composing = false;
        String before = compositionBefore == null ? "" : compositionBefore;
        int beforeStart = compositionBeforeStart < 0 ? before.length() : compositionBeforeStart;
        int beforeEnd = compositionBeforeEnd < 0 ? beforeStart : compositionBeforeEnd;
        compositionBefore = null;
        pendingEdit = null;
        overrideStart = overrideEnd = -1;
        String after = getText().toString();
        if (before.equals(after)) return;
        pushUndo(new EditRecord(before, clampIndex(beforeStart, before.length()),
                clampIndex(beforeEnd, before.length()), after, getSelectionStart(), getSelectionEnd()));
    }

    private static int clampIndex(int value, int length) {
        return Math.max(0, Math.min(length, value < 0 ? length : value));
    }

    private void applyRecord(String text, int start, int end) {
        applying = true;
        try {
            setText(text);
            setSelection(clampSelection(start), clampSelection(end));
        } finally {
            applying = false;
        }
    }

    private void pushUndo(EditRecord record) {
        long recordChars = recordChars(record);
        clearRedo();
        if (recordChars > MAX_HISTORY_CHARS) {
            undo.clear();
            undo.addLast(record);
            historyChars = recordChars;
            notifyHistoryChanged();
            return;
        }
        while (!undo.isEmpty() && (undo.size() >= MAX_HISTORY
                || historyChars + recordChars > MAX_HISTORY_CHARS)) {
            historyChars -= recordChars(undo.removeFirst());
        }
        undo.addLast(record);
        historyChars += recordChars;
        notifyHistoryChanged();
    }

    private void clearRedo() {
        while (!redo.isEmpty()) historyChars -= recordChars(redo.removeFirst());
        if (historyChars < 0) historyChars = 0;
    }

    private static long recordChars(EditRecord record) {
        return (long) record.before.length() + record.after.length();
    }

    private int clampSelection(int value) { return Math.max(0, Math.min(length(), value < 0 ? length() : value)); }

    private void notifyHistoryChanged() {
        if (historyListener != null) historyListener.run();
    }

    private static String removeOneIndent(String value, String unit) {
        return CodeIndent.removeOneIndent(value, unit);
    }

    @Override protected void onDraw(Canvas canvas) {
        Layout layout = getLayout();
        if (layout != null && colors != null && layout.getLineCount() > 0) {
            int x = getScrollX(), y = getScrollY(), padding = getTotalPaddingTop();
            int first = layout.getLineForVertical(y - padding);
            int last = layout.getLineForVertical(y + getHeight() - padding);
            int caret = getSelectionEnd();
            int current = caret < 0 ? -1 : layout.getLineForOffset(caret);
            int saved = canvas.save();
            canvas.clipRect(x, y + getExtendedPaddingTop(), x + getWidth(),
                    y + getHeight() - getExtendedPaddingBottom());
            for (int row = first; row <= last; row++) {
                AgentDiff.Row diffLine = diffRow(row);
                if (diffLine != null && diffLine.kind != AgentDiff.SAME) {
                    paint.setColor(diffBackground(diffLine.kind));
                    canvas.drawRect(x, layout.getLineTop(row) + padding, x + getWidth(),
                            layout.getLineBottom(row) + padding, paint);
                    continue;
                }
                if (diff != null) continue;
                CompilerDiagnostic.Severity severity = marks == null ? null : marks.at(row + 1);
                if (severity == null && row != current) continue;
                paint.setColor(severity == CompilerDiagnostic.Severity.ERROR ? colors.errorLine
                        : severity == CompilerDiagnostic.Severity.WARNING ? colors.warningLine : colors.currentLine);
                int top = layout.getLineTop(row) + padding;
                int bottom = layout.getLineBottom(row) + padding;
                canvas.drawRect(x, top, x + getWidth(), bottom, paint);
                if (severity != null) {
                    paint.setColor(severity == CompilerDiagnostic.Severity.ERROR ? colors.error : colors.warning);
                    canvas.drawRect(x, top, x + colors.dp(this, 2), bottom, paint);
                }
            }
            canvas.restoreToCount(saved);
        }
        super.onDraw(canvas);
    }
}
