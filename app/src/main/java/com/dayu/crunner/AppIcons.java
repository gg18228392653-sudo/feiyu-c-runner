package com.dayu.crunner;

import android.content.Context;
import android.graphics.drawable.Drawable;

public final class AppIcons {
    private AppIcons() {}

    public static Drawable of(Context context, String name, int color, int size) {
        if (context == null) throw new IllegalArgumentException("context");
        int id = drawableId(name);
        if (id == 0) throw new IllegalArgumentException("Unknown icon: " + name);
        Drawable drawable = context.getDrawable(id).mutate();
        drawable.setTint(color);
        drawable.setBounds(0, 0, Math.max(1, size), Math.max(1, size));
        return drawable;
    }

    private static int drawableId(String value) {
        if (value == null) return 0;
        String name = value.trim().toUpperCase(java.util.Locale.ROOT);
        if (name.equals("API")) return R.drawable.ic_settings;
        if (name.equals("ADD")) return R.drawable.ic_add;
        if (name.equals("AGENT")) return R.drawable.ic_agent;
        if (name.equals("BACK")) return R.drawable.ic_back;
        if (name.equals("BOOK")) return R.drawable.ic_book;
        if (name.equals("BRANCH")) return R.drawable.ic_branch;
        if (name.equals("CLEAR")) return R.drawable.ic_clear;
        if (name.equals("CLOSE")) return R.drawable.ic_close;
        if (name.equals("CODE")) return R.drawable.ic_code;
        if (name.equals("COPY")) return R.drawable.ic_copy;
        if (name.equals("DOWN")) return R.drawable.ic_down;
        if (name.equals("FILE")) return R.drawable.ic_file;
        if (name.equals("FOLDER")) return R.drawable.ic_folder;
        if (name.equals("HISTORY")) return R.drawable.ic_history;
        if (name.equals("INSERT")) return R.drawable.ic_insert;
        if (name.equals("MENU")) return R.drawable.ic_menu;
        if (name.equals("MONITOR")) return R.drawable.ic_monitor;
        if (name.equals("MOON")) return R.drawable.ic_moon;
        if (name.equals("MORE")) return R.drawable.ic_more;
        if (name.equals("PLAY")) return R.drawable.ic_play;
        if (name.equals("PROMPT")) return R.drawable.ic_prompt;
        if (name.equals("REFRESH") || name.equals("REGENERATE")) return R.drawable.ic_refresh;
        if (name.equals("REDO")) return R.drawable.ic_redo;
        if (name.equals("SEND")) return R.drawable.ic_send;
        if (name.equals("SETTINGS")) return R.drawable.ic_settings;
        if (name.equals("STOP")) return R.drawable.ic_stop;
        if (name.equals("SUN")) return R.drawable.ic_sun;
        if (name.equals("THINKING")) return R.drawable.ic_thinking;
        if (name.equals("UNDO")) return R.drawable.ic_undo;
        if (name.equals("UP")) return R.drawable.ic_up;
        return 0;
    }
}
