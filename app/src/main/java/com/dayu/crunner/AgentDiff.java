package com.dayu.crunner;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

final class AgentDiff {
    static final int SAME = 0, DELETED = -1, ADDED = 1;

    static final class Row {
        final String text;
        final int kind, oldLine, newLine;

        Row(String text, int kind, int oldLine, int newLine) {
            this.text = text;
            this.kind = kind;
            this.oldLine = oldLine;
            this.newLine = newLine;
        }
    }

    final List<Row> rows = new ArrayList<>();
    final String display;
    private final String[] before, after;

    AgentDiff(String original, String updated) {
        before = lines(original);
        after = lines(updated);
        appendRange(0, before.length, 0, after.length);
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < rows.size(); i++) {
            Row row = rows.get(i);
            if (i > 0) text.append('\n');
            String value = row.text;
            int end = value.length();
            if (end > 0 && value.charAt(end - 1) == '\n') end--;
            if (end > 0 && value.charAt(end - 1) == '\r') end--;
            text.append(value, 0, end);
        }
        display = text.toString();
    }

    Row row(int index) { return index >= 0 && index < rows.size() ? rows.get(index) : null; }

    int firstChange() {
        for (int i = 0; i < rows.size(); i++) if (rows.get(i).kind != SAME) return i;
        return 0;
    }

    private void appendRange(int a, int aEnd, int b, int bEnd) {
        while (a < aEnd && b < bEnd && before[a].equals(after[b])) add(a++, b++, SAME);
        int suffix = 0;
        while (a < aEnd - suffix && b < bEnd - suffix
                && before[aEnd - suffix - 1].equals(after[bEnd - suffix - 1])) suffix++;
        int aStop = aEnd - suffix, bStop = bEnd - suffix;
        if ((long) (aStop - a) * (bStop - b) <= 1_000_000L) {
            appendLcs(a, aStop, b, bStop);
        } else {
            List<int[]> anchors = anchors(a, aStop, b, bStop);
            if (anchors.isEmpty()) {
                while (a < aStop) add(a++, -1, DELETED);
                while (b < bStop) add(-1, b++, ADDED);
            } else {
                for (int[] anchor : anchors) {
                    appendRange(a, anchor[0], b, anchor[1]);
                    add(anchor[0], anchor[1], SAME);
                    a = anchor[0] + 1;
                    b = anchor[1] + 1;
                }
                appendRange(a, aStop, b, bStop);
            }
        }
        for (int i = 0; i < suffix; i++) add(aStop + i, bStop + i, SAME);
    }

    private void appendLcs(int a, int aEnd, int b, int bEnd) {
        int n = aEnd - a, m = bEnd - b;
        if (n == 0 || m == 0) {
            while (a < aEnd) add(a++, -1, DELETED);
            while (b < bEnd) add(-1, b++, ADDED);
            return;
        }
        int width = m + 1;
        int[] lengths = new int[(n + 1) * width];
        for (int i = n - 1; i >= 0; i--) {
            for (int j = m - 1; j >= 0; j--) {
                lengths[i * width + j] = before[a + i].equals(after[b + j])
                        ? lengths[(i + 1) * width + j + 1] + 1
                        : Math.max(lengths[(i + 1) * width + j], lengths[i * width + j + 1]);
            }
        }
        int i = 0, j = 0;
        while (i < n && j < m) {
            if (before[a + i].equals(after[b + j])) add(a + i++, b + j++, SAME);
            else if (lengths[(i + 1) * width + j] >= lengths[i * width + j + 1]) add(a + i++, -1, DELETED);
            else add(-1, b + j++, ADDED);
        }
        while (i < n) add(a + i++, -1, DELETED);
        while (j < m) add(-1, b + j++, ADDED);
    }

    private List<int[]> anchors(int a, int aEnd, int b, int bEnd) {
        Map<String, Integer> old = unique(before, a, aEnd), next = unique(after, b, bEnd);
        ArrayList<int[]> candidates = new ArrayList<>();
        for (int i = a; i < aEnd; i++) {
            Integer left = old.get(before[i]), right = next.get(before[i]);
            if (left != null && left == i && right != null && right >= 0) candidates.add(new int[]{i, right});
        }
        int[] tails = new int[candidates.size()], previous = new int[candidates.size()];
        Arrays.fill(previous, -1);
        int size = 0;
        for (int i = 0; i < candidates.size(); i++) {
            int low = 0, high = size;
            while (low < high) {
                int mid = (low + high) >>> 1;
                if (candidates.get(tails[mid])[1] < candidates.get(i)[1]) low = mid + 1;
                else high = mid;
            }
            if (low > 0) previous[i] = tails[low - 1];
            tails[low] = i;
            if (low == size) size++;
        }
        ArrayList<int[]> result = new ArrayList<>();
        int index = size == 0 ? -1 : tails[size - 1];
        while (index >= 0) {
            result.add(candidates.get(index));
            index = previous[index];
        }
        java.util.Collections.reverse(result);
        return result;
    }

    private static Map<String, Integer> unique(String[] lines, int start, int end) {
        Map<String, Integer> result = new HashMap<>();
        for (int i = start; i < end; i++) {
            String line = lines[i];
            result.put(line, result.containsKey(line) ? -1 : i);
        }
        return result;
    }

    private void add(int a, int b, int kind) {
        rows.add(new Row(kind == ADDED ? after[b] : before[a], kind, a + 1, b + 1));
    }

    private static String[] lines(String source) {
        ArrayList<String> result = new ArrayList<>();
        int start = 0;
        for (int i = 0; i < source.length(); i++) {
            if (source.charAt(i) == '\n') {
                result.add(source.substring(start, i + 1));
                start = i + 1;
            }
        }
        if (start < source.length()) result.add(source.substring(start));
        return result.toArray(new String[0]);
    }
}
