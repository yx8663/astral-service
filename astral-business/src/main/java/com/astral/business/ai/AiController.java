package com.astral.business.ai;

import com.astral.business.ai.provider.AiProvider;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.commons.io.IOUtils;
import org.apache.commons.io.input.BoundedInputStream;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.servlet.http.HttpSession;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CancellationException;

@RestController
@RequestMapping("/ai")
public class AiController {
    private final ObjectMapper json = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    private final AiProvider provider;
    private final AiArtifacts artifacts;
    private final AiSessions sessions;
    private final long chatLimit;
    private final int candidates;
    private final int summaries;

    AiController(AiProvider provider, AiArtifacts artifacts, AiSessions sessions,
                 @Value("${astral.ai.candidate-limit:8}") int candidates,
                 @Value("${astral.ai.summary-limit:3}") int summaries) {
        this.provider = provider;
        this.artifacts = artifacts;
        this.sessions = sessions;
        chatLimit = 1024 * 1024 + provider.maxAttachmentBytes();
        this.candidates = candidates;
        this.summaries = summaries;
    }

    @GetMapping("/capabilities")
    public ObjectNode capabilities() {
        return provider.capabilities();
    }

    @PostMapping(value = "/artifacts/register", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Boolean> register(HttpServletRequest request) throws IOException {
        String version = body(request, 1024 * 1024).path("aiArtifactVersion").asText();
        if (!artifacts.exists(version)) {
            request.getSession().setAttribute("ai.publish." + version, true);
            throw AiArtifacts.missing();
        }
        HttpSession browser = request.getSession(false);
        if (browser != null) browser.removeAttribute("ai.publish." + version);
        return Collections.singletonMap("registered", true);
    }

    @PostMapping(value = "/artifacts/publish", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Boolean> publish(HttpServletRequest request) throws IOException {
        HttpSession browser = request.getSession(false);
        if (browser == null || "cross-site".equals(request.getHeader("Sec-Fetch-Site"))) {
            throw new AiException(HttpStatus.FORBIDDEN, "AI_PUBLISH_FORBIDDEN", "当前请求无权发布 AI 能力表");
        }
        String source = new String(read(request, 32 * 1024 * 1024), StandardCharsets.UTF_8);
        JsonNode artifact = json.readTree(source);
        String version = artifact.path("aiArtifactVersion").asText();
        // 另一标签页可能已经完成同版注册。迟到的重复上传仍需校验内容，且只能执行 SET NX。
        if (browser.getAttribute("ai.publish." + version) == null && !artifacts.exists(version)) {
            throw new AiException(HttpStatus.FORBIDDEN, "AI_PUBLISH_FORBIDDEN", "请先在当前浏览器注册该版本");
        }
        artifacts.publish(source, artifact);
        return Collections.singletonMap("published", true);
    }

    @PostMapping("/chat/stream")
    public void chat(HttpServletRequest request, HttpServletResponse response) throws IOException {
        stream(request, response, false);
    }

    @PostMapping("/chat/tool-result/stream")
    public void resume(HttpServletRequest request, HttpServletResponse response) throws IOException {
        stream(request, response, true);
    }

    @PostMapping("/chat/stop")
    public Map<String, String> stop(HttpServletRequest request) throws IOException {
        ObjectNode input = body(request, 1024 * 1024);
        return Collections.singletonMap("sessionId", sessions.stop(request.getSession().getId(), input));
    }

    private void stream(HttpServletRequest request, HttpServletResponse response, boolean continuation) throws IOException {
        ObjectNode input = body(request, continuation ? 2 * 1024 * 1024 : chatLimit);
        if (continuation) {
            input.retain("sessionId", "responseId", "aiArtifactVersion", "results");
        } else {
            input.retain("sessionId", "messageId", "message", "aiArtifactVersion", "sceneContext", "visualAttachments", "fileAttachments");
            if (!input.path("message").isTextual() || input.get("message").asText().trim().isEmpty()
                    || input.get("message").asText().length() > 32768 || input.path("sceneContext").toString().length() > 32768) {
                throw AiException.invalid("请输入有效消息并检查场景上下文长度");
            }
        }
        String version = input.path("aiArtifactVersion").asText();
        // 工具回传沿用会话中已确定的工具和版本，不重新检索，也不依赖 Redis 仍保留这一批资料。
        ToolCatalog catalog = continuation ? null : artifacts.get(version);
        AiSession session = sessions.acquire(request.getSession().getId(), version, input, continuation);
        response.setContentType("text/event-stream;charset=UTF-8");
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Accel-Buffering", "no");
        try {
            send(response, "meta", json.createObjectNode()
                    .put("sessionId", input.get("sessionId").asText())
                    .put("requestId", UUID.randomUUID().toString())
                    .put("traceId", UUID.randomUUID().toString())
                    .put("turnType", continuation ? "tool_result" : "user"));
            send(response, "status", Collections.singletonMap("phase", "thinking"));
            ToolCatalog.Selection selection = continuation ? null : catalog.select(
                    input.get("message").asText(), input.get("sceneContext"), candidates, summaries);
            AiProvider.Turn turn = session.run(provider, input, selection,
                    delta -> send(response, "assistant_delta", Collections.singletonMap("delta", delta)));
            send(response, "assistant_done", Collections.singletonMap("text", turn.text));
            if (!turn.calls.isEmpty()) send(response, "tool_calls", turn.calls);
            send(response, "done", Collections.singletonMap("terminalState",
                    turn.calls.isEmpty() ? "completed" : "awaiting_tool_result"));
        } catch (CancellationException stopped) {
            // 浏览器已终止旧流，无需写入结束事件。
        } catch (AiException error) {
            send(response, "error", error.body());
        } catch (IllegalArgumentException error) {
            send(response, "error", AiException.invalid(error.getMessage()).body());
        } catch (IllegalStateException error) {
            send(response, "error", new AiException(HttpStatus.BAD_GATEWAY, "AI_PROVIDER_ERROR", error.getMessage()).body());
        } catch (UncheckedIOException disconnected) {
            throw disconnected.getCause();
        } catch (RuntimeException error) {
            send(response, "error", new AiException(HttpStatus.INTERNAL_SERVER_ERROR, "AI_STREAM_ERROR", "对话处理失败").body());
        } finally {
            sessions.release(session);
        }
    }

    private void send(HttpServletResponse response, String name, Object data) {
        try {
            String event = "event: " + name + "\ndata: " + json.writeValueAsString(data) + "\n\n";
            response.getOutputStream().write(event.getBytes(StandardCharsets.UTF_8));
            response.flushBuffer();
        } catch (IOException disconnected) {
            throw new UncheckedIOException(disconnected);
        }
    }

    // 读取原始请求，避免 MVC 调试日志记录附件，并保留前端用于摘要计算的 JSON 字节。
    private byte[] read(HttpServletRequest request, long limit) throws IOException {
        BoundedInputStream stream = BoundedInputStream.builder()
                .setInputStream(request.getInputStream()).setMaxCount(limit + 1).get();
        byte[] bytes = IOUtils.toByteArray(stream);
        if (bytes.length > limit) throw new AiException(HttpStatus.PAYLOAD_TOO_LARGE, "AI_PAYLOAD_TOO_LARGE", "请求体过大");
        return bytes;
    }

    private ObjectNode body(HttpServletRequest request, long limit) throws IOException {
        JsonNode body = json.readTree(read(request, limit));
        if (!body.isObject()) throw AiException.invalid("请求格式错误");
        return (ObjectNode) body;
    }

    @ExceptionHandler(AiException.class)
    ResponseEntity<Map<String, String>> error(AiException error) {
        return ResponseEntity.status(error.status).body(error.body());
    }

    @ExceptionHandler(JsonProcessingException.class)
    ResponseEntity<Map<String, String>> invalidJson() {
        return error(AiException.invalid("JSON 格式无效"));
    }

    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<Map<String, String>> redisUnavailable() {
        return error(new AiException(HttpStatus.SERVICE_UNAVAILABLE, "AI_REDIS_UNAVAILABLE", "AI 能力表存储不可用，请检查 Redis 连接"));
    }
}
