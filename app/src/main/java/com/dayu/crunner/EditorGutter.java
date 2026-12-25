package com.dayu.crunner;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.text.Layout;
import android.view.View;
import android.widget.EditText;

final class EditorGutter extends View {
    interface Marks {
        CompilerDiagnostic.Severity at(int oneBasedLine);
    }

    private final EditText editor;
    private final Marks marks;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float density;
    private int foreground;
    private int selected;
    private int currentBackground;
    private int divider;
    private int error;
    private int warning;

    EditorGutter(Context context, EditText editor, Marks marks) {
        super(context);
        this.editor = editor;
        this.marks = marks;
        density = getResources().getDisplayMetrics().density;
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        setFocusable(false);
        paint.setTypeface(Typeface.MONOSPACE);
    }

    void colors(int background, int foreground, int selected, int currentBackground,
                int divider, int error, int warning) {
        setBackgroundColor(background);
        this.foreground = foreground;
        this.selected = selected;
        this.currentBackground = currentBackground;
        this.divider = divider;
        this.error = error;
        this.warning = warning;
        invalidate();
    }

    int preferredWidth() {
        paint.setTextSize(editor.getTextSize() * .85f);
        int lines = Math.max(1, editor.getLineCount());
        int digits = Math.max(3, String.valueOf(lines).length());
        return (int) Math.ceil(paint.measureText("0") * digits + 24 * density);
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        Layout layout = editor.getLayout();
        if (layout != null && layout.getLineCount() > 0) {
            int offsetY = editor.getTotalPaddingTop() - editor.getScrollY();
            int start = layout.getLineForVertical(-offsetY);
            int stop = layout.getLineForVertical(getHeight() - offsetY);
            int caret = editor.getSelectionEnd();
            int current = caret < 0 ? -1 : layout.getLineForOffset(caret);
            float textX = getWidth() - 10 * density;
            paint.setTextAlign(Paint.Align.RIGHT);
            paint.setTextSize(editor.getTextSize() * .85f);
            for (int row = start; row <= stop; row++) {
                int top = offsetY + layout.getLineTop(row);
                int bottom = offsetY + layout.getLineBottom(row);
                AgentDiff.Row diff = editor instanceof SourceEditor ? ((SourceEditor) editor).diffRow(row) : null;
                if (diff != null) {
                    if (diff.kind != AgentDiff.SAME) {
                        paint.setColor(((SourceEditor) editor).diffBackground(diff.kind));
                        canvas.drawRect(0, top, getWidth(), bottom, paint);
                        paint.setColor(((SourceEditor) editor).diffForeground(diff.kind));
                        paint.setTextAlign(Paint.Align.LEFT);
                        canvas.drawText(diff.kind == AgentDiff.DELETED ? "−" : "+", 4 * density,
                                offsetY + layout.getLineBaseline(row), paint);
                        paint.setTextAlign(Paint.Align.RIGHT);
                    } else paint.setColor(foreground);
                    canvas.drawText(String.valueOf(diff.kind == AgentDiff.DELETED ? diff.oldLine : diff.newLine),
                            textX, offsetY + layout.getLineBaseline(row), paint);
                    continue;
                }
                if (row == current) {
                    paint.setColor(currentBackground);
                    canvas.drawRect(0, top, getWidth(), bottom, paint);
                    paint.setColor(selected);
                    canvas.drawRect(0, top + density, 2 * density, bottom - density, paint);
                }
                int line = row + 1;
                CompilerDiagnostic.Severity mark = marks.at(line);
                if (mark != null) {
                    paint.setColor(mark == CompilerDiagnostic.Severity.ERROR ? error : warning);
                    paint.setTextAlign(Paint.Align.CENTER);
                    canvas.drawText("!", 8 * density, offsetY + layout.getLineBaseline(row), paint);
                    paint.setTextAlign(Paint.Align.RIGHT);
                } else {
                    paint.setColor(row == current ? selected : foreground);
                }
                canvas.drawText(String.valueOf(line), textX, offsetY + layout.getLineBaseline(row), paint);
            }
        }
        paint.setColor(divider);
        canvas.drawRect(getWidth() - Math.max(1, density), 0, getWidth(), getHeight(), paint);
    }
}
