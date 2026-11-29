//go:build integration && deliveryauthority

package workflow

import (
	"database/sql"
	"strings"
	"testing"
	"time"
)

func exercisePricingSuccessor(t *testing.T, store *Store, issuer *ReviewIssuer, admin *sql.DB, proof PricingContinuationProof) {
	t.Helper()
	ctx := t.Context()
	original := proof.Request
	originalHash, err := original.Hash()
	if err != nil {
		t.Fatal(err)
	}
	// Age the synthetic original proof only; verify the result of renewal
	// against this historical snapshot rather than over a still-current grant.
	tx, err := admin.BeginTx(ctx, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer tx.Rollback()
	for _, stmt := range []string{
		`ALTER TABLE orchestration.delivery_review_evidence DISABLE TRIGGER delivery_review_guard`,
		`UPDATE orchestration.delivery_review_evidence SET issued_at=clock_timestamp()-interval '301 seconds',
		  expires_at=clock_timestamp()-interval '1 second' WHERE evidence_id=$1::uuid`,
		`ALTER TABLE orchestration.delivery_review_evidence ENABLE TRIGGER delivery_review_guard`,
	} {
		var args []any
		if strings.HasPrefix(stmt, "UPDATE") {
			args = append(args, original.OperationID)
		}
		if _, err := tx.ExecContext(ctx, stmt, args...); err != nil {
			t.Fatal(err)
		}
	}
	if err := tx.Commit(); err != nil {
		t.Fatal(err)
	}
	history := func() string {
		var snapshot string
		err := admin.QueryRowContext(ctx, `SELECT jsonb_build_object('review',to_jsonb(e),'original',to_jsonb(a),
		  'run',to_jsonb(r),'deliveryAttempt',to_jsonb(d),'profile',to_jsonb(p))::text
		  FROM orchestration.delivery_authorizations a JOIN orchestration.delivery_review_evidence e USING(evidence_id)
		  JOIN orchestration.workflow_runs r ON r.run_id=a.run_id
		  JOIN orchestration.stage_attempts d ON d.attempt_id=a.delivery_attempt_id
		  JOIN orchestration.workflow_slice_profiles p ON p.run_id=a.run_id WHERE a.operation_id=$1::uuid`,
			original.OperationID).Scan(&snapshot)
		if err != nil {
			t.Fatal(err)
		}
		return snapshot
	}
	before := history()
	if _, err := store.CurrentDeliveryAuthority(ctx, original.OperationID, original.RunID, original.AttemptID); err == nil {
		t.Fatal("original proof unexpectedly current")
	}
	var originalPolicyExpiry time.Time
	if err := admin.QueryRowContext(ctx, `SELECT expires_at FROM orchestration.delivery_policies WHERE policy_id=$1`, original.PolicyID).Scan(&originalPolicyExpiry); err != nil {
		t.Fatal(err)
	}
	expiredPolicy := time.Now().UTC().Add(-time.Minute).Truncate(time.Microsecond)
	setFixturePolicyExpiry := func(expiry time.Time) {
		testTx, err := admin.BeginTx(ctx, nil)
		if err != nil {
			t.Fatal(err)
		}
		defer testTx.Rollback()
		if _, err = testTx.ExecContext(ctx, `ALTER TABLE orchestration.delivery_policies DISABLE TRIGGER delivery_policy_guard`); err != nil {
			t.Fatal(err)
		}
		if _, err = testTx.ExecContext(ctx, `UPDATE orchestration.delivery_policies SET expires_at=$2 WHERE policy_id=$1`, original.PolicyID, expiry); err != nil {
			t.Fatal(err)
		}
		if _, err = testTx.ExecContext(ctx, `ALTER TABLE orchestration.delivery_policies ENABLE TRIGGER delivery_policy_guard`); err != nil {
			t.Fatal(err)
		}
		if err = testTx.Commit(); err != nil {
			t.Fatal(err)
		}
	}
	setFixturePolicyExpiry(expiredPolicy)
	defer setFixturePolicyExpiry(originalPolicyExpiry)
	window := PricingSuccessorWindow{original.OperationID, original.RunID, originalHash, original.CandidateCommitSHA,
		expiredPolicy, original.PolicyEpoch + 1, time.Now().Add(-time.Second).Truncate(time.Microsecond), time.Now().Add(time.Hour).Truncate(time.Microsecond)}
	badWindow := window
	badWindow.CandidateSHA = strings.Repeat("0", 40)
	if issuer.OpenPricingSuccessorWindow(ctx, badWindow) == nil {
		t.Fatal("window approved another candidate")
	}
	if err := issuer.OpenPricingSuccessorWindow(ctx, window); err != nil {
		t.Fatal("open scoped successor window", err)
	}
	if issuer.OpenPricingSuccessorWindow(ctx, window) == nil {
		t.Fatal("window replay")
	}
	if issuer.OpenPricingSuccessorReplacementWindow(ctx, window) == nil {
		t.Fatal("replacement overlapped active window")
	}
	// Simulate the first collection window aging out in the disposable fixture.
	priorEnd := time.Now().UTC().Add(-2 * time.Second).Truncate(time.Microsecond)
	if _, err := admin.ExecContext(ctx, `UPDATE orchestration.pricing_successor_windows
		SET starts_at=$2,expires_at=$3 WHERE operation_id=$1::uuid`, original.OperationID, priorEnd.Add(-time.Second), priorEnd); err != nil {
		t.Fatal(err)
	}
	windowHistory := func() string {
		var retained string
		if err := admin.QueryRowContext(ctx, `SELECT to_jsonb(w)::text FROM orchestration.pricing_successor_windows w
			WHERE operation_id=$1::uuid`, original.OperationID).Scan(&retained); err != nil {
			t.Fatal(err)
		}
		return retained
	}
	firstWindow := windowHistory()
	replacement := window
	replacement.StartsAt = priorEnd.Add(time.Second)
	badReplacement := replacement
	badReplacement.CandidateSHA = strings.Repeat("0", 40)
	if issuer.OpenPricingSuccessorReplacementWindow(ctx, badReplacement) == nil {
		t.Fatal("replacement accepted another candidate")
	}
	badReplacement = replacement
	badReplacement.StartsAt = priorEnd.Add(-time.Millisecond)
	if issuer.OpenPricingSuccessorReplacementWindow(ctx, badReplacement) == nil {
		t.Fatal("replacement overlapped original collection times")
	}
	if err := issuer.OpenPricingSuccessorReplacementWindow(ctx, replacement); err != nil {
		t.Fatal("open replacement window", err)
	}
	if issuer.OpenPricingSuccessorReplacementWindow(ctx, replacement) == nil {
		t.Fatal("replacement replay")
	}
	if firstWindow != windowHistory() {
		t.Fatal("replacement rewrote original window")
	}
	if _, err := issuer.db.ExecContext(ctx, `UPDATE orchestration.pricing_successor_replacement_windows
		SET expires_at=clock_timestamp() WHERE operation_id=$1::uuid`, original.OperationID); err == nil {
		t.Fatal("issuer rewrote replacement window")
	}
	fresh := original
	fresh.PolicyEpoch = window.Epoch
	fresh.OwnerGrantID, fresh.SealReceiptID, fresh.VerificationReceiptID = newCloseoutID(t), newCloseoutID(t), newCloseoutID(t)
	proof.Request = fresh
	now := time.Now().UTC().Add(-time.Millisecond)
	proof.Seal.ReceiptID, proof.Seal.SealedAt, proof.Seal.ExpiresAt = fresh.SealReceiptID, now, now.Add(300*time.Second)
	proof.Verification.ReceiptID, proof.Verification.SealReceiptID = fresh.VerificationReceiptID, fresh.SealReceiptID
	proof.Verification.IssuedAt, proof.Verification.ExpiresAt = now, proof.Seal.ExpiresAt
	freshHash, _ := fresh.Hash()
	proof.OwnerReview.RequestHash, proof.OwnerReview.ReviewedAt = freshHash, now
	successor := PricingSuccessor{originalHash, 2, fresh, strings.Repeat("b", 64), proof.OwnerReview.Hash(), now.Add(120 * time.Second)}
	oldSeal := proof
	oldSeal.Seal.SealedAt = replacement.StartsAt.Add(-time.Millisecond)
	if issuer.RegisterPricingSuccessor(ctx, successor, oldSeal) == nil {
		t.Fatal("replacement accepted a receipt from before its window")
	}
	for _, fault := range []string{"candidate", "stale-review", "policy-epoch", "writer-stop", "expired"} {
		bad, badProof := successor, proof
		switch fault {
		case "candidate":
			bad.Request.CandidateCommitSHA = strings.Repeat("0", 40)
		case "stale-review":
			bad.ReviewSHA256 = strings.Repeat("0", 64)
		case "policy-epoch":
			bad.Request.PolicyEpoch++
		case "writer-stop":
			badProof.Seal.WriterStoppedAt = now
		case "expired":
			bad.ExpiresAt = now.Add(-time.Second)
		}
		if issuer.RegisterPricingSuccessor(ctx, bad, badProof) == nil {
			t.Fatal("successor accepted", fault)
		}
	}
	hash, _ := successor.Hash()
	if _, err := store.CurrentPricingSuccessorAuthority(ctx, original.OperationID, original.RunID, original.AttemptID, hash); err == nil {
		t.Fatal("unissued successor accepted")
	}
	if err := issuer.RegisterPricingSuccessor(ctx, successor, proof); err != nil {
		t.Fatal("successor issuance", err)
	}
	if issuer.RegisterPricingSuccessor(ctx, successor, proof) == nil {
		t.Fatal("successor replay accepted")
	}
	if _, err := store.CurrentPricingSuccessorAuthority(ctx, original.OperationID, original.RunID, original.AttemptID, originalHash); err == nil {
		t.Fatal("successor accepted under original hash")
	}
	got, err := store.CurrentPricingSuccessorAuthority(ctx, original.OperationID, original.RunID, original.AttemptID, hash)
	if err != nil || !got.DeliveryPolicyApproved || got.AuthorizedRequestHash != freshHash || !got.ValidUntil.Equal(successor.ExpiresAt) {
		t.Fatal("current successor", got, err)
	}
	if before != history() {
		t.Fatal("original delivery authorization, review, run, attempt or profile changed")
	}
	if _, err := store.db.ExecContext(ctx, `DELETE FROM orchestration.pricing_successor_proofs WHERE operation_id=$1::uuid`, original.OperationID); err == nil {
		t.Fatal("runtime removed successor evidence")
	}
	if _, err := issuer.db.ExecContext(ctx, `UPDATE orchestration.pricing_successor_proofs SET accepted_at=clock_timestamp() WHERE operation_id=$1::uuid`, original.OperationID); err == nil {
		t.Fatal("issuer rewrote successor evidence")
	}
	callback := DeliveryCallback{
		OperationID: original.OperationID, RunID: original.RunID, ExpectedRunVersion: original.RunVersion,
		RequestHash: originalHash, Revision: 7, Push: "MANUAL_RECONCILIATION_REQUIRED", MergeRequest: "MANUAL_RECONCILIATION_REQUIRED",
		PushClaimed: true, MRClaimed: true, LastConfirmedPushHead: &original.CandidateCommitSHA,
		KnownMRIIDs: []int64{},
	}
	envelope := func(c DeliveryCallback, h string) DeliveryOutcomeEnvelope {
		c.CallbackID = callbackID(c.OperationID, c.Revision)
		return DeliveryOutcomeEnvelope{Callback: c, SuccessorHash: h,
			PayloadHash: contractHash([]string{"asep.vn-t16.successor-callback.v1", c.hash(), h})}
	}
	if store.AcceptDeliveryOutcome(ctx, envelope(callback, originalHash)) == nil {
		t.Fatal("unbound callback accepted")
	}
	if err := store.AcceptDeliveryOutcome(ctx, envelope(callback, hash)); err != nil {
		t.Fatal("unknown response callback", err)
	}
	if before != history() {
		t.Fatal("uncertain response changed run or historical authority")
	}
	callback.Revision++
	callback.Push, callback.MergeRequest, callback.KnownMRIIDs = "CONFIRMED", "CONFIRMED", []int64{42}
	for n := 0; n < 2; n++ {
		if err := store.AcceptDeliveryOutcome(ctx, envelope(callback, hash)); err != nil {
			t.Fatal("reconciled callback/replay", err)
		}
	}
	status, err := store.PricingContinuationStatus(ctx, original.RunID, original.OperationID)
	if err != nil || status.State != "COMPLETED_DRAFT_MR" || status.Version != original.RunVersion+1 {
		t.Fatal("wrong reconciled workflow status", status, err)
	}
	if _, err := store.CurrentPricingSuccessorAuthority(ctx, original.OperationID, original.RunID, original.AttemptID, hash); err == nil {
		t.Fatal("completed operation kept write authority")
	}
}
