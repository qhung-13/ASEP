package workflow

import (
	"context"
	"database/sql"
	"errors"
)

const vnT16Policy = "vn-t16-intake-v1"
const vnT16Command = "64161016-0047-4cd1-8110-000000091142"
const vnT16Base = "438105394664f7332eb920a172c429f9428bb867"

type VnT16IntakeStatus struct {
	State       string `json:"state"`
	RunID       string `json:"runId,omitempty"`
	Fingerprint string `json:"fingerprint,omitempty"`
	Outcome     string `json:"outcome,omitempty"`
}

// The protected intake socket serves one Owner-approved admission slot.
func (s *Store) AdmitVnT16(ctx context.Context, fingerprint string) (VnT16IntakeStatus, error) {
	if !isLowerHex(fingerprint, 64) {
		return VnT16IntakeStatus{}, ErrDeliveryDenied
	}
	command := Admission{
		CommandID: vnT16Command, SubjectKey: "vn-t16:FIXTURE-47", ActorID: "owner-approved-vn-t16-intake",
		JiraSiteID: "00000000-0000-4000-8000-000000001001", JiraProjectID: "91002", JiraIssueID: "91142",
		GitLabProjectID: "87786140", RepositoryBaseSHA: vnT16Base, TargetBranch: "main", ObservedTargetHeadSHA: vnT16Base,
		SourceFingerprintSHA256: fingerprint, PolicyID: vnT16Policy, PolicyEpoch: 1, BudgetLimit: 1,
	}
	receipt, err := s.admitAt(ctx, command, nil, nil, "ADMITTED", "MANUAL")
	if err != nil {
		return VnT16IntakeStatus{}, err
	}
	return VnT16IntakeStatus{State: "ADMITTED", RunID: receipt.RunID, Fingerprint: fingerprint}, nil
}

func (s *Store) VnT16IntakeStatus(ctx context.Context) (VnT16IntakeStatus, error) {
	var status VnT16IntakeStatus
	var version int64
	err := s.db.QueryRowContext(ctx, `SELECT state,run_id::text,source_fingerprint_sha256,run_version,
        COALESCE((SELECT a.state FROM orchestration.stage_attempts a
          WHERE a.run_id=r.run_id AND a.stage='INVESTIGATING' AND a.semantic_attempt_no=1),'')
		FROM orchestration.workflow_runs r WHERE command_id=$1::uuid AND policy_id=$2 AND policy_epoch=1`,
		vnT16Command, vnT16Policy).Scan(&status.State, &status.RunID, &status.Fingerprint, &version, &status.Outcome)
	if errors.Is(err, sql.ErrNoRows) {
		return VnT16IntakeStatus{State: "READY"}, nil
	}
	if err == nil && !(status.State == "ADMITTED" && version == 0 || status.State == "INVESTIGATING" && version == 1) {
		return VnT16IntakeStatus{}, ErrDeliveryDenied
	}
	return status, err
}

func (s *Store) lookupVnT16Admission(ctx context.Context, digest string) (AdmissionReceipt, error) {
	var receipt AdmissionReceipt
	var previous string
	err := s.db.QueryRowContext(ctx, `SELECT run_id::text,command_payload_sha256 FROM orchestration.workflow_runs
		WHERE command_id=$1::uuid AND policy_id=$2 AND state='ADMITTED'`, vnT16Command, vnT16Policy).
		Scan(&receipt.RunID, &previous)
	if errors.Is(err, sql.ErrNoRows) || err == nil && previous != digest {
		return AdmissionReceipt{}, ErrConflict
	}
	receipt.Replayed = err == nil
	return receipt, err
}
