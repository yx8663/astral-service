package com.astral.business.ai.provider;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.function.Consumer;

public interface AiProvider {

    ObjectNode capabilities();

    long maxAttachmentBytes();

    Turn stream(Turn previous, String instructions, ArrayNode tools, ObjectNode request, Consumer<String> onDelta);

    /** Responses 按响应 ID 续接，Chat Completions 保留有界的消息快照。 */
    final class Turn {
        public final String responseId;
        public final String text;
        public final ArrayNode calls;
        final ArrayNode history;

        Turn(String responseId, String text, ArrayNode calls, ArrayNode history) {
            this.responseId = responseId;
            this.text = text;
            this.calls = calls;
            this.history = history;
        }

        public Turn withText(String text) {
            return new Turn(responseId, text, calls, history);
        }
    }
}
