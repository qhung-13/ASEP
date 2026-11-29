package io.github.qhung13.asep.codedelivery;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** Owner-scoped read model of Java delivery facts and a current GitLab observation.
 * This model neither completes a Go workflow nor grants authority to send.
 */
final class WorkflowDashboard {
    enum CiStatus { NOT_VERIFIED, NO_PIPELINE, PENDING, FAILED, PASSED }
    enum MergeState { NOT_VERIFIED, NOT_MERGED, MERGED }

    record Pipeline(CiStatus status, String pipelineId, String candidateSha, String observedAt) {
        static Pipeline unverified() { return new Pipeline(CiStatus.NOT_VERIFIED, null, null, null); }
        static Pipeline of(CiStatus status, Long id, String sha, Instant at) {
            return new Pipeline(status, id == null ? null : id.toString(), sha, at.toString());
        }
    }
    record Snapshot(Pipeline ci, MergeState humanMerge) {
        static Snapshot unverified() { return new Snapshot(Pipeline.unverified(), MergeState.NOT_VERIFIED); }
    }

    record Delivery(UUID runId, UUID operationId, long projectId, String sourceBranch, String targetBranch,
                    String candidateSha, DeliveryRecord.State branchPush, DeliveryRecord.State draftMr,
                    boolean residualRace, long revision, Long mrIid) {
        Delivery {
            if (runId == null || operationId == null || projectId != 87786140L
                    || !("test/vn-t14/" + operationId).equals(sourceBranch) || !"main".equals(targetBranch)
                    || candidateSha == null || !candidateSha.matches("[0-9a-f]{40}")
                    || branchPush == null || draftMr == null || revision < 1 || mrIid != null && mrIid < 1) {
                throw new IllegalArgumentException("Invalid delivery observation identity");
            }
        }

        boolean observable() {
            return !residualRace && branchPush == DeliveryRecord.State.CONFIRMED
                    && draftMr == DeliveryRecord.State.CONFIRMED && mrIid != null;
        }
    }
    record View(Delivery delivery, Pipeline ci, MergeState humanMerge) {}
    interface Ledger { Optional<Delivery> find(UUID run, UUID operation); }
    interface Remote { Snapshot read(Delivery delivery); }

    private final Ledger ledger;
    private final Remote remote;
    WorkflowDashboard(Ledger ledger, Remote remote) {
        this.ledger = ledger;
        this.remote = remote;
    }

    Optional<View> read(UUID run, UUID operation) {
        return ledger.find(run, operation)
                .filter(d -> d.runId().equals(run) && d.operationId().equals(operation))
                .map(d -> {
                    Snapshot snapshot = d.observable() ? remote.read(d) : Snapshot.unverified();
                    Pipeline ci = snapshot.ci();
                    if (!d.candidateSha().equals(ci.candidateSha())) ci = Pipeline.unverified();
                    return new View(d, ci, snapshot.humanMerge());
                });
    }
}
