package com.astral.business.ai;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 每个版本只整理一次可搜索字段。用户输入和选区的权重仅对当次请求有效。 */
final class SearchText {
    private static final Pattern TERM = Pattern.compile("[a-z0-9]+(?:\\.[a-z0-9]+)*|(?=([\\p{IsHan}]{2}))");
    private static final Pattern SCRIPT = Pattern.compile("脚本|script|行为逻辑|每帧|绑定事件|生命周期|onpick|afteranimation");
    private final String path;
    private final Set<String> keys = new HashSet<>();
    private final String body;

    SearchText(String path, String text, JsonNode... entries) {
        this.path = path.toLowerCase(Locale.ROOT);
        for (JsonNode entry : entries) {
            for (String key : new String[]{"name", "target", "method", "source"}) add(entry.path(key));
            for (String key : new String[]{"aliases", "keywords", "examples"}) {
                for (JsonNode value : entry.path(key)) add(value);
            }
        }
        if (!path.isEmpty()) keys.add(this.path.substring(this.path.lastIndexOf('.') + 1));
        body = this.path + " " + String.join(" ", keys) + " " + text.toLowerCase(Locale.ROOT);
    }

    private void add(JsonNode value) {
        if (value.isTextual() && !value.textValue().isEmpty() && !"sdk".equalsIgnoreCase(value.textValue())) {
            keys.add(value.textValue().toLowerCase(Locale.ROOT));
        }
    }

    static final class Query {
        final String message;
        final Set<String> terms;
        final Set<String> selection;
        final boolean script;

        Query(String message, JsonNode selection) {
            this.message = message.toLowerCase(Locale.ROOT);
            terms = terms(this.message);
            this.selection = terms((selection.path("type").asText() + " " + selection.path("name").asText())
                    .toLowerCase(Locale.ROOT));
            script = SCRIPT.matcher(this.message).find();
        }
    }

    int score(Query query) {
        // 完整路径压过短别名和全文命中，避免同名类方法或父级路径挤掉目标方法。
        int exact = !path.isEmpty() && contains(query.message, path) ? 2000 + Math.min(256, path.length()) : 0;
        if (exact == 0 && path.length() >= 5) {
            for (String term : query.terms) {
                if (near(term, path)) {
                    exact = 1200;
                    break;
                }
            }
        }
        if (exact == 0) {
            for (String key : keys) {
                if (contains(query.message, key)) {
                    exact = Math.max(exact, 500 + Math.min(128, key.length()));
                    continue;
                }
                if (exact > 0 || key.length() < 5 || key.length() > 64) continue;
                for (String term : query.terms) {
                    if (near(term, key)) {
                        exact = 100;
                        break;
                    }
                }
            }
        }
        return exact + 4 * overlap(query.terms) + overlap(query.selection);
    }

    // 只比较首次差异后的后缀，允许长标识符多写、漏写或错写一个字符。
    private static boolean near(String term, String key) {
        if (Math.abs(term.length() - key.length()) > 1) return false;
        int length = Math.min(term.length(), key.length());
        int i = 0;
        while (i < length && term.charAt(i) == key.charAt(i)) i++;
        if (i == length) return true;
        int suffix = length - i - (term.length() == key.length() ? 1 : 0);
        return term.regionMatches(term.length() - suffix, key, key.length() - suffix, suffix);
    }

    private static boolean contains(String message, String key) {
        if (key.isEmpty()) return false;
        for (int i = message.indexOf(key); i >= 0; i = message.indexOf(key, i + 1)) {
            int end = i + key.length();
            if (end + 1 < message.length() && message.charAt(end) == '.' && identifier(message.charAt(end + 1))) continue;
            if ((i == 0 || !identifier(message.charAt(i - 1))) && (end == message.length() || !identifier(message.charAt(end)))) {
                return true;
            }
        }
        return false;
    }

    private static boolean identifier(char c) {
        return c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '_';
    }

    private static Set<String> terms(String text) {
        Set<String> terms = new HashSet<>();
        Matcher matcher = TERM.matcher(text);
        while (matcher.find() && terms.size() < 128) {
            String term = matcher.group(1) == null ? matcher.group() : matcher.group(1);
            if (!term.equals("sdk")) terms.add(term);
        }
        return terms;
    }

    private int overlap(Set<String> terms) {
        int count = 0;
        for (String term : terms) if (body.contains(term)) count++;
        return count;
    }
}
