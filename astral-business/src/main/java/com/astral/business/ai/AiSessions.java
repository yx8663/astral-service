package com.astral.business.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@Component
final class AiSessions {
    private final Map<String, AiSession> sessions = new HashMap<>();
    private final int capacity;
    private final long idleNanos;

    AiSessions(@Value("${astral.ai.session-capacity:256}") int capacity,
               @Value("${astral.ai.session-ttl-minutes:30}") int minutes) {
        this.capacity = capacity;
        idleNanos = TimeUnit.MINUTES.toNanos(minutes);
    }

    synchronized AiSession acquire(String browserId, String version, ObjectNode request, boolean continuation) {
        String id = required(request, "sessionId");
        JsonNode context = request.path("sceneContext");
        String project = continuation ? null : required(context, "projectId");
        String scene = continuation ? null : required(context, "sceneId");
        long now = System.nanoTime();
        sessions.values().removeIf(item -> !item.busy && now - item.lastUsed >= idleNanos);
        AiSession session = sessions.get(id);
        if (session == null) {
            if (continuation) throw AiException.conflict("会话不存在或已过期");
            if (sessions.size() >= capacity) {
                throw new AiException(HttpStatus.TOO_MANY_REQUESTS, "AI_SESSION_LIMIT", "会话已满，请稍后再试");
            }
            session = new AiSession(browserId, version, project, scene);
            sessions.put(id, session);
        }
        if (!session.browserId.equals(browserId) || !session.version.equals(version)
                || (!continuation && (!session.project.equals(project) || !session.scene.equals(scene)))) {
            throw AiException.conflict("浏览器会话、场景、项目或工具版本与会话不符");
        }
        if (session.busy) throw AiException.conflict("该会话正在处理请求");
        session.busy = true;
        return session;
    }

    synchronized void release(AiSession session) {
        session.lastUsed = System.nanoTime();
        session.busy = false;
    }

    synchronized String stop(String browserId, ObjectNode request) {
        String id = required(request, "sessionId");
        String version = required(request, "aiArtifactVersion");
        AiSession session = sessions.get(id);
        String nextId = UUID.randomUUID().toString();
        if (session == null) return nextId;
        if (!session.browserId.equals(browserId) || !session.version.equals(version)) {
            throw AiException.conflict("浏览器会话或工具版本不符");
        }
        sessions.remove(id);
        sessions.put(nextId, session.stop());
        return nextId;
    }

    private static String required(JsonNode request, String field) {
        JsonNode value = request.path(field);
        if (!value.isTextual() || value.textValue().trim().isEmpty() || value.textValue().length() > 256) {
            throw AiException.invalid("缺少有效的 " + field);
        }
        return value.textValue();
    }
}
