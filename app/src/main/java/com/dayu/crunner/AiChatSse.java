package com.dayu.crunner;

import java.io.IOException;
import java.io.Reader;

final class AiChatSse {
    private static final int MAX_EVENT = 512 * 1024;

    interface EventSink {
        boolean onEvent(String type, String data) throws IOException;
    }

    private AiChatSse() {}

    static void read(Reader reader, EventSink sink) throws IOException {
        StringBuilder line = new StringBuilder();
        StringBuilder data = new StringBuilder();
        String type = "";
        boolean first = true;
        boolean skipLf = false;
        for (int c; (c = reader.read()) != -1; ) {
            if (first) {
                first = false;
                if (c == 0xfeff) continue;
            }
            if (skipLf) {
                skipLf = false;
                if (c == '\n') continue;
            }
            if (c != '\n' && c != '\r') {
                if (line.length() >= MAX_EVENT) throw new IOException();
                line.append((char) c);
                continue;
            }
            skipLf = c == '\r';
            if (line.length() == 0) {
                if (data.length() > 0 && !sink.onEvent(type, data.substring(0, data.length() - 1))) return;
                data.setLength(0);
                type = "";
            } else if (line.charAt(0) != ':') {
                int colon = line.indexOf(":");
                int value = colon < 0 ? line.length() : colon + 1;
                if (value < line.length() && line.charAt(value) == ' ') value++;
                String name = colon < 0 ? line.toString() : line.substring(0, colon);
                if ("data".equals(name)) {
                    if (data.length() + line.length() - value >= MAX_EVENT) throw new IOException();
                    data.append(line, value, line.length()).append('\n');
                } else if ("event".equals(name)) {
                    type = line.substring(value);
                }
            }
            line.setLength(0);
        }
    }
}
