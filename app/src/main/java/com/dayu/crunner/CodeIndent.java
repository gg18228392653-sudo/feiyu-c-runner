package com.dayu.crunner;

import java.util.ArrayList;
import java.util.List;

final class CodeIndent {
    static final class Plan {
        final String indentation;
        final String unit;
        final boolean pair;

        Plan(String indentation, String unit, boolean pair) {
            this.indentation = indentation;
            this.unit = unit;
            this.pair = pair;
        }
    }

    private static final class Scan {
        final char[] code;
        final boolean inBlockComment;
        final boolean inCode;

        Scan(char[] code, int state) {
            this.code = code;
            this.inBlockComment = state == 2;
            this.inCode = state == 0;
        }
    }

    private CodeIndent() {}

    static Plan nextLine(String source, int offset) {
        if (source == null) source = "";
        int at = Math.max(0, Math.min(offset, source.length()));
        int lineStart = lineStart(source, at);
        String prefix = leading(source, lineStart, at);
        String unit = indentUnit(source);
        Scan scan = sanitize(source, at);
        String line = new String(scan.code, lineStart, at - lineStart);
        String trimmed = line.trim();

        boolean codeLine = !trimmed.isEmpty();
        boolean opensBlock = codeLine && endsWithCode(line, '{');
        boolean continuesCase = codeLine && isCaseHeader(trimmed);
        if (trimmed.startsWith("}") || trimmed.startsWith(")") || trimmed.startsWith("]")) {
            prefix = removeOneIndent(prefix, unit);
        }
        int paren = lastOpening(scan.code, at, '(', ')');
        int bracket = lastOpening(scan.code, at, '[', ']');
        int continuation = Math.max(paren, bracket);
        if (opensBlock || continuesCase) prefix += unit;
        else if (continuation >= 0) {
            String base = currentIndent(source, continuation);
            if (indentationColumns(prefix, 0, prefix.length())
                    <= indentationColumns(base, 0, base.length())) prefix = base + unit;
        }
        int remainingBlocks = blockDepth(source, at);
        int minimumColumns = remainingBlocks * indentationColumns(unit, 0, unit.length());
        while (indentationColumns(prefix, 0, prefix.length()) < minimumColumns) prefix += unit;
        return new Plan(prefix, unit, opensBlock);
    }

    static boolean isCodeAt(String source, int offset) {
        int at = Math.max(0, Math.min(offset, source.length()));
        return sanitize(source, at).inCode;
    }

    static boolean hasOpenBlock(String source, int offset) {
        int at = Math.max(0, Math.min(offset, source.length()));
        return lastOpening(sanitize(source, at).code, at, '{', '}') >= 0;
    }

    static int blockOpenAt(String source, int offset) {
        int at = Math.max(0, Math.min(offset, source.length()));
        return lastOpening(sanitize(source, at).code, at, '{', '}');
    }

    static int blockDepth(String source, int offset) {
        int at = Math.max(0, Math.min(offset, source.length()));
        char[] code = sanitize(source, at).code;
        int depth = 0;
        for (int i = 0; i < at && i < code.length; i++) {
            if (code[i] == '{') depth++;
            else if (code[i] == '}' && depth > 0) depth--;
        }
        return depth;
    }

    static int matchingBlockClose(String source, int offset) {
        int at = Math.max(0, Math.min(offset, source.length()));
        char[] code = sanitize(source, source.length()).code;
        int open = lastOpening(code, at, '{', '}');
        if (open < 0) return -1;
        int depth = 0;
        for (int i = open; i < code.length; i++) {
            if (code[i] == '{') depth++;
            else if (code[i] == '}' && --depth == 0) return i;
        }
        return -1;
    }

    static String closingIndent(String source, int offset, String current, String unit) {
        int at = Math.max(0, Math.min(offset, source.length()));
        int open = lastOpening(sanitize(source, at).code, at, '{', '}');
        return open >= 0 ? currentIndent(source, open) : removeOneIndent(current, unit);
    }

    static boolean currentLineIsWhitespace(String source, int offset) {
        if (source == null) return true;
        int at = Math.max(0, Math.min(offset, source.length()));
        int start = lineStart(source, at);
        for (int i = start; i < at; i++) {
            char c = source.charAt(i);
            if (c != ' ' && c != '\t') return false;
        }
        for (int i = at; i < source.length(); i++) {
            char c = source.charAt(i);
            if (c == '\n' || c == '\r') break;
            if (c != ' ' && c != '\t') return false;
        }
        return true;
    }

    static String currentIndent(String source, int offset) {
        if (source == null) return "";
        int at = Math.max(0, Math.min(offset, source.length()));
        int start = lineStart(source, at);
        return leading(source, start, at);
    }

    static String removeOneIndent(String indentation, String unit) {
        if (indentation == null || indentation.isEmpty()) return "";
        if (unit != null && !unit.isEmpty() && indentation.endsWith(unit)) {
            return indentation.substring(0, indentation.length() - unit.length());
        }
        if (indentation.charAt(indentation.length() - 1) == '\t') {
            return indentation.substring(0, indentation.length() - 1);
        }
        int count = Math.min(4, indentation.length());
        while (count > 0 && indentation.charAt(indentation.length() - count) != ' ') count--;
        return indentation.substring(0, indentation.length() - Math.max(1, count));
    }

    static String indentUnit(String source) {
        if (source == null || source.isEmpty()) return "    ";
        List<Integer> levels = new ArrayList<>();
        boolean hasTab = false;
        int lineStart = 0;
        for (int i = 0; i <= source.length(); i++) {
            if (i == source.length() || source.charAt(i) == '\n') {
                int p = lineStart;
                while (p < i && (source.charAt(p) == ' ' || source.charAt(p) == '\t')) {
                    if (source.charAt(p) == '\t') hasTab = true;
                    p++;
                }
                if (p < i && source.charAt(p) != '\r') {
                    levels.add(indentationColumns(source, lineStart, p));
                }
                lineStart = i + 1;
            }
        }
        if (hasTab) return "\t";
        int gcd = 0;
        for (int level : levels) if (level > 0) gcd = gcd(gcd, level);
        if (gcd >= 2 && gcd <= 8) return spaces(gcd);
        return "    ";
    }

    private static boolean isCaseHeader(String line) {
        return line.matches("^(case\\b.*:|default\\s*:).*");
    }

    private static boolean endsWithCode(String line, char expected) {
        for (int i = line.length() - 1; i >= 0; i--) {
            char c = line.charAt(i);
            if (c == ' ' || c == '\t' || c == '\r') continue;
            return c == expected;
        }
        return false;
    }

    private static int lastOpening(char[] code, int length, char open, char close) {
        int[] stack = new int[Math.min(length, code.length)];
        int depth = 0;
        for (int i = 0; i < length && i < code.length; i++) {
            if (code[i] == open) stack[depth++] = i;
            else if (code[i] == close && depth > 0) depth--;
        }
        return depth == 0 ? -1 : stack[depth - 1];
    }

    private static Scan sanitize(String source, int end) {
        char[] out = source.substring(0, end).toCharArray();
        int state = 0;
        boolean escape = false;
        for (int i = 0; i < out.length; i++) {
            char c = out[i];
            char next = i + 1 < out.length ? out[i + 1] : 0;
            if (state == 1) {
                if (c != '\n' && c != '\r') out[i] = ' ';
                else state = 0;
                continue;
            }
            if (state == 2) {
                if (c == '*' && next == '/') {
                    out[i] = ' ';
                    if (i + 1 < out.length) out[++i] = ' ';
                    state = 0;
                } else if (c != '\n' && c != '\r') out[i] = ' ';
                continue;
            }
            if (state == 3 || state == 4) {
                if (escape) {
                    if (c != '\n' && c != '\r') out[i] = ' ';
                    escape = false;
                } else if (c == '\\') {
                    out[i] = ' ';
                    escape = true;
                } else if ((state == 3 && c == '"') || (state == 4 && c == '\'')) {
                    out[i] = ' ';
                    state = 0;
                } else if (c != '\n' && c != '\r') out[i] = ' ';
                continue;
            }
            if (c == '/' && next == '/') {
                out[i] = ' ';
                if (i + 1 < out.length) out[++i] = ' ';
                state = 1;
            } else if (c == '/' && next == '*') {
                out[i] = ' ';
                if (i + 1 < out.length) out[++i] = ' ';
                state = 2;
            } else if (c == '"') {
                out[i] = ' ';
                state = 3;
            } else if (c == '\'') {
                out[i] = ' ';
                state = 4;
            }
        }
        return new Scan(out, state);
    }

    private static int lineStart(String source, int offset) {
        int i = Math.max(0, Math.min(offset, source.length()));
        while (i > 0 && source.charAt(i - 1) != '\n') i--;
        return i;
    }

    private static String leading(String source, int start, int end) {
        int i = start;
        while (i < end && (source.charAt(i) == ' ' || source.charAt(i) == '\t')) i++;
        return source.substring(start, i);
    }

    private static int indentationColumns(String source, int start, int end) {
        int columns = 0;
        for (int i = start; i < end; i++) columns += source.charAt(i) == '\t' ? 4 : 1;
        return columns;
    }

    private static int gcd(int a, int b) {
        while (b != 0) {
            int t = a % b;
            a = b;
            b = t;
        }
        return Math.abs(a);
    }

    private static String spaces(int count) {
        StringBuilder out = new StringBuilder(count);
        for (int i = 0; i < count; i++) out.append(' ');
        return out.toString();
    }
}
