//go:build integration && deliveryauthority

package workflow

import (
	"errors"
	"strings"
	"testing"
	"time"
)

func TestVnT16ExecutionSealBudgetAndReplay(t *testing.T) {
	s := storeForTest(t)
	ctx := t.Context()
	issuer := &ReviewIssuer{deliveryAuthorityDatabase(t, "asep_orch_authority", "ASEP_DELIVERY_AUTHORITY_TEST_PASSWORD")}
	_, err := issuer.db.ExecContext(ctx, `INSERT INTO orchestration.delivery_policies(policy_id,policy_epoch,project_id,repository_path,target_branch,enabled,expires_at,changed_at) VALUES($1,1,87786140,'qhung-13/asep-m01-sandbox','main',true,clock_timestamp()+interval '1 hour',clock_timestamp()) ON CONFLICT DO NOTHING`, VnT16ExecutionPolicy)
	if err != nil {
		t.Fatal(err)
	}
	_, err = issuer.db.ExecContext(ctx, `INSERT INTO orchestration.delivery_verification_profiles VALUES($1,1,$2,$3,$4,8,300) ON CONFLICT DO NOTHING`, VnT16ExecutionPolicy, "a745d9952b75ec71f69ce82055de779d0e37e619c7974c8bacc6c3fc813f6e40", "23a657af23a3f33b005fdba6a32cabbf5bdea64b262c6b2683aa8325f6c99e12", "fb4cd12c85ee03686f6af5362a0b0d56d50c58a04632e6c0fb8363f609372293")
	if err != nil {
		t.Fatal(err)
	}
	for _, fault := range []string{"happy", "renewal", "failed-tests", "expired", "model-failed", "policy-revoked"} {
		t.Run(fault, func(t *testing.T) {

			scope := VnT16ExecutionScope{CommandID: newCloseoutID(t), ExpiresAt: time.Now().Add(time.Hour)}
			fp := strings.Repeat("d", 64)
			admitted, err := s.AdmitVnT16Execution(ctx, scope, fp)
			if err != nil {
				t.Fatal("admit", err)
			}
			defer func() {
				_, _ = s.db.ExecContext(ctx, `UPDATE orchestration.workflow_runs SET state='ESCALATED' WHERE run_id=$1::uuid`, admitted.RunID)
			}() // owned fixture cleanup only
			again, err := s.AdmitVnT16Execution(ctx, scope, fp)
			if err != nil || again != admitted {
				t.Fatal("admission replay", err)
			}
			changed := strings.Repeat("e", 64)
			if _, err = s.AdmitVnT16Execution(ctx, scope, changed); err == nil {
				t.Fatal("changed replay")
			}
			var version int64
			var permit VnT16StagePermit
			var c SliceAdvance
			for _, stage := range []string{"INVESTIGATING", "PLANNING", "IMPLEMENTING"} {
				permit, err = s.ReserveVnT16Stage(ctx, scope, admitted.RunID, fp, version)
				if err != nil {
					t.Fatal("reserve", stage, err)
				}
				if permit.Lease.Stage != stage || permit.TokenLimit != 1024 {
					t.Fatal("incorrect permit")
				}
				// A new Store/connection and replay cannot reset the allowance or reclaim.
				reopened, e := Open(ctx, s.databaseURL)
				if e != nil {
					t.Fatal(e)
				}
				_, e = reopened.ReserveVnT16Stage(ctx, scope, admitted.RunID, fp, version)
				reopened.Close()
				if e == nil {
					t.Fatal("restart repeated reservation")
				}
				if _, e = s.ClaimForRun(ctx, admitted.RunID, "agent-spoof", 120); !errors.Is(e, ErrNoTask) {
					t.Fatal("generic claim reached live run", e)
				}
				c = SliceAdvance{OperationID: newCloseoutID(t), Lease: permit.Lease, ExpectedRunVersion: permit.Version, PolicyEpoch: 1, SourceFingerprint: fp, EvidenceRef: "vn-t16:proposal:" + strings.Repeat("1", 64)}
				if stage == "IMPLEMENTING" {
					break
				}
				result, e := s.AdvanceVnT16Execution(ctx, c)
				if e != nil {
					t.Fatal("advance", e)
				}
				version = result.RunVersion
				repeated, e := s.AdvanceVnT16Execution(ctx, c)
				if e != nil || repeated != result {
					t.Fatal("advance replay", e)
				}
			}
			c.SealedCandidateEvidenceID = newCloseoutID(t)
			if _, err = s.AdvanceVnT16Execution(ctx, c); err == nil {
				t.Fatal("missing seal handed off")
			}
			var state string
			var queued int
			if s.db.QueryRowContext(ctx, `SELECT a.state,(SELECT count(*) FROM orchestration.task_deliveries WHERE run_id=a.run_id AND stage='VERIFYING') FROM orchestration.stage_attempts a WHERE a.attempt_id=$1::uuid`, permit.Lease.AttemptID).Scan(&state, &queued) != nil || state != "RUNNING" || queued != 0 {
				t.Fatal("failed seal changed durable state")
			}
			now := time.Now().Add(-time.Millisecond)
			candidate := VnT16Candidate{"asep.vn-t16.candidate.v1", admitted.RunID, permit.Lease.AttemptID, 3, VnT16ExecutionPolicy, 1, fp, vnT16Base, strings.Repeat("2", 40), strings.Repeat("3", 40), strings.Repeat("4", 64), "src/pricing.js"}
			seal := CandidateSeal{newCloseoutID(t), candidate.RunID, candidate.AttemptID, vnT16Base, candidate.CommitSHA, candidate.TreeSHA, candidate.ManifestSHA256, now, now, now.Add(time.Minute)}
			v := CandidateVerification{newCloseoutID(t), candidate.RunID, candidate.AttemptID, seal.ReceiptID, candidate.ManifestSHA256, "a745d9952b75ec71f69ce82055de779d0e37e619c7974c8bacc6c3fc813f6e40", "23a657af23a3f33b005fdba6a32cabbf5bdea64b262c6b2683aa8325f6c99e12", "fb4cd12c85ee03686f6af5362a0b0d56d50c58a04632e6c0fb8363f609372293", strings.Repeat("f", 64), 8, 8, 0, 0, 0, false, now, now.Add(time.Minute)}
			evidence := VnT16Evidence{c.SealedCandidateEvidenceID, permit.Lease.TaskID, 1, candidate, seal, v}
			for _, bad := range []string{"source", "attempt", "writer", "path", "profile", "skip"} {
				wrong := evidence
				switch bad {
				case "source":
					wrong.Candidate.SourceFingerprint = changed
				case "attempt":
					wrong.Candidate.AttemptID = newCloseoutID(t)
				case "writer":
					wrong.Seal.WriterStoppedAt = now.Add(time.Second)
				case "path":
					wrong.Candidate.Path = ".gitlab-ci.yml"
				case "profile":
					wrong.Verification.ProfileSHA256 = strings.Repeat("0", 64)
				case "skip":
					wrong.Verification.Skipped = 1
				}
				if issuer.SubmitVnT16Evidence(ctx, wrong) == nil {
					t.Fatal("unbound independent evidence", bad)
				}
			}
			if fault == "failed-tests" {
				evidence.Verification.Failed = 1
				evidence.Verification.ExitCode = 1
				if issuer.SubmitVnT16Evidence(ctx, evidence) == nil {
					t.Fatal("failed tests issued receipt")
				}
			}
			if fault == "failed-tests" || fault == "model-failed" {
				c.SealedCandidateEvidenceID = ""
				c.EvidenceRef = "vn-t16:execution-failed"
				if _, err = s.StopVnT16Execution(ctx, c); err != nil {
					t.Fatal("fail closed", err)
				}
			} else {
				if err = issuer.SubmitVnT16Evidence(ctx, evidence); err != nil {
					t.Fatal("submit", err)
				}
				if fault == "policy-revoked" {
					_, err = issuer.db.ExecContext(ctx, `UPDATE orchestration.delivery_policies SET enabled=false WHERE policy_id=$1`, VnT16ExecutionPolicy)
					if err != nil {
						t.Fatal(err)
					}
				}
				if fault == "expired" {
					// Owned fixture moves profile creation/expiry together; runtime has no
					// UPDATE permission on either timestamp and cannot refresh its own TTL.
					admin := deliveryAuthorityDatabase(t, "asep_orch_migrator", "ASEP_DELIVERY_MIGRATOR_TEST_PASSWORD")
					_, err = admin.ExecContext(ctx, `UPDATE orchestration.workflow_slice_profiles SET created_at=clock_timestamp()-interval '301 seconds',expires_at=clock_timestamp()-interval '1 second' WHERE run_id=$1::uuid`, admitted.RunID)
					if err != nil {
						t.Fatal(err)
					}
				}
				result, e := s.AdvanceVnT16Execution(ctx, c)
				if fault != "happy" && fault != "renewal" {
					if e == nil {
						t.Fatal("invalid runtime gate passed")
					}
					c.OperationID = newCloseoutID(t)
					c.EvidenceRef = "vn-t16:blocked"
					c.SealedCandidateEvidenceID = ""
					if _, e = s.StopVnT16Execution(ctx, c); e != nil {
						t.Fatal(e)
					}
				} else {
					if e != nil || result.RunVersion != 4 {
						t.Fatal("trusted handoff", e)
					}
					if _, e = s.AuthorizeDelivery(ctx, evidence.EvidenceID); e == nil {
						t.Fatal("candidate-only proof became delivery authority")
					}
					verify, e := s.ReserveVnT16Stage(ctx, scope, admitted.RunID, fp, 4)
					if e != nil || verify.TokenLimit != 0 {
						t.Fatal("verification permit", e)
					}
					next := SliceAdvance{OperationID: newCloseoutID(t), Lease: verify.Lease, ExpectedRunVersion: 4, PolicyEpoch: 1, SourceFingerprint: fp, EvidenceRef: "vn-t16:candidate:" + evidence.EvidenceID}
					review, e := s.AdvanceVnT16Execution(ctx, next)
					if e != nil || review.RunVersion != 5 {
						t.Fatal("independent verification gate", e)
					}
				}
			}
			var calls, tokens, mutations int
			if s.db.QueryRowContext(ctx, `SELECT model_calls_reserved,model_tokens_reserved,(SELECT count(*) FROM orchestration.delivery_authorizations WHERE run_id=p.run_id) FROM orchestration.workflow_slice_profiles p WHERE run_id=$1::uuid`, admitted.RunID).Scan(&calls, &tokens, &mutations) != nil || calls != 3 || tokens != 3072 || mutations != 0 {
				t.Fatal("budgets reset or delivery issued")
			}
			if fault == "happy" || fault == "renewal" {
				exercisePricingContinuation(t, s, issuer, evidence, fault == "renewal")
			}
		})
	}
}
