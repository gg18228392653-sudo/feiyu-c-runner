package com.dayu.crunner;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.Executor;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLException;

final class AiChatClient {
    static final int MAX_REPLY = 100_000;
    private static final int MAX_JSON = 512 * 1024;

    interface Sink {
        void text(String delta) throws IOException;
        default void reasoning(String delta) throws IOException {}
    }

    static final class Request {
        private HttpsURLConnection connection;
        private volatile boolean cancelled;

        synchronized boolean attach(HttpsURLConnection value) {
            if (cancelled) return false;
            connection = value;
            return true;
        }

        synchronized void release(HttpsURLConnection value) {
            if (connection == value) connection = null;
        }

        void cancel(Executor executor) {
            HttpsURLConnection current;
            synchronized (this) {
                cancelled = true;
                current = connection;
                connection = null;
            }
            if (current != null) executor.execute(current::disconnect);
        }

        boolean isCancelled() { return cancelled; }
    }

    static final class Failure extends IOException {
        Failure(String message) { super(message); }
    }

    static JSONArray fetchModels(String endpoint, String key, Request request) throws IOException, JSONException {
        if (request.isCancelled()) return new JSONArray();
        HttpsURLConnection conn = (HttpsURLConnection) URI.create(endpoint).toURL().openConnection();
        try {
            if (!request.attach(conn)) return new JSONArray();
            conn.setRequestMethod("GET");
            conn.setInstanceFollowRedirects(false);
            conn.setUseCaches(false);
            conn.setConnectTimeout(15_000);
            conn.setReadTimeout(30_000);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("Authorization", "Bearer " + key);
            int status = conn.getResponseCode();
            if (status < 200 || status >= 300) throw new Failure(httpError(status));
            StringBuilder response = new StringBuilder();
            try (InputStream input = conn.getInputStream();
                 BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
                char[] buffer = new char[4096];
                for (int count; (count = reader.read(buffer)) != -1; ) {
                    if (request.isCancelled()) return new JSONArray();
                    if (response.length() + count > MAX_JSON) throw new Failure("模型列表超过上限");
                    response.append(buffer, 0, count);
                }
            }
            Object parsed = new org.json.JSONTokener(response.toString()).nextValue();
            if (parsed instanceof JSONArray) return (JSONArray) parsed;
            if (parsed instanceof JSONObject) {
                JSONObject object = (JSONObject) parsed;
                JSONArray models = object.optJSONArray("data");
                if (models == null) models = object.optJSONArray("models");
                if (models != null) return models;
            }
            throw new Failure("模型列表格式无效");
        } catch (SocketTimeoutException e) {
            throw new Failure("连接超时");
        } catch (SSLException e) {
            throw new Failure("HTTPS 连接失败");
        } finally {
            request.release(conn);
            conn.disconnect();
        }
    }

    private AiChatClient() {}

    static String endpoint(String input) {
        try {
            URI url = new URI(input);
            if (!"https".equalsIgnoreCase(url.getScheme()) || url.getHost() == null
                    || url.getRawUserInfo() != null || url.getRawFragment() != null
                    || url.getPort() == 0 || url.getPort() > 65535) {
                throw new IllegalArgumentException();
            }
            if (input.length() > 2048) throw new IllegalArgumentException();
            return input;
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException();
        }
    }

    static void complete(String endpoint, String model, String key, JSONArray messages,
                         Request request, Sink sink) throws IOException, JSONException {
        complete(endpoint, model, key, messages, false, request, sink);
    }

    static void complete(String endpoint, String model, String key, JSONArray messages,
                         boolean thinking, Request request, Sink sink) throws IOException, JSONException {
        complete(endpoint, model, key, messages, thinking ? "medium" : "off", request, sink);
    }

    static void complete(String endpoint, String model, String key, JSONArray messages,
                         String reasoningEffort, Request request, Sink sink) throws IOException, JSONException {
        if (request.isCancelled()) return;
        JSONObject body = new JSONObject().put("model", model).put("stream", true).put("messages", messages);
        String effort = normalizeEffort(reasoningEffort);
        boolean thinking = !"off".equals(effort);
        String host = URI.create(endpoint).getHost();
        String provider = host == null ? "" : host.toLowerCase(Locale.ROOT);
        boolean glmOrDeepSeek = provider.contains("deepseek") || provider.contains("bigmodel")
                || provider.contains("zhipu") || provider.contains("glm");
        boolean openAiCompatibleReasoning = provider.contains("openai") || provider.contains("azure")
                || provider.contains("openrouter");
        String providerEffort = mapReasoningEffort(provider, effort);
        if (glmOrDeepSeek) {
            body.put("thinking", new JSONObject().put("type", thinking ? "enabled" : "disabled"));
            if (thinking && !providerEffort.isEmpty()) body.put("reasoning_effort", providerEffort);
        } else if (openAiCompatibleReasoning) {
            body.put("reasoning_effort", providerEffort);
        } else {
            body.put("thinking", new JSONObject().put("type", thinking ? "enabled" : "disabled"));
            if (thinking) body.put("reasoning_effort", effort);
        }
        byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
        HttpsURLConnection conn = (HttpsURLConnection) URI.create(endpoint).toURL().openConnection();
        try {
            if (!request.attach(conn)) return;
            conn.setRequestMethod("POST");
            conn.setInstanceFollowRedirects(false);
            conn.setUseCaches(false);
            conn.setConnectTimeout(15_000);
            conn.setReadTimeout(60_000);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setRequestProperty("Accept", "text/event-stream, application/json");
            conn.setRequestProperty("Authorization", "Bearer " + key);
            conn.setDoOutput(true);
            conn.setFixedLengthStreamingMode(payload.length);
            if (request.isCancelled()) return;
            try (OutputStream output = conn.getOutputStream()) {
                output.write(payload);
            }
            int status = conn.getResponseCode();
            if (status < 200 || status >= 300) throw new Failure(httpError(status));
            try (InputStream input = conn.getInputStream();
                 BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
                String type = conn.getContentType();
                if (type != null && type.toLowerCase(Locale.ROOT).contains("json")) {
                    StringBuilder json = new StringBuilder();
                    char[] buffer = new char[4096];
                    for (int count; (count = reader.read(buffer)) != -1; ) {
                        if (request.isCancelled()) return;
                        if (json.length() + count > MAX_JSON) throw new Failure("回复超过上限");
                        json.append(buffer, 0, count);
                    }
                    ChatStream stream = new ChatStream(sink);
                    stream.chunk(json.toString(), false);
                    stream.verify(false);
                } else {
                    ChatStream stream = new ChatStream(sink);
                    AiChatSse.read(reader, (event, data) -> {
                        if (request.isCancelled()) return false;
                        if ("error".equals(event)) throw new Failure("服务返回错误");
                        if ("[DONE]".equals(data.trim())) {
                            stream.finished = true;
                            return false;
                        }
                        if (!data.trim().isEmpty()) stream.chunk(data, true);
                        return true;
                    });
                    if (!request.isCancelled()) stream.verify(true);
                }
            }
        } catch (SocketTimeoutException e) {
            throw new Failure("连接超时");
        } catch (SSLException e) {
            throw new Failure("HTTPS 连接失败");
        } finally {
            request.release(conn);
            conn.disconnect();
        }
    }

    private static String normalizeEffort(String value) {
        if (value == null) return "off";
        String effort = value.trim().toLowerCase(Locale.ROOT);
        return effort.matches("[a-z][a-z0-9_-]{0,31}") ? effort : "off";
    }

    private static String mapReasoningEffort(String provider, String effort) {
        if (effort.equals("off")) return "none";
        if (provider.contains("deepseek")) return effort.equals("xhigh") ? "high" : effort;
        if (provider.contains("bigmodel") || provider.contains("zhipu") || provider.contains("glm")) {
            switch (effort) {
                case "low": return "low";
                case "medium": return "medium";
                default: return "high";
            }
        }
        return effort;
    }

    static final class ChatStream {
        private final Sink sink;
        private int length;
        private int reasoningLength;
        private boolean finished;

        ChatStream(Sink sink) { this.sink = sink; }

        void chunk(String data, boolean stream) throws IOException {
            try {
                JSONObject event = new JSONObject(data);
                if (event.has("error")) throw new Failure("服务返回错误");
                JSONArray choices = event.optJSONArray("choices");
                if (choices == null) return;
                JSONObject choice = choices.optJSONObject(0);
                if (choice == null) return;
                JSONObject message = choice.optJSONObject(stream ? "delta" : "message");
                if (stream && !choice.isNull("finish_reason")) finished = true;
                if (message == null) return;
                Object content = message.opt("content");
                if (content instanceof String && !((String) content).isEmpty()) {
                    String text = (String) content;
                    if (text.length() > MAX_REPLY - length) {
                        int end = MAX_REPLY - length;
                        if (end > 0 && Character.isHighSurrogate(text.charAt(end - 1))) end--;
                        if (end > 0) sink.text(text.substring(0, end));
                        throw new Failure("回复超过上限");
                    }
                    length += text.length();
                    sink.text(text);
                }
                Object reasoning = message.has("reasoning_content") ? message.opt("reasoning_content") : message.opt("reasoning");
                if (reasoning instanceof String && !((String) reasoning).isEmpty()) {
                    String text = (String) reasoning;
                    if (text.length() > MAX_REPLY - reasoningLength) {
                        int end = MAX_REPLY - reasoningLength;
                        if (end > 0 && Character.isHighSurrogate(text.charAt(end - 1))) end--;
                        if (end > 0) sink.reasoning(text.substring(0, end));
                        throw new Failure("思考内容超过上限");
                    }
                    reasoningLength += text.length();
                    sink.reasoning(text);
                }
            } catch (JSONException e) {
                throw new Failure("回复格式无效");
            }
        }

        void verify(boolean stream) throws Failure {
            if (stream && !finished) throw new Failure("回复中断");
            if (length == 0) throw new Failure("服务未返回文本");
        }
    }

    private static String httpError(int status) {
        if (status == 401 || status == 403) return "鉴权失败（HTTP " + status + "）";
        if (status == 404) return "地址或模型不存在（HTTP 404）";
        if (status == 429) return "服务限流（HTTP 429）";
        if (status >= 300 && status < 400) return "服务地址重定向（HTTP " + status + "）";
        return "请求失败（HTTP " + status + "）";
    }
}
