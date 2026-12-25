package com.dayu.crunner;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Rect;
import android.view.ActionMode;
import android.view.Gravity;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.PointerIcon;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.function.BiConsumer;

final class SelectionActions {
    private static final int GROUP = 0x465941;
    private static final String[] ACTIONS = {"解释一下", "这样对吗", "换思路", "变简单", "变复杂", "追问"};
    private SelectionActions() {}

    static void bind(TextView text, WorkspaceTheme theme, BiConsumer<String, String> action) {
        text.setCustomSelectionActionModeCallback(new ActionMode.Callback2() {
            @Override public boolean onCreateActionMode(ActionMode mode, Menu menu) {
                if (menu.findItem(GROUP) == null) {
                    android.view.SubMenu ai = menu.addSubMenu(GROUP, GROUP, 90, "AI 旁聊");
                    for (int i = 0; i < ACTIONS.length; i++) ai.add(GROUP, GROUP + i + 1, i, ACTIONS[i]);
                }
                return true;
            }
            @Override public boolean onPrepareActionMode(ActionMode mode, Menu menu) { return false; }
            @Override public boolean onActionItemClicked(ActionMode mode, MenuItem item) {
                int index = item.getItemId() - GROUP - 1;
                if (item.getGroupId() != GROUP || index < 0 || index >= ACTIONS.length) return false;
                String selected = selection(text);
                if (!selected.isEmpty()) {
                    mode.finish();
                    action.accept(ACTIONS[index], selected);
                }
                return true;
            }
            @Override public void onDestroyActionMode(ActionMode mode) {}
        });
        final float[] pointer = {-1, -1};
        text.setOnGenericMotionListener((v, event) -> {
            if (event.getActionMasked() == MotionEvent.ACTION_BUTTON_PRESS) {
                pointer[0] = event.getRawX();
                pointer[1] = event.getRawY();
                // A plain right click must not select a random word or expose AI rewrite actions.
                if ((event.getButtonState() & MotionEvent.BUTTON_SECONDARY) != 0 && selection(text).isEmpty()) return true;
            }
            return false;
        });
        text.setOnContextClickListener(v -> {
            String selected = selection(text);
            if (selected.isEmpty()) return true;
            Context context = text.getContext();
            LinearLayout rows = new LinearLayout(context);
            rows.setOrientation(LinearLayout.VERTICAL);
            rows.setPadding(dp(text, 8), dp(text, 8), dp(text, 8), dp(text, 8));
            rows.setBackground(theme.surface(rows, theme.floating, theme.hairline, 16));
            ScrollView scroll = new ScrollView(context);
            scroll.addView(rows);
            PopupWindow popup = new PopupWindow(scroll, dp(text, 224), -2, true);
            popup.setBackgroundDrawable(theme.surface(scroll, theme.floating, theme.hairline, 16));
            popup.setElevation(dp(text, 8));
            popup.setOutsideTouchable(true);
            add(rows, theme, "复制", () -> {
                ClipboardManager clipboard = context.getSystemService(ClipboardManager.class);
                if (clipboard != null) clipboard.setPrimaryClip(ClipData.newPlainText("", selected));
                popup.dismiss();
            });
            if (text instanceof EditText) add(rows, theme, "粘贴", () -> {
                text.onTextContextMenuItem(android.R.id.paste);
                popup.dismiss();
            });
            for (String name : ACTIONS) add(rows, theme, name, () -> {
                popup.dismiss();
                action.accept(name, selected);
            });
            Rect frame = new Rect();
            text.getWindowVisibleDisplayFrame(frame);
            int[] at = new int[2];
            text.getLocationOnScreen(at);
            int x = Math.round(pointer[0] < 0 ? at[0] + dp(text, 24) : pointer[0]);
            int y = Math.round(pointer[1] < 0 ? at[1] + dp(text, 24) : pointer[1]);
            int height = Math.min(dp(text, 48 * rows.getChildCount() + 16), frame.height() - dp(text, 16));
            popup.setHeight(height);
            popup.showAtLocation(text, Gravity.TOP | Gravity.LEFT,
                    Math.max(frame.left, Math.min(x, frame.right - dp(text, 224))),
                    Math.max(frame.top, Math.min(y, frame.bottom - height)));
            return true;
        });
    }

    private static String selection(TextView text) {
        int a = text.getSelectionStart(), b = text.getSelectionEnd();
        if (a < 0 || b < 0 || a == b) return "";
        return text.getText().subSequence(Math.min(a, b), Math.max(a, b)).toString();
    }

    private static void add(LinearLayout rows, WorkspaceTheme theme, String title, Runnable action) {
        Button button = new Button(rows.getContext());
        button.setText(title);
        button.setTextSize(14);
        button.setAllCaps(false);
        button.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        button.setPadding(dp(rows, 16), 0, dp(rows, 16), 0);
        button.setTextColor(theme.text);
        button.setPointerIcon(PointerIcon.getSystemIcon(button.getContext(), PointerIcon.TYPE_HAND));
        button.setStateListAnimator(null);
        button.setBackground(theme.interactive(button, android.graphics.Color.TRANSPARENT, 0, 8));
        button.setOnClickListener(v -> action.run());
        rows.addView(button, new LinearLayout.LayoutParams(-1, dp(rows, 48)));
    }

    private static int dp(View view, int value) {
        return Math.round(value * view.getResources().getDisplayMetrics().density);
    }
}
