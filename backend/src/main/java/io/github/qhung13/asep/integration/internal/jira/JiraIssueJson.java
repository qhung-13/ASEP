package io.github.qhung13.asep.integration.internal.jira;

import io.github.qhung13.asep.integration.JiraReadException;
import io.github.qhung13.asep.integration.JiraTicketReader.Limits;
import java.nio.charset.StandardCharsets;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Shared JSON/ADF decoding for bounded Jira issue responses. */
final class JiraIssueJson {
    private JiraIssueJson() {}

    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    static JsonNode parse(byte[] body) { return JSON.readTree(body); }

    static String description(JsonNode description, Limits limits) {
        String normalized = "";
        if (description != null && !description.isNull()) {
            if (!description.isObject() || !"doc".equals(text(description.get("type")))
                    || !description.path("version").isInt() || description.path("version").intValue() != 1) throw invalid();
            StringBuilder result = new StringBuilder();
            adf(description, 0, new int[]{0}, result, limits);
            normalized = result.toString();
        }
        return normalized;
    }

    private static void adf(JsonNode node, int depth, int[] nodes, StringBuilder text, Limits limits) {
        if (!node.isObject() || depth > limits.adfDepth() || ++nodes[0] > limits.adfNodes()) throw invalid();
        String type = text(node.get("type"));
        switch (type) {
            case "text" -> {
                JsonNode value = node.get("text");
                if (value == null || !value.isString() || value.asString().isEmpty()) throw invalid();
                text.append(value.asString());
                if (node.has("content")) throw invalid();
            }
            case "hardBreak" -> {
                if (node.has("content") || node.has("text")) throw invalid();
                text.append('\n');
            }
            case "doc", "paragraph", "heading", "blockquote", "bulletList", "orderedList", "listItem", "codeBlock" -> {
                JsonNode content = node.get("content");
                // Jira omits content on blank paragraphs, headings and code blocks.
                if (content == null && java.util.Set.of("paragraph", "heading", "codeBlock").contains(type)) {
                    if (node.has("text")) throw invalid();
                    text.append('\n');
                    break;
                }
                if (content == null || !content.isArray()) throw invalid();
                for (JsonNode child : content) {
                    String childType = text(child.get("type"));
                    boolean allowed = switch (type) {
                        case "paragraph", "heading", "codeBlock" -> childType.equals("text") || childType.equals("hardBreak");
                        case "bulletList", "orderedList" -> childType.equals("listItem");
                        default -> java.util.Set.of("paragraph", "heading", "blockquote", "bulletList", "orderedList", "codeBlock").contains(childType);
                    };
                    if (!allowed) throw invalid();
                    adf(child, depth + 1, nodes, text, limits);
                }
                if (!"doc".equals(type) && !"text".equals(type)) text.append('\n');
            }
            default -> throw invalid(); // Media, cards and unknown node types cannot add capabilities.
        }
        bounded(text.toString(), limits.descriptionBytes());
    }

    static String text(JsonNode value) {
        if (value == null || !value.isString() || value.asString().isBlank()) throw invalid();
        return value.asString();
    }
    static void bounded(String text, int maximum) {
        if (text.getBytes(StandardCharsets.UTF_8).length > maximum || text.indexOf('\0') >= 0) throw invalid();
    }
    static JiraReadException invalid() { return new JiraReadException(JiraReadException.Reason.INVALID_RESPONSE); }
}
