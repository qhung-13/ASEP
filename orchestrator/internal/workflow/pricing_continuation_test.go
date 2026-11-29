package workflow

import (
	"strings"
	"testing"
	"time"
)

func pricingFixture() (PricingContinuationProof, VnT16Candidate, time.Time) {
	now := time.Date(2026, 11, 25, 0, 0, 0, 0, time.UTC)
	id := func(n string) string { return "00000000-0000-4000-8000-00000000000" + n }
	old := VnT16Candidate{Schema: "asep.vn-t16.candidate.v1", RunID: id("1"), AttemptID: id("2"), RunVersion: 3, PolicyID: VnT16ExecutionPolicy, PolicyEpoch: 1, SourceFingerprint: strings.Repeat("a", 64), BaseSHA: vnT16Base, CommitSHA: strings.Repeat("b", 40), TreeSHA: strings.Repeat("c", 40), ManifestSHA256: strings.Repeat("d", 64), Path: "src/pricing.js"}
	r := DeliveryRequest{OperationID: id("3"), RunID: old.RunID, AttemptID: old.AttemptID, RunVersion: 6, OwnerGrantID: id("4"), PolicyID: old.PolicyID, PolicyEpoch: 1, BaseSHA: old.BaseSHA, ExpectedTargetSHA: old.BaseSHA, CandidateCommitSHA: old.CommitSHA, CandidateTreeSHA: old.TreeSHA, SealReceiptID: id("5"), VerificationReceiptID: id("6"), VerifierProfileSHA256: PricingVerifierProfile, SafeCIProfileSHA256: strings.Repeat("e", 64)}
	p := PricingContinuationProof{Schema: "asep.vn-t16.pricing-continuation.v1", HistoricalEvidenceID: id("7"), HistoricalManifestSHA256: old.ManifestSHA256, SourceFingerprint: old.SourceFingerprint, BlobSHA: strings.Repeat("f", 40), ContentSHA256: strings.Repeat("1", 64)}
	r.ManifestSHA256 = contractHash([]string{"asep.vn-t16.pricing-delivery-manifest.v1", "87786140", r.RunID, r.AttemptID, r.BaseSHA, r.ExpectedTargetSHA, r.CandidateCommitSHA, r.CandidateTreeSHA, "src/pricing.js", "100644", p.BlobSHA, p.ContentSHA256, pricingHarness, pricingImage})
	p.Request = r
	p.Seal = CandidateSeal{ReceiptID: r.SealReceiptID, RunID: r.RunID, AttemptID: r.AttemptID, BaseSHA: r.BaseSHA, CommitSHA: r.CandidateCommitSHA, TreeSHA: r.CandidateTreeSHA, ManifestSHA256: r.ManifestSHA256, WriterStoppedAt: now.Add(-time.Hour), SealedAt: now.Add(-2 * time.Second), ExpiresAt: now.Add(298 * time.Second)}
	p.Verification = CandidateVerification{ReceiptID: r.VerificationReceiptID, RunID: r.RunID, AttemptID: r.AttemptID, SealReceiptID: r.SealReceiptID, ManifestSHA256: r.ManifestSHA256, ProfileSHA256: PricingVerifierProfile, HarnessSHA256: pricingHarness, ImageSHA256: pricingImage, LogsSHA256: strings.Repeat("2", 64), Discovered: 8, Executed: 8, IssuedAt: now.Add(-time.Second), ExpiresAt: now.Add(299 * time.Second)}
	hash, _ := r.Hash()
	p.OwnerReview = PricingOwnerReview{Schema: "asep.vn-t16.owner-pricing-review.v1", RequestHash: hash, Rubric: PricingReviewRubric, Principal: "asep_owner_fixture", ReviewerUID: 992, ReviewedAt: now, Checks: append([]string(nil), pricingChecks...)}
	return p, old, now
}
func TestPricingContinuationFreshProofPreservesHistoricalIdentity(t *testing.T) {
	p, old, now := pricingFixture()
	if err := validatePricingProof(p, old, now); err != nil {
		t.Fatal(err)
	}
	scope := PricingReviewScope{Request: p.Request, HistoricalEvidenceID: p.HistoricalEvidenceID, ExpiresAt: now.Add(10 * time.Minute)}
	if !scope.valid(now) {
		t.Fatal("review scope rejected")
	}
	scope.ExpiresAt = now.Add(2 * time.Hour)
	if scope.valid(now) {
		t.Fatal("unbounded continuation accepted")
	}
	if p.Seal.WriterStoppedAt != now.Add(-time.Hour) {
		t.Fatal("historical stop changed")
	}
}
func TestPricingContinuationRejectsStaleUnboundOrAgentReview(t *testing.T) {
	for _, fault := range []string{"old-receipt", "wrong-source", "wrong-manifest", "wrong-candidate", "wrong-attempt", "agent-review", "unbound-review", "rubric-missing", "failed-tests", "wrong-profile", "future-review", "writer-running"} {
		t.Run(fault, func(t *testing.T) {
			p, old, now := pricingFixture()
			switch fault {
			case "old-receipt":
				p.Seal.SealedAt = now.Add(-time.Hour)
				p.Seal.ExpiresAt = now.Add(-time.Minute)
			case "wrong-source":
				p.SourceFingerprint = strings.Repeat("3", 64)
			case "wrong-manifest":
				p.HistoricalManifestSHA256 = strings.Repeat("3", 64)
			case "wrong-candidate":
				p.Request.CandidateCommitSHA = strings.Repeat("3", 40)
			case "wrong-attempt":
				p.Request.AttemptID = p.Request.OperationID
			case "agent-review":
				p.OwnerReview.ReviewerUID = 994
			case "unbound-review":
				p.OwnerReview.RequestHash = strings.Repeat("3", 64)
			case "rubric-missing":
				p.OwnerReview.Checks = p.OwnerReview.Checks[:4]
			case "failed-tests":
				p.Verification.Failed = 1
			case "wrong-profile":
				p.Verification.ProfileSHA256 = strings.Repeat("3", 64)
			case "future-review":
				p.OwnerReview.ReviewedAt = now.Add(time.Second)
			case "writer-running":
				p.Seal.WriterStoppedAt = now
			}
			if validatePricingProof(p, old, now) == nil {
				t.Fatal("unsafe continuation accepted")
			}
		})
	}
}
