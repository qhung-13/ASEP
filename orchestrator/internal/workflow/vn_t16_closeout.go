package workflow

import (
	"context"
	"database/sql"
	"time"
)

// closeExpiredVnT16Investigation is a Go-owned disposition for a completed
// investigation whose execution window expired. The protected Owner command
// binds the exact run, authoritative fingerprint, and original deadline.
func (s *Store) closeExpiredVnT16Investigation(ctx context.Context, runID, fingerprint string, deadline time.Time) error {
	if !canonicalUUID(runID) || !isLowerHex(fingerprint, 64) || deadline.IsZero() {
		return ErrDeliveryDenied
	}
	tx, err := s.db.BeginTx(ctx, &sql.TxOptions{Isolation: sql.LevelReadCommitted})
	if err != nil {
		return err
	}
	defer tx.Rollback()
	var attempt string
	var originalDeadline time.Time
	err = tx.QueryRowContext(ctx, `SELECT a.attempt_id::text,x.created_at+interval '300 seconds'
        FROM orchestration.workflow_runs r
        JOIN orchestration.workflow_transitions x ON x.run_id=r.run_id AND x.prior_run_version=0
        JOIN orchestration.stage_attempts a ON a.run_id=r.run_id AND a.attempt_id=x.attempt_id
        JOIN orchestration.task_deliveries d ON d.run_id=r.run_id AND d.attempt_id=a.attempt_id
        WHERE r.run_id=$1::uuid AND r.command_id=$2::uuid AND r.policy_id=$3 AND r.policy_epoch=1
          AND r.state='INVESTIGATING' AND r.run_version=1 AND r.budget_limit=1 AND r.budget_used=1
          AND r.source_fingerprint_sha256=$4 AND r.repository_base_sha=$5
          AND x.from_state='ADMITTED' AND x.to_state='INVESTIGATING' AND x.budget_debit=1
          AND a.stage='INVESTIGATING' AND a.semantic_attempt_no=1 AND a.state='SUCCEEDED'
          AND d.stage='INVESTIGATING' AND d.status='COMPLETED' AND d.claimant_id=$6
          AND d.lease_epoch=1 AND d.delivery_count=1 AND a.completed_at<=d.lease_expires_at
        FOR UPDATE OF r`, runID, vnT16Command, vnT16Policy, fingerprint, vnT16Base, vnT16Claimant).
		Scan(&attempt, &originalDeadline)
	if err != nil || !deadline.Equal(originalDeadline) {
		return ErrDeliveryDenied
	}
	result, err := tx.ExecContext(ctx, `UPDATE orchestration.workflow_runs r
        SET state='ESCALATED',run_version=2,updated_at=clock_timestamp()
        WHERE r.run_id=$1::uuid AND $2::timestamptz<=clock_timestamp()
          AND NOT EXISTS (SELECT 1 FROM orchestration.task_deliveries d WHERE d.run_id=r.run_id AND d.status IN ('QUEUED','LEASED'))
          AND NOT EXISTS (SELECT 1 FROM orchestration.workflow_outbox o WHERE o.run_id=r.run_id)
          AND NOT EXISTS (SELECT 1 FROM orchestration.delivery_authorizations g WHERE g.run_id=r.run_id)`, runID, originalDeadline)
	if err := oneCancellationRow(result, err); err != nil {
		return ErrDeliveryDenied
	}
	transition, err := freshUUID()
	if err != nil {
		return err
	}
	_, err = tx.ExecContext(ctx, `INSERT INTO orchestration.workflow_transitions
        (transition_id,run_id,attempt_id,from_state,to_state,prior_run_version,evidence_ref)
        VALUES($1::uuid,$2::uuid,$3::uuid,'INVESTIGATING','ESCALATED',1,'vn-t16:execution-window-expired')`, transition, runID, attempt)
	if err != nil {
		return err
	}
	return tx.Commit()
}

// CloseExpiredVnT16Investigation is exposed only by the protected, config-bound
// Owner command. It is deliberately absent from intake/agent socket actions.
func (s *Store) CloseExpiredVnT16Investigation(ctx context.Context, runID, fingerprint string, deadline time.Time) error {
	return s.closeExpiredVnT16Investigation(ctx, runID, fingerprint, deadline)
}

// VnT16CloseoutStatus reconciles the original decision without mutating it or
// treating an absent result as permission to issue a replacement admission.
func (s *Store) VnT16CloseoutStatus(ctx context.Context, runID, fingerprint string, deadline time.Time) (string, error) {
	if !canonicalUUID(runID) || !isLowerHex(fingerprint, 64) || deadline.IsZero() {
		return "", ErrDeliveryDenied
	}
	var state string
	err := s.db.QueryRowContext(ctx, `SELECT r.state FROM orchestration.workflow_runs r
 JOIN orchestration.workflow_transitions x ON x.run_id=r.run_id AND x.prior_run_version=0
 WHERE r.run_id=$1::uuid AND r.command_id=$2::uuid AND r.policy_id=$3 AND r.policy_epoch=1
 AND r.source_fingerprint_sha256=$4 AND x.created_at+interval '300 seconds'=$5
 AND ((r.state='INVESTIGATING' AND r.run_version=1) OR
 (r.state='ESCALATED' AND r.run_version=2 AND EXISTS(SELECT 1 FROM orchestration.workflow_transitions c
 WHERE c.run_id=r.run_id AND c.prior_run_version=1 AND c.from_state='INVESTIGATING'
 AND c.to_state='ESCALATED' AND c.evidence_ref='vn-t16:execution-window-expired')))`,
		runID, vnT16Command, vnT16Policy, fingerprint, deadline).Scan(&state)
	if err != nil {
		return "", ErrDeliveryDenied
	}
	return state, nil
}

// VnT16CloseoutFingerprint obtains the original source binding from Go's own
// durable record, constrained by the root-reviewed run and immutable deadline.
// This avoids copying the fingerprint into another long-lived operator file.
func (s *Store) VnT16CloseoutFingerprint(ctx context.Context, run string, deadline time.Time) (string, error) {
	if !canonicalUUID(run) || deadline.IsZero() {
		return "", ErrDeliveryDenied
	}
	var fingerprint string
	err := s.db.QueryRowContext(ctx, `SELECT r.source_fingerprint_sha256 FROM orchestration.workflow_runs r
 JOIN orchestration.workflow_transitions x ON x.run_id=r.run_id AND x.prior_run_version=0
 WHERE r.run_id=$1::uuid AND r.command_id=$2::uuid AND r.policy_id=$3 AND r.policy_epoch=1
 AND r.repository_base_sha=$4 AND x.from_state='ADMITTED' AND x.to_state='INVESTIGATING'
 AND x.created_at+interval '300 seconds'=$5`, run, vnT16Command, vnT16Policy, vnT16Base, deadline).Scan(&fingerprint)
	if err != nil || !isLowerHex(fingerprint, 64) {
		return "", ErrDeliveryDenied
	}
	return fingerprint, nil
}
