//go:build integration && deliveryauthority

package deliveryapi

import (
	"context"
	"database/sql"
	"encoding/json"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"testing"
	"time"

	"github.com/qhung-13/ASEP/orchestrator/internal/testsupport"
	"github.com/qhung-13/ASEP/orchestrator/internal/workflow"
)

func exerciseJavaPricingContinuation(t *testing.T, store *workflow.Store, issuer *workflow.ReviewIssuer, run, scratch, node, classpath string, renew bool, policyID string) {
	t.Helper()
	ctx := t.Context()
	db := testsupport.Database(t)
	var old, producer, base, candidate string
	if err := db.QueryRowContext(ctx, `SELECT evidence_id::text,producer_attempt_id::text,request_json->>'baseSha',request_json->>'commitSha' FROM orchestration.controlled_candidate_evidence WHERE run_id=$1::uuid`, run).Scan(&old, &producer, &base, &candidate); err != nil {
		t.Fatal(err)
	}
	op := "64161016-0047-4cd1-8440-000000010142"
	job := map[string]any{"operationId": op, "runId": run, "producerAttemptId": producer, "deliveryRunVersion": 6, "grantId": "64161016-0047-4cd1-8550-000000010142", "policyId": policyID, "policyEpoch": 1, "baseSha": base, "safeCiProfileSha256": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}
	if policyID == workflow.MvpPricingExecutionPolicy {
		op = "64161016-0048-4cd1-8440-000000010150"
		job["operationId"] = op
		job["grantId"] = "64161016-0048-4cd1-8550-000000010150"
	}
	if renew {
		// Prove the actual Java->Go epoch2 codec, not just separate language mocks.
		u, err := url.Parse(testsupport.DatabaseURL(t))
		if err != nil {
			t.Fatal(err)
		}
		password := os.Getenv("ASEP_DELIVERY_MIGRATOR_TEST_PASSWORD")
		if len(password) != 64 {
			t.Fatal("owned migration role missing")
		}
		u.User = url.UserPassword("asep_orch_migrator", password)
		admin, err := sql.Open("pgx", u.String())
		if err != nil {
			t.Fatal("owned admin")
		}
		defer admin.Close()
		var originalExpiry time.Time
		if admin.QueryRowContext(ctx, `SELECT expires_at FROM orchestration.delivery_policies WHERE policy_id='vn-t16-local-v1'`).Scan(&originalExpiry) != nil {
			t.Fatal("owned policy snapshot")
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
		defer func() {
			if _, err := db.ExecContext(ctx, `UPDATE orchestration.workflow_runs SET state='ESCALATED' WHERE run_id=$1::uuid`, run); err != nil {
				t.Fatal("owned renewal run cleanup", err)
			}
		}()
		// Age only the verified owned fixture; production triggers are never disabled.
		tx, err := admin.BeginTx(ctx, nil)
		if err != nil {
			t.Fatal(err)
		}
		defer tx.Rollback()
		for _, query := range []string{`ALTER TABLE orchestration.delivery_policies DISABLE TRIGGER delivery_policy_guard`, `ALTER TABLE orchestration.controlled_candidate_evidence DISABLE TRIGGER controlled_evidence_guard`, `UPDATE orchestration.delivery_policies SET expires_at=clock_timestamp()-interval '1 minute' WHERE policy_id='vn-t16-local-v1'`, `ALTER TABLE orchestration.delivery_policies ENABLE TRIGGER delivery_policy_guard`} {
			if _, err = tx.ExecContext(ctx, query); err != nil {
				t.Fatal("owned aging", err)
			}
		}
		if _, err = tx.ExecContext(ctx, `UPDATE orchestration.controlled_candidate_evidence SET issued_at=statement_timestamp()-interval '2 hours',expires_at=statement_timestamp()-interval '1 hour' WHERE evidence_id=$1::uuid`, old); err != nil {
			t.Fatal(err)
		}
		if _, err = tx.ExecContext(ctx, `ALTER TABLE orchestration.controlled_candidate_evidence ENABLE TRIGGER controlled_evidence_guard`); err != nil {
			t.Fatal(err)
		}
		if _, err = tx.ExecContext(ctx, `UPDATE orchestration.workflow_slice_profiles SET created_at=statement_timestamp()-interval '301 seconds',expires_at=statement_timestamp()-interval '1 second' WHERE run_id=$1::uuid`, run); err != nil {
			t.Fatal(err)
		}
		if err = tx.Commit(); err != nil {
			t.Fatal(err)
		}
		var source, tree, manifest string
		var oldExpiry time.Time
		if admin.QueryRowContext(ctx, `SELECT request_json->>'sourceFingerprint',request_json->>'treeSha',request_json->>'manifestSha256' FROM orchestration.controlled_candidate_evidence WHERE evidence_id=$1::uuid`, old).Scan(&source, &tree, &manifest) != nil {
			t.Fatal("owned candidate bindings")
		}
		if admin.QueryRowContext(ctx, `SELECT expires_at FROM orchestration.delivery_policies WHERE policy_id='vn-t16-local-v1'`).Scan(&oldExpiry) != nil {
			t.Fatal(err)
		}
		op = "64161016-0047-4cd1-8441-000000010142"
		window := workflow.PricingPolicyWindow{RunID: run, OperationID: op, HistoricalEvidenceID: old, ProducerAttemptID: producer, SourceFingerprint: source, CandidateSHA: candidate, TreeSHA: tree, ManifestSHA256: manifest, OldExpiresAt: oldExpiry, StartsAt: time.Now().Add(-time.Second), ExpiresAt: time.Now().Add(time.Hour).Truncate(time.Microsecond)}
		if err = store.CheckPricingPolicyWindow(ctx, window); err != nil {
			t.Fatal("Java boundary policy precheck", err)
		}
		if err = issuer.AdvancePricingPolicyWindow(ctx, window); err != nil {
			t.Fatal(err)
		}
		if err = store.RebindPricingPolicy(ctx, window); err != nil {
			t.Fatal(err)
		}
		job["operationId"] = op
		job["policyEpoch"] = 2
		job["deliveryRunVersion"] = 7
	}
	jobFile := filepath.Join(scratch, "pricing-job.json")
	body, _ := json.Marshal(job)
	if err := os.WriteFile(jobFile, body, 0600); err != nil {
		t.Fatal(err)
	}
	bounded, cancel := context.WithTimeout(ctx, 25*time.Second)
	defer cancel()
	cmd := exec.CommandContext(bounded, os.Getenv("ASEP_VN_T12_JAVA_BIN"), "-cp", classpath, "io.github.qhung13.asep.codedelivery.PricingContinuationProcessFixture", filepath.Join(scratch, "evidence"), filepath.Join(scratch, "base"), filepath.Join(scratch, "continuation"), node, filepath.Join(scratch, "pricing-oracle.mjs"), jobFile)
	cmd.Env = []string{"PATH=/usr/bin:/bin", "ASEP_FIXTURE_ONLY=DUMMY_ONLY"}
	output, err := cmd.CombinedOutput()
	if err != nil {
		t.Fatalf("Java fresh evidence boundary: %v %s", err, output)
	}
	var p pricingReviewPublication
	if !strictJSON(output, &p) || p.Schema != "asep.vn-t16.protected-review-publication.v1" || p.DecisionSHA256 != p.Proof.OwnerReview.Hash() || p.Proof.Request.CandidateCommitSHA != candidate {
		t.Fatal("Java/Go publication/hash/candidate binding")
	}
	scope := workflow.PricingReviewScope{Request: p.Proof.Request, HistoricalEvidenceID: old, ExpiresAt: time.Now().Add(5 * time.Minute)}
	if _, err = store.ClaimPricingReview(ctx, scope); err != nil {
		t.Fatal("review claim", err)
	}
	if err = issuer.RegisterPricingReview(ctx, scope, p.Proof); err != nil {
		t.Fatal("fresh Java proof rejected by Go", err)
	}
	authority, err := store.AuthorizeDelivery(ctx, op)
	if err != nil || authority.RunVersion != int64(job["deliveryRunVersion"].(int)) {
		t.Fatal("Go gate", err)
	}
	var calls, tokens, authorizations int
	if err = db.QueryRowContext(ctx, `SELECT model_calls_reserved,model_tokens_reserved,(SELECT count(*) FROM orchestration.delivery_authorizations a WHERE a.run_id=p.run_id) FROM orchestration.workflow_slice_profiles p WHERE run_id=$1::uuid`, run).Scan(&calls, &tokens, &authorizations); err != nil || calls != 3 || tokens != 3072 || authorizations != 1 {
		t.Fatal("review replenished model budget or duplicated delivery", err)
	}
	t.Logf("VERIFIED SYNTHETIC: same candidate -> fresh protected Java/Node tests -> Java review publication codec -> Go leased review/authority v%d; synthetic reviewer only, no live grant", authority.RunVersion)
}
