package com.dayu.crunner;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.text.LineBreakConfig;
import android.os.Build;
import android.text.Layout;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.BackgroundColorSpan;
import android.text.style.TypefaceSpan;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.PointerIcon;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class AiReplyView extends LinearLayout {
    interface Actions {
        void onCopy(String code);
        void onInsert(String code);
        void onRegenerate();
        default void onBranchFromReply() {}
        void onBranch(String action, String selection);
    }

    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final int ACTION_DP = 48;

    private static final Pattern INLINE_CODE = Pattern.compile("(?<![\\\\`])`([^`\r\n]++)`(?!`)");

    private final WorkspaceTheme theme;
    private final boolean chinese;
    private final List<PartView> sections = new ArrayList<>();
    private List<AiReplyText.Part> parts = Collections.emptyList();
    private String lastReply;
    private boolean lastFinished;
    private Actions actions;
    private String primaryCode;
    private boolean regenEnabled;
    private PartView primarySection;
    private LinearLayout replyActions;
    private ActionButton regenerate, branch;

    AiReplyView(Context context, WorkspaceTheme theme) {
        super(context);
        this.theme = theme;
        chinese = "zh".equals(getResources().getConfiguration().getLocales().get(0).getLanguage());
        setOrientation(VERTICAL);
        setPointerIcon(PointerIcon.getSystemIcon(getContext(), PointerIcon.TYPE_DEFAULT));
    }

    void bind(String reply, boolean hasFinished, boolean canRegenerate, Actions actions) {
        this.actions = actions;
        if (!reply.equals(lastReply) || hasFinished != lastFinished) {
            if (hasFinished && !lastFinished) {
                for (PartView section : sections) section.renderedFinished = false;
            }
            parts = AiReplyText.parse(reply, hasFinished);
            bindParts(hasFinished);
            lastReply = reply;
            lastFinished = hasFinished;
        }
        bindActions(hasFinished, canRegenerate);
        setVisibility(getChildCount() == 0 ? GONE : VISIBLE);
    }

    private void bindParts(boolean finished) {
        for (int i = 0; i < parts.size(); i++) {
            AiReplyText.Part part = parts.get(i);
            PartView existing = i < sections.size() ? sections.get(i) : null;
            if (existing == null || existing.isCode != part.isCode()) {
                PartView replacement = new PartView(part.isCode());
                if (existing == null) {
                    sections.add(replacement);
                    addView(replacement.root, i, new LayoutParams(MATCH, WRAP));
                } else {
                    int position = indexOfChild(existing.root);
                    removeViewAt(position);
                    sections.set(i, replacement);
                    addView(replacement.root, position, new LayoutParams(MATCH, WRAP));
                }
                existing = replacement;
            }
            existing.bind(part, i > 0, i + 1 < parts.size(), finished);
        }
        for (int i = sections.size() - 1; i >= parts.size(); i--) {
            removeView(sections.remove(i).root);
        }
    }

    private void bindActions(boolean finished, boolean canRegenerate) {
        int primary = -1;
        int usable = 0;
        boolean hasExplicit = false;
        if (finished && actions != null) {
            for (int i = 0; i < parts.size(); i++) {
                AiReplyText.Part part = parts.get(i);
                if (!part.canUseAsC() || part.text.trim().isEmpty()) continue;
                usable++;
                if (primary == -1 || (part.isC() && !hasExplicit)) {
                    primary = i;
                    hasExplicit = part.isC();
                }
            }
        }
        primaryCode = primary < 0 ? null : parts.get(primary).text;
        PartView section = primary < 0 ? null : sections.get(primary);
        if (primarySection != null && primarySection != section) primarySection.setPrimary(false, false);
        primarySection = section;
        if (section != null) section.setPrimary(true, usable > 1);

        regenEnabled = finished && canRegenerate && actions != null;
        boolean canBranch = finished && actions != null && !parts.isEmpty();
        if (primaryCode == null && !regenEnabled && !canBranch) {
            if (replyActions != null && replyActions.getParent() == this) removeView(replyActions);
            return;
        }
        if (regenerate == null) {
            regenerate = action(Icon.REGENERATE, label("重新生成回复", "Regenerate reply"), v -> {
                if (actions != null && regenEnabled) actions.onRegenerate();
            });
        }
        if (replyActions == null) {
            replyActions = new LinearLayout(getContext());
            replyActions.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
            replyActions.setOrientation(HORIZONTAL);
            branch = action(Icon.BRANCH, label("从此回复新建旁聊", "Branch from this reply"), v -> {
                if (actions != null && lastFinished) actions.onBranchFromReply();
            });
        }
        if (replyActions.getParent() == null) {
            LayoutParams rowSize = new LayoutParams(MATCH, dp(46));
            rowSize.gravity = Gravity.END;
            addView(replyActions, rowSize);
        }
        if (regenerate.getParent() != replyActions) {
            if (regenerate.getParent() instanceof ViewGroup) ((ViewGroup) regenerate.getParent()).removeView(regenerate);
            replyActions.addView(regenerate, actionSize());
        }
        if (branch.getParent() != replyActions) replyActions.addView(branch, actionSize());
        regenerate.setVisibility(canRegenerate ? VISIBLE : GONE);
        branch.setVisibility(canBranch ? VISIBLE : GONE);
        regenerate.setEnabled(regenEnabled);
        regenerate.setFocusable(regenEnabled);
        branch.setEnabled(canBranch);
        branch.setFocusable(canBranch);
    }

    private ActionButton action(Icon icon, String description, View.OnClickListener click) {
        ActionButton button = new ActionButton(icon, description);
        button.setOnClickListener(click);
        return button;
    }

    private LayoutParams actionSize() { return new LayoutParams(dp(ACTION_DP), dp(ACTION_DP)); }

    private String label(String zh, String en) { return chinese ? zh : en; }
    private int dp(int value) { return theme.dp(this, value); }

    private static String previewText(AiReplyText.Part part, boolean followsPart, boolean precedesPart) {
        String text = part.text;
        if (part.isCode()) {
            int end = text.length();
            if (text.endsWith("\r\n")) end -= 2;
            else if (text.endsWith("\r") || text.endsWith("\n")) end--;
            return text.substring(0, end);
        }
        int start = 0, end = text.length();
        if (followsPart) {
            for (int i = 0; i < end; i++) {
                char c = text.charAt(i);
                if (c == '\n' || c == '\r') start = i + 1;
                else if (c != ' ' && c != '\t') break;
            }
        }
        if (precedesPart) {
            for (int i = end - 1; i >= start; i--) {
                char c = text.charAt(i);
                if (c == '\n' || c == '\r') end = i;
                else if (c != ' ' && c != '\t') break;
            }
        }
        return text.substring(start, end);
    }

    private CharSequence inlineCode(String text) {
        text = readableText(text);
        if (text.indexOf('`') < 0) return text;
        Matcher match = INLINE_CODE.matcher(text);
        if (!match.find()) return text;
        SpannableStringBuilder styled = new SpannableStringBuilder();
        int previous = 0;
        do {
            styled.append(text, previous, match.start());
            int start = styled.length();
            styled.append(text, match.start(1), match.end(1));
            styled.setSpan(new TypefaceSpan("monospace"), start, styled.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            styled.setSpan(new BackgroundColorSpan(theme.codeSurface), start, styled.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            previous = match.end();
        } while (match.find());
        return styled.append(text, previous, text.length());
    }

    private static String readableText(String text) {
        if (text == null) return "";
        return text.replace("**", "").replace("__", "").replace("###", "").replace("##", "#");
    }

    private final class PartView {
        final boolean isCode;
        final View root;
        final TextView body;
        final TextView language;
        final LinearLayout header;
        final CodeScroll scroll;
        private ActionButton copy, insert;
        private String shownText;
        private String shownPreview;
        private String shownLanguage;
        private boolean hadPrecedingPart, hadFollowingPart;
        private boolean renderedFinished;

        PartView(boolean code) {
            isCode = code;
            body = new TextView(getContext());
            body.setTextColor(theme.text);
            body.setHighlightColor(theme.selection);
            body.setTextIsSelectable(true);
            body.setTextSize(code ? 14 : 15);
            body.setLineSpacing(dp(code ? 2 : 3), 1f);
            if (!code) {
                root = body;
                language = null;
                header = null;
                scroll = null;
                body.setBreakStrategy(Layout.BREAK_STRATEGY_BALANCED);
                if (Build.VERSION.SDK_INT >= 33) body.setLineBreakStyle(LineBreakConfig.LINE_BREAK_STYLE_STRICT);
                SelectionActions.bind(body, theme, (action, selection) -> {
                    if (actions != null) actions.onBranch(action, selection);
                });
                return;
            }
            LinearLayout card = new LinearLayout(getContext());
            card.setOrientation(VERTICAL);
            card.setBackground(theme.surface(card, theme.codeSurface, theme.hairline, 7));
            card.setPointerIcon(PointerIcon.getSystemIcon(getContext(), PointerIcon.TYPE_DEFAULT));
            card.setPadding(dp(1), dp(1), dp(1), dp(1));
            card.setClipToOutline(true);
            root = card;

            header = new LinearLayout(getContext());
            header.setOrientation(HORIZONTAL);
            header.setGravity(Gravity.CENTER_VERTICAL);
            header.setMinimumHeight(dp(ACTION_DP));
            header.setBackgroundColor(theme.floatingBar);
            card.addView(header, new LayoutParams(MATCH, WRAP));

            language = new TextView(getContext());
            language.setTextColor(theme.muted);
            language.setTextSize(12);
            language.setTypeface(Typeface.MONOSPACE);
            language.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            language.setPadding(dp(12), dp(4), dp(4), dp(4));
            language.setSingleLine(true);
            language.setEllipsize(android.text.TextUtils.TruncateAt.END);
            header.addView(language, new LayoutParams(0, WRAP, 1));

            View divider = new View(getContext());
            divider.setBackgroundColor(theme.hairline);
            card.addView(divider, new LayoutParams(MATCH, dp(1)));

            scroll = new CodeScroll();
             scroll.setFillViewport(true);
             scroll.setOverScrollMode(OVER_SCROLL_IF_CONTENT_SCROLLS);
             scroll.setHorizontalScrollBarEnabled(true);
             scroll.setScrollbarFadingEnabled(false);
             scroll.setScrollBarStyle(View.SCROLLBARS_INSIDE_INSET);
            scroll.setLayoutDirection(LAYOUT_DIRECTION_LTR);
            card.addView(scroll, new LayoutParams(MATCH, WRAP));

            body.setTypeface(Typeface.MONOSPACE);
            body.setTextDirection(TEXT_DIRECTION_LTR);
            body.setGravity(Gravity.TOP | Gravity.LEFT);
            body.setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE);
            body.setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE);
            body.setHorizontallyScrolling(true);
            body.setPadding(dp(12), dp(7), dp(12), dp(7));
            SelectionActions.bind(body, theme, (action, selection) -> {
                if (actions != null) actions.onBranch(action, selection);
            });
            scroll.addView(body, new FrameLayout.LayoutParams(WRAP, WRAP));
        }

        void setPrimary(boolean primary, boolean multiple) {
            if (!primary) {
                if (copy != null) {
                    copy.setVisibility(GONE);
                    insert.setVisibility(GONE);
                }
                return;
            }
            String copyLabel = multiple ? label("复制主代码块", "Copy primary code block") : label("复制代码", "Copy code");
            String insertLabel = multiple ? label("插入主代码块", "Insert primary code block") : label("插入代码", "Insert code");
            if (copy == null) {
                copy = action(Icon.COPY, copyLabel, v -> {
                    if (actions != null && primarySection == this && primaryCode != null) actions.onCopy(primaryCode);
                });
                insert = action(Icon.INSERT, insertLabel, v -> {
                    if (actions != null && primarySection == this && primaryCode != null) actions.onInsert(primaryCode);
                });
                header.addView(copy, actionSize());
                header.addView(insert, actionSize());
            } else {
                copy.setLabel(copyLabel);
                insert.setLabel(insertLabel);
                copy.setVisibility(VISIBLE);
                insert.setVisibility(VISIBLE);
            }
        }

        void bind(AiReplyText.Part part, boolean followsPart, boolean precedesPart, boolean finished) {
            boolean languageChanged = isCode && !part.language.equals(shownLanguage);
            if (languageChanged) {
                shownLanguage = part.language;
                String label = part.language.isEmpty() ? label("代码", "Code") : part.language;
                language.setText(part.isC() ? "C" : label);
            }
            String preview = previewText(part, followsPart, precedesPart);
            boolean paddingChanged = followsPart != hadPrecedingPart || precedesPart != hadFollowingPart;
            boolean sourceChanged = !part.text.equals(shownText);
            boolean needsRender = sourceChanged || languageChanged || (!isCode && paddingChanged)
                    || (isCode && finished && !renderedFinished);
            if (!needsRender) return;

            if (isCode && !finished && shownText != null && part.text.startsWith(shownText)
                    && shownPreview != null && preview.equals(shownPreview)) {
                shownText = part.text;
                hadPrecedingPart = followsPart;
                hadFollowingPart = precedesPart;
                return;
            }
            if (isCode && !finished && shownText != null && part.text.startsWith(shownText)
                    && shownPreview != null && preview.startsWith(shownPreview)
                    && preview.length() > shownPreview.length()) {
                appendStreamingCode(preview.substring(shownPreview.length()));
            } else {
                CharSequence styled;
                if (isCode) styled = part.canUseAsC() ? CSyntax.highlight(preview, theme) : preview;
                else {
                    styled = inlineCode(preview);
                    body.setVisibility(preview.isEmpty() ? GONE : VISIBLE);
                    body.setPadding(0, followsPart ? dp(7) : 0, 0, precedesPart ? dp(7) : 0);
                }
                if (shownText != null && part.text.startsWith(shownText)) {
                    body.setTextKeepState(styled);
                } else {
                    if (scroll != null && shownText != null) scroll.scrollTo(0, 0);
                    body.setText(styled);
                }
            }
            shownText = part.text;
            shownPreview = preview;
            hadPrecedingPart = followsPart;
            hadFollowingPart = precedesPart;
            if (isCode && finished) renderedFinished = true;
        }

        private void appendStreamingCode(String suffix) {
            CharSequence current = body.getText();
            SpannableStringBuilder builder;
            if (current instanceof SpannableStringBuilder) {
                builder = (SpannableStringBuilder) current;
            } else {
                builder = new SpannableStringBuilder(current);
            }
            builder.append(suffix);
            body.setTextKeepState(builder);
        }
    }

    private final class CodeScroll extends HorizontalScrollView {
        private final int slop = ViewConfiguration.get(getContext()).getScaledTouchSlop();
        private float downX, downY;
        private boolean checkDirection;

        CodeScroll() {
            super(AiReplyView.this.getContext());
            setPointerIcon(PointerIcon.getSystemIcon(getContext(), PointerIcon.TYPE_DEFAULT));
        }

        @Override public boolean onInterceptTouchEvent(MotionEvent event) {
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                downX = event.getX();
                downY = event.getY();
                checkDirection = true;
            } else if (event.getActionMasked() == MotionEvent.ACTION_MOVE && checkDirection) {
                float x = Math.abs(event.getX() - downX);
                float y = Math.abs(event.getY() - downY);
                if (x <= slop || x <= y || getChildAt(0).getWidth() <= getWidth()) return false;
                checkDirection = false;
            }
            return super.onInterceptTouchEvent(event);
        }
    }

    private enum Icon { COPY, INSERT, REGENERATE, BRANCH }

    private final class ActionButton extends Button {
        private final Icon icon;

        ActionButton(Icon icon, String description) {
            super(AiReplyView.this.getContext());
            this.icon = icon;
            setLabel(description);
            setFocusable(true);
            setPadding(0, 0, 0, 0);
            setPointerIcon(PointerIcon.getSystemIcon(getContext(), PointerIcon.TYPE_HAND));
            setStateListAnimator(null);
            int fill = icon == Icon.INSERT ? theme.accentSoft : Color.TRANSPARENT;
            setBackground(new InsetDrawable(theme.interactive(this, fill, 0), dp(6), dp(6), dp(6), dp(6)));
        }

        void setLabel(String label) {
            if (label.contentEquals(getContentDescription() == null ? "" : getContentDescription())) return;
            setContentDescription(label);
            setTooltipText(label);
        }

        @Override protected void onDraw(Canvas canvas) {
            float size = dp(20);
            int color = isEnabled() && (icon == Icon.INSERT || isFocused() || isHovered() || isPressed())
                    ? theme.onAccentSoft : theme.muted;
            Drawable glyph = AppIcons.of(getContext(), icon.name(), color, Math.round(size));
            glyph.setAlpha(isEnabled() ? 255 : 112);
            glyph.setBounds(Math.round((getWidth() - size) / 2f), Math.round((getHeight() - size) / 2f),
                    Math.round((getWidth() + size) / 2f), Math.round((getHeight() + size) / 2f));
            glyph.draw(canvas);
        }
    }
}
