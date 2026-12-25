package com.dayu.crunner;

import android.content.res.ColorStateList;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.View;

final class WorkspaceTheme {
    final boolean light;
    final int chrome, editor, gutter, panel, control, line, text, muted, accent, onAccent;
    final int selection, currentLine, error, errorLine, warning, warningLine;
    final int floating, floatingBar, codeSurface, bubble, hairline, tabs;
    final int accentSoft, onAccentSoft, activeLineNumber, runAccent, onRun;
    final int syntaxComment, syntaxString, syntaxCharacter, syntaxEscape, syntaxFormat;
    final int syntaxDirective, syntaxHeader, syntaxType, syntaxControl, syntaxKeyword;
    final int syntaxFunction, syntaxConstant, syntaxNumber;

    WorkspaceTheme(boolean light) {
        this.light = light;
        chrome = light ? 0xfff4f2eb : 0xff252522;
        editor = light ? 0xfffffefb : 0xff1f1f1d;
        gutter = light ? 0xfffaf9f5 : 0xff21211f;
        panel = light ? 0xfff8f7f2 : 0xff242421;
        control = light ? 0xfffffefa : 0xff32322e;
        hairline = light ? 0xffdcd9cf : 0xff44443e;
        line = light ? 0xff847d71 : 0xff918d82;
        text = light ? 0xff25231f : 0xfff5f2eb;
        muted = light ? 0xff605c54 : 0xffbdb8ac;
        accent = light ? 0xff983d22 : 0xffef9b77;
        onAccent = light ? 0xffffffff : 0xff31180f;
        runAccent = light ? 0xffad482b : 0xffe68b69;
        onRun = light ? 0xffffffff : 0xff29150f;
        tabs = light ? 0xffece9e1 : 0xff30302b;
        floating = light ? 0xfffffefa : 0xff2b2b28;
        floatingBar = light ? 0xfff6f4ee : 0xff30302d;
        codeSurface = light ? 0xfff8f6f0 : 0xff22221f;
        bubble = light ? 0xffedeae2 : 0xff3b3a35;
        accentSoft = light ? 0xfff5e3d8 : 0xff493329;
        onAccentSoft = light ? 0xff83391e : 0xffffb28c;
        activeLineNumber = light ? 0xff904326 : 0xffffaf89;
        selection = light ? 0xffeedccf : 0xff503a30;
        currentLine = light ? 0xfff7f1e8 : 0xff312c27;
        error = light ? 0xffa82239 : 0xffff9c9c;
        errorLine = light ? 0xfffbe8e7 : 0xff412525;
        warning = light ? 0xff764807 : 0xffffd18c;
        warningLine = light ? 0xfffaf0dd : 0xff393022;
        syntaxComment = light ? 0xff535d49 : 0xffb4c4a3;
        syntaxString = light ? 0xff8a381c : 0xffffbb96;
        syntaxCharacter = light ? 0xff804620 : 0xfff2c99d;
        syntaxEscape = light ? 0xff813871 : 0xffedb4df;
        syntaxFormat = light ? 0xff92224a : 0xffffaac1;
        syntaxDirective = light ? 0xff5b4780 : 0xffd6bcf7;
        syntaxHeader = light ? 0xff1c5f43 : 0xffa7daba;
        syntaxType = light ? 0xff155f60 : 0xff92d8cb;
        syntaxControl = light ? 0xff702f70 : 0xffe8b6e4;
        syntaxKeyword = light ? 0xff454e82 : 0xffc5c6f3;
        syntaxFunction = light ? 0xff21518a : 0xffa1ccf4;
        syntaxConstant = light ? 0xff82334c : 0xfff7b7c7;
        syntaxNumber = light ? 0xff705108 : 0xffefd18a;
    }

    int dp(View view, int value) {
        return Math.round(value * view.getResources().getDisplayMetrics().density);
    }

    GradientDrawable surface(View view, int color, int border, int radius) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(color);
        background.setCornerRadius(dp(view, radius));
        if (border != 0) background.setStroke(Math.max(1, dp(view, 1)), border);
        return background;
    }

    RippleDrawable interactive(View view, int fill, int border) {
        return interactive(view, fill, border, 12);
    }

    RippleDrawable interactive(View view, int fill, int border, int radius) {
        boolean solid = fill == accent || fill == runAccent;
        int ink = fill == runAccent ? onRun : solid ? onAccent : accent;
        int hover = solid ? fill : accentSoft;
        android.graphics.drawable.StateListDrawable states = new android.graphics.drawable.StateListDrawable();
        states.addState(new int[]{-android.R.attr.state_enabled}, surface(view, fill, border, radius));
        states.addState(new int[]{android.R.attr.state_pressed}, surface(view, hover, ink, radius));
        GradientDrawable focus = surface(view, fill, 0, radius);
        focus.setStroke(dp(view, 2), ink);
        states.addState(new int[]{android.R.attr.state_focused}, focus);
        states.addState(new int[]{android.R.attr.state_hovered}, surface(view, hover, solid ? ink : line, radius));
        states.addState(new int[]{}, surface(view, fill, border, radius));
        view.setDefaultFocusHighlightEnabled(false);
        return new RippleDrawable(ColorStateList.valueOf((ink & 0xffffff) | 0x23000000), states,
                surface(view, 0xffffffff, 0, radius));
    }

    void styleAction(View view, boolean primary) {
        view.setBackground(interactive(view, primary ? accent : control, primary ? 0 : line));
    }
}
