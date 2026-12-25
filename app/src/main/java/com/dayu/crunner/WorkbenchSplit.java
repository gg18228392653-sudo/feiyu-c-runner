package com.dayu.crunner;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.PointerIcon;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;

final class WorkbenchSplit extends ViewGroup {
    interface Changed { void save(float fraction); }

    private final Divider divider;
    private final Changed changed;
    private float fraction;

    WorkbenchSplit(Context context, WorkspaceTheme theme, float fraction, Changed changed, String label) {
        super(context);
        this.fraction = Math.max(.12f, Math.min(.88f, fraction));
        this.changed = changed;
        divider = new Divider(context, theme);
        divider.setContentDescription(label);
        divider.setTooltipText(label);
    }

    void mount(View editor, View output) {
        addView(editor);
        addView(output);
        addView(divider);
    }

    private int dp(float value) { return Math.round(value * getResources().getDisplayMetrics().density); }

    private int topHeight(int usable) {
        int minTop = Math.min(dp(64), usable * 4 / 10);
        int minBottom = Math.min(dp(106), usable * 5 / 10);
        return Math.max(minTop, Math.min(usable - minBottom, Math.round(fraction * usable)));
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getSize(widthSpec), height = MeasureSpec.getSize(heightSpec);
        android.view.WindowInsets insets = getRootWindowInsets();
        boolean keyboard = android.os.Build.VERSION.SDK_INT >= 30 && insets != null
                && insets.isVisible(android.view.WindowInsets.Type.ime());
        if (keyboard && height < dp(220) && getChildAt(0).hasFocus()) {
            getChildAt(0).measure(exact(width), exact(height));
            divider.measure(exact(width), exact(0));
            getChildAt(1).measure(exact(width), exact(0));
            setMeasuredDimension(width, height);
            return;
        }
        int usable = height;
        int top = topHeight(usable);
        getChildAt(0).measure(exact(width), exact(top));
        getChildAt(1).measure(exact(width), exact(usable - top));
        divider.measure(exact(width), exact(Math.min(dp(48), Math.max(0, usable - top))));
        setMeasuredDimension(width, height);
    }

    private static int exact(int size) { return MeasureSpec.makeMeasureSpec(size, MeasureSpec.EXACTLY); }

    @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
        View editor = getChildAt(0);
        View output = getChildAt(1);
        int outputTop = editor.getMeasuredHeight();
        editor.layout(0, 0, getWidth(), outputTop);
        output.layout(0, outputTop, getWidth(), outputTop + output.getMeasuredHeight());
        divider.layout(0, outputTop, getWidth(), outputTop + divider.getMeasuredHeight());
    }

    private void moveTo(int y, boolean persist) {
        int usable = Math.max(1, getHeight());
        fraction = Math.max(.12f, Math.min(.88f, (float) y / usable));
        requestLayout();
        if (persist) changed.save(fraction);
    }

    private final class Divider extends View {
        private final WorkspaceTheme theme;
        private final Paint brush = new Paint(Paint.ANTI_ALIAS_FLAG);
        private float startY;
        private int startTop;

        Divider(Context context, WorkspaceTheme theme) {
            super(context);
            this.theme = theme;
            setFocusable(true);
            setClickable(true);
            setPointerIcon(PointerIcon.getSystemIcon(context, PointerIcon.TYPE_VERTICAL_DOUBLE_ARROW));
        }

        @Override protected void onDraw(Canvas canvas) {
            int mid = getHeight() / 2 - dp(5);
            boolean engaged = isPressed() || isFocused() || isHovered();
            brush.setColor(theme.hairline);
            canvas.drawRect(0, 0, getWidth(), Math.max(1, dp(1)), brush);
            brush.setColor(engaged ? theme.accent : theme.line);
            float half = getWidth() / 2f;
            float radius = Math.max(1, dp(1));
            canvas.drawRoundRect(half - dp(14), mid - radius, half + dp(14), mid + radius,
                    radius, radius, brush);
            if (isFocused()) {
                brush.setColor(theme.accent);
                canvas.drawRect(0, 0, getWidth(), Math.max(1, dp(1)), brush);
            }
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            if (e.getActionMasked() == MotionEvent.ACTION_DOWN
                    && Math.abs(e.getX() - getWidth() / 2f) > dp(48)) return false;
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    startY = e.getRawY();
                    startTop = getTop();
                    getParent().requestDisallowInterceptTouchEvent(true);
                    setPressed(true);
                    invalidate();
                    return true;
                case MotionEvent.ACTION_MOVE:
                    moveTo(startTop + Math.round(e.getRawY() - startY), false);
                    return true;
                case MotionEvent.ACTION_UP:
                    if (Math.abs(e.getRawY() - startY) >= dp(2)) {
                        moveTo(startTop + Math.round(e.getRawY() - startY), true);
                    } else performClick();
                    setPressed(false);
                    invalidate();
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    moveTo(startTop, false);
                    setPressed(false);
                    invalidate();
                    return true;
                default: return super.onTouchEvent(e);
            }
        }

        @Override public boolean performClick() { super.performClick(); return true; }
        @Override protected void drawableStateChanged() { super.drawableStateChanged(); invalidate(); }

        @Override public boolean onKeyDown(int code, KeyEvent event) {
            if (code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN) {
                moveTo(getTop() + (code == KeyEvent.KEYCODE_DPAD_UP ? -dp(24) : dp(24)), true);
                return true;
            }
            return super.onKeyDown(code, event);
        }

        @Override public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
            super.onInitializeAccessibilityNodeInfo(info);
            info.setScrollable(true);
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD);
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD);
        }

        @Override public boolean performAccessibilityAction(int action, Bundle args) {
            if (action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD || action == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) {
                moveTo(getTop() + (action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD ? dp(24) : -dp(24)), true);
                return true;
            }
            return super.performAccessibilityAction(action, args);
        }
    }
}
