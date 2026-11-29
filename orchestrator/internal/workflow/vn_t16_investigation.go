package workflow

import (
	"context"
	"database/sql"
	"time"
)

const vnT16Claimant = "vn-t16-local-investigation"

type VnT16InvestigationPermit struct {
	RunID         string    `json:"runId"`
	AttemptID     string    `json:"attemptId"`
	TaskID        string    `json:"taskId"`
	ModelDeadline time.Time `json:"modelDeadline"`
	RunDeadline   time.Time `json:"runDeadline"`
}

// StartVnT16Investigation changes the held row and reserves one model call in
// the same transaction. A replay cannot obtain a permit or redeliver the task.
func (s *Store) StartVnT16Investigation(ctx context.Context, runID, fingerprint string) (VnT16InvestigationPermit, error) {
	if !canonicalUUID(runID) || !isLowerHex(fingerprint, 64) {
		return VnT16InvestigationPermit{}, ErrDeliveryDenied
	}
	attempt, err := freshUUID()
	if err != nil {
		return VnT16InvestigationPermit{}, err
	}
	task, err := freshUUID()
	if err != nil {
		return VnT16InvestigationPermit{}, err
	}
	transition, err := freshUUID()
	if err != nil {
		return VnT16InvestigationPermit{}, err
	}
	tx, err := s.db.BeginTx(ctx, &sql.TxOptions{Isolation: sql.LevelReadCommitted})
	if err != nil {
		return VnT16InvestigationPermit{}, err
	}
	defer tx.Rollback()
	var started time.Time
	err = tx.QueryRowContext(ctx, `UPDATE orchestration.workflow_runs
        SET state='INVESTIGATING',run_version=1,budget_used=1,updated_at=clock_timestamp()
        WHERE run_id=$1::uuid AND command_id=$2::uuid AND policy_id=$3 AND policy_epoch=1
          AND state='ADMITTED' AND run_version=0 AND budget_limit=1 AND budget_used=0
          AND source_fingerprint_sha256=$4 AND repository_base_sha=$5
          AND created_at<=clock_timestamp()
          AND created_at + interval '24 hours' > clock_timestamp()+interval '300 seconds'
        RETURNING updated_at`, runID, vnT16Command, vnT16Policy, fingerprint, vnT16Base).Scan(&started)
	if err != nil {
		return VnT16InvestigationPermit{}, ErrDeliveryDenied
	}
	modelDeadline := started.Add(45 * time.Second)
	if _, err = tx.ExecContext(ctx, `INSERT INTO orchestration.stage_attempts
        (attempt_id,run_id,stage,semantic_attempt_no,state,input_artifact_ref,created_at)
        VALUES ($1::uuid,$2::uuid,'INVESTIGATING',1,'RUNNING',$3,$4)`, attempt, runID, "jira-sha256:"+fingerprint, started); err != nil {
		return VnT16InvestigationPermit{}, err
	}
	if _, err = tx.ExecContext(ctx, `INSERT INTO orchestration.task_deliveries
        (task_id,run_id,attempt_id,stage,status,claimant_id,lease_epoch,lease_expires_at,delivery_count)
        VALUES ($1::uuid,$2::uuid,$3::uuid,'INVESTIGATING','LEASED',$4,1,$5,1)`, task, runID, attempt, vnT16Claimant, modelDeadline); err != nil {
		return VnT16InvestigationPermit{}, err
	}
	if _, err = tx.ExecContext(ctx, `INSERT INTO orchestration.workflow_transitions
        (transition_id,run_id,attempt_id,from_state,to_state,prior_run_version,budget_debit,created_at)
        VALUES ($1::uuid,$2::uuid,$3::uuid,'ADMITTED','INVESTIGATING',0,1,$4)`, transition, runID, attempt, started); err != nil {
		return VnT16InvestigationPermit{}, err
	}
	if err = tx.Commit(); err != nil {
		return VnT16InvestigationPermit{}, err
	}
	return VnT16InvestigationPermit{runID, attempt, task, modelDeadline, started.Add(300 * time.Second)}, nil
}

// FinishVnT16Investigation records only the outcome. It cannot queue planning.
func (s *Store) FinishVnT16Investigation(ctx context.Context, runID, task, attempt, outcome string) error {
	if !canonicalUUID(runID) || !canonicalUUID(task) || !canonicalUUID(attempt) || (outcome != "SUCCEEDED" && outcome != "FAILED") {
		return ErrDeliveryDenied
	}
	tx, err := s.db.BeginTx(ctx, &sql.TxOptions{Isolation: sql.LevelReadCommitted})
	if err != nil {
		return err
	}
	defer tx.Rollback()
	var held bool
	err = tx.QueryRowContext(ctx, `SELECT true FROM orchestration.workflow_runs
        WHERE run_id=$1::uuid AND command_id=$2::uuid AND policy_id=$3 AND policy_epoch=1
          AND state='INVESTIGATING' AND run_version=1 FOR UPDATE`, runID, vnT16Command, vnT16Policy).Scan(&held)
	if err != nil {
		return ErrDeliveryDenied
	}
	var expired bool
	err = tx.QueryRowContext(ctx, `UPDATE orchestration.task_deliveries SET status='COMPLETED',updated_at=clock_timestamp()
        WHERE run_id=$1::uuid AND task_id=$2::uuid AND attempt_id=$3::uuid AND stage='INVESTIGATING'
          AND status='LEASED' AND claimant_id=$4 AND lease_epoch=1
        RETURNING lease_expires_at<=clock_timestamp()`, runID, task, attempt, vnT16Claimant).Scan(&expired)
	if err != nil || (expired && outcome == "SUCCEEDED") {
		return ErrDeliveryDenied
	}
	result, err := tx.ExecContext(ctx, `UPDATE orchestration.stage_attempts SET state=$3,completed_at=clock_timestamp()
        WHERE run_id=$1::uuid AND attempt_id=$2::uuid AND stage='INVESTIGATING' AND state='RUNNING'`, runID, attempt, outcome)
	if err != nil {
		return err
	}
	if count, err := result.RowsAffected(); err != nil || count != 1 {
		return ErrDeliveryDenied
	}
	return tx.Commit()
}
