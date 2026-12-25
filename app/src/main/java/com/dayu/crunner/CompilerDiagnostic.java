package com.dayu.crunner;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class CompilerDiagnostic {
    enum Severity { ERROR, WARNING }

    private static final Pattern LOCATED = Pattern.compile(
            "(?:.*[\\\\/])?active\\.c:(\\d+):(?:(\\d+):)?\\s*(error|warning):\\s*(.*)");
    private static final Pattern OTHER = Pattern.compile("tcc:\\s*(error|warning):\\s*(.*)");

    final int line;
    final int column;
    final Severity severity;
    final String original;
    private final String message;

    private CompilerDiagnostic(int line, int column, String level, String original, String message) {
        this.line = line;
        this.column = column;
        this.severity = level.equals("warning") ? Severity.WARNING : Severity.ERROR;
        this.original = original;
        this.message = message;
    }

    static CompilerDiagnostic parse(String outputLine) {
        Matcher match = LOCATED.matcher(outputLine);
        if (match.matches()) {
            return new CompilerDiagnostic(position(match.group(1)), position(match.group(2)),
                    match.group(3), outputLine, match.group(4));
        }
        match = OTHER.matcher(outputLine);
        if (match.matches()) {
            return new CompilerDiagnostic(0, 0, match.group(1), outputLine, match.group(2));
        }
        return null;
    }

    private static int position(String value) {
        if (value == null) return 0;
        try { return Integer.parseInt(value); }
        catch (NumberFormatException ignored) { return 0; }
    }

    String explanationZh() {
        String m = message.toLowerCase(Locale.ROOT);
        if (m.contains("undeclared") || m.contains("undefined identifier")) {
            return "找不到这个名称的声明。检查拼写、声明位置和所需的头文件。";
        }
        if (m.contains("implicit declaration of function")) {
            return "调用函数前没有看到它的声明。检查头文件，或先声明函数。";
        }
        if (m.contains("expected ';'") || m.contains("';' expected")) {
            return "这里缺少分号。也检查上一条语句是否已经结束。";
        }
        if (m.contains("expected ')'") || m.contains("')' expected")) {
            return "这里缺少右圆括号。检查附近的括号是否成对。";
        }
        if (m.contains("expected '}'") || m.contains("'}' expected")) {
            return "这里缺少右花括号。检查函数或代码块是否闭合。";
        }
        if (m.contains("unterminated") && (m.contains("string") || m.contains("character"))) {
            return "字符串或字符常量没有闭合。检查两端的引号。";
        }
        if (m.contains("file not found") || m.contains("no such file")) {
            return "找不到文件。检查头文件的拼写及它是否可用。";
        }
        if (m.contains("unresolved reference") && m.contains("__builtin_")) {
            return "链接失败：当前编译环境缺少这个内建函数的实现。检查所用头文件与 TinyCC 是否兼容。";
        }
        if (m.contains("undefined symbol") || m.contains("undefined reference") || m.contains("unresolved reference")) {
            return "找不到这个名称对应的实现。检查定义是否存在，且名称是否和声明一致。";
        }
        if (m.contains("redefinition") || m.contains("already defined")) {
            return "同一个名称被重复定义。检查附近是否写了两次。";
        }
        if (m.contains("incompatible") || m.contains("type mismatch")) {
            return "这里的类型不匹配。检查赋值两端或传给函数的参数类型。";
        }
        if (m.contains("too few arguments") || m.contains("too many arguments")) {
            return "传给函数的参数数量和声明不一致。";
        }
        if (m.contains("expected") || m.contains("syntax error")) {
            return "这里的语法不符合预期。也检查上一行是否少了分号、括号或引号。";
        }
        return severity == Severity.ERROR
                ? "编译器报告了错误，详细信息见英文原文。"
                : "编译器报告了警告，详细信息见英文原文。";
    }
}
