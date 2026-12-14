package com.astral.business.ai.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.function.Consumer;

final class ResponsesProvider extends StreamingProvider {

    ResponsesProvider(String provider, String baseUrl, String model, String apiKey, AttachmentPolicy attachments) {
        super(provider, baseUrl, "/responses", model, apiKey, attachments);
    }

    @Override
    public ObjectNode capabilities() {
        return attachments.capabilities(provider, "responses");
    }

    @Override
    Reply prepare(ObjectNode body, Turn previous, String instructions, ObjectNode request, ArrayNode parts) {
        body.put("instructions", instructions);
        if (previous != null) {
            body.put("previous_response_id", previous.responseId);
        }
        ArrayNode input = body.putArray("input");
        if (request.has("results")) {
            for (JsonNode result : request.path("results")) {
                input.addObject().put("type", "function_call_output").put("call_id", result.path("callId").asText())
                        .put("output", result.path("output").toString());
            }
        } else {
            ArrayNode content = input.addObject().put("role", "user").putArray("content");
            content.addObject().put("type", "input_text").put("text", request.path("message").asText(""));
            content.addAll(parts);
        }
        return new ResponsesReply();
    }

    private static final class ResponsesReply extends Reply {
        @Override
        boolean event(JsonNode data, Consumer<String> onDelta) {
            require(data != null);
            JsonNode item = data.path("item");
            switch (data.path("type").asText()) {
                case "error":
                case "response.failed":
                case "response.incomplete":
                    throw new IllegalStateException("AI 提供商未完成本轮响应");
                case "response.output_text.delta":
                case "response.refusal.delta":
                    emit(data.path("delta").asText(""), onDelta);
                    break;
                case "response.output_item.added":
                case "response.output_item.done":
                    if ("function_call".equals(item.path("type").asText())) {
                        merge(data.path("output_index").asInt(-1), item);
                    }
                    break;
                case "response.function_call_arguments.delta":
                    Call call = calls.get(data.path("output_index").asInt(-1));
                    require(call != null && data.path("delta").isTextual());
                    call.arguments.append(data.get("delta").textValue());
                    break;
                case "response.completed":
                    JsonNode response = data.path("response");
                    require("completed".equals(response.path("status").asText()) && !response.hasNonNull("error"));
                    id = response.path("id").textValue();
                    JsonNode output = response.path("output");
                    require(output.isArray());
                    int count = 0;
                    StringBuilder finalText = new StringBuilder();
                    for (int i = 0; i < output.size(); i++) {
                        JsonNode result = output.get(i);
                        if ("function_call".equals(result.path("type").asText())) {
                            merge(i, result);
                            count++;
                        } else if ("message".equals(result.path("type").asText())) {
                            for (JsonNode part : result.path("content")) {
                                finalText.append(part.path("text").asText("")).append(part.path("refusal").asText(""));
                            }
                        }
                    }
                    require(calls.size() == count);
                    if (finalText.length() > 0) {
                        if (text.length() == 0) onDelta.accept(finalText.toString());
                        text.setLength(0);
                        text.append(finalText);
                    }
                    return true;
                default:
                    break;
            }
            return false;
        }

        private void merge(int index, JsonNode item) {
            require(index >= 0 && item.path("call_id").isTextual() && item.path("name").isTextual()
                    && item.path("arguments").isTextual());
            Call call = calls.computeIfAbsent(index, ignored -> new Call());
            String callId = item.get("call_id").textValue();
            String name = item.get("name").textValue();
            String arguments = item.get("arguments").textValue();
            require((call.id.isEmpty() || call.id.equals(callId)) && (call.name.isEmpty() || call.name.equals(name)));
            call.id = callId;
            call.name = name;
            if (call.arguments.length() == 0) {
                call.arguments.append(arguments);
            } else {
                require(arguments.contentEquals(call.arguments));
            }
        }
    }
}
