package com.dayu.crunner;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;

public final class AiAgentEdit {
    public static final String SYSTEM_PROMPT = "FEIYU_AGENT_RESPONSE_V2\n"
            + "你是肥鱼C里的大肥鱼，负责自然回答问题，也能按用户明确要求修改当前C源码。"
            + "先理解命令意图：问原因、求解释、请求建议或讨论方案时，给自然语言答复，不生成代码补丁、不假装已修改源码；"
            + "用户明确要求编写、添加、删除、替换、重构、修复或按指令编辑当前代码时，生成代码编辑计划，并在 summary 中用简洁自然的中文解释改动内容、位置和理由。"
            + "只返回一个完整 JSON 对象。自然回答格式为 {\"kind\":\"answer\",\"answer\":\"面向用户的自然语言回答\"}。"
            + "代码编辑格式为 {\"kind\":\"patch\",\"summary\":\"改动说明\",\"edits\":[{\"op\":\"replace|insert|delete\",\"line\":1,\"endLine\":1,\"text\":\"...\"}]}。"
            + "summary 是会直接显示给用户的解释，不要留空或只写‘已修改’，不要声称补丁已经应用。"
            + "编辑最多40项，行号从请求快照的1开始；replace/delete 必须有 endLine，replace/insert 必须有 text。"
            + "insert.line 表示在该行之前插入，文件行数加1表示追加，空文件可用1生成。delete 的 text 可省略或为空。"
            + "编辑均基于同一快照，不得重叠或有相同起始行。可用单层json围栏，不输出围栏外的段落。"
            + "保留C源码所有字符，包括 **、__ 标识符和 # 预处理内容，不对源码整体做Markdown清理。";

    private static final int MAX_CHARS = 1_000_000;
    private static final int MAX_EDITS = 40;

    private AiAgentEdit() {}

    public static final class Result {
        public final boolean patch;
        public final String answer;
        public final String summary;
        public final String source;
        public final int editCount;
        public final String editSummary;

        private Result(boolean patch, String answer, String summary, String source, int editCount, String editSummary) {
            this.patch = patch;
            this.answer = answer;
            this.summary = summary;
            this.source = source;
            this.editCount = editCount;
            this.editSummary = editSummary;
        }
    }

    public static Result parseAndApply(String raw, String source) throws IllegalArgumentException {
        if (raw == null || source == null) throw error("响应参数为空");
        JSONObject object = parseObject(raw);
        String kind = requiredString(object, "kind");
        if ("answer".equals(kind)) {
            rejectUnknownKeys(object, "kind", "answer");
            String answer = requiredString(object, "answer").trim();
            if (answer.isEmpty()) throw error("回答为空");
            return new Result(false, answer, "", source, 0, "");
        }
        if (!"patch".equals(kind)) throw error("响应类型无效");
        return parsePatch(raw, source, object);
    }

    private static final class Edit {
        final String op;
        final int line;
        final int endLine;
        final String text;

        Edit(String op, int line, int endLine, String text) {
            this.op = op;
            this.line = line;
            this.endLine = endLine;
            this.text = text;
        }

        boolean insertion() {
            return "insert".equals(op);
        }
    }

    private static final class Lines {
        final ArrayList<String> values;
        final String newline;
        final boolean trailingNewline;

        Lines(ArrayList<String> values, String newline, boolean trailingNewline) {
            this.values = values;
            this.newline = newline;
            this.trailingNewline = trailingNewline;
        }

        String render() {
            if (values.isEmpty()) return "";
            StringBuilder result = new StringBuilder();
            for (int i = 0; i < values.size(); i++) {
                if (i > 0) result.append(newline);
                result.append(values.get(i));
            }
            if (trailingNewline) result.append(newline);
            return result.toString();
        }
    }

    public static Result parseAgentResponse(String raw, String source) throws IllegalArgumentException {
        return parseAndApply(raw, source);
    }

    private static Result parsePatch(String raw, String source, JSONObject object) {
        if (raw == null || source == null) throw error("参数为空");
        if (source.length() > MAX_CHARS) throw error("源码超过100万字符");

        rejectUnknownKeys(object, "kind", "summary", "edits");
        String summary = requiredString(object, "summary").trim();
        if (summary.isEmpty()) throw error("改动说明为空");
        JSONArray jsonEdits = requiredArray(object, "edits");
        if (jsonEdits.length() == 0) throw error("没有编辑");
        if (jsonEdits.length() > MAX_EDITS) throw error("编辑数量超过40");

        Lines original = splitSource(source);
        ArrayList<Edit> edits = new ArrayList<>(jsonEdits.length());
        for (int i = 0; i < jsonEdits.length(); i++) {
            edits.add(readEdit(jsonEdits, i, original.values.size()));
        }
        validateRanges(edits, original.values.size());

        ArrayList<Edit> reversed = new ArrayList<>(edits);
        reversed.sort(Comparator.comparingInt((Edit edit) -> edit.line).reversed());
        ArrayList<String> output = new ArrayList<>(original.values);
        for (Edit edit : reversed) {
            int start = edit.line - 1;
            if (edit.insertion()) {
                output.addAll(start, splitText(edit.text, original.newline));
                continue;
            }
            int end = edit.endLine;
            for (int index = end - 1; index >= start; index--) output.remove(index);
            if ("replace".equals(edit.op)) {
                output.addAll(start, splitText(edit.text, original.newline));
            }
        }

        Lines resultLines = new Lines(output, original.newline, original.trailingNewline);
        String updated = resultLines.render();
        if (updated.length() > MAX_CHARS) throw error("结果超过100万字符");
        return new Result(true, "", summary, updated, edits.size(), summarizeEdits(edits));
    }

    public static String userMessage(String fileName, String source, String instruction) {
        String snapshotSource = source == null ? "" : source;
        if (snapshotSource.length() > MAX_CHARS) throw error("源码超过100万字符");
        try {
            JSONObject snapshot = new JSONObject()
                    .put("fileName", fileName == null ? "" : fileName)
                    .put("source", snapshotSource);
            return new JSONObject()
                    .put("snapshot", snapshot)
                    .put("command", instruction == null ? "" : instruction)
                    .toString();
        } catch (JSONException impossible) {
            throw new IllegalStateException("无法构造Agent请求", impossible);
        }
    }

    private static JSONObject parseObject(String raw) {
        String text = raw.trim();
        if (text.isEmpty()) throw error("回复为空");
        if (text.startsWith("```")) text = unwrapFence(text);
        try {
            JSONTokener tokener = new JSONTokener(text);
            Object value = tokener.nextValue();
            if (!(value instanceof JSONObject) || tokener.nextClean() != 0) {
                throw error("JSON格式错误");
            }
            return (JSONObject) value;
        } catch (JSONException | RuntimeException cause) {
            throw error("JSON格式错误");
        }
    }

    private static String unwrapFence(String text) {
        if (!text.startsWith("```")) throw error("JSON代码围栏错误");
        int newline = text.indexOf('\n');
        if (newline < 0) throw error("JSON代码围栏错误");
        String header = text.substring(0, newline).trim();
        if (!("```".equals(header) || "```json".equalsIgnoreCase(header))) {
            throw error("JSON代码围栏错误");
        }
        int close = text.lastIndexOf("```");
        if (close <= newline || close + 3 != text.length()) throw error("JSON代码围栏错误");
        String body = text.substring(newline + 1, close).trim();
        if (body.isEmpty()) throw error("JSON代码围栏错误");
        return body;
    }

    private static String requiredString(JSONObject object, String key) {
        try {
            Object value = object.get(key);
            if (!(value instanceof String)) throw error(key + "必须是字符串");
            return (String) value;
        } catch (JSONException cause) {
            throw error("缺少" + key);
        }
    }

    private static JSONArray requiredArray(JSONObject object, String key) {
        try {
            Object value = object.get(key);
            if (!(value instanceof JSONArray)) throw error(key + "必须是数组");
            return (JSONArray) value;
        } catch (JSONException cause) {
            throw error("缺少" + key);
        }
    }

    private static Edit readEdit(JSONArray array, int index, int lineCount) {
        JSONObject object;
        try {
            Object value = array.get(index);
            if (!(value instanceof JSONObject)) throw error("编辑项必须是对象");
            object = (JSONObject) value;
        } catch (JSONException cause) {
            throw error("编辑项格式错误");
        }
        rejectUnknownKeys(object, "op", "line", "endLine", "text");
        String op = requiredString(object, "op");
        if (!("replace".equals(op) || "insert".equals(op) || "delete".equals(op))) {
            throw error("操作无效");
        }
        int line = requiredInteger(object, "line");
        int endLine = line;
        if (!"insert".equals(op)) {
            endLine = requiredInteger(object, "endLine");
        } else if (object.has("endLine")) {
            requiredInteger(object, "endLine");
        }

        String text = "";
        if (object.has("text")) {
            text = requiredString(object, "text");
        } else if (!"delete".equals(op)) {
            throw error("缺少text");
        }
        if ("delete".equals(op) && !text.isEmpty()) throw error("delete不能带文本");
        return new Edit(op, line, endLine, text);
    }

    private static int requiredInteger(JSONObject object, String key) {
        try {
            Object value = object.get(key);
            if (!(value instanceof Integer) && !(value instanceof Long)) {
                throw error("行号必须是整数");
            }
            long number = ((Number) value).longValue();
            if (number < Integer.MIN_VALUE || number > Integer.MAX_VALUE) {
                throw error("行号超出范围");
            }
            return (int) number;
        } catch (JSONException cause) {
            throw error("缺少" + key);
        }
    }

    private static void rejectUnknownKeys(JSONObject object, String... allowed) {
        Iterator<String> keys = object.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            boolean known = false;
            for (String candidate : allowed) {
                if (candidate.equals(key)) {
                    known = true;
                    break;
                }
            }
            if (!known) throw error("包含未知字段");
        }
    }

    private static void validateRanges(List<Edit> edits, int lineCount) {
        for (Edit edit : edits) {
            if (edit.line < 1 || edit.line > lineCount + 1) throw error("行号越界");
            if (!edit.insertion()) {
                if (edit.endLine < edit.line || edit.endLine > lineCount) {
                    throw error("结束行越界");
                }
            }
        }
        for (int i = 0; i < edits.size(); i++) {
            Edit first = edits.get(i);
            for (int j = i + 1; j < edits.size(); j++) {
                Edit second = edits.get(j);
                if (first.line == second.line || overlaps(first, second)) {
                    throw error("编辑重叠");
                }
            }
        }
    }

    private static boolean overlaps(Edit first, Edit second) {
        if (first.insertion() && second.insertion()) return false;
        if (first.insertion()) return second.line <= first.line && first.line <= second.endLine;
        if (second.insertion()) return first.line <= second.line && second.line <= first.endLine;
        return first.line <= second.endLine && second.line <= first.endLine;
    }

    private static Lines splitSource(String source) {
        String newline = detectNewline(source);
        String normalized = normalizeNewlines(source);
        boolean trailing = normalized.endsWith("\n");
        String body = trailing ? normalized.substring(0, normalized.length() - 1) : normalized;
        ArrayList<String> lines = new ArrayList<>();
        if (trailing && body.isEmpty()) {
            lines.add("");
        } else if (!body.isEmpty()) {
            addSplitLines(lines, body);
        }
        return new Lines(lines, newline, trailing);
    }

    private static ArrayList<String> splitText(String text, String newline) {
        String normalized = normalizeNewlines(text);
        boolean trailing = normalized.endsWith("\n");
        String body = trailing ? normalized.substring(0, normalized.length() - 1) : normalized;
        ArrayList<String> lines = new ArrayList<>();
        if (trailing && body.isEmpty()) {
            lines.add("");
        } else if (!body.isEmpty()) {
            addSplitLines(lines, body);
        }
        return lines;
    }

    private static void addSplitLines(ArrayList<String> target, String body) {
        int start = 0;
        for (int index = 0; index <= body.length(); index++) {
            if (index == body.length() || body.charAt(index) == '\n') {
                target.add(body.substring(start, index));
                start = index + 1;
            }
        }
    }

    private static String detectNewline(String source) {
        for (int i = 0; i < source.length(); i++) {
            char current = source.charAt(i);
            if (current == '\r') return i + 1 < source.length() && source.charAt(i + 1) == '\n'
                    ? "\r\n" : "\r";
            if (current == '\n') return "\n";
        }
        return "\n";
    }

    private static String normalizeNewlines(String value) {
        return value.replace("\r\n", "\n").replace('\r', '\n');
    }

    private static String summarizeEdits(List<Edit> edits) {
        StringBuilder result = new StringBuilder();
        for (Edit edit : edits) {
            if (result.length() > 0) result.append(", ");
            result.append(edit.op).append(' ').append(edit.line);
            if (!edit.insertion()) result.append('-').append(edit.endLine);
        }
        return result.toString();
    }

    private static IllegalArgumentException error(String message) {
        return new IllegalArgumentException(message);
    }
}
