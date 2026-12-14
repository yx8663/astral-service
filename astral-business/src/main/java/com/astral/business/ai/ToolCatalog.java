package com.astral.business.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 同一版本共享检索资料。只有通过两份清单交叉校验的工具可以进入模型函数列表。 */
final class ToolCatalog {
    static final String GET_SCHEMAS = "getToolSchemas";
    private final Map<String, Tool> tools = new LinkedHashMap<>();
    private final List<Document> documents = new ArrayList<>();

    ToolCatalog(JsonNode full, JsonNode callable, String rag, ObjectMapper json) throws IOException {
        Map<String, JsonNode> definitions = new HashMap<>();
        Map<String, JsonNode> apis = new LinkedHashMap<>();
        for (JsonNode entry : full) {
            if (!entry.path("enabled").isBoolean()) throw AiException.invalid("清单缺少启用状态");
            if ("sdk-api".equals(entry.path("kind").asText())) {
                String owner = entry.path("owner").asText();
                if (entry.has("name") || entry.path("enabled").asBoolean() || !hasText(entry, "id")
                        || !hasText(entry, "path") || !hasText(entry, "apiKind")
                        || !("sdk".equals(owner) || "third-party".equals(owner))
                        || !entry.path("description").isTextual() || !entry.path("signature").isTextual()
                        || !entry.path("source").isTextual() || apis.put(entry.get("id").textValue(), entry) != null) {
                    throw AiException.invalid("SDK 资料条目无效或标识重复");
                }
            } else if (!hasText(entry, "name") || !entry.get("name").textValue().matches("[a-zA-Z0-9_-]{1,64}")
                    || definitions.put(entry.get("name").textValue(), entry) != null) {
                throw AiException.invalid("工具名称无效或重复");
            }
        }
        for (JsonNode entry : callable) {
            String name = entry.path("name").asText();
            if (GET_SCHEMAS.equals(name)) throw AiException.invalid("工具名称与服务端 Schema 查询重名");
            if (!entry.equals(definitions.get(name)) || !entry.path("enabled").asBoolean()
                    || !entry.path("parameters").isObject() || !hasText(entry, "description")
                    || tools.putIfAbsent(name, new Tool(entry)) != null) {
                throw AiException.invalid("可调用工具不完整、重复或与完整清单不符");
            }
            // 旧版本只有工具。包含 SDK 索引的版本须把每个执行器绑定到同名的自有声明。
            if (!apis.isEmpty() && "sdk".equals(entry.path("dispatch").asText())) {
                JsonNode api = apis.get(entry.path("apiId").textValue());
                String target = entry.path("target").asText();
                String path = ("SDK".equals(target) ? "" : target + ".") + entry.path("method").asText();
                if (api == null || !"sdk".equals(api.get("owner").asText()) || !name.equals(api.path("toolName").asText())
                        || !path.equals(api.get("path").asText()) || !path.equals(entry.path("path").asText())
                        || !api.get("signature").equals(entry.path("signature"))) {
                    throw AiException.invalid("SDK 工具需要对应的自有 API 签名和目标");
                }
            }
        }
        for (String line : rag.split("\\r?\\n")) {
            if (line.trim().isEmpty()) continue;
            JsonNode row = json.readTree(line);
            String kind = row.path("kind").asText();
            if (!hasText(row, "text") || !hasText(row, "kind")) throw AiException.invalid("检索资料缺少类型或正文");
            if ("sdk".equals(kind)) {
                JsonNode api = apis.remove(row.path("apiId").textValue());
                if (api == null || !api.get("path").equals(row.path("path"))
                        || row.has("toolName") && !row.get("toolName").equals(api.path("toolName"))) {
                    throw AiException.invalid("SDK 检索资料重复或与清单不符");
                }
                addApi(api, row, definitions);
            } else {
                String name = toolName(row, definitions);
                boolean reference = "doc".equals(kind) || "example".equals(kind) || "script".equals(kind);
                if (row.has("apiId") || (!reference && !"api".equals(kind) && !"task".equals(kind))
                        || (name == null && !(reference && hasText(row, "path")))) {
                    throw AiException.invalid("检索资料缺少有效关联或类型错误");
                }
                String path = row.path("path").asText("");
                String text = row.get("text").textValue();
                documents.add(new Document(name, false, "script".equals(kind), new SearchText(path, text, row),
                        (name == null ? "" : name + " ") + (path.isEmpty() ? "" : path + " ") + text));
            }
        }
        // 没有附加资料的 API 仍能通过完整清单的路径、签名和说明检索。
        for (JsonNode api : apis.values()) addApi(api, api, definitions);
    }

    private static boolean hasText(JsonNode entry, String key) {
        return entry.path(key).isTextual() && !entry.get(key).textValue().trim().isEmpty();
    }

    private static String toolName(JsonNode entry, Map<String, JsonNode> definitions) {
        if (!entry.has("toolName")) return null;
        String name = entry.get("toolName").textValue();
        if (!definitions.containsKey(name)) throw AiException.invalid("检索资料关联了未知工具");
        return name;
    }

    private void addApi(JsonNode api, JsonNode row, Map<String, JsonNode> definitions) {
        String path = api.get("path").textValue();
        String name = toolName(api, definitions);
        if (name != null && definitions.get(name).has("apiId")
                && !api.get("id").equals(definitions.get(name).get("apiId"))) {
            throw AiException.invalid("SDK 资料与工具关联不一致");
        }
        String details = api.get("signature").asText() + " " + api.get("description").asText();
        String text = row.path("text").asText(details);
        String summary = api.get("owner").asText() + " " + path + " " + text;
        documents.add(new Document(name, true, false,
                new SearchText(path, details + " " + text + " " + api.get("source").asText(), api, row), summary));
    }

    static final class Selection {
        final ObjectNode directory = JsonNodeFactory.instance.objectNode();
        final Map<String, JsonNode> byName = new LinkedHashMap<>();
        final ArrayNode summaries = JsonNodeFactory.instance.arrayNode();

        void add(Tool tool) {
            if (byName.putIfAbsent(tool.name, tool.entry) == null) {
                directory.put(tool.name, tool.brief);
            }
        }

        ArrayNode functions(Set<String> loaded) {
            ArrayNode functions = JsonNodeFactory.instance.arrayNode();
            if (loaded.size() < byName.size()) {
                ObjectNode lookup = functions.addObject().put("name", GET_SCHEMAS)
                        .put("description", "按目录 ID 批量加载本任务所需的工具定义，后续可追加。单独调用，不执行场景操作。");
                ObjectNode parameters = lookup.putObject("parameters").put("type", "object").put("additionalProperties", false);
                parameters.putArray("required").add("ids");
                parameters.putObject("properties").putObject("ids").put("type", "array").put("minItems", 1)
                        .putObject("items").put("type", "string");
            }
            for (String name : loaded) functions.add(byName.get(name));
            return functions;
        }
    }

    private static final class Tool {
        final JsonNode entry;
        final String name;
        final String brief;
        final SearchText search;

        Tool(JsonNode entry) {
            this.entry = entry;
            name = entry.get("name").asText();
            String path = entry.path("path").asText(entry.has("method")
                    ? entry.path("target").asText() + "." + entry.path("method").asText() : name);
            String description = entry.get("description").asText();
            int end = description.indexOf('。');
            if (end >= 8) description = description.substring(0, end);
            brief = description.length() > 48 ? description.substring(0, 48) + "…" : description;
            search = new SearchText(path, entry.get("description").asText() + " " + entry.path("examples"), entry);
        }
    }

    private static final class Document {
        final String toolName;
        final boolean api;
        final boolean script;
        final SearchText search;
        final String summary;

        Document(String toolName, boolean api, boolean script, SearchText search, String summary) {
            this.toolName = toolName;
            this.api = api;
            this.script = script;
            this.search = search;
            this.summary = summary;
        }
    }

    Selection select(String message, JsonNode scene, int limit, int summaries) {
        SearchText.Query query = new SearchText.Query(message, scene.path("selection"));
        Map<Tool, Integer> candidates = new LinkedHashMap<>();
        Map<Document, Integer> references = new LinkedHashMap<>();
        for (Tool tool : tools.values()) {
            candidates.put(tool, tool.search.score(query));
        }
        for (Document doc : documents) {
            Tool tool = tools.get(doc.toolName);
            int score = doc.search.score(query);
            if (query.script && doc.script) score += 1000;
            if (score == 0) continue;
            references.put(doc, score);
            if (tool != null) candidates.merge(tool, score, Math::max);
        }
        Selection selected = new Selection();
        if (query.script) candidates.replaceAll((tool, score) -> tool.entry.path("script").asBoolean() ? score + 4000 : score);
        candidates.entrySet().stream().filter(item -> item.getValue() > 0)
                .sorted(Map.Entry.<Tool, Integer>comparingByValue().reversed())
                .limit(limit).forEach(item -> selected.add(item.getKey()));
        candidates.keySet().stream().filter(tool -> tool.entry.path("common").asBoolean()).forEach(selected::add);
        references.entrySet().stream().filter(item -> item.getKey().api || item.getKey().toolName == null
                        || selected.byName.containsKey(item.getKey().toolName))
                .sorted(Map.Entry.<Document, Integer>comparingByValue().reversed())
                .map(item -> item.getKey().summary.substring(0, Math.min(512, item.getKey().summary.length())))
                .distinct().limit(summaries).forEach(selected.summaries::add);
        // 检索只决定优先顺序和参考资料。后续步骤可能依赖用户没有直接提到的工具。
        tools.values().forEach(selected::add);
        return selected;
    }
}
