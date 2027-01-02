package com.dayu.crunner;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class ConsoleColors {
    private static final char ESC = '\033';
    private static final Pattern COMMAND = Pattern.compile("\033\\]FYCLR;(-|[0-9A-F]{2})\007");
    private static final int[] PALETTE = {
            0xff000000, 0xff000080, 0xff008000, 0xff008080,
            0xff800000, 0xff800080, 0xff808000, 0xffc0c0c0,
            0xff808080, 0xff0000ff, 0xff00ff00, 0xff00ffff,
            0xffff0000, 0xffff00ff, 0xffffff00, 0xffffffff
    };

    private int attribute = -1;
    private String pending = "";
    private int clearedPrefix;

    int attribute() { return attribute; }

    int foreground(int themeColor) {
        return attribute < 0 ? themeColor : PALETTE[attribute & 15];
    }

    int background(int themeColor) {
        return attribute < 0 ? themeColor : PALETTE[attribute >> 4];
    }

    String read(String chunk) {
        String input = pending.isEmpty() ? chunk : pending + chunk;
        int escape = input.indexOf(ESC);
        if (escape < 0) return input;

        StringBuilder text = new StringBuilder(input.length());
        Matcher command = COMMAND.matcher(input);
        int from = clearedPrefix;
        pending = "";
        clearedPrefix = 0;
        while (escape >= 0) {
            command.region(escape, input.length());
            if (command.lookingAt()) {
                if (from < escape) text.append(input, from, escape);
                String code = command.group(1);
                attribute = code.equals("-") ? -1 : Integer.parseInt(code, 16);
                from = command.end();
            } else if (command.hitEnd()) {
                if (from < escape) text.append(input, from, escape);
                pending = input.substring(escape);
                clearedPrefix = Math.max(0, from - escape);
                return text.toString();
            }
            escape = input.indexOf(ESC, escape + 1);
        }
        return text.append(input, from, input.length()).toString();
    }

    String finish() {
        String remaining = pending.substring(clearedPrefix);
        pending = "";
        clearedPrefix = 0;
        return remaining;
    }

    void clear() {
        attribute = -1;
        clearedPrefix = pending.length();
    }

    void reset() {
        attribute = -1;
        pending = "";
        clearedPrefix = 0;
    }
}
