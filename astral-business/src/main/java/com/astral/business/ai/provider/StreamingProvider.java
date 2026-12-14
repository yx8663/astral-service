package com.astral.business.ai.provider;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;

abstract class StreamingProvider implements AiProvider {
    static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    private final String endpoint;
    private final String model;
    private final String apiKey;
    final String provider;
    final AttachmentPolicy attachments;

    StreamingProvider(String provider, String baseUrl, String path, String model, String apiKey, AttachmentPolicy attachments) {
        this.provider = provider;
        this.endpoint = (baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl) + path;
        this.model = model;
        this.apiKey = apiKey;
        this.attachments = attachments;
    }

    abstract Reply prepare(ObjectNode body, Turn previous, String instructions, ObjectNode request, ArrayNode parts);

    @Override
    public long maxAttachmentBytes() {
        return attachments.maxEncodedBytes();
    }

    @Override
    public Turn stream(Turn previous, String instructions, ArrayNode tools, ObjectNode request, Consumer<String> onDelta) {
        ArrayNode parts = attachments.parts(request);
        if (apiKey.trim().isEmpty() || apiKey.indexOf('\n') >= 0 || apiKey.indexOf('\r') >= 0) {
            throw new IllegalStateException("AI 提供商密钥缺失或格式错误");
        }
        ObjectNode body = JSON.createObjectNode().put("model", model).put("stream", true);
        Reply reply = prepare(body, previous, instructions, request, parts);
        if (!tools.isEmpty()) {
            ArrayNode functions = body.putArray("tools");
            for (JsonNode tool : tools) {
                ObjectNode function = functions.addObject().put("type", "function");
                if (body.has("messages")) {
                    function = function.putObject("function");
                } else {
                    // 保留清单中的可选参数语义。
                    function.put("strict", false);
                }
                function.set("name", tool.get("name"));
                function.set("description", tool.get("description"));
                function.set("parameters", tool.get("parameters"));
            }
        }

        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(endpoint).openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(10000);
            connection.setReadTimeout(90000);
            connection.setRequestMethod("POST");
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setRequestProperty("Accept", "text/event-stream");
            connection.setRequestProperty("Authorization", "Bearer " + apiKey);
            connection.setDoOutput(true);
            byte[] payload = JSON.writeValueAsBytes(body);
            connection.setFixedLengthStreamingMode(payload.length);
            try (OutputStream stream = connection.getOutputStream()) {
                stream.write(payload);
            }
            int status = connection.getResponseCode();
            if (status != 200) {
                throw new IllegalStateException("AI 提供商请求失败，HTTP " + status);
            }
            try (BufferedReader input = new BufferedReader(new InputStreamReader(
                    connection.getInputStream(), StandardCharsets.UTF_8.newDecoder()))) {
                return reply.read(input, onDelta);
            }
        } catch (IOException ex) {
            // 上游错误正文和 JSON 解析异常可能含请求原文。
            throw new IllegalStateException("AI 提供商连接中断或响应格式无效");
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    abstract static class Reply {
        String id;
        final StringBuilder text = new StringBuilder();
        final TreeMap<Integer, Call> calls = new TreeMap<>();

        abstract boolean event(JsonNode data, Consumer<String> onDelta);
        ArrayNode snapshot() {
            return null;
        }

        Turn read(BufferedReader input, Consumer<String> onDelta) throws IOException {
            StringBuilder data = new StringBuilder();
            String line;
            int size = 0;
            while ((line = input.readLine()) != null) {
                size += line.length();
                require(size <= 8 * 1024 * 1024);
                if (line.startsWith("data:")) {
                    if (data.length() > 0) {
                        data.append('\n');
                    }
                    data.append(line.substring(5).trim());
                } else if (line.isEmpty() && data.length() > 0) {
                    JsonNode chunk = "[DONE]".contentEquals(data) ? null : JSON.readTree(data.toString());
                    require(chunk == null || chunk.isObject() && !chunk.hasNonNull("error"));
                    if (event(chunk, onDelta)) {
                        return finish();
                    }
                    data.setLength(0);
                }
            }
            throw new IllegalStateException("AI 提供商未完整返回本轮响应");
        }

        void emit(String delta, Consumer<String> onDelta) {
            if (!delta.isEmpty()) {
                text.append(delta);
                onDelta.accept(delta);
            }
        }

        private Turn finish() throws IOException {
            require(id != null && !id.trim().isEmpty() && (text.length() != 0 || !calls.isEmpty()));
            Set<String> ids = new HashSet<>();
            ArrayNode result = JSON.createArrayNode();
            for (Call call : calls.values()) {
                require(!call.id.trim().isEmpty() && ids.add(call.id) && !call.name.trim().isEmpty());
                JsonNode arguments = JSON.readTree(call.arguments.toString());
                require(arguments.isObject());
                result.addObject().put("callId", call.id).put("name", call.name).set("arguments", arguments);
            }
            return new Turn(id, text.toString(), result, snapshot());
        }
    }

    static final class Call {
        String id = "";
        String name = "";
        final StringBuilder arguments = new StringBuilder();
    }

    static void require(boolean condition) {
        if (!condition) {
            throw new IllegalStateException("AI 提供商返回了无效或不完整的响应");
        }
    }
}
