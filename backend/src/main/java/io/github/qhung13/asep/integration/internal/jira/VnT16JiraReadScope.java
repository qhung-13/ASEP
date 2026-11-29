package io.github.qhung13.asep.integration.internal.jira;

import io.github.qhung13.asep.integration.JiraTicketReader.Limits;
import io.github.qhung13.asep.integration.JiraTicketReader.Selection;
import io.github.qhung13.asep.integration.JiraTicketSnapshot;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static io.github.qhung13.asep.integration.internal.jira.JiraIssueJson.*;

/** Offline request and snapshot contract. Owns neither HTTP execution nor credentials. */
final class VnT16JiraReadScope {
    private static final String PROJECT_KEY = "FIXTURE";
    private final String issueKey;
    private final Selection selection;

    VnT16JiraReadScope() { this("FIXTURE-47"); }

    VnT16JiraReadScope(String issueKey) {
        String issueId = switch (issueKey) {
            case "FIXTURE-47" -> "91142";
            case "FIXTURE-48" -> "91150";
            default -> throw invalid();
        };
        this.issueKey = issueKey;
        this.selection = new Selection("00000000-0000-4000-8000-000000001001", "91002", issueId);
    }
    private static final String FIELDS = GuardedJiraHttpReader.FIELDS;
    static final Duration DEADLINE = Duration.ofSeconds(10);
    static final Limits LIMITS = new Limits(16384, 512, 4096, 8, 128);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    HttpRequest request() {
        URI endpoint = URI.create("https://api.atlassian.com/ex/jira/" + selection.siteId()
                + "/rest/api/3/issue/" + issueKey + "?fields=" + FIELDS + "&updateHistory=false");
        return HttpRequest.newBuilder(endpoint).timeout(DEADLINE)
                .header("Accept", "application/json").header("Accept-Encoding", "identity")
                .GET().build();
    }

    record Snapshot(Selection identity, String issueTypeId, String issueType, String statusId,
                    String status, String summary, String description, String fingerprint) {
        @Override public String toString() { return "VnT16JiraSnapshot[redacted]"; }
    }

    Snapshot decode(byte[] body) {
        if (body == null || body.length == 0 || body.length > LIMITS.responseBytes()) throw invalid();
        try {
            JsonNode root = parse(body);
            JsonNode fields = root.path("fields");
            JsonNode project = fields.path("project");
            JsonNode issueType = fields.path("issuetype");
            JsonNode status = fields.path("status");
            JsonNode subtask = issueType.path("subtask");
            if (!issueKey.equals(text(root.get("key"))) || !selection.issueId().equals(text(root.get("id")))
                    || !PROJECT_KEY.equals(text(project.get("key")))
                    || !selection.projectId().equals(text(project.get("id")))
                    || !subtask.isBoolean() || subtask.booleanValue() || !fields.has("description")) {
                throw invalid();
            }
            String typeId = numericId(issueType.get("id"));
            String statusId = numericId(status.get("id"));
            String typeName = checkedText(issueType.get("name"), 128);
            String statusName = checkedText(status.get("name"), 128);
            String summary = checkedText(fields.get("summary"), LIMITS.summaryBytes());
            String description = description(fields.get("description"), LIMITS);
            if (!StandardCharsets.UTF_8.newEncoder().canEncode(description)) throw invalid();

            // Fixed-order JSON tuple. Ignored Jira metadata, key order and raw formatting do not affect this digest.
            byte[] canonical = JSON.writeValueAsBytes(List.of("asep-jira-cloud-snapshot-v1", selection.siteId(),
                    selection.projectId(), PROJECT_KEY, selection.issueId(), issueKey,
                    typeId, typeName, statusId, statusName, summary, description));
            return new Snapshot(selection, typeId, typeName, statusId, statusName, summary, description,
                    JiraTicketSnapshot.sha256(canonical));
        } catch (RuntimeException failure) {
            throw invalid(); // Do not surface response data through parser exceptions.
        }
    }

    private static String numericId(JsonNode node) {
        String value = text(node);
        if (!value.matches("[1-9][0-9]{0,18}")) throw invalid();
        return value;
    }

    private static String checkedText(JsonNode node, int maximumBytes) {
        String value = text(node);
        bounded(value, maximumBytes);
        if (!StandardCharsets.UTF_8.newEncoder().canEncode(value)) throw invalid();
        return value;
    }
}
