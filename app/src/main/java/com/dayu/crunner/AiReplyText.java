package com.dayu.crunner;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

final class AiReplyText {
    private static final Pattern DIRECTIVE = Pattern.compile(
            "#\\s*(?:include\\s*[<\"]|(?:define|undef|ifdef|ifndef|if|elif|else|endif|pragma|error|line)\\b).*");
    private static final Pattern DECLARATION = Pattern.compile(
            "(?:(?:static|extern|inline|const|volatile|register|typedef|signed|unsigned|short|long)\\s+)*"
            + "(?:(?:struct|union|enum)\\s+\\w+|(?:_Bool|bool|char|double|float|int|long|short|void|"
            + "signed|unsigned|size_t|ssize_t|ptrdiff_t|u?int(?:8|16|32|64)_t|FILE)\\b)"
            + "\\s*(?:[*\\s]*\\w+\\s*[(\\[=;,].*|\\{)?");
    private static final Pattern STATEMENT = Pattern.compile(
            "(?:[{}](?:\\s*[;},]|\\s*else\\b.*)*|case\\b.*:|default:|"
            + "(?:if|else|for|while|switch|do)\\b(?:\\s*[({].*)?|"
            + "(?:return|goto|break|continue)\\b.*;|"
            + "[a-zA-Z_]\\w*(?:\\s*[(=].*|\\s*(?:->|\\.|\\[|[+-]{2}|[+*/%&|^<>-]=).*;)|"
            + "[)][\\s;,{]*|\\]\\s*[;,]?|[!&*+\\-]?[a-zA-Z_]\\w*[,;])");

    static final class Part {
        final String text;
        final String language;

        Part(String text, String language) {
            this.text = text;
            this.language = language;
        }

        boolean isCode() { return language != null; }
        boolean isC() { return "c".equals(language); }
        boolean canUseAsC() {
            return isC() || (isCode() && language.isEmpty());
        }
    }

    static List<Part> parse(String source, boolean finished) {
        if (source.isEmpty()) return Collections.emptyList();
        if (!source.contains("```") && !source.contains("~~~")) {
            return finished ? rawOrProse(source) : prose(source);
        }

        List<Part> parts = new ArrayList<>();
        int proseStart = 0;
        int codeStart = -1;
        int openingLength = 0;
        char marker = 0;
        String language = null;
        for (int start = 0; start < source.length();) {
            int end = lineEnd(source, start);
            int next = nextLine(source, end);
            int fence = start;
            while (fence < end && fence - start < 3 && source.charAt(fence) == ' ') fence++;
            if (fence < end) {
                char first = source.charAt(fence);
                if (first == '`' || first == '~') {
                    int info = fence;
                    while (info < end && source.charAt(info) == first) info++;
                    int length = info - fence;
                    if (codeStart >= 0 && first == marker && length >= openingLength
                            && source.substring(info, end).trim().isEmpty()) {
                        parts.add(new Part(source.substring(codeStart, start), language));
                        codeStart = -1;
                        proseStart = next;
                    } else if (codeStart < 0 && length >= 3 && next > end) {
                        String infoString = source.substring(info, end).trim();
                        if (first != '`' || infoString.indexOf('`') < 0) {
                            addProse(parts, source, proseStart, start);
                            codeStart = next;
                            openingLength = length;
                            marker = first;
                            language = language(infoString);
                        }
                    }
                }
            }
            start = next;
        }
        if (codeStart >= 0) parts.add(new Part(source.substring(codeStart), language));
        else addProse(parts, source, proseStart, source.length());
        if (parts.size() == 1 && !parts.get(0).isCode() && finished) return rawOrProse(source);
        return parts;
    }

    private static String language(String info) {
        int end = 0;
        while (end < info.length() && !Character.isWhitespace(info.charAt(end))) end++;
        return info.substring(0, end).toLowerCase(Locale.ROOT);
    }

    private static int lineEnd(String source, int start) {
        int end = start;
        while (end < source.length() && source.charAt(end) != '\n' && source.charAt(end) != '\r') end++;
        return end;
    }

    private static int nextLine(String source, int end) {
        if (end == source.length()) return end;
        if (source.charAt(end) == '\r' && end + 1 < source.length() && source.charAt(end + 1) == '\n') {
            return end + 2;
        }
        return end + 1;
    }

    private static void addProse(List<Part> parts, String source, int start, int end) {
        if (end > start) parts.add(new Part(source.substring(start, end), null));
    }

    private static List<Part> prose(String source) {
        return Collections.singletonList(new Part(source, null));
    }

    private static List<Part> rawOrProse(String source) {
        int bestStart = -1;
        int bestEnd = -1;
        int bestEvidence = 0;
        int regionStart = 0;
        int regionEnd = 0;
        int evidence = 0;
        boolean comment = false;
        boolean continuation = false;
        for (int start = 0; start < source.length();) {
            int end = lineEnd(source, start);
            int next = nextLine(source, end);
            String line = source.substring(start, end).trim();
            if (!line.isEmpty()) {
                int signal = rawSignal(line, comment, continuation);
                if (signal == 0) {
                    regionStart = next;
                    regionEnd = next;
                    evidence = 0;
                } else {
                    regionEnd = next;
                    evidence += signal - 1;
                    if (evidence > bestEvidence || (evidence == bestEvidence && evidence > 0
                            && regionEnd - regionStart > bestEnd - bestStart)) {
                        bestStart = regionStart;
                        bestEnd = regionEnd;
                        bestEvidence = evidence;
                    }
                }
                if (comment) comment = !line.contains("*/");
                else comment = line.startsWith("/*") && !line.contains("*/");
                continuation = signal > 0 && line.endsWith("\\");
            } else if (next == source.length() && regionEnd == bestEnd && bestEvidence > 0) {
                bestEnd = next;
            }
            start = next;
        }
        if (bestEvidence == 0) return prose(source);
        List<Part> parts = new ArrayList<>(3);
        addProse(parts, source, 0, bestStart);
        parts.add(new Part(source.substring(bestStart, bestEnd), "c"));
        addProse(parts, source, bestEnd, source.length());
        return parts;
    }

    private static int rawSignal(String line, boolean comment, boolean continuation) {
        if (comment || continuation || line.startsWith("//") || line.startsWith("/*")) return 1;
        if (DIRECTIVE.matcher(line).matches()) return 2;
        String beforeComment = line.replaceFirst("[ \\t]+(?://|/\\*).*", "");
        if (DECLARATION.matcher(beforeComment).matches()
                && (beforeComment.endsWith(";") || beforeComment.endsWith("{")
                || beforeComment.endsWith(")") || beforeComment.contains("="))) return 2;
        return STATEMENT.matcher(beforeComment).matches() ? 1 : 0;
    }
}
