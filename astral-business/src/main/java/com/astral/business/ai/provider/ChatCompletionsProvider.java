package com.astral.business.ai.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.function.Consumer;

final class ChatCompletionsProvider extends StreamingProvider {

    ChatCompletionsProvider(String provider, String baseUrl, String model, String apiKey, AttachmentPolicy attachments) {
        super(provider, baseUrl, "/chat/completions", model, apiKey, attachments);
    }

    @Override
    public ObjectNode capabilities() {
        return attachments.capabilities(provider, "chat_completions");
    }

    @Override
    Reply prepare(ObjectNode body, Turn previous, String instructions, ObjectNode request, ArrayNode parts) {
        ArrayNode history = JSON.createArrayNode();
        if (previous != null) {
            history.addAll(previous.history);
        }
        ArrayNode messages = body.putArray("messages");
        messages.addObject().put("role", "system").put("content", instructions);
        messages.addAll(history);
        if (request.has("results")) {
            for (JsonNode result : request.path("results")) {
                ObjectNode tool = messages.addObject().put("role", "tool")
                        .put("tool_call_id", result.path("callId").asText()).put("content", result.path("output").toString());
                history.add(tool);
            }
        } else {
            String message = request.path("message").asText("");
            history.addObject().put("role", "user").put("content", message);
            messages.addObject().put("role", "user").set("content", content(message, parts));
        }
        return new ChatReply(history);
    }

    // 纯文本模型也能接收内联文件。图片和原始文件仅在显式启用时转为多模态消息。
    private JsonNode content(String message, ArrayNode parts) {
        StringBuilder text = new StringBuilder(message);
        ArrayNode content = JSON.createArrayNode();
        for (JsonNode part : parts) {
            switch (part.get("type").asText()) {
                case "input_text":
                    text.append(part.get("text").asText());
                    break;
                case "input_image":
                    content.addObject().put("type", "image_url").putObject("image_url").set("url", part.get("image_url"));
                    break;
                case "input_file":
                    ObjectNode file = content.addObject().put("type", "file").putObject("file");
                    file.set("filename", part.get("filename"));
                    file.set("file_data", part.get("file_data"));
                    break;
            }
        }
        if (content.isEmpty()) return JSON.getNodeFactory().textNode(text.toString());
        content.insertObject(0).put("type", "text").put("text", text.toString());
        return content;
    }

    private static final class ChatReply extends Reply {
        private final ArrayNode history;
        private final StringBuilder reasoning = new StringBuilder();
        private String finishReason;

        ChatReply(ArrayNode history) {
            this.history = history;
        }

        @Override
        boolean event(JsonNode data, Consumer<String> onDelta) {
            if (data == null) {
                require((calls.isEmpty() ? "stop" : "tool_calls").equals(finishReason));
                require(calls.isEmpty() || calls.lastKey() == calls.size() - 1);
                return true;
            }
            if (id == null) {
                id = data.path("id").textValue();
            }
            require(id != null && id.equals(data.path("id").textValue()));
            JsonNode choices = data.path("choices");
            if (choices.isArray() && choices.isEmpty()) {
                return false;
            }
            require(finishReason == null && choices.isArray() && choices.size() == 1);
            JsonNode choice = choices.get(0);
            JsonNode delta = choice.path("delta");
            emit(delta.path("content").asText(""), onDelta);
            reasoning.append(delta.path("reasoning_content").asText(""));
            JsonNode fragments = delta.path("tool_calls");
            require(!delta.hasNonNull("tool_calls") || fragments.isArray());
            for (JsonNode fragment : fragments) {
                JsonNode index = fragment.path("index");
                require(index.isInt() && index.intValue() >= 0);
                Call call = calls.computeIfAbsent(index.intValue(), ignored -> new Call());
                JsonNode function = fragment.path("function");
                if (fragment.hasNonNull("id")) {
                    require(fragment.get("id").isTextual() && (call.id.isEmpty() || call.id.equals(fragment.get("id").textValue())));
                    call.id = fragment.get("id").textValue();
                }
                require(!function.hasNonNull("name") || function.get("name").isTextual());
                require(!function.hasNonNull("arguments") || function.get("arguments").isTextual());
                call.name += function.path("name").asText("");
                call.arguments.append(function.path("arguments").asText(""));
            }
            finishReason = choice.path("finish_reason").textValue();
            return false;
        }

        @Override
        ArrayNode snapshot() {
            ObjectNode assistant = history.addObject().put("role", "assistant").put("content", text.toString());
            // 仅向返回这一扩展字段的上游续传；不作为回答下发到浏览器。
            if (reasoning.length() > 0) assistant.put("reasoning_content", reasoning.toString());
            if (!calls.isEmpty()) {
                ArrayNode tools = assistant.putArray("tool_calls");
                for (Call call : calls.values()) {
                    tools.addObject().put("type", "function").put("id", call.id).putObject("function")
                            .put("name", call.name).put("arguments", call.arguments.toString());
                }
            }
            // 按完整用户轮次裁剪，避免留下缺失 assistant.tool_calls 的孤立工具结果。
            int length = 0;
            int start = history.size();
            for (int i = history.size() - 1; i >= 0 && history.size() - i <= 64; i--) {
                JsonNode item = history.get(i);
                length += item.toString().length();
                if (length > 256 * 1024) {
                    break;
                }
                if ("user".equals(item.path("role").asText())) {
                    start = i;
                }
            }
            if (start == history.size()) {
                throw new IllegalStateException("本轮上下文超过模型会话上限");
            }
            ArrayNode kept = JSON.createArrayNode();
            for (int i = start; i < history.size(); i++) {
                kept.add(history.get(i));
            }
            return kept;
        }
    }
}
