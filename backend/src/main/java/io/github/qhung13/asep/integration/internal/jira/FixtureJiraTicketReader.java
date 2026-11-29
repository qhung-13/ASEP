package io.github.qhung13.asep.integration.internal.jira;

import io.github.qhung13.asep.integration.JiraReadException;
import io.github.qhung13.asep.integration.JiraTicketReader;
import io.github.qhung13.asep.integration.JiraTicketSnapshot;
import java.util.HashMap;
import java.util.Map;
import tools.jackson.databind.JsonNode;

import static io.github.qhung13.asep.integration.internal.jira.JiraIssueJson.*;

/** Offline transport only. No HTTP client, credential, Spring bean or production Jira wiring. */
public final class FixtureJiraTicketReader implements JiraTicketReader {
    public record Response(int status, String contentType, byte[] body) {
        public Response { body = body.clone(); }
        @Override public byte[] body() { return body.clone(); }
        @Override public String toString() { return "FixtureJiraResponse[redacted]"; }
    }
    // Transport and normalization are separate from the Application's eligibility
    // gate. Only a copied offline map can be installed through this constructor.
    private interface Transport { Response read(Selection selection); }
    private final Transport transport;

    public FixtureJiraTicketReader(Map<Selection, Response> fixtures) {
        Map<Selection, Response> copied = Map.copyOf(new HashMap<>(fixtures));
        this.transport = copied::get;
    }

    /** There is deliberately no opt-in switch that enables a live transport. */
    public static JiraTicketReader liveAccessDisabled() {
        return (selection, limits) -> { throw new JiraReadException(JiraReadException.Reason.LIVE_ACCESS_DISABLED); };
    }

    @Override public JiraTicketSnapshot read(Selection selection, Limits limits) {
        if (selection == null || limits == null) throw invalid();
        Response response = transport.read(selection);
        if (response == null || response.status() != 200) {
            throw new JiraReadException(JiraReadException.Reason.UNAVAILABLE);
        }
        byte[] body = response.body();
        if (!"application/json".equalsIgnoreCase(response.contentType()) || body.length > limits.responseBytes()) {
            throw invalid();
        }
        return normalize(selection, limits, body);
    }

    static JiraTicketSnapshot normalize(Selection selection, Limits limits, byte[] body) {
        try {
            JsonNode root = parse(body);
            if (!root.isObject() || !text(root.get("id")).equals(selection.issueId())) throw invalid();
            JsonNode fields = root.get("fields");
            if (fields == null || !fields.isObject()
                    || !text(fields.path("project").get("id")).equals(selection.projectId())) throw invalid();
            String summary = text(fields.get("summary"));
            bounded(summary, limits.summaryBytes());
            JsonNode subtask = fields.path("issuetype").get("subtask");
            if (subtask != null && (!subtask.isBoolean() || subtask.booleanValue())) throw invalid();
            String normalized = description(fields.get("description"), limits);
            return new JiraTicketSnapshot(selection, text(fields.path("issuetype").get("name")),
                    text(fields.path("status").get("name")), summary, normalized, JiraTicketSnapshot.sha256(body));
        } catch (RuntimeException failure) {
            throw invalid(); // Never retain the parser's raw source-bearing cause.
        }
    }

}
