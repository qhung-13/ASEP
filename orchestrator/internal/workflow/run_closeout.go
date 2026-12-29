package workflow

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"strconv"
	"time"
)

// Owner closeout releases the active slot held by a run that no component can
// advance. It never completes a run, retries work, reads or writes GitLab, or
// converts an uncertain remote effect into "nothing happened".
const (
	RemoteNoSend   = "NO_SEND"   // Owner checked the Java ledger and GitLab: nothing was sent.
	RemoteMayExist = "MAY_EXIST" // A branch or Draft MR may exist; its facts stay on record.

	closeoutAdmissionIdle = vnT16AdmissionHeadroom
	// Longer than the delivery unit's 100-second bound, so a send that passed its
	// last authority check before the fence has finished before anyone attests.
	closeoutQuiet = 300 * time.Second
)

// RunCloseout comes only from the root-installed Owner configuration. State and
// RunVersion are what the Owner reviewed; any later movement invalidates it.
type RunCloseout struct {
	RunID           string     `json:"runId"`
	State           string     `json:"state,omitempty"`
	RunVersion      int64      `json:"runVersion"`
	RemoteOutcome   string     `json:"remoteOutcome,omitempty"`
	RemoteCheckedAt *time.Time `json:"remoteCheckedAt,omitempty"`
}

type RunCloseoutStatus struct {
	RunID              string    `json:"runId"`
	State              string    `json:"state"`
	RunVersion         int64     `json:"runVersion"`
	PolicyID           string    `json:"policyId"`
	Next               string    `json:"next"` // CANCEL, WAIT, CLOSE, CLOSED or UNSUPPORTED
	CloseableAfter     time.Time `json:"closeableAfter,omitzero"`
	OperationID        string    `json:"operationId,omitempty"`
	NeedsRemoteOutcome bool      `json:"needsRemoteOutcome"`
	RecordedSend       bool      `json:"recordedSend"`
	KnownMRIIDs        []int64   `json:"knownMrIids"`
	SchemaReady        bool      `json:"schemaReady"`
}

type closeoutFacts struct {
	RunCloseoutStatus
	epoch       int64
	fingerprint string
	target      string
	now         time.Time
}

func terminalRunState(state string) bool {
	switch state {
	case "COMPLETED_DRAFT_MR", "BLOCKED", "ESCALATED", "FAILED", "CANCELLED", "SUPERSEDED":
		return true
	}
	return false
}

func (c RunCloseout) hash() string {
	checked := ""
	if c.RemoteCheckedAt != nil {
		checked = c.RemoteCheckedAt.UTC().Format(time.RFC3339Nano)
	}
	return digestFields([]string{"asep-owner-closeout-v1", c.RunID, c.State, strconv.FormatInt(c.RunVersion, 10), c.RemoteOutcome, checked})
}

func (c RunCloseout) operationID() string {
	hash := c.hash()
	return hash[:8] + "-" + hash[8:12] + "-" + hash[12:16] + "-" + hash[16:20] + "-" + hash[20:32]
}

func (c RunCloseout) evidenceRef() string {
	switch c.RemoteOutcome {
	case RemoteNoSend:
		return "owner-closeout:no-send-attested:" + c.RemoteCheckedAt.UTC().Format(time.RFC3339)
	case RemoteMayExist:
		return "owner-closeout:remote-may-exist:" + c.RemoteCheckedAt.UTC().Format(time.RFC3339)
	default:
		return "owner-closeout:delivery-never-authorized"
	}
}

// readCloseoutFacts takes the run lock first when used for a mutation, matching
// the run -> task order of every other gate. Time comes from PostgreSQL after it.
func readCloseoutFacts(ctx context.Context, db executionReader, run string, lock bool) (closeoutFacts, error) {
	var f closeoutFacts
	var trigger string
	var created time.Time
	query := `SELECT run_id::text,state,run_version,policy_id,policy_epoch,source_fingerprint_sha256,trigger_kind,created_at
 FROM orchestration.workflow_runs WHERE run_id=$1::uuid`
	if lock {
		query += ` FOR UPDATE`
	}
	if err := db.QueryRowContext(ctx, query, run).Scan(&f.RunID, &f.State, &f.RunVersion, &f.PolicyID, &f.epoch, &f.fingerprint, &trigger, &created); err != nil {
		return f, ErrDeliveryDenied
	}
	var fenced, lease, profile sql.NullTime
	var control, operation sql.NullString
	var known []byte
	err := db.QueryRowContext(ctx, `SELECT clock_timestamp(),
 (SELECT created_at FROM orchestration.workflow_transitions WHERE run_id=$1::uuid AND prior_run_version=$2::bigint-1),
 (SELECT control_kind FROM orchestration.workflow_transitions WHERE run_id=$1::uuid AND prior_run_version=$2::bigint-1),
 (SELECT max(lease_expires_at) FROM orchestration.task_deliveries WHERE run_id=$1::uuid AND status='LEASED'),
 (SELECT expires_at FROM orchestration.workflow_slice_profiles WHERE run_id=$1::uuid),
 (SELECT operation_id::text FROM orchestration.delivery_authorizations WHERE run_id=$1::uuid),
 EXISTS(SELECT 1 FROM orchestration.delivery_outcome_inbox i JOIN orchestration.delivery_authorizations a USING(operation_id)
   WHERE a.run_id=$1::uuid AND ((i.payload->>'pushClaimed')::boolean OR (i.payload->>'mrClaimed')::boolean))
 OR EXISTS(SELECT 1 FROM orchestration.delivery_observations o JOIN orchestration.delivery_authorizations a USING(operation_id)
   WHERE a.run_id=$1::uuid AND (o.last_confirmed_push_head IS NOT NULL OR jsonb_array_length(o.known_mr_iids)>0)),
 COALESCE((SELECT o.known_mr_iids FROM orchestration.delivery_observations o JOIN orchestration.delivery_authorizations a USING(operation_id) WHERE a.run_id=$1::uuid),'[]'::jsonb),
 EXISTS(SELECT 1 FROM pg_constraint WHERE conrelid='orchestration.workflow_transitions'::regclass
   AND conname='ck_cancel_request_metadata' AND pg_get_constraintdef(oid) LIKE '%OWNER_CLOSEOUT%')`, run, f.RunVersion).
		Scan(&f.now, &fenced, &control, &lease, &profile, &operation, &f.RecordedSend, &known, &f.SchemaReady)
	if err != nil || json.Unmarshal(known, &f.KnownMRIIDs) != nil {
		return f, ErrDeliveryDenied
	}
	f.OperationID = operation.String
	since := created
	if fenced.Valid {
		since = fenced.Time
	}
	if terminalRunState(f.State) {
		f.Next = "CLOSED"
		return f, nil
	}
	f.Next = "UNSUPPORTED"
	next := "CLOSE"
	pricing := trigger == "MANUAL" && (pricingExecutionPolicy(f.PolicyID) || f.PolicyID == vnT16Policy)
	switch f.State {
	case "ADMITTED", "INVESTIGATING", "PLANNING", "VERIFYING", "IMPLEMENTING":
		if f.State == "IMPLEMENTING" && trigger == "CONTROLLER_PROBE" {
			next = "CANCEL"
			break
		}
		// Synthetic slices and RF-07 runs keep their own evidence-bearing stops.
		if !pricing {
			return f, nil
		}
		f.target = map[string]string{"ADMITTED": "BLOCKED", "INVESTIGATING": "ESCALATED", "PLANNING": "ESCALATED", "IMPLEMENTING": "FAILED", "VERIFYING": "BLOCKED"}[f.State]
		f.CloseableAfter = since.Add(closeoutQuiet)
		if f.State == "ADMITTED" {
			f.CloseableAfter = since.Add(closeoutAdmissionIdle)
		} else if profile.Valid {
			f.CloseableAfter = profile.Time
		}
	case "REVIEWING", "DELIVERY_PENDING":
		next = "CANCEL"
	case "CANCEL_REQUESTED", "RECONCILIATION_REQUIRED":
		f.target = "BLOCKED"
		if f.State == "CANCEL_REQUESTED" {
			// CANCEL_REQUEST needs its keeper cleanup proof, never this attestation.
			if control.String != "DELIVERY_CANCEL" {
				return f, nil
			}
			f.target = "CANCELLED"
		}
		f.CloseableAfter = since
		if operation.Valid {
			f.NeedsRemoteOutcome = true
			f.CloseableAfter = since.Add(closeoutQuiet)
		}
	default:
		return f, nil
	}
	if lease.Valid && lease.Time.After(f.now) && lease.Time.After(f.CloseableAfter) {
		f.CloseableAfter = lease.Time // A live worker is not a stuck run.
	}
	f.Next = next
	if f.CloseableAfter.After(f.now) {
		f.Next = "WAIT"
	}
	return f, nil
}

// RunCloseoutStatus is read-only and usable before State/RunVersion are chosen.
func (s *Store) RunCloseoutStatus(ctx context.Context, run string) (RunCloseoutStatus, error) {
	if !canonicalUUID(run) {
		return RunCloseoutStatus{}, ErrDeliveryDenied
	}
	f, err := readCloseoutFacts(ctx, s.db, run, false)
	return f.RunCloseoutStatus, err
}

// CloseStuckRun performs the next supported step. A run that could still deliver
// is first fenced with the existing cancellation; closing it is a later step once
// the quiet period has passed. Exact replays return the recorded outcome.
func (s *Store) CloseStuckRun(ctx context.Context, c RunCloseout) (RunCloseoutStatus, error) {
	if !canonicalUUID(c.RunID) || c.State == "" || c.RunVersion < 0 || (c.RemoteOutcome == "") != (c.RemoteCheckedAt == nil) ||
		c.RemoteOutcome != "" && c.RemoteOutcome != RemoteNoSend && c.RemoteOutcome != RemoteMayExist {
		return RunCloseoutStatus{}, ErrDeliveryDenied
	}
	closed, err := s.closeStuckRun(ctx, c)
	if err != nil {
		return RunCloseoutStatus{}, err
	}
	if !closed {
		current, err := s.RunCloseoutStatus(ctx, c.RunID)
		if err != nil || current.Next != "CANCEL" || current.State != c.State || current.RunVersion != c.RunVersion {
			return RunCloseoutStatus{}, ErrDeliveryDenied
		}
		// An attestation made before the fence cannot describe what happens after it.
		if c.RemoteOutcome != "" || !current.SchemaReady {
			return RunCloseoutStatus{}, ErrDeliveryDenied
		}
		if err = s.CancelDelivery(ctx, c.RunID, c.RunVersion); err != nil {
			return RunCloseoutStatus{}, err
		}
		if current, err = s.RunCloseoutStatus(ctx, c.RunID); err != nil || current.Next != "CLOSE" || current.NeedsRemoteOutcome {
			return current, err
		}
		if _, err = s.closeStuckRun(ctx, c); err != nil {
			return RunCloseoutStatus{}, err
		}
	}
	return s.RunCloseoutStatus(ctx, c.RunID)
}

// closeStuckRun reports false when the run must be fenced by cancellation first.
func (s *Store) closeStuckRun(ctx context.Context, c RunCloseout) (bool, error) {
	tx, err := s.db.BeginTx(ctx, &sql.TxOptions{Isolation: sql.LevelReadCommitted})
	if err != nil {
		return false, err
	}
	defer tx.Rollback()
	f, err := readCloseoutFacts(ctx, tx, c.RunID, true)
	if err != nil {
		return false, err
	}
	var recorded string
	err = tx.QueryRowContext(ctx, `SELECT control_payload_sha256 FROM orchestration.workflow_transitions
 WHERE control_operation_id=$1::uuid AND run_id=$2::uuid AND control_kind='OWNER_CLOSEOUT'`, c.operationID(), c.RunID).Scan(&recorded)
	if err == nil && recorded == c.hash() {
		return true, nil
	}
	if !errors.Is(err, sql.ErrNoRows) {
		return false, ErrDeliveryDenied
	}
	// The reviewed version may be followed only by this run's own cancellation.
	reviewed := f.State == c.State && f.RunVersion == c.RunVersion
	if reviewed && f.Next == "CANCEL" {
		return false, nil
	}
	if !reviewed && f.State == "CANCEL_REQUESTED" && f.RunVersion == c.RunVersion+1 {
		if err = tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM orchestration.workflow_transitions WHERE run_id=$1::uuid
 AND prior_run_version=$2 AND from_state=$3 AND control_kind='DELIVERY_CANCEL')`, c.RunID, c.RunVersion, c.State).Scan(&reviewed); err != nil {
			return false, ErrDeliveryDenied
		}
	}
	if !reviewed || f.Next != "CLOSE" || !f.SchemaReady || f.NeedsRemoteOutcome != (c.RemoteOutcome != "") {
		return false, ErrDeliveryDenied
	}
	if f.NeedsRemoteOutcome && (c.RemoteCheckedAt.Before(f.CloseableAfter) || c.RemoteCheckedAt.After(f.now) ||
		c.RemoteOutcome == RemoteNoSend && f.RecordedSend) {
		return false, ErrDeliveryDenied
	}
	transition, err := freshUUID()
	if err != nil {
		return false, err
	}
	for _, q := range []struct {
		sql  string
		args []any
	}{
		{`UPDATE orchestration.workflow_runs SET state=$2,run_version=run_version+1,updated_at=clock_timestamp() WHERE run_id=$1::uuid`, []any{c.RunID, f.target}},
		{`UPDATE orchestration.task_deliveries SET status='CANCELLED',lease_epoch=lease_epoch+1,updated_at=clock_timestamp() WHERE run_id=$1::uuid AND status IN ('QUEUED','LEASED')`, []any{c.RunID}},
		{`UPDATE orchestration.stage_attempts SET state=CASE state WHEN 'RUNNING' THEN 'FAILED' ELSE 'CANCELLED' END,completed_at=clock_timestamp() WHERE run_id=$1::uuid AND state IN ('PENDING','RUNNING')`, []any{c.RunID}},
		{`INSERT INTO orchestration.workflow_transitions(transition_id,run_id,from_state,to_state,prior_run_version,evidence_ref,
 control_operation_id,control_kind,control_digest_version,control_payload_sha256,control_policy_epoch,control_source_fingerprint_sha256)
 VALUES($1::uuid,$2::uuid,$3,$4,$5,$6,$7::uuid,'OWNER_CLOSEOUT',1,$8,$9,$10)`,
			[]any{transition, c.RunID, f.State, f.target, f.RunVersion, c.evidenceRef(), c.operationID(), c.hash(), f.epoch, f.fingerprint}},
	} {
		if _, err = tx.ExecContext(ctx, q.sql, q.args...); err != nil {
			return false, ErrDeliveryDenied
		}
	}
	if err = tx.Commit(); err != nil {
		return false, &resultUnknownError{err}
	}
	return true, nil
}
