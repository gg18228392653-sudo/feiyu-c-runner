package com.dayu.crunner;

import android.text.Spannable;
import android.text.SpannableString;
import android.text.style.ForegroundColorSpan;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class CSyntax {
    private static final int MAX_LENGTH = 200_000;
    private static final int MAX_SPANS = 12_000;
    private static final Set<String> TYPES = words(
            "char short int long float double signed unsigned void _Bool bool _Complex _Imaginary "
            + "_Decimal32 _Decimal64 _Decimal128 _BitInt struct union enum typeof typeof_unqual "
            + "size_t ssize_t ptrdiff_t intptr_t uintptr_t intmax_t uintmax_t wchar_t wint_t "
            + "int8_t uint8_t int16_t uint16_t int32_t uint32_t int64_t uint64_t FILE fpos_t "
            + "va_list time_t clock_t div_t ldiv_t lldiv_t mbstate_t max_align_t");
    private static final Set<String> CONTROL = words(
            "if else switch case default for while do break continue return goto");
    private static final Set<String> KEYWORDS = words(
            "auto const extern inline register restrict static typedef volatile sizeof alignas alignof "
            + "_Alignas _Alignof _Atomic _Generic _Noreturn _Static_assert _Thread_local static_assert "
            + "thread_local constexpr asm __asm__ __attribute__");
    private static final Set<String> CONSTANTS = words("true false NULL nullptr EOF");
    private static final Pattern FORMAT = Pattern.compile(
            "%(?:%|(?:[1-9][0-9]*+\\$)?[-+ #0']*+"
            + "(?:[1-9][0-9]*+|\\*(?:[1-9][0-9]*+\\$)?)?"
            + "(?:\\.(?:[0-9]*+|\\*(?:[1-9][0-9]*+\\$)?))?"
            + "(?:hh|ll|[hljztL])?[diouxXfFeEgGaAcspnbB])");

    enum Kind {
        COMMENT, STRING, CHARACTER, ESCAPE, FORMAT, DIRECTIVE, HEADER,
        TYPE, CONTROL, KEYWORD, FUNCTION, CONSTANT, NUMBER
    }

    interface Tokens {
        void token(Kind kind, int start, int end);
    }

    private enum Directive { NONE, NAME, HEADER, MACRO, BODY }

    private static final class SyntaxColorSpan extends ForegroundColorSpan {
        SyntaxColorSpan(int color) { super(color); }
    }

    private CSyntax() {}

    static void refresh(Spannable code, WorkspaceTheme theme) {
        for (SyntaxColorSpan span : code.getSpans(0, code.length(), SyntaxColorSpan.class)) {
            code.removeSpan(span);
        }
        if (code.length() <= MAX_LENGTH) apply(code.toString(), code, theme);
    }

    static CharSequence highlight(String code, WorkspaceTheme theme) {
        if (code.isEmpty() || code.length() > MAX_LENGTH) return code;
        SpannableString styled = new SpannableString(code);
        apply(code, styled, theme);
        return styled;
    }

    private static void apply(String code, Spannable styled, WorkspaceTheme theme) {
        scan(code, (kind, start, end) -> styled.setSpan(new SyntaxColorSpan(color(theme, kind)),
                start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE));
    }

    static void scan(String code, Tokens tokens) {
        if (code.length() <= MAX_LENGTH) new Lexer(code, tokens).scan();
    }

    private static int color(WorkspaceTheme theme, Kind kind) {
        switch (kind) {
            case COMMENT: return theme.syntaxComment;
            case STRING: return theme.syntaxString;
            case CHARACTER: return theme.syntaxCharacter;
            case ESCAPE: return theme.syntaxEscape;
            case FORMAT: return theme.syntaxFormat;
            case DIRECTIVE: return theme.syntaxDirective;
            case HEADER: return theme.syntaxHeader;
            case TYPE: return theme.syntaxType;
            case CONTROL: return theme.syntaxControl;
            case KEYWORD: return theme.syntaxKeyword;
            case FUNCTION: return theme.syntaxFunction;
            case CONSTANT: return theme.syntaxConstant;
            case NUMBER: return theme.syntaxNumber;
            default: throw new AssertionError(kind);
        }
    }

    private static Set<String> words(String values) {
        return new HashSet<>(Arrays.asList(values.split(" ")));
    }

    private static final class Lexer {
        private final String code;
        private final Tokens tokens;
        private final int length;
        private int emitted;
        private Matcher format;

        Lexer(String code, Tokens tokens) {
            this.code = code;
            this.tokens = tokens;
            this.length = code.length();
        }

        void scan() {
            boolean lineStart = true;
            boolean typeTag = false;
            Directive directive = Directive.NONE;
            for (int i = 0; i < length && emitted < MAX_SPANS;) {
                char c = code.charAt(i);
                char next = at(i + 1);
                if (c == '\\' && newline(next)) {
                    i = afterNewline(i + 1);
                    continue;
                }
                if (Character.isWhitespace(c)) {
                    if (newline(c)) {
                        directive = Directive.NONE;
                        lineStart = true;
                    }
                    i++;
                    continue;
                }
                if (c == '/' && (next == '/' || next == '*')) {
                    int end = next == '/' ? lineComment(i + 2) : blockComment(i + 2);
                    emit(Kind.COMMENT, i, end);
                    i = end;
                    continue;
                }
                if (lineStart && c == '#') {
                    emit(Kind.DIRECTIVE, i, i + 1);
                    directive = Directive.NAME;
                    lineStart = false;
                    typeTag = false;
                    i++;
                    continue;
                }
                lineStart = false;
                if (directive == Directive.HEADER && (c == '<' || c == '"')) {
                    int end = header(i + 1, c == '<' ? '>' : '"');
                    emit(Kind.HEADER, i, end);
                    directive = Directive.BODY;
                    i = end;
                    continue;
                }
                int quote = literalQuote(i);
                if (quote >= 0) {
                    i = quoted(i, quote);
                } else if (identifierStart(c)) {
                    int end = i + 1;
                    while (identifierPart(at(end))) end++;
                    String word = code.substring(i, end);
                    if (directive == Directive.NAME) {
                        emit(Kind.DIRECTIVE, i, end);
                        switch (word) {
                            case "include": case "include_next": case "import": case "embed":
                                directive = Directive.HEADER;
                                break;
                            case "define": case "undef": case "ifdef": case "ifndef":
                            case "elifdef": case "elifndef":
                                directive = Directive.MACRO;
                                break;
                            default:
                                directive = Directive.BODY;
                        }
                        i = end;
                        continue;
                    }
                    if (directive == Directive.MACRO || (directive == Directive.BODY && word.equals("defined"))) {
                        emit(directive == Directive.MACRO ? Kind.CONSTANT : Kind.DIRECTIVE, i, end);
                    } else {
                        emit(identifierKind(word, end, typeTag), i, end);
                    }
                    typeTag = word.equals("struct") || word.equals("union") || word.equals("enum");
                    i = end;
                    if (directive == Directive.HEADER || directive == Directive.MACRO) directive = Directive.BODY;
                    continue;
                } else if (digit(c) || (c == '.' && digit(next))) {
                    int end = number(i + 1);
                    emit(Kind.NUMBER, i, end);
                    i = end;
                } else {
                    i++;
                }
                typeTag = false;
                if (directive != Directive.NONE) directive = Directive.BODY;
            }
        }

        private Kind identifierKind(String word, int end, boolean typeTag) {
            if (TYPES.contains(word)) return Kind.TYPE;
            if (CONTROL.contains(word)) return Kind.CONTROL;
            if (KEYWORDS.contains(word)) return Kind.KEYWORD;
            if (CONSTANTS.contains(word) || uppercaseConstant(word)) return Kind.CONSTANT;
            if (typeTag || word.endsWith("_t")) return Kind.TYPE;
            return at(skipTrivia(end)) == '(' ? Kind.FUNCTION : null;
        }

        private int skipTrivia(int index) {
            while (index < length) {
                char c = code.charAt(index);
                if (Character.isWhitespace(c)) {
                    index++;
                } else if (c == '/') {
                    char next = at(index + 1);
                    if (next == '/') index = lineComment(index + 2);
                    else if (next == '*') index = blockComment(index + 2);
                    else break;
                } else if (c == '\\' && newline(at(index + 1))) {
                    index = afterNewline(index + 1);
                } else {
                    break;
                }
            }
            return index;
        }

        private int lineComment(int index) {
            while (index < length && !newline(at(index))) {
                if (at(index) == '\\' && newline(at(index + 1))) index = afterNewline(index + 1);
                else index++;
            }
            return index;
        }

        private int blockComment(int index) {
            while (index < length) {
                if (at(index) == '*' && at(index + 1) == '/') return index + 2;
                index++;
            }
            return index;
        }

        private int header(int index, char close) {
            while (index < length && !newline(at(index))) {
                char c = at(index++);
                if (c == close) break;
                if (c == '\\' && newline(at(index))) index = afterNewline(index);
            }
            return index;
        }

        private int literalQuote(int index) {
            char first = at(index);
            if (first == '"' || first == '\'') return index;
            if (first != 'L' && first != 'u' && first != 'U') return -1;
            index++;
            if (first == 'u' && at(index) == '8') index++;
            return at(index) == '"' || at(index) == '\'' ? index : -1;
        }

        private int quoted(int start, int quote) {
            char delimiter = code.charAt(quote);
            Kind literal = delimiter == '"' ? Kind.STRING : Kind.CHARACTER;
            int segment = start;
            int i = quote + 1;
            while (i < length && !newline(at(i))) {
                char c = code.charAt(i);
                if (c == delimiter) {
                    i++;
                    break;
                }
                int end = i;
                if (c == '\\') end = escape(i + 1);
                else if (c == '%' && literal == Kind.STRING) end = format(i);
                if (end > i) {
                    emit(literal, segment, i);
                    emit(c == '\\' ? Kind.ESCAPE : Kind.FORMAT, i, end);
                    segment = end;
                    i = end;
                } else {
                    i++;
                }
            }
            emit(literal, segment, i);
            return i;
        }

        private int escape(int index) {
            if (index == length) return index;
            char first = code.charAt(index);
            if (newline(first)) return afterNewline(index);
            int end = index + 1;
            if (first == 'x') {
                while (hex(at(end))) end++;
            } else if (first == 'u' || first == 'U') {
                int limit = end + (first == 'u' ? 4 : 8);
                while (end < limit && hex(at(end))) end++;
            } else if (octal(first)) {
                while (end < index + 3 && octal(at(end))) end++;
            }
            return end;
        }

        private int format(int index) {
            if (format == null) format = FORMAT.matcher(code);
            format.region(index, Math.min(length, index + 64));
            if (!format.lookingAt()) return index;
            int end = format.end();
            return at(index + 1) == ' ' && identifierPart(at(end)) ? index : end;
        }

        private int number(int end) {
            while (end < length) {
                char c = code.charAt(end);
                char previous = code.charAt(end - 1);
                if (identifierPart(c) || c == '.' || (c == '\'' && identifierPart(at(end + 1)))
                        || ((c == '+' || c == '-') && "eEpP".indexOf(previous) >= 0)) {
                    end++;
                } else {
                    break;
                }
            }
            return end;
        }

        private void emit(Kind kind, int start, int end) {
            if (kind == null || start >= end || emitted >= MAX_SPANS) return;
            tokens.token(kind, start, end);
            emitted++;
        }

        private char at(int index) { return index < length ? code.charAt(index) : '\0'; }

        private int afterNewline(int index) {
            return at(index) == '\r' && at(index + 1) == '\n' ? index + 2 : index + 1;
        }
    }

    private static boolean uppercaseConstant(String word) {
        int letters = 0;
        for (int i = 0; i < word.length(); i++) {
            char c = word.charAt(i);
            if (c >= 'A' && c <= 'Z') letters++;
            else if (c != '_' && !digit(c)) return false;
        }
        return letters >= 2;
    }

    private static boolean identifierStart(char c) {
        return c == '_' || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                || (c >= 0x80 && Character.isLetter(c));
    }

    private static boolean identifierPart(char c) { return identifierStart(c) || digit(c); }
    private static boolean newline(char c) { return c == '\n' || c == '\r'; }
    private static boolean digit(char c) { return c >= '0' && c <= '9'; }
    private static boolean octal(char c) { return c >= '0' && c <= '7'; }
    private static boolean hex(char c) {
        return digit(c) || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
    }
}
