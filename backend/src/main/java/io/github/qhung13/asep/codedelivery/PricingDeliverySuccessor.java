package io.github.qhung13.asep.codedelivery;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import static io.github.qhung13.asep.codedelivery.DeliveryRecord.State.*;

/** One successor of an existing pricing delivery, with a distinct Owner approval digest. */
record PricingDeliverySuccessor(String originalRequestHash, long ledgerRevision,
        TestProjectDeliveryRequest request, String enrollmentSha256, String reviewSha256, Instant expiresAt) {
    static final String SCHEDULE = "one-bounded-jira-read-before-each-first-send;withhold-mr-201-and-one-observation;get-only-reconcile";

    PricingDeliverySuccessor {
        if (!digest(originalRequestHash) || !digest(enrollmentSha256) || !digest(reviewSha256)
                || request == null || originalRequestHash.equals(request.bodyHash())
                || ledgerRevision < 2 || expiresAt == null) throw ProtectedDeliveryRuntime.denied();
    }

    String bodyHash() {
        return DeliveryIntent.hash(List.of("asep.vn-t16.pricing-delivery-successor.v1",
                originalRequestHash, Long.toString(ledgerRevision), request.bodyHash(),
                enrollmentSha256, reviewSha256, Long.toString(expiresAt.getEpochSecond()),
                Integer.toString(expiresAt.getNano()), SCHEDULE));
    }

    void requireIdentity(TestProjectDeliveryRequest original) {
        var fresh = request;
        if (!PricingDeliveryProfile.selected(original) || !originalRequestHash.equals(original.bodyHash())
                || !fresh.operationId().equals(original.operationId()) || !fresh.runId().equals(original.runId())
                || !fresh.attemptId().equals(original.attemptId()) || fresh.runVersion() != original.runVersion()
                || !fresh.policyId().equals(original.policyId())
                || (fresh.policyEpoch()!=original.policyEpoch() && fresh.policyEpoch()-1!=original.policyEpoch())
                || !fresh.baseSha().equals(original.baseSha()) || !fresh.expectedTargetSha().equals(original.expectedTargetSha())
                || !fresh.candidateCommitSha().equals(original.candidateCommitSha())
                || !fresh.candidateTreeSha().equals(original.candidateTreeSha())
                || !fresh.manifestSha256().equals(original.manifestSha256())
                || !fresh.verifierProfileSha256().equals(original.verifierProfileSha256())
                || !fresh.safeCiProfileSha256().equals(original.safeCiProfileSha256())
                || fresh.ownerGrantId().equals(original.ownerGrantId())
                || Set.of(original.sealReceiptId(), original.verificationReceiptId()).contains(fresh.sealReceiptId())
                || Set.of(original.sealReceiptId(), original.verificationReceiptId()).contains(fresh.verificationReceiptId())) {
            throw ProtectedDeliveryRuntime.denied();
        }
    }

    void requireCheckpoint(TestProjectDeliveryRecord original, Clock clock) {
        requireIdentity(original.request());
        requireCurrent(clock);
        if (original.revision() != ledgerRevision || original.pushClaimed() || original.mrClaimed()
                || original.residualRace() || original.lastConfirmedPushHead() != null
                || !original.knownMrIids().isEmpty() || original.push() != PLANNED
                || (original.mergeRequest() != MANUAL_RECONCILIATION_REQUIRED && original.mergeRequest() != PLANNED)) {
            throw ProtectedDeliveryRuntime.denied();
        }
    }

    void requireCurrent(Clock clock) {
        Instant now = clock.instant();
        if (!expiresAt.isAfter(now) || expiresAt.isAfter(now.plusSeconds(300))) {
            throw ProtectedDeliveryRuntime.denied();
        }
    }

    private static boolean digest(String value) {
        return value != null && value.matches("[0-9a-f]{64}");
    }
}
