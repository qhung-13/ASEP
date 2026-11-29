package workflow

// Protected VN-T16 connector. It reuses the existing workflow, finite profile,
// result receipts and authority-owned candidate evidence; no delivery authority
// or live-policy defaults are issued by these methods.
import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"strings"
	"time"
)

const VnT16ExecutionPolicy = "vn-t16-local-v1"
const MvpPricingExecutionPolicy = "vnext-mvp-pricing-fixture-v1"
const vnT16AdmissionHeadroom = 330 * time.Second

func pricingSubject(policy string) (label, issueID string) {
	switch policy {
	case VnT16ExecutionPolicy:
		return "vn-t16:FIXTURE-47", "91142"
	case MvpPricingExecutionPolicy:
		return "vn-t16:FIXTURE-48", "91150"
	default:
		return "", ""
	}
}

func pricingExecutionPolicy(policy string) bool {
	label, _ := pricingSubject(policy)
	return label != ""
}

// Scope originates only in the root-installed execution configuration.
// Changing command or expiry requires a new reviewed configuration, never retry.
type VnT16ExecutionScope struct {
	CommandID string    `json:"commandId"`
	ExpiresAt time.Time `json:"expiresAt"`
	IssueKey  string    `json:"issueKey,omitempty"`
}

func (c VnT16ExecutionScope) Valid(now time.Time) bool {
	return canonicalUUID(c.CommandID) && c.CommandID != vnT16Command && c.ExpiresAt.After(now) && c.supported()
}

func (c VnT16ExecutionScope) supported() bool {
	return c.IssueKey == "" || c.IssueKey == "FIXTURE-48"
}

func (c VnT16ExecutionScope) policy() string {
	if c.IssueKey == "FIXTURE-48" {
		return MvpPricingExecutionPolicy
	}
	return VnT16ExecutionPolicy
}

type VnT16ExecutionStatus struct {
	State       string `json:"state"`
	RunID       string `json:"runId,omitempty"`
	Version     int64  `json:"version"`
	Fingerprint string `json:"fingerprint,omitempty"`
}

func (s *Store) VnT16ExecutionStatus(ctx context.Context, c VnT16ExecutionScope) (VnT16ExecutionStatus, error) {
	var r VnT16ExecutionStatus
	if !c.supported() {
		return r, ErrDeliveryDenied
	}
	policy := c.policy()
	_, issueID := pricingSubject(policy)
	var deployed bool
	if s.db.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM pg_constraint WHERE conrelid='orchestration.workflow_slice_profiles'::regclass AND conname='workflow_slice_profiles_scope_prefix_check' AND pg_get_constraintdef(oid) LIKE '%vn-t16%') AND EXISTS(SELECT 1 FROM pg_constraint WHERE conrelid='orchestration.workflow_slice_reservations'::regclass AND conname='workflow_slice_reservations_tokens_check' AND pg_get_constraintdef(oid) LIKE '%1024%')`).Scan(&deployed) != nil || !deployed {
		return r, ErrDeliveryDenied
	}
	err := s.db.QueryRowContext(ctx, `SELECT state,run_id::text,run_version,source_fingerprint_sha256
    FROM orchestration.workflow_runs WHERE command_id=$1::uuid AND policy_id=$2 AND policy_epoch=1`, c.CommandID, policy).
		Scan(&r.State, &r.RunID, &r.Version, &r.Fingerprint)
	if errors.Is(err, sql.ErrNoRows) {
		var ready, active bool
		var now time.Time
		if s.db.QueryRowContext(ctx, `SELECT clock_timestamp(),EXISTS(SELECT 1 FROM orchestration.delivery_policies p
        JOIN orchestration.delivery_verification_profiles v USING(policy_id,policy_epoch)
        WHERE p.policy_id=$1 AND p.policy_epoch=1 AND p.enabled AND p.expires_at>clock_timestamp()+interval '330 seconds'
        AND (NOT $4::boolean OR p.expires_at=$3)),
        EXISTS(SELECT 1 FROM orchestration.workflow_runs WHERE jira_site_id='00000000-0000-4000-8000-000000001001'
        AND jira_project_id='91002' AND jira_issue_id=$2 AND gitlab_project_id='87786140'
        AND state NOT IN ('COMPLETED_DRAFT_MR','BLOCKED','ESCALATED','FAILED','CANCELLED','SUPERSEDED'))`, policy, issueID, c.ExpiresAt, policy == MvpPricingExecutionPolicy).Scan(&now, &ready, &active) != nil || !ready || !c.Valid(now) || !c.ExpiresAt.After(now.Add(vnT16AdmissionHeadroom)) {
			return r, ErrDeliveryDenied
		}
		if active {
			return VnT16ExecutionStatus{State: "BLOCKED_ACTIVE"}, nil
		}
		return VnT16ExecutionStatus{State: "READY"}, nil
	}
	return r, err
}
func (s *Store) AdmitVnT16Execution(ctx context.Context, c VnT16ExecutionScope, fingerprint string) (VnT16ExecutionStatus, error) {
	var now time.Time
	if s.db.QueryRowContext(ctx, `SELECT clock_timestamp()`).Scan(&now) != nil || !c.Valid(now) || !c.ExpiresAt.After(now.Add(vnT16AdmissionHeadroom)) {
		return VnT16ExecutionStatus{}, ErrDeliveryDenied
	}
	// Admission remains held: no agent task or model reservation exists yet.
	policy := c.policy()
	label, issueID := pricingSubject(policy)
	if policy == MvpPricingExecutionPolicy {
		if status, err := s.VnT16ExecutionStatus(ctx, c); err != nil || status.State != "READY" && status.State != "ADMITTED" {
			return VnT16ExecutionStatus{}, ErrDeliveryDenied
		}
	}
	a := Admission{CommandID: c.CommandID, SubjectKey: label, ActorID: ControllerClaimant,
		JiraSiteID: "00000000-0000-4000-8000-000000001001", JiraProjectID: "91002", JiraIssueID: issueID,
		GitLabProjectID: "87786140", RepositoryBaseSHA: vnT16Base, ObservedTargetHeadSHA: vnT16Base, TargetBranch: "main",
		SourceFingerprintSHA256: fingerprint, PolicyID: policy, PolicyEpoch: 1, BudgetLimit: 3}
	if _, err := s.admitAt(ctx, a, nil, nil, "ADMITTED", "MANUAL"); err != nil {
		return VnT16ExecutionStatus{}, err
	}
	return s.VnT16ExecutionStatus(ctx, c)
}

type VnT16StagePermit struct {
	Lease         TaskLease `json:"lease"`
	Version       int64     `json:"version"`
	Fingerprint   string    `json:"fingerprint"`
	RunDeadline   time.Time `json:"runDeadline"`
	ModelDeadline time.Time `json:"modelDeadline"`
	TokenLimit    int       `json:"tokenLimit"`
}

// ReserveVnT16Stage commits the initial transition/profile or claims a queued
// successor AND consumes one 1024-token model allowance in that transaction.
// No reclaimed lease, restart or repeated reservation yields another permit.
func (s *Store) ReserveVnT16Stage(ctx context.Context, c VnT16ExecutionScope, run, fingerprint string, version int64) (VnT16StagePermit, error) {
	if !canonicalUUID(run) || !isLowerHex(fingerprint, 64) || version < 0 || version > 4 {
		return VnT16StagePermit{}, ErrDeliveryDenied
	}
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return VnT16StagePermit{}, err
	}
	defer tx.Rollback()
	var state string
	var actual int64
	var now, admitted time.Time
	err = tx.QueryRowContext(ctx, `SELECT state,run_version,clock_timestamp(),created_at FROM orchestration.workflow_runs
     WHERE run_id=$1::uuid AND command_id=$2::uuid AND policy_id=$3 AND policy_epoch=1
     AND source_fingerprint_sha256=$4 AND repository_base_sha=$5 AND budget_limit=3 FOR UPDATE`, run, c.CommandID, c.policy(), fingerprint, vnT16Base).Scan(&state, &actual, &now, &admitted)
	if err != nil || actual != version || !c.Valid(now) || !admitted.Add(24*time.Hour).After(now.Add(300*time.Second)) {
		return VnT16StagePermit{}, ErrDeliveryDenied
	}
	policyExpiry, err := lockDeliveryPolicy(ctx, tx, c.policy(), 1)
	if err != nil || !policyExpiry.After(now) || c.policy() == MvpPricingExecutionPolicy && !policyExpiry.Equal(c.ExpiresAt) {
		return VnT16StagePermit{}, ErrDeliveryDenied
	}
	if state == "ADMITTED" && version == 0 {
		// Expiry starts here, not when a token is issued or admission is held.
		if tx.QueryRowContext(ctx, `SELECT clock_timestamp()`).Scan(&now) != nil || !c.ExpiresAt.After(now.Add(300*time.Second)) || !policyExpiry.After(now.Add(300*time.Second)) {
			return VnT16StagePermit{}, ErrDeliveryDenied
		}
		if _, err = tx.ExecContext(ctx, `INSERT INTO orchestration.workflow_slice_profiles(run_id,scope_prefix,expires_at,model_token_limit,maximum_model_calls,created_at)
        VALUES($1::uuid,'vn-t16',$2::timestamptz+interval '300 seconds',3072,3,$2)`, run, now); err != nil {
			return VnT16StagePermit{}, err
		}
		attempt, err := freshUUID()
		if err != nil {
			return VnT16StagePermit{}, err
		}
		task, err := freshUUID()
		if err != nil {
			return VnT16StagePermit{}, err
		}
		transition, err := freshUUID()
		if err != nil {
			return VnT16StagePermit{}, err
		}
		for _, q := range []struct {
			sql  string
			args []any
		}{
			{`UPDATE orchestration.workflow_runs SET state='INVESTIGATING',run_version=1,updated_at=$2 WHERE run_id=$1::uuid`, []any{run, now}},
			{`INSERT INTO orchestration.stage_attempts(attempt_id,run_id,stage,semantic_attempt_no) VALUES($1::uuid,$2::uuid,'INVESTIGATING',1)`, []any{attempt, run}},
			{`INSERT INTO orchestration.task_deliveries(task_id,run_id,attempt_id,stage) VALUES($1::uuid,$2::uuid,$3::uuid,'INVESTIGATING')`, []any{task, run, attempt}},
			{`INSERT INTO orchestration.workflow_transitions(transition_id,run_id,attempt_id,from_state,to_state,prior_run_version,evidence_ref,created_at) VALUES($1::uuid,$2::uuid,$3::uuid,'ADMITTED','INVESTIGATING',0,'vn-t16:bounded-local-start',$4)`, []any{transition, run, attempt, now}},
		} {
			if _, err = tx.ExecContext(ctx, q.sql, q.args...); err != nil {
				return VnT16StagePermit{}, err
			}
		}
		state = "INVESTIGATING"
		actual = 1
	}
	seconds := map[string]int{"INVESTIGATING": 45, "PLANNING": 45, "IMPLEMENTING": 75, "VERIFYING": 30}[state]
	if seconds == 0 {
		return VnT16StagePermit{}, ErrDeliveryDenied
	}
	p := VnT16StagePermit{Version: actual, Fingerprint: fingerprint, TokenLimit: 1024}
	p.Lease.RunID = run
	p.Lease.Stage = state
	p.Lease.ClaimantID = ControllerClaimant
	if state == "VERIFYING" {
		p.TokenLimit = 0
		err = tx.QueryRowContext(ctx, `SELECT expires_at FROM orchestration.workflow_slice_profiles WHERE run_id=$1::uuid AND scope_prefix='vn-t16' AND expires_at>clock_timestamp()`, run).Scan(&p.RunDeadline)
	} else {
		err = tx.QueryRowContext(ctx, `UPDATE orchestration.workflow_slice_profiles SET model_calls_reserved=model_calls_reserved+1,model_tokens_reserved=model_tokens_reserved+1024
     WHERE run_id=$1::uuid AND scope_prefix='vn-t16' AND expires_at>clock_timestamp()
     AND model_calls_reserved<maximum_model_calls AND model_tokens_reserved+1024<=model_token_limit RETURNING expires_at`, run).Scan(&p.RunDeadline)
	}
	if err != nil {
		return VnT16StagePermit{}, ErrSliceBudget
	}
	err = tx.QueryRowContext(ctx, `UPDATE orchestration.task_deliveries SET status='LEASED',claimant_id=$3,lease_epoch=1,delivery_count=1,
     lease_expires_at=LEAST(clock_timestamp()+($4::int*interval '1 second'),$5::timestamptz),updated_at=clock_timestamp()
     WHERE run_id=$1::uuid AND stage=$2 AND status='QUEUED' AND lease_epoch=0 AND delivery_count=0
     RETURNING task_id::text,attempt_id::text,lease_expires_at`, run, state, ControllerClaimant, seconds, p.RunDeadline).
		Scan(&p.Lease.TaskID, &p.Lease.AttemptID, &p.ModelDeadline)
	if err != nil {
		return VnT16StagePermit{}, ErrResultConflict
	}
	p.Lease.LeaseEpoch = 1
	p.Lease.DeliveryCount = 1
	p.Lease.ExpiresAt = p.ModelDeadline
	if _, err = tx.ExecContext(ctx, `UPDATE orchestration.stage_attempts SET state='RUNNING' WHERE attempt_id=$1::uuid AND state='PENDING'`, p.Lease.AttemptID); err != nil {
		return VnT16StagePermit{}, err
	}
	if state != "VERIFYING" {
		if _, err = tx.ExecContext(ctx, `UPDATE orchestration.workflow_runs SET budget_used=budget_used+1 WHERE run_id=$1::uuid`, run); err != nil {
			return VnT16StagePermit{}, err
		}
		if _, err = tx.ExecContext(ctx, `INSERT INTO orchestration.workflow_slice_reservations(task_id,run_id,attempt_id,lease_epoch,tokens) VALUES($1::uuid,$2::uuid,$3::uuid,1,1024)`, p.Lease.TaskID, run, p.Lease.AttemptID); err != nil {
			return VnT16StagePermit{}, err
		}
	}
	if err = tx.Commit(); err != nil {
		return VnT16StagePermit{}, &resultUnknownError{err}
	}
	return p, nil
}

func (s *Store) AdvanceVnT16Execution(ctx context.Context, c SliceAdvance) (advanceReceipt, error) {
	if c.Lease.ClaimantID != ControllerClaimant {
		return advanceReceipt{}, ErrDeliveryDenied
	}
	return s.advanceBoundedSlice(ctx, c, true)
}

// Candidate-only scope deliberately has no Owner grant, remote branch or
// delivery request codec. Existing delivery decoders reject this schema.
type VnT16Candidate struct {
	Schema            string `json:"schema"`
	RunID             string `json:"runId"`
	AttemptID         string `json:"attemptId"`
	RunVersion        int64  `json:"runVersion"`
	PolicyID          string `json:"policyId"`
	PolicyEpoch       int64  `json:"policyEpoch"`
	SourceFingerprint string `json:"sourceFingerprint"`
	BaseSHA           string `json:"baseSha"`
	CommitSHA         string `json:"commitSha"`
	TreeSHA           string `json:"treeSha"`
	ManifestSHA256    string `json:"manifestSha256"`
	Path              string `json:"path"`
}

type VnT16Evidence struct {
	EvidenceID   string                `json:"evidenceId"`
	TaskID       string                `json:"taskId"`
	LeaseEpoch   int64                 `json:"leaseEpoch"`
	Candidate    VnT16Candidate        `json:"candidate"`
	Seal         CandidateSeal         `json:"seal"`
	Verification CandidateVerification `json:"verification"`
}

func (c VnT16Candidate) valid() bool {
	return c.Schema == "asep.vn-t16.candidate.v1" && canonicalUUID(c.RunID) && canonicalUUID(c.AttemptID) && c.RunVersion == 3 &&
		pricingExecutionPolicy(c.PolicyID) && c.PolicyEpoch == 1 && isLowerHex(c.SourceFingerprint, 64) && c.BaseSHA == vnT16Base &&
		isLowerHex(c.CommitSHA, 40) && isLowerHex(c.TreeSHA, 40) && isLowerHex(c.ManifestSHA256, 64) && c.Path == "src/pricing.js"
}

// Uses the existing authority role and immutable evidence table. Submission is
// reachable only by the installed Java controller, never an agent tool/result.
func (i *ReviewIssuer) SubmitVnT16Evidence(ctx context.Context, c VnT16Evidence) error {
	r, seal, v := c.Candidate, c.Seal, c.Verification
	if !r.valid() || !canonicalUUID(c.EvidenceID) || !canonicalUUID(c.TaskID) || c.LeaseEpoch != 1 {
		return ErrDeliveryDenied
	}
	tx, err := i.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	var now, expires time.Time
	var profile, harness, image string
	var minimum, maxAge int
	err = tx.QueryRowContext(ctx, `SELECT p.expires_at,clock_timestamp(),v.profile_sha256,v.harness_sha256,v.image_sha256,v.minimum_tests,v.maximum_age_seconds
    FROM orchestration.slice_candidate_context p JOIN orchestration.delivery_verification_profiles v USING(policy_id,policy_epoch)
    WHERE p.run_id=$1::uuid AND p.producer_attempt_id=$2::uuid AND p.producer_task_id=$3::uuid AND p.claimant_id=$4 AND p.lease_epoch=$5
    AND p.state='IMPLEMENTING' AND p.run_version=$6 AND p.policy_id=$7 AND p.policy_epoch=1 AND p.source_fingerprint_sha256=$8 AND p.repository_base_sha=$9`,
		r.RunID, r.AttemptID, c.TaskID, ControllerClaimant, c.LeaseEpoch, r.RunVersion, r.PolicyID, r.SourceFingerprint, r.BaseSHA).
		Scan(&expires, &now, &profile, &harness, &image, &minimum, &maxAge)
	fresh := func(issued, end time.Time) bool {
		return !issued.IsZero() && !issued.After(now) && end.After(now) && end.After(issued) && end.Sub(issued) <= time.Hour && now.Sub(issued) <= time.Duration(maxAge)*time.Second
	}
	if err != nil || !expires.After(now) || !canonicalUUID(seal.ReceiptID) || !canonicalUUID(v.ReceiptID) || seal.ReceiptID == v.ReceiptID ||
		seal.RunID != r.RunID || seal.AttemptID != r.AttemptID || seal.BaseSHA != r.BaseSHA || seal.CommitSHA != r.CommitSHA || seal.TreeSHA != r.TreeSHA || seal.ManifestSHA256 != r.ManifestSHA256 || seal.WriterStoppedAt.IsZero() || seal.WriterStoppedAt.After(seal.SealedAt) || !fresh(seal.SealedAt, seal.ExpiresAt) ||
		v.RunID != r.RunID || v.AttemptID != r.AttemptID || v.SealReceiptID != seal.ReceiptID || v.ManifestSHA256 != r.ManifestSHA256 || v.ProfileSHA256 != profile || v.HarnessSHA256 != harness || v.ImageSHA256 != image || !isLowerHex(v.LogsSHA256, 64) || v.Discovered < minimum || v.Executed != v.Discovered || v.Skipped != 0 || v.Failed != 0 || v.ExitCode != 0 || v.TimedOut || v.IssuedAt.Before(seal.SealedAt) || !fresh(v.IssuedAt, v.ExpiresAt) {
		return ErrDeliveryDenied
	}
	for _, end := range []time.Time{seal.ExpiresAt, v.ExpiresAt} {
		if end.Before(expires) {
			expires = end
		}
	}
	requestHash, _ := privateDigest(r)
	submissionHash, _ := privateDigest(c)
	rb, _ := json.Marshal(r)
	sb, _ := json.Marshal(seal)
	vb, _ := json.Marshal(v)
	if _, err = tx.ExecContext(ctx, `INSERT INTO orchestration.controlled_candidate_evidence(evidence_id,run_id,producer_attempt_id,producer_task_id,claimant_id,lease_epoch,submission_hash,request_hash,request_json,seal_json,verification_json,expires_at)
    VALUES($1::uuid,$2::uuid,$3::uuid,$4::uuid,$5,1,$6,$7,$8::jsonb,$9::jsonb,$10::jsonb,$11) ON CONFLICT DO NOTHING`,
		c.EvidenceID, r.RunID, r.AttemptID, c.TaskID, ControllerClaimant, submissionHash, requestHash, string(rb), string(sb), string(vb), expires); err != nil {
		return ErrDeliveryDenied
	}
	var matches bool
	if tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM orchestration.controlled_candidate_evidence WHERE evidence_id=$1::uuid AND submission_hash=$2 AND revoked_at IS NULL AND expires_at>clock_timestamp())`, c.EvidenceID, submissionHash).Scan(&matches) != nil || !matches {
		return ErrDeliveryDenied
	}
	return tx.Commit()
}
func requireVnT16Candidate(ctx context.Context, tx *sql.Tx, c SliceAdvance, version int64) error {
	id := c.SealedCandidateEvidenceID
	if c.Lease.Stage == "VERIFYING" {
		if !strings.HasPrefix(c.EvidenceRef, "vn-t16:candidate:") {
			return ErrDeliveryDenied
		}
		id = strings.TrimPrefix(c.EvidenceRef, "vn-t16:candidate:")
	}
	if !canonicalUUID(id) || c.Lease.ClaimantID != ControllerClaimant {
		return ErrDeliveryDenied
	}
	var rb, sb []byte
	var hash, source, base, policy string
	err := tx.QueryRowContext(ctx, `SELECT e.request_json,e.seal_json,e.request_hash,r.source_fingerprint_sha256,r.repository_base_sha,r.policy_id
    FROM orchestration.controlled_candidate_evidence e JOIN orchestration.workflow_runs r ON r.run_id=e.run_id
    WHERE e.evidence_id=$1::uuid AND e.run_id=$2::uuid AND e.revoked_at IS NULL AND e.expires_at>clock_timestamp()
    AND pg_has_role(e.issued_by,'asep_orch_authority','USAGE') FOR SHARE OF e`, id, c.Lease.RunID).Scan(&rb, &sb, &hash, &source, &base, &policy)
	var r VnT16Candidate
	var seal CandidateSeal
	if err != nil || json.Unmarshal(rb, &r) != nil || json.Unmarshal(sb, &seal) != nil || !r.valid() {
		return ErrDeliveryDenied
	}
	actual, _ := privateDigest(r)
	if actual != hash || r.RunID != c.Lease.RunID || r.PolicyID != policy || r.SourceFingerprint != source || r.BaseSHA != base || r.SourceFingerprint != c.SourceFingerprint {
		return ErrDeliveryDenied
	}
	if c.Lease.Stage == "IMPLEMENTING" {
		if version != r.RunVersion || r.AttemptID != c.Lease.AttemptID {
			return ErrDeliveryDenied
		}
		var bound bool
		if tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM orchestration.controlled_candidate_evidence WHERE evidence_id=$1::uuid AND producer_task_id=$2::uuid AND lease_epoch=$3 AND claimant_id=$4)`, id, c.Lease.TaskID, c.Lease.LeaseEpoch, ControllerClaimant).Scan(&bound) != nil || !bound {
			return ErrDeliveryDenied
		}
	} else {
		var succeeded bool
		if version != r.RunVersion+1 || tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM orchestration.stage_attempts WHERE run_id=$1::uuid AND attempt_id=$2::uuid AND state='SUCCEEDED' AND output_artifact_ref=$3)`, r.RunID, r.AttemptID, "vn-t16:candidate:"+id).Scan(&succeeded) != nil || !succeeded {
			return ErrDeliveryDenied
		}
	}
	if seal.RunID != r.RunID || seal.AttemptID != r.AttemptID || seal.ManifestSHA256 != r.ManifestSHA256 || seal.CommitSHA != r.CommitSHA || seal.TreeSHA != r.TreeSHA || seal.BaseSHA != r.BaseSHA || seal.WriterStoppedAt.IsZero() || seal.WriterStoppedAt.After(seal.SealedAt) {
		return ErrDeliveryDenied
	}
	return nil
}

// ConfigureVnT16Verification is a separate protected Owner action, not an agent
// socket action. It uses the existing issuer role and cannot refresh an existing
// policy expiry, re-enable a revoked epoch, issue a grant or change run state.
func (i *ReviewIssuer) ConfigureVnT16Verification(ctx context.Context, scope VnT16ExecutionScope) error {
	var now time.Time
	if i.db.QueryRowContext(ctx, `SELECT clock_timestamp()`).Scan(&now) != nil || !scope.Valid(now) || scope.ExpiresAt.After(now.Add(24*time.Hour)) {
		return ErrDeliveryDenied
	}
	tx, err := i.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	if _, err = tx.ExecContext(ctx, `INSERT INTO orchestration.delivery_policies(policy_id,policy_epoch,project_id,repository_path,target_branch,enabled,expires_at)
 VALUES($1,1,87786140,'qhung-13/asep-m01-sandbox','main',true,$2) ON CONFLICT DO NOTHING`, scope.policy(), scope.ExpiresAt); err != nil {
		return ErrDeliveryDenied
	}
	const profile = "a745d9952b75ec71f69ce82055de779d0e37e619c7974c8bacc6c3fc813f6e40"
	const harness = "23a657af23a3f33b005fdba6a32cabbf5bdea64b262c6b2683aa8325f6c99e12"
	const image = "fb4cd12c85ee03686f6af5362a0b0d56d50c58a04632e6c0fb8363f609372293"
	if _, err = tx.ExecContext(ctx, `INSERT INTO orchestration.delivery_verification_profiles VALUES($1,1,$2,$3,$4,8,300) ON CONFLICT DO NOTHING`, scope.policy(), profile, harness, image); err != nil {
		return ErrDeliveryDenied
	}
	var same bool
	if tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM orchestration.delivery_policies p JOIN orchestration.delivery_verification_profiles v USING(policy_id,policy_epoch)
 WHERE p.policy_id=$1 AND p.policy_epoch=1 AND p.project_id=87786140 AND p.repository_path='qhung-13/asep-m01-sandbox' AND p.target_branch='main' AND p.enabled AND p.expires_at=$2 AND p.expires_at>clock_timestamp()
 AND v.profile_sha256=$3 AND v.harness_sha256=$4 AND v.image_sha256=$5 AND v.minimum_tests=8 AND v.maximum_age_seconds=300)`, scope.policy(), scope.ExpiresAt, profile, harness, image).Scan(&same) != nil || !same {
		return ErrDeliveryDenied
	}
	return tx.Commit()
}

// Deployment checks are read-only and use the actual protected DB roles.
func (s *Store) CheckVnT16RuntimeTLS(ctx context.Context) error {
	var valid bool
	if s.db.QueryRowContext(ctx, `SELECT session_user=current_user AND session_user='asep_orch_runtime' AND EXISTS(SELECT 1 FROM pg_stat_ssl WHERE pid=pg_backend_pid() AND ssl AND version='TLSv1.3')`).Scan(&valid) != nil || !valid {
		return ErrDeliveryDenied
	}
	return nil
}
func (i *ReviewIssuer) CheckVnT16IssuerTLS(ctx context.Context) error {
	var valid bool
	if i.db.QueryRowContext(ctx, `SELECT session_user=current_user AND session_user='asep_orch_authority' AND EXISTS(SELECT 1 FROM pg_stat_ssl WHERE pid=pg_backend_pid() AND ssl AND version='TLSv1.3')`).Scan(&valid) != nil || !valid {
		return ErrDeliveryDenied
	}
	return nil
}
