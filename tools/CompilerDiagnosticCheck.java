package com.dayu.crunner;

final class CompilerDiagnosticCheck {
    private static void check(boolean value, String test) {
        if (!value) throw new AssertionError(test);
    }

    public static void main(String[] args) {
        String missing = "active.c:2: error: 'missing' undeclared";
        CompilerDiagnostic error = CompilerDiagnostic.parse(missing);
        check(error != null && error.line == 2 && error.column == 0, "TinyCC location");
        check(error.severity == CompilerDiagnostic.Severity.ERROR && error.original.equals(missing), "original diagnostic");
        check(error.explanationZh().contains("声明"), "unknown identifier explanation");
        CompilerDiagnostic warn = CompilerDiagnostic.parse("/data/user/0/example/run/active.c:12:8: warning: implicit declaration of function 'puts'");
        check(warn != null && warn.line == 12 && warn.column == 8, "path and column");
        check(warn.severity == CompilerDiagnostic.Severity.WARNING && warn.explanationZh().contains("头文件"), "warning explanation");
        CompilerDiagnostic noLocation = CompilerDiagnostic.parse("tcc: error: undefined symbol 'main'");
        check(noLocation != null && noLocation.line == 0 && noLocation.explanationZh().contains("实现"), "unlocated linker error");
        check(CompilerDiagnostic.parse("active.c:3: error: ';' expected").explanationZh().contains("分号"), "semicolon");
        check(CompilerDiagnostic.parse("active.c:1: error: custom statement").explanationZh().contains("英文原文"), "unknown diagnostic fallback");
        check(CompilerDiagnostic.parse("First: 42") == null && CompilerDiagnostic.parse("header.h:3: warning: unrelated") == null, "non-editor output");
        check(CompilerDiagnostic.parse("active.c:123456789012345: warning: other").line == 0, "oversize line number");
        System.out.println("8 diagnostic checks passed");
    }
}
