//go:build integration

package workflow

import (
	"context"
	"errors"
	"strings"
	"testing"
	"time"
)

func TestVnT16ExpiredInvestigationCloseout(t *testing.T) {
	s := storeForTest(t)
	ctx := t.Context()
	fingerprint := strings.Repeat("a", 64)
	run, err := s.AdmitVnT16(ctx, fingerprint)
	if err != nil {
		t.Fatal(err)
	}
	replacement := Admission{CommandID: newCloseoutID(t), SubjectKey: "synthetic:vn-t16-replacement", ActorID: "fixture",
		JiraSiteID: "00000000-0000-4000-8000-000000001001", JiraProjectID: "91002", JiraIssueID: "91142",
		GitLabProjectID: "87786140", RepositoryBaseSHA: vnT16Base, ObservedTargetHeadSHA: vnT16Base,
		TargetBranch: "main", SourceFingerprintSHA256: fingerprint, PolicyID: "synthetic-vn-t16-replacement", PolicyEpoch: 1, BudgetLimit: 3}
	if _, err = s.Admit(ctx, replacement); !errors.Is(err, ErrConflict) {
		t.Fatalf("replacement bypassed active subject: %v", err)
	}
	// Seed only this owned disposable DB with a completed investigation whose
	// immutable transition is about to expire. The runtime cannot edit that audit.
	attempt, task, transition := newCloseoutID(t), newCloseoutID(t), newCloseoutID(t)
	var start time.Time
	if err := s.db.QueryRowContext(ctx, `SELECT clock_timestamp()-interval '296 seconds'`).Scan(&start); err != nil {
		t.Fatal(err)
	}
	for _, step := range []struct {
		sql  string
		args []any
	}{
		{`UPDATE orchestration.workflow_runs SET state='INVESTIGATING',run_version=1,budget_used=1,updated_at=$2 WHERE run_id=$1::uuid`, []any{run.RunID, start}},
		{`INSERT INTO orchestration.stage_attempts(attempt_id,run_id,stage,semantic_attempt_no,state,created_at,completed_at)
          VALUES($1::uuid,$2::uuid,'INVESTIGATING',1,'SUCCEEDED',$3,$4)`, []any{attempt, run.RunID, start, start.Add(8 * time.Second)}},
		{`INSERT INTO orchestration.task_deliveries(task_id,run_id,attempt_id,stage,status,claimant_id,lease_epoch,lease_expires_at,delivery_count)
          VALUES($1::uuid,$2::uuid,$3::uuid,'INVESTIGATING','COMPLETED',$4,1,$5,1)`, []any{task, run.RunID, attempt, vnT16Claimant, start.Add(45 * time.Second)}},
		{`INSERT INTO orchestration.workflow_transitions(transition_id,run_id,attempt_id,from_state,to_state,prior_run_version,budget_debit,created_at)
          VALUES($1::uuid,$2::uuid,$3::uuid,'ADMITTED','INVESTIGATING',0,1,$4)`, []any{transition, run.RunID, attempt, start}},
	} {
		if _, err := s.db.ExecContext(ctx, step.sql, step.args...); err != nil {
			t.Fatal(err)
		}
	}
	deadline := start.Add(300 * time.Second)
	if err := s.closeExpiredVnT16Investigation(ctx, run.RunID, fingerprint, deadline); !errors.Is(err, ErrDeliveryDenied) {
		t.Fatalf("closeout before expiry: %v", err)
	}
	if _, err := s.db.ExecContext(ctx, `SELECT pg_sleep(GREATEST(0,extract(epoch FROM $1::timestamptz-clock_timestamp())))`, deadline); err != nil {
		t.Fatal(err)
	}
	for _, wrong := range []struct {
		fingerprint string
		deadline    time.Time
	}{{strings.Repeat("b", 64), deadline}, {fingerprint, deadline.Add(-time.Second)}} {
		if err := s.closeExpiredVnT16Investigation(ctx, run.RunID, wrong.fingerprint, wrong.deadline); !errors.Is(err, ErrDeliveryDenied) {
			t.Fatalf("misbound closeout: %v", err)
		}
	}
	if source, e := s.VnT16CloseoutFingerprint(ctx, run.RunID, deadline); e != nil || source != fingerprint {
		t.Fatal("protected source derivation", e)
	}
	if _, e := s.VnT16CloseoutFingerprint(ctx, run.RunID, deadline.Add(time.Second)); e == nil {
		t.Fatal("mismatched immutable deadline")
	}
	if state, e := s.VnT16CloseoutStatus(ctx, run.RunID, fingerprint, deadline); e != nil || state != "INVESTIGATING" {
		t.Fatal("pre-closeout status", e)
	}
	if err := s.closeExpiredVnT16Investigation(ctx, run.RunID, fingerprint, deadline); err != nil {
		t.Fatal(err)
	}
	if err := s.closeExpiredVnT16Investigation(ctx, run.RunID, fingerprint, deadline); !errors.Is(err, ErrDeliveryDenied) {
		t.Fatalf("repeated closeout: %v", err)
	}
	if state, e := s.VnT16CloseoutStatus(ctx, run.RunID, fingerprint, deadline); e != nil || state != "ESCALATED" {
		t.Fatal("reconcile closeout", e)
	}
	if _, e := s.VnT16CloseoutStatus(ctx, run.RunID, strings.Repeat("b", 64), deadline); e == nil {
		t.Fatal("misbound closeout status")
	}
	var state, result string
	var version, budget, audits, outbox int
	var original time.Time
	err = s.db.QueryRowContext(ctx, `SELECT r.state,r.run_version,r.budget_used,a.state,x.created_at,
        (SELECT count(*) FROM orchestration.workflow_transitions WHERE run_id=r.run_id),
        (SELECT count(*) FROM orchestration.workflow_outbox WHERE run_id=r.run_id)
        FROM orchestration.workflow_runs r JOIN orchestration.stage_attempts a USING(run_id)
        JOIN orchestration.workflow_transitions x USING(run_id,attempt_id)
        WHERE r.run_id=$1::uuid AND x.prior_run_version=0`, run.RunID).
		Scan(&state, &version, &budget, &result, &original, &audits, &outbox)
	if err != nil || state != "ESCALATED" || version != 2 || budget != 1 || result != "SUCCEEDED" ||
		!original.Equal(start) || audits != 2 || outbox != 0 {
		t.Fatalf("closeout changed original evidence or issued work: %v", err)
	}
	if newRun, err := s.Admit(ctx, replacement); err != nil || newRun.RunID == run.RunID {
		t.Fatalf("fresh command could not pass the released canonical slot: %v", err)
	} else {
		t.Cleanup(func() {
			_, _ = s.db.ExecContext(context.Background(), `UPDATE orchestration.workflow_runs SET state='ESCALATED' WHERE run_id=$1::uuid`, newRun.RunID)
		})
	}

}

func newCloseoutID(t *testing.T) string {
	t.Helper()
	id, err := freshUUID()
	if err != nil {
		t.Fatal(err)
	}
	return id
}
