//go:build integration && deliveryauthority

package workflow

import (
	"encoding/json"
	"strings"
	"testing"
	"time"
)

// Invoked from the real VN-T16 transition fixture, after REVIEWING is reached.
// All evidence is explicitly synthetic and the database is owned/disposable.
func exercisePricingContinuation(t *testing.T, s *Store, issuer *ReviewIssuer, e VnT16Evidence, renew bool) {
	t.Helper()
	ctx := t.Context()
	admin := deliveryAuthorityDatabase(t, "asep_orch_migrator", "ASEP_DELIVERY_MIGRATOR_TEST_PASSWORD")
	// Age the owned fixture only. The live runtime has no timestamp UPDATE or
	// trigger-management capability. Preserve snapshots below across continuation.
	tx, err := admin.BeginTx(ctx, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer tx.Rollback()
	for _, q := range []string{
		`ALTER TABLE orchestration.controlled_candidate_evidence DISABLE TRIGGER controlled_evidence_guard`,
		`UPDATE orchestration.controlled_candidate_evidence SET issued_at=clock_timestamp()-interval '2 hours',expires_at=clock_timestamp()-interval '90 minutes' WHERE evidence_id=$1::uuid`,
		`ALTER TABLE orchestration.controlled_candidate_evidence ENABLE TRIGGER controlled_evidence_guard`,
		`UPDATE orchestration.workflow_slice_profiles SET created_at=clock_timestamp()-interval '301 seconds',expires_at=clock_timestamp()-interval '1 second' WHERE run_id=$1::uuid`,
	} {
		var args []any
		if strings.HasPrefix(q, "UPDATE orchestration.controlled") {
			args = []any{e.EvidenceID}
		} else if strings.HasPrefix(q, "UPDATE orchestration.workflow") {
			args = []any{e.Candidate.RunID}
		}
		if _, err = tx.ExecContext(ctx, q, args...); err != nil {
			t.Fatal("fixture aging", err)
		}
	}
	if err = tx.Commit(); err != nil {
		t.Fatal(err)
	}
	snapshot := func() string {
		var text string
		err := s.db.QueryRowContext(ctx, `SELECT jsonb_build_object('candidate',to_jsonb(c),'profile',to_jsonb(p))::text FROM orchestration.controlled_candidate_evidence c JOIN orchestration.workflow_slice_profiles p USING(run_id) WHERE c.evidence_id=$1::uuid`, e.EvidenceID).Scan(&text)
		if err != nil {
			t.Fatal(err)
		}
		return text
	}
	before := snapshot()
	var window PricingPolicyWindow
	if renew {
		var originalExpiry time.Time
		if admin.QueryRowContext(ctx, `SELECT expires_at FROM orchestration.delivery_policies WHERE policy_id=$1`, VnT16ExecutionPolicy).Scan(&originalExpiry) != nil {
			t.Fatal("fixture policy")
		}
		// Owned fixture only: age this policy without changing the live trigger.
		if _, err = admin.ExecContext(ctx, `ALTER TABLE orchestration.delivery_policies DISABLE TRIGGER delivery_policy_guard; UPDATE orchestration.delivery_policies SET expires_at=clock_timestamp()-interval '1 minute' WHERE policy_id='vn-t16-local-v1'; ALTER TABLE orchestration.delivery_policies ENABLE TRIGGER delivery_policy_guard;`); err != nil {
			t.Fatal(err)
		}
		defer func() {
			tx, err := admin.BeginTx(ctx, nil)
			if err != nil {
				t.Fatal(err)
			}
			defer tx.Rollback()
			if _, err = tx.ExecContext(ctx, `ALTER TABLE orchestration.delivery_policies DISABLE TRIGGER delivery_policy_guard`); err != nil {
				t.Fatal(err)
			}
			if _, err = tx.ExecContext(ctx, `UPDATE orchestration.delivery_policies SET policy_epoch=1,enabled=true,expires_at=$1 WHERE policy_id='vn-t16-local-v1'`, originalExpiry); err != nil {
				t.Fatal(err)
			}
			if _, err = tx.ExecContext(ctx, `ALTER TABLE orchestration.delivery_policies ENABLE TRIGGER delivery_policy_guard`); err != nil {
				t.Fatal(err)
			}
			if err = tx.Commit(); err != nil {
				t.Fatal(err)
			}
		}()
		var oldExpiry time.Time
		if admin.QueryRowContext(ctx, `SELECT expires_at FROM orchestration.delivery_policies WHERE policy_id=$1`, VnT16ExecutionPolicy).Scan(&oldExpiry) != nil {
			t.Fatal("fixture expired policy")
		}
		window = PricingPolicyWindow{e.Candidate.RunID, newCloseoutID(t), e.EvidenceID, e.Candidate.AttemptID, e.Candidate.SourceFingerprint, e.Candidate.CommitSHA, e.Candidate.TreeSHA, e.Candidate.ManifestSHA256, oldExpiry, time.Now().Add(-time.Second), time.Now().Add(time.Hour).Truncate(time.Microsecond), 0}
		if _, err = issuer.db.ExecContext(ctx, `UPDATE orchestration.delivery_policies SET expires_at=clock_timestamp()+interval '1 hour' WHERE policy_id=$1`, VnT16ExecutionPolicy); err == nil {
			t.Fatal("same epoch extension passed")
		}
		if s.RebindPricingPolicy(ctx, window) == nil {
			t.Fatal("rebound before new policy")
		}
		if err = issuer.AdvancePricingPolicyWindow(ctx, window); err != nil {
			t.Fatal("advance policy", err)
		}
		// Model a lost first response: observe the durable policy/run split before
		// continuing the fenced second step, not another policy UPDATE.
		status, err := s.PricingContinuationStatus(ctx, window.RunID, window.OperationID)
		if err != nil || status.Version != 5 || status.PolicyEpoch != 2 || status.RunPolicyEpoch != 1 || status.DeliveryAuthorized {
			t.Fatal("policy-only reconciliation", status, err)
		}
		wrong := window
		wrong.SourceFingerprint = strings.Repeat("0", 64)
		if s.RebindPricingPolicy(ctx, wrong) == nil {
			t.Fatal("wrong source rebind")
		}
		if err = s.RebindPricingPolicy(ctx, window); err != nil {
			t.Fatal("rebind", err)
		}
		if err = s.RebindPricingPolicy(ctx, window); err != nil {
			t.Fatal("rebind replay", err)
		}
		var count int
		if s.db.QueryRowContext(ctx, `SELECT count(*) FROM orchestration.workflow_transitions WHERE run_id=$1::uuid AND prior_run_version=5`, window.RunID).Scan(&count) != nil || count != 1 {
			t.Fatal("duplicate rebind")
		}
		// Age the owned epoch 2 fixture before authorizing a separate window.
		if _, err = admin.ExecContext(ctx, `ALTER TABLE orchestration.delivery_policies DISABLE TRIGGER delivery_policy_guard; UPDATE orchestration.delivery_policies SET expires_at=clock_timestamp()-interval '1 minute' WHERE policy_id='vn-t16-local-v1'; ALTER TABLE orchestration.delivery_policies ENABLE TRIGGER delivery_policy_guard;`); err != nil {
			t.Fatal(err)
		}
		window.NextEpoch = 3
		if admin.QueryRowContext(ctx, `SELECT expires_at FROM orchestration.delivery_policies WHERE policy_id=$1`, VnT16ExecutionPolicy).Scan(&window.OldExpiresAt) != nil {
			t.Fatal("fixture expired epoch 2")
		}
		window.StartsAt = time.Now().Add(-time.Second)
		window.ExpiresAt = time.Now().Add(75 * time.Minute).Truncate(time.Microsecond)
		wrong = window
		wrong.OperationID = newCloseoutID(t)
		if s.CheckPricingPolicyWindow(ctx, wrong) == nil {
			t.Fatal("third policy window cannot change the operation")
		}
		if err = issuer.AdvancePricingPolicyWindow(ctx, window); err != nil {
			t.Fatal("advance epoch 3", err)
		}
		status, err = s.PricingContinuationStatus(ctx, window.RunID, window.OperationID)
		if err != nil || status.Version != 6 || status.PolicyEpoch != 3 || status.RunPolicyEpoch != 2 || status.DeliveryAuthorized {
			t.Fatal("third policy without rebind must remain fenced", status, err)
		}
		for n := 0; n < 2; n++ {
			if err = s.RebindPricingPolicy(ctx, window); err != nil {
				t.Fatal("epoch 3 rebind", err)
			}
		}
		if s.db.QueryRowContext(ctx, `SELECT count(*) FROM orchestration.workflow_transitions WHERE run_id=$1::uuid AND prior_run_version=6 AND evidence_ref=$2 AND budget_debit=0`, window.RunID, window.reference()).Scan(&count) != nil || count != 1 {
			t.Fatal("third window audit is missing or duplicated")
		}
		if snapshot() != before {
			t.Fatal("renewal changed old evidence/profile/budget")
		}
		var command string
		if s.db.QueryRowContext(ctx, `SELECT command_id::text FROM orchestration.workflow_runs WHERE run_id=$1::uuid`, window.RunID).Scan(&command) != nil {
			t.Fatal("original command")
		}
		if _, err = s.ReserveVnT16Stage(ctx, VnT16ExecutionScope{CommandID: command, ExpiresAt: time.Now().Add(time.Hour)}, window.RunID, window.SourceFingerprint, 7); err == nil {
			t.Fatal("renewal reopened model execution")
		}
	}
	now := time.Now().UTC().Add(-time.Millisecond)
	p, _, _ := pricingFixture()
	p.HistoricalEvidenceID = e.EvidenceID
	p.HistoricalManifestSHA256 = e.Candidate.ManifestSHA256
	p.SourceFingerprint = e.Candidate.SourceFingerprint
	r := p.Request
	r.OperationID = newCloseoutID(t)
	r.RunID = e.Candidate.RunID
	r.AttemptID = e.Candidate.AttemptID
	r.CandidateCommitSHA = e.Candidate.CommitSHA
	r.CandidateTreeSHA = e.Candidate.TreeSHA
	r.OwnerGrantID = newCloseoutID(t)
	r.SealReceiptID = newCloseoutID(t)
	r.VerificationReceiptID = newCloseoutID(t)
	if renew {
		r.RunVersion = 8
		r.PolicyEpoch = 3
		r.OperationID = window.OperationID
	}
	r.ManifestSHA256 = contractHash([]string{"asep.vn-t16.pricing-delivery-manifest.v1", "87786140", r.RunID, r.AttemptID, r.BaseSHA, r.ExpectedTargetSHA, r.CandidateCommitSHA, r.CandidateTreeSHA, "src/pricing.js", "100644", p.BlobSHA, p.ContentSHA256, pricingHarness, pricingImage})
	p.Request = r
	p.Seal = CandidateSeal{r.SealReceiptID, r.RunID, r.AttemptID, r.BaseSHA, r.CandidateCommitSHA, r.CandidateTreeSHA, r.ManifestSHA256, e.Seal.WriterStoppedAt, now, now.Add(300 * time.Second)}
	p.Verification = CandidateVerification{r.VerificationReceiptID, r.RunID, r.AttemptID, r.SealReceiptID, r.ManifestSHA256, PricingVerifierProfile, pricingHarness, pricingImage, strings.Repeat("a", 64), 8, 8, 0, 0, 0, false, now, now.Add(300 * time.Second)}
	hash, _ := r.Hash()
	p.OwnerReview = PricingOwnerReview{"asep.vn-t16.owner-pricing-review.v1", hash, PricingReviewRubric, "asep_owner_fixture", 992, now, append([]string(nil), pricingChecks...)}
	scope := PricingReviewScope{r, e.EvidenceID, time.Now().Add(10 * time.Minute)}
	if renew {
		wrong := scope
		wrong.Request.OperationID = newCloseoutID(t)
		if _, err := s.ClaimPricingReview(ctx, wrong); err == nil {
			t.Fatal("different operation consumed renewal")
		}
	}
	if issuer.RegisterPricingReview(ctx, scope, p) == nil {
		t.Fatal("unclaimed review accepted")
	}
	lease, err := s.ClaimPricingReview(ctx, scope)
	if err != nil {
		t.Fatal("claim", err)
	}
	repeated, err := s.ClaimPricingReview(ctx, scope)
	if err != nil || repeated != lease {
		t.Fatal("claim replay", err)
	}
	wrongScope := scope
	wrongScope.Request.OperationID = newCloseoutID(t)
	if _, err = s.ClaimPricingReview(ctx, wrongScope); err == nil {
		t.Fatal("different operation stole claim")
	}
	for _, fault := range []string{"agent", "stale", "source", "writer", "candidate"} {
		bad := p
		switch fault {
		case "agent":
			bad.OwnerReview.ReviewerUID = 994
		case "stale":
			bad.Verification.ExpiresAt = now.Add(-time.Second)
		case "source":
			bad.SourceFingerprint = strings.Repeat("0", 64)
		case "writer":
			bad.Seal.WriterStoppedAt = now
		case "candidate":
			bad.Request.CandidateCommitSHA = strings.Repeat("0", 40)
		}
		if issuer.RegisterPricingReview(ctx, scope, bad) == nil {
			t.Fatal("bad proof", fault)
		}
	}
	if err = issuer.RegisterPricingReview(ctx, scope, p); err != nil {
		t.Fatal("register", err)
	}
	if err = issuer.RegisterPricingReview(ctx, scope, p); err != nil {
		t.Fatal("register replay", err)
	}
	result, err := s.AuthorizeDelivery(ctx, r.OperationID)
	if err != nil || result.RunVersion != r.RunVersion {
		t.Fatal("authorize", err)
	}
	again, err := s.AuthorizeDelivery(ctx, r.OperationID)
	if err != nil || again.OperationID != result.OperationID || again.AuthorizedRequestHash != result.AuthorizedRequestHash || again.RunVersion != result.RunVersion || !again.ValidUntil.Equal(result.ValidUntil) {
		t.Fatal("authorize replay", err)
	}
	status, err := s.PricingContinuationStatus(ctx, r.RunID, r.OperationID)
	if err != nil || status.State != "DELIVERY_PENDING" || !status.DeliveryAuthorized {
		t.Fatal("status", status, err)
	}
	if snapshot() != before {
		t.Fatal("historical evidence/profile/model budgets changed")
	}
	var count int
	if s.db.QueryRowContext(ctx, `SELECT count(*) FROM orchestration.delivery_authorizations WHERE run_id=$1::uuid`, r.RunID).Scan(&count) != nil || count != 1 {
		t.Fatal("duplicate authorization")
	}
	current, err := s.CurrentDeliveryAuthority(ctx, r.OperationID, r.RunID, r.AttemptID)
	if err != nil || !current.DeliveryPolicyApproved {
		t.Fatal("current authority", err)
	}
	if renew {
		exercisePricingSuccessor(t, s, issuer, admin, p)
	}
	if _, err = issuer.db.ExecContext(ctx, `UPDATE orchestration.controlled_candidate_evidence SET revoked_at=clock_timestamp() WHERE evidence_id=$1::uuid`, e.EvidenceID); err != nil {
		t.Fatal(err)
	}
	current, err = s.CurrentDeliveryAuthority(ctx, r.OperationID, r.RunID, r.AttemptID)
	if err == nil && current.DeliveryPolicyApproved {
		t.Fatal("revoked historical chain remained authorized")
	}
	if renew {
		if err = issuer.DisablePricingPolicyWindow(ctx, window); err != nil {
			t.Fatal("fail-closed disable", err)
		}
		var changed time.Time
		if issuer.db.QueryRowContext(ctx, `SELECT changed_at FROM orchestration.delivery_policies WHERE policy_id=$1 AND policy_epoch=3 AND NOT enabled`, VnT16ExecutionPolicy).Scan(&changed) != nil {
			t.Fatal("disabled epoch not retained")
		}
		if err = issuer.DisablePricingPolicyWindow(ctx, window); err != nil {
			t.Fatal("disable replay", err)
		}
		var replayChanged time.Time
		if issuer.db.QueryRowContext(ctx, `SELECT changed_at FROM orchestration.delivery_policies WHERE policy_id=$1`, VnT16ExecutionPolicy).Scan(&replayChanged) != nil || !changed.Equal(replayChanged) {
			t.Fatal("disable replay rewrote audit")
		}
	}
	var body any
	if json.Unmarshal([]byte(before), &body) != nil {
		t.Fatal("snapshot invalid")
	}
}
