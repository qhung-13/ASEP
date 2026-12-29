//go:build integration && deliveryauthority

package workflow

import (
	"database/sql"
	"errors"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/jackc/pgx/v5/pgconn"
)

func closeoutState(t *testing.T, s *Store, run string) (state string, version int64) {
	t.Helper()
	if err := s.db.QueryRowContext(testContext(t), `SELECT state,run_version FROM orchestration.workflow_runs WHERE run_id=$1::uuid`, run).Scan(&state, &version); err != nil {
		t.Fatal(err)
	}
	return
}

func denyCloseout(t *testing.T, s *Store, c RunCloseout, reason string) {
	t.Helper()
	state, version := closeoutState(t, s, c.RunID)
	if _, err := s.CloseStuckRun(testContext(t), c); !errors.Is(err, ErrDeliveryDenied) {
		t.Fatalf("%s: %v", reason, err)
	}
	if after, now := closeoutState(t, s, c.RunID); after != state || now != version {
		t.Fatalf("%s: denied closeout changed the run", reason)
	}
}

// Fixture-only: the runtime cannot age its append-only audit or slice deadline.
func ageCloseout(t *testing.T, owner *sql.DB, run string, seconds int) {
	t.Helper()
	for _, q := range []string{
		`UPDATE orchestration.workflow_transitions SET created_at=created_at-$2::int*interval '1 second' WHERE run_id=$1::uuid`,
		`UPDATE orchestration.workflow_slice_profiles SET created_at=created_at-$2::int*interval '1 second',expires_at=expires_at-$2::int*interval '1 second' WHERE run_id=$1::uuid`,
		`UPDATE orchestration.workflow_runs SET created_at=created_at-$2::int*interval '1 second' WHERE run_id=$1::uuid`,
		`UPDATE orchestration.task_deliveries SET lease_expires_at=lease_expires_at-$2::int*interval '1 second' WHERE run_id=$1::uuid`,
	} {
		if _, err := owner.ExecContext(testContext(t), q, run, seconds); err != nil {
			t.Fatal(err)
		}
	}
}

func remoteCheck(t *testing.T, s *Store, offset time.Duration) *time.Time {
	t.Helper()
	var now time.Time
	if err := s.db.QueryRowContext(testContext(t), `SELECT clock_timestamp()`).Scan(&now); err != nil {
		t.Fatal(err)
	}
	now = now.Add(offset)
	return &now
}

func TestRunCloseoutReleasesInterruptedExecution(t *testing.T) {
	s := storeForTest(t)
	ctx := testContext(t)
	owner := deliveryAuthorityDatabase(t, "asep_orch_migrator", "ASEP_DELIVERY_MIGRATOR_TEST_PASSWORD")
	issuer := deliveryAuthorityDatabase(t, "asep_orch_authority", "ASEP_DELIVERY_AUTHORITY_TEST_PASSWORD")
	if _, err := issuer.ExecContext(ctx, `INSERT INTO orchestration.delivery_policies(policy_id,policy_epoch,project_id,repository_path,target_branch,enabled,expires_at) VALUES($1,1,87786140,'qhung-13/asep-m01-sandbox','main',true,clock_timestamp()+interval '2 hours')`, VnT16ExecutionPolicy); err != nil {
		t.Fatal(err)
	}
	if _, err := issuer.ExecContext(ctx, `INSERT INTO orchestration.delivery_verification_profiles VALUES($1,1,$2,$3,$4,8,300)`, VnT16ExecutionPolicy, strings.Repeat("a", 64), strings.Repeat("b", 64), strings.Repeat("c", 64)); err != nil {
		t.Fatal(err)
	}
	fp := strings.Repeat("d", 64)
	// Every case admits the same Jira issue, so each success also proves that the
	// previous closeout released the active slot.
	for _, test := range []struct{ name, state, want string }{
		{"admitted-never-reserved", "ADMITTED", "BLOCKED"},
		{"lost-first-permit", "INVESTIGATING", "ESCALATED"},
		{"queued-after-lost-advance", "PLANNING", "ESCALATED"},
		{"killed-while-implementing", "IMPLEMENTING", "FAILED"},
		{"killed-while-verifying", "VERIFYING", "BLOCKED"},
	} {
		t.Run(test.name, func(t *testing.T) {
			scope := VnT16ExecutionScope{CommandID: newCloseoutID(t), ExpiresAt: time.Now().Add(time.Hour)}
			admitted, err := s.AdmitVnT16Execution(ctx, scope, fp)
			if err != nil {
				t.Fatal("slot was not released", err)
			}
			var last VnT16StagePermit
			var version int64
			for _, stage := range []string{"INVESTIGATING", "PLANNING", "IMPLEMENTING"} {
				if test.state == "ADMITTED" || stage == "PLANNING" && test.state == "PLANNING" {
					break
				}
				if last, err = s.ReserveVnT16Stage(ctx, scope, admitted.RunID, fp, version); err != nil {
					t.Fatal(err)
				}
				version = last.Version
				if stage == test.state || stage == "IMPLEMENTING" {
					break
				}
				result, err := s.AdvanceVnT16Execution(ctx, SliceAdvance{OperationID: newCloseoutID(t), Lease: last.Lease, ExpectedRunVersion: version, PolicyEpoch: 1, SourceFingerprint: fp, EvidenceRef: "vn-t16:proposal:" + strings.Repeat("1", 64)})
				if err != nil {
					t.Fatal(err)
				}
				version = result.RunVersion
			}
			if test.state == "VERIFYING" { // Fixture-only stage seed; no sealed evidence is claimed.
				if _, err = s.db.ExecContext(ctx, `UPDATE orchestration.workflow_runs SET state='VERIFYING' WHERE run_id=$1::uuid`, admitted.RunID); err != nil {
					t.Fatal(err)
				}
			}
			state, current := closeoutState(t, s, admitted.RunID)
			if state != test.state {
				t.Fatal("fixture stage", state)
			}
			c := RunCloseout{RunID: admitted.RunID, State: state, RunVersion: current}
			if status, err := s.RunCloseoutStatus(ctx, c.RunID); err != nil || status.Next != "WAIT" || !status.SchemaReady || status.NeedsRemoteOutcome {
				t.Fatal("live run reported closeable", status, err)
			}
			denyCloseout(t, s, c, "closeout before the run deadline")
			ageCloseout(t, owner, c.RunID, 331)
			wrong := c
			wrong.RunVersion++
			denyCloseout(t, s, wrong, "wrong version")
			wrong = c
			wrong.RemoteOutcome, wrong.RemoteCheckedAt = RemoteNoSend, remoteCheck(t, s, 0)
			denyCloseout(t, s, wrong, "remote claim for a run never authorized to deliver")

			done, err := s.CloseStuckRun(ctx, c)
			if err != nil || done.State != test.want || done.RunVersion != current+1 || done.Next != "CLOSED" {
				t.Fatal("closeout", done, err)
			}
			if again, err := s.CloseStuckRun(ctx, c); err != nil || again.RunVersion != done.RunVersion {
				t.Fatal("exact replay after a lost response", err)
			}
			var open, audits, authorizations int
			var ref string
			if err = s.db.QueryRowContext(ctx, `SELECT (SELECT count(*) FROM orchestration.task_deliveries WHERE run_id=$1::uuid AND status IN ('QUEUED','LEASED'))
 +(SELECT count(*) FROM orchestration.stage_attempts WHERE run_id=$1::uuid AND state IN ('PENDING','RUNNING')),
 (SELECT count(*) FROM orchestration.workflow_transitions WHERE run_id=$1::uuid AND control_kind='OWNER_CLOSEOUT'),
 (SELECT evidence_ref FROM orchestration.workflow_transitions WHERE run_id=$1::uuid AND control_kind='OWNER_CLOSEOUT'),
 (SELECT count(*) FROM orchestration.delivery_authorizations WHERE run_id=$1::uuid)`, c.RunID).Scan(&open, &audits, &ref, &authorizations); err != nil || open != 0 || audits != 1 || authorizations != 0 || ref != "owner-closeout:delivery-never-authorized" {
				t.Fatal("incomplete closeout bundle", open, audits, ref, err)
			}
			if last.Lease.TaskID != "" {
				if _, err = s.AdvanceVnT16Execution(ctx, SliceAdvance{OperationID: newCloseoutID(t), Lease: last.Lease, ExpectedRunVersion: current, PolicyEpoch: 1, SourceFingerprint: fp, EvidenceRef: "vn-t16:late"}); err == nil {
					t.Fatal("late worker advanced a closed run")
				}
			}
			if _, err = s.ReserveVnT16Stage(ctx, scope, c.RunID, fp, current); err == nil {
				t.Fatal("closed run issued another model permit")
			}
		})
	}
}

func TestRunCloseoutPendingDeliveryNeedsFenceQuietAndAttestation(t *testing.T) {
	f := authorizedDeliveryFixture(t)
	ctx := testContext(t)
	owner := deliveryAuthorityDatabase(t, "asep_orch_migrator", "ASEP_DELIVERY_MIGRATOR_TEST_PASSWORD")
	c := RunCloseout{RunID: f.request.RunID, State: "DELIVERY_PENDING", RunVersion: f.request.RunVersion}
	attested := func(outcome string, at *time.Time) RunCloseout {
		v := c
		v.RemoteOutcome, v.RemoteCheckedAt = outcome, at
		return v
	}
	denyCloseout(t, f.store, attested(RemoteNoSend, remoteCheck(t, f.store, 0)), "attestation before the fence")
	fenced, err := f.store.CloseStuckRun(ctx, c)
	if err != nil || fenced.State != "CANCEL_REQUESTED" || fenced.Next != "WAIT" || !fenced.NeedsRemoteOutcome || fenced.OperationID != f.request.OperationID {
		t.Fatal("pending delivery was not fenced first", fenced, err)
	}
	if _, err = f.current(t); err == nil {
		t.Fatal("fenced run kept delivery authority")
	}
	denyCloseout(t, f.store, attested(RemoteNoSend, remoteCheck(t, f.store, 0)), "closeout inside the quiet period")
	ageCloseout(t, owner, c.RunID, 301)
	denyCloseout(t, f.store, c, "missing attestation")
	denyCloseout(t, f.store, attested(RemoteNoSend, remoteCheck(t, f.store, -time.Minute)), "check made inside the quiet period")
	denyCloseout(t, f.store, attested(RemoteNoSend, remoteCheck(t, f.store, time.Minute)), "future check")
	denyCloseout(t, f.store, attested("NOTHING", remoteCheck(t, f.store, 0)), "unknown outcome")
	final := attested(RemoteNoSend, remoteCheck(t, f.store, 0))
	done, err := f.store.CloseStuckRun(ctx, final)
	if err != nil || done.State != "CANCELLED" || done.Next != "CLOSED" {
		t.Fatal("quiet delivery closeout", done, err)
	}
	if _, err = f.store.CloseStuckRun(ctx, final); err != nil {
		t.Fatal("exact replay", err)
	}
	denyCloseout(t, f.store, attested(RemoteMayExist, final.RemoteCheckedAt), "changed attestation after closeout")
	// An incorrect attestation never hides a later authenticated remote fact.
	sendCallback(t, f, confirmedCallback(f, 5))
	status, err := f.store.RunCloseoutStatus(ctx, c.RunID)
	if err != nil || status.State != "CANCELLED" || !status.RecordedSend || len(status.KnownMRIIDs) != 1 || status.KnownMRIIDs[0] != 17 {
		t.Fatal("late remote fact lost or run reactivated", status, err)
	}
	if _, err = f.current(t); err == nil {
		t.Fatal("closed run regained delivery authority")
	}
}

func TestRunCloseoutCannotDenyRecordedSend(t *testing.T) {
	f := authorizedDeliveryFixture(t)
	ctx := testContext(t)
	owner := deliveryAuthorityDatabase(t, "asep_orch_migrator", "ASEP_DELIVERY_MIGRATOR_TEST_PASSWORD")
	sendCallback(t, f, DeliveryCallback{callbackID(f.request.OperationID, 2), f.request.OperationID, f.request.RunID, f.request.RunVersion, mustRequestHash(f.request), 2, "UNKNOWN", "PLANNED", true, false, nil, []int64{}, false})
	c := RunCloseout{RunID: f.request.RunID, State: "DELIVERY_PENDING", RunVersion: f.request.RunVersion}
	if _, err := f.store.CloseStuckRun(ctx, c); err != nil {
		t.Fatal(err)
	}
	ageCloseout(t, owner, c.RunID, 301)
	c.RemoteOutcome, c.RemoteCheckedAt = RemoteNoSend, remoteCheck(t, f.store, 0)
	denyCloseout(t, f.store, c, "UNKNOWN push attested as never sent")
	c.RemoteOutcome = RemoteMayExist
	if done, err := f.store.CloseStuckRun(ctx, c); err != nil || done.State != "CANCELLED" || !done.RecordedSend {
		t.Fatal("uncertain delivery closeout", done, err)
	}
	var push, ref string
	if err := f.store.db.QueryRowContext(ctx, `SELECT o.push_state,x.evidence_ref FROM orchestration.delivery_observations o, orchestration.workflow_transitions x WHERE o.operation_id=$1::uuid AND x.run_id=$2::uuid AND x.control_kind='OWNER_CLOSEOUT'`, f.request.OperationID, c.RunID).Scan(&push, &ref); err != nil || push != "UNKNOWN" || !strings.HasPrefix(ref, "owner-closeout:remote-may-exist:") {
		t.Fatal("closeout rewrote the uncertain remote step", push, ref, err)
	}
}

func TestRunCloseoutReconciliationReleasesSlotAndKeepsRemoteFacts(t *testing.T) {
	f := authorizedDeliveryFixture(t)
	ctx := testContext(t)
	owner := deliveryAuthorityDatabase(t, "asep_orch_migrator", "ASEP_DELIVERY_MIGRATOR_TEST_PASSWORD")
	raced := confirmedCallback(f, 5)
	raced.ResidualRace = true
	sendCallback(t, f, raced)
	state, version := closeoutState(t, f.store, f.request.RunID)
	if state != "RECONCILIATION_REQUIRED" {
		t.Fatal("fixture state", state)
	}
	ageCloseout(t, owner, f.request.RunID, 301)
	c := RunCloseout{RunID: f.request.RunID, State: state, RunVersion: version, RemoteOutcome: RemoteMayExist, RemoteCheckedAt: remoteCheck(t, f.store, 0)}
	// Concurrent identical commands record one decision.
	var group sync.WaitGroup
	failures := make(chan error, 6)
	for range 6 {
		group.Go(func() {
			if _, err := f.store.CloseStuckRun(ctx, c); err != nil {
				failures <- err
			}
		})
	}
	group.Wait()
	close(failures)
	for err := range failures {
		t.Fatal("concurrent replay", err)
	}
	if state, after := closeoutState(t, f.store, c.RunID); state != "BLOCKED" || after != version+1 {
		t.Fatal("reconciliation closeout", state, after)
	}
	// The same Jira issue can run again, and a later callback for the old run
	// neither reactivates it nor collides with the new active run.
	again := admissionForTest(t, "after-closeout")
	if err := f.store.db.QueryRowContext(ctx, `SELECT jira_site_id,jira_project_id,jira_issue_id,gitlab_project_id FROM orchestration.workflow_runs WHERE run_id=$1::uuid`, c.RunID).Scan(&again.JiraSiteID, &again.JiraProjectID, &again.JiraIssueID, &again.GitLabProjectID); err != nil {
		t.Fatal(err)
	}
	if _, err := f.store.Admit(ctx, again); err != nil {
		t.Fatal("closed run still holds its slot", err)
	}
	later := confirmedCallback(f, 6)
	later.KnownMRIIDs = []int64{17, 18}
	later.MergeRequest = "BLOCKED"
	sendCallback(t, f, later)
	if status, err := f.store.RunCloseoutStatus(ctx, c.RunID); err != nil || status.State != "BLOCKED" || len(status.KnownMRIIDs) != 2 {
		t.Fatal("late facts after closeout", status, err)
	}
}

func TestRunCloseoutReviewAndProbeNeverAuthorized(t *testing.T) {
	ctx := testContext(t)
	owner := deliveryAuthorityDatabase(t, "asep_orch_migrator", "ASEP_DELIVERY_MIGRATOR_TEST_PASSWORD")
	f := deliveryReviewFixture(t)
	c := RunCloseout{RunID: f.request.RunID, State: "REVIEWING", RunVersion: 8}
	denyCloseout(t, f.store, c, "live review lease")
	ageCloseout(t, owner, c.RunID, 301)
	if done, err := f.store.CloseStuckRun(ctx, c); err != nil || done.State != "CANCELLED" || done.NeedsRemoteOutcome {
		t.Fatal("expired review closeout", done, err)
	}
	if _, err := f.store.CloseStuckRun(ctx, c); err != nil {
		t.Fatal("two-step replay", err)
	}
	if _, err := f.store.AuthorizeDelivery(ctx, f.evidence); err == nil {
		t.Fatal("closed review was authorized")
	}

	s, _, submission := controlledFixture(t)
	state, version := closeoutState(t, s, submission.Request.RunID)
	if state != "IMPLEMENTING" {
		t.Fatal("probe fixture state", state)
	}
	ageCloseout(t, owner, submission.Request.RunID, 301)
	if done, err := s.CloseStuckRun(ctx, RunCloseout{RunID: submission.Request.RunID, State: state, RunVersion: version}); err != nil || done.State != "CANCELLED" {
		t.Fatal("abandoned probe closeout", done, err)
	}
}

func TestRunCloseoutRefusesOtherOwnersAndForgedAudit(t *testing.T) {
	s := storeForTest(t)
	ctx := testContext(t)
	owner := deliveryAuthorityDatabase(t, "asep_orch_migrator", "ASEP_DELIVERY_MIGRATOR_TEST_PASSWORD")
	synthetic, err := s.Admit(ctx, admissionForTest(t, "closeout-refused"))
	if err != nil {
		t.Fatal(err)
	}
	ageCloseout(t, owner, synthetic.RunID, 900)
	state, version := closeoutState(t, s, synthetic.RunID)
	if status, err := s.RunCloseoutStatus(ctx, synthetic.RunID); err != nil || status.Next != "UNSUPPORTED" {
		t.Fatal("synthetic run lost its own stop contract", status, err)
	}
	denyCloseout(t, s, RunCloseout{RunID: synthetic.RunID, State: state, RunVersion: version}, "synthetic run")

	completed := authorizedDeliveryFixture(t)
	sendCallback(t, completed, confirmedCallback(completed, 5))
	state, version = closeoutState(t, s, completed.request.RunID)
	if state != "COMPLETED_DRAFT_MR" {
		t.Fatal("fixture completion", state)
	}
	denyCloseout(t, s, RunCloseout{RunID: completed.request.RunID, State: state, RunVersion: version, RemoteOutcome: RemoteMayExist, RemoteCheckedAt: remoteCheck(t, s, 0)}, "completed run")

	// Even a direct runtime write cannot record closeout as success or reactivation.
	for _, edge := range [][2]string{{"DELIVERY_PENDING", "COMPLETED_DRAFT_MR"}, {"RECONCILIATION_REQUIRED", "COMPLETED_DRAFT_MR"}, {"CANCEL_REQUESTED", "BLOCKED"}, {"BLOCKED", "INVESTIGATING"}} {
		_, err = s.db.ExecContext(ctx, `INSERT INTO orchestration.workflow_transitions(transition_id,run_id,from_state,to_state,prior_run_version,evidence_ref,control_operation_id,control_kind,control_digest_version,control_payload_sha256,control_policy_epoch,control_source_fingerprint_sha256)
 VALUES($1::uuid,$2::uuid,$3,$4,900,'owner-closeout:forged',$1::uuid,'OWNER_CLOSEOUT',1,$5,1,$5)`, newCloseoutID(t), synthetic.RunID, edge[0], edge[1], strings.Repeat("a", 64))
		var failure *pgconn.PgError
		if !errors.As(err, &failure) || failure.Code != "23514" {
			t.Fatalf("forged closeout edge %v: %v", edge, err)
		}
	}
}
