package com.astral.business.ai;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.commons.codec.digest.DigestUtils;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.util.ConcurrentLruCache;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

@Component
final class AiArtifacts {
    private final ObjectMapper json = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final StringRedisTemplate redis;
    // Redis 保存所有版本的原文。进程只复用最近四个版本的检索索引，避免每轮重建数千条文档。
    private final ConcurrentLruCache<String, ToolCatalog> catalogs = new ConcurrentLruCache<>(4, this::load);

    AiArtifacts(StringRedisTemplate redis) {
        this.redis = redis;
    }

    private String key(String version) {
        if (!version.matches("[0-9a-f]{64}")) throw AiException.invalid("AI 工具版本必须是 SHA-256 摘要");
        return "astral:ai:artifacts:" + version;
    }

    boolean exists(String version) {
        return Boolean.TRUE.equals(redis.hasKey(key(version)));
    }

    ToolCatalog get(String version) {
        if (catalogs.contains(version) && !exists(version)) {
            catalogs.remove(version);
            throw missing();
        }
        return catalogs.get(version);
    }

    static AiException missing() {
        return new AiException(HttpStatus.NOT_FOUND, "AI_ARTIFACT_NOT_FOUND", "该版本尚未发布");
    }

    private ToolCatalog load(String version) {
        String source = redis.opsForValue().get(key(version));
        if (source == null) throw missing();
        try {
            return verify(version, source, json.readTree(source));
        } catch (IOException | AiException error) {
            throw new AiException(HttpStatus.INTERNAL_SERVER_ERROR, "AI_ARTIFACT_INVALID", "Redis 中的 AI 能力表未通过版本校验");
        }
    }

    void publish(String source, JsonNode artifact) throws IOException {
        String version = artifact.path("aiArtifactVersion").asText();
        String key = key(version);
        verify(version, source, artifact);
        // 同一版本的完整清单、可调用清单和检索资料一次写入，多个浏览器并发发布时只保留首份。
        redis.opsForValue().setIfAbsent(key, source);
    }

    private ToolCatalog verify(String version, String source, JsonNode artifact) throws IOException {
        JsonNode meta = artifact.path("meta");
        if (artifact.size() != 5 || !version.equals(artifact.path("aiArtifactVersion").textValue())
                || meta.size() != (meta.has("aiArtifactVersion") ? 4 : 3)
                || (meta.has("aiArtifactVersion") && !version.equals(meta.get("aiArtifactVersion").textValue()))
                || !artifact.path("fullManifest").isArray() || !artifact.path("callableManifest").isArray()
                || !artifact.path("ragNdjson").isTextual() || !meta.path("sdkVersion").isTextual()) {
            throw AiException.invalid("工具清单或元数据缺失");
        }
        String manifestHash = manifestHash(source);
        String rag = artifact.get("ragNdjson").textValue();
        String ragHash = DigestUtils.sha256Hex(rag);
        String actual = DigestUtils.sha256Hex(meta.get("sdkVersion").asText() + ":" + manifestHash + ":" + ragHash);
        if (!version.equals(actual) || !manifestHash.equals(meta.path("manifestHash").asText())
                || !ragHash.equals(meta.path("ragHash").asText())) {
            throw AiException.invalid("工具清单、检索资料或版本摘要不匹配");
        }
        return new ToolCatalog(artifact.get("fullManifest"), artifact.get("callableManifest"), rag, json);
    }

    // 保留 JSON.stringify 的小数、转义和属性顺序，避免 Jackson 二次序列化改变签名。
    private String manifestHash(String source) throws IOException {
        Map<String, String> manifests = new HashMap<>();
        try (JsonParser parser = json.createParser(source)) {
            parser.nextToken();
            while (parser.nextToken() == JsonToken.FIELD_NAME) {
                String name = parser.getCurrentName();
                parser.nextToken();
                int start = (int) parser.getTokenLocation().getCharOffset();
                parser.skipChildren();
                if (name.equals("fullManifest") || name.equals("callableManifest")) {
                    manifests.put(name, source.substring(start, (int) parser.getCurrentLocation().getCharOffset()));
                }
            }
        }
        return DigestUtils.sha256Hex("[" + manifests.get("fullManifest") + "," + manifests.get("callableManifest") + "]");
    }
}
