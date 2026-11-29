package io.github.qhung13.asep.codedelivery;

import java.time.Clock;
import java.util.HashSet;
import java.util.Map;
import tools.jackson.databind.JsonNode;

import static io.github.qhung13.asep.codedelivery.WorkflowDashboard.*;

/** Bounded read of the ledger-bound MR and candidate pipelines. Remote links
 * and response text other than typed status/identity fields never reach the UI.
 */
final class WorkflowDashboardGitLab implements Remote {
    private static final String PAGE = "per_page=100&page=1";
    private final DeliveryHttpTransport reads;
    private final Clock clock;

    WorkflowDashboardGitLab(DeliveryHttpTransport reads, Clock clock) {
        this.reads = reads;
        this.clock = clock;
    }

    @Override public Snapshot read(Delivery delivery) {
        String project = "/api/v4/projects/" + delivery.projectId();
        String mrPath = project + "/merge_requests/" + delivery.mrIid();
        MergeState merge = MergeState.NOT_VERIFIED;
        try {
            JsonNode mr = json(get(mrPath));
            if (!identityMatches(mr, delivery)) return Snapshot.unverified();
            merge = switch (mr.path("state").asString()) {
                case "opened", "closed" -> MergeState.NOT_MERGED;
                case "merged" -> MergeState.MERGED;
                default -> MergeState.NOT_VERIFIED;
            };
            JsonNode head = mr.get("head_pipeline");
            if (head == null) return new Snapshot(Pipeline.unverified(), merge);
            if (!head.isNull()) return new Snapshot(pipeline(head, delivery), merge);

            return new Snapshot(observeBranchWhenNoMrPipeline(mrPath + "/pipelines", project + "/pipelines", delivery), merge);
        } catch (RuntimeException denied) {
            return new Snapshot(Pipeline.unverified(), merge);
        }
    }

    private Pipeline observeBranchWhenNoMrPipeline(String mrList, String branchList, Delivery delivery) {
        var params = Map.of("page", "1", "per_page", "100");
        JsonNode mrPipelines = completePage(mrList, PAGE, params);
        if (mrPipelines == null || !mrPipelines.isEmpty()) return Pipeline.unverified();
        String branchQuery = "sha=" + delivery.candidateSha()
                + "&ref=" + delivery.sourceBranch().replace("/", "%2F") + "&" + PAGE;
        JsonNode branchPipelines = completePage(branchList, branchQuery,
                Map.of("page", "1", "per_page", "100", "sha", delivery.candidateSha(), "ref", delivery.sourceBranch()));
        if (branchPipelines == null) return Pipeline.unverified();
        if (branchPipelines.isEmpty()) {
            return Pipeline.of(CiStatus.NO_PIPELINE, null, delivery.candidateSha(), clock.instant());
        }
        var seen = new HashSet<Long>();
        JsonNode newest = null;
        long latest = 0;
        for (JsonNode entry : branchPipelines) {
            Long id = positiveId(entry.path("id"));
            if (id == null || !seen.add(id) || !delivery.candidateSha().equals(entry.path("sha").asString())
                    || !delivery.sourceBranch().equals(entry.path("ref").asString())) return Pipeline.unverified();
            if (id > latest) {
                latest = id;
                newest = entry;
            }
        }
        return pipeline(newest, delivery);
    }

    private Pipeline pipeline(JsonNode head, Delivery delivery) {
        Long pipelineId = positiveId(head.path("id"));
        if (pipelineId == null || !delivery.candidateSha().equals(head.path("sha").asString())) {
            return Pipeline.unverified();
        }
        CiStatus status = switch (head.path("status").asString()) {
            case "created", "waiting_for_resource", "preparing", "pending", "running", "scheduled", "manual" -> CiStatus.PENDING;
            case "failed" -> CiStatus.FAILED;
            case "success" -> CiStatus.PASSED;
            default -> CiStatus.NOT_VERIFIED;
        };
        return status == CiStatus.NOT_VERIFIED ? Pipeline.unverified()
                : Pipeline.of(status, pipelineId, delivery.candidateSha(), clock.instant());
    }

    private static boolean identityMatches(JsonNode mr, Delivery delivery) {
        return mr.isObject() && Long.valueOf(delivery.projectId()).equals(positiveId(mr.path("project_id")))
                && Long.valueOf(delivery.projectId()).equals(positiveId(mr.path("source_project_id")))
                && Long.valueOf(delivery.projectId()).equals(positiveId(mr.path("target_project_id")))
                && delivery.mrIid().equals(positiveId(mr.path("iid")))
                && delivery.sourceBranch().equals(mr.path("source_branch").asString())
                && delivery.targetBranch().equals(mr.path("target_branch").asString())
                && delivery.candidateSha().equals(mr.path("sha").asString());
    }

    private static Long positiveId(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToLong() && value.asLong() > 0 ? value.asLong() : null;
    }

    private JsonNode completePage(String path, String query, Map<String,String> params) {
        var response = get(path + "?" + query);
        JsonNode listing = json(response);
        return listing.isArray() && GitLabDeliveryAdapter.completeFirstPage(listing.size(), response.headers(),
                reads.origin(), path, params, Map.of("id", "87786140", "order_by", "id", "sort", "desc"))
                ? listing : null;
    }

    private DeliveryHttpTransport.Response get(String path) {
        return reads.exchange("GET", path, null, new byte[0]);
    }

    private static JsonNode json(DeliveryHttpTransport.Response response) {
        String type = response.header("Content-Type");
        if (response.status() != 200 || type == null || !type.matches("(?i)application/json(?:;\\s*charset=utf-8)?")) {
            throw new IllegalStateException("GitLab observation unavailable");
        }
        return JdbcDeliveryLedger.JSON.readTree(response.body());
    }
}
