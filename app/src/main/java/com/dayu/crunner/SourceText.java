package com.dayu.crunner;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

final class SourceText {
    private SourceText() {}

    static String decode(byte[] bytes) {
        if (bytes == null || bytes.length == 0) return "";
        if (bytes.length >= 3 && (bytes[0] & 255) == 0xef && (bytes[1] & 255) == 0xbb && (bytes[2] & 255) == 0xbf) {
            return decodeStrict(bytes, 3, StandardCharsets.UTF_8);
        }
        if (bytes.length >= 2 && (bytes[0] & 255) == 0xff && (bytes[1] & 255) == 0xfe) {
            return decodeStrict(bytes, 2, StandardCharsets.UTF_16LE);
        }
        if (bytes.length >= 2 && (bytes[0] & 255) == 0xfe && (bytes[1] & 255) == 0xff) {
            return decodeStrict(bytes, 2, StandardCharsets.UTF_16BE);
        }
        String utf8 = tryDecode(bytes, StandardCharsets.UTF_8);
        if (utf8 != null) return utf8;
        try {
            String gb = tryDecode(bytes, Charset.forName("GB18030"));
            if (gb != null) return gb;
        } catch (RuntimeException ignored) {}
        for (String name : new String[]{"windows-1252", "ISO-8859-1"}) {
            try {
                String legacy = tryDecode(bytes, Charset.forName(name));
                if (legacy != null) return legacy;
            } catch (RuntimeException ignored) {}
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static String decodeStrict(byte[] bytes, int offset, Charset charset) {
        String value = tryDecode(ByteBuffer.wrap(bytes, offset, bytes.length - offset), charset);
        return value == null ? new String(bytes, offset, bytes.length - offset, charset) : value;
    }

    private static String tryDecode(byte[] bytes, Charset charset) {
        return tryDecode(ByteBuffer.wrap(bytes), charset);
    }

    private static String tryDecode(ByteBuffer buffer, Charset charset) {
        try {
            return charset.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(buffer).toString();
        } catch (CharacterCodingException invalid) {
            return null;
        }
    }
}
