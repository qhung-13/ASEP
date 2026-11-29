package workflow

// A separately Owner-authorized policy epoch, never a receipt/deadline refresh.
// The authority advances policy first; the intervening old run is fenced. Only
// the protected Go command may then bind the unchanged REVIEWING candidate.
import (
	"context"
	"encoding/json"
	"strconv"
	"time"
)

type PricingPolicyWindow struct {
	RunID                string    `json:"runId"`
	OperationID          string    `json:"operationId"`
	HistoricalEvidenceID string    `json:"historicalEvidenceId"`
	ProducerAttemptID    string    `json:"producerAttemptId"`
	SourceFingerprint    string    `json:"sourceFingerprint"`
	CandidateSHA         string    `json:"candidateSha"`
	TreeSHA              string    `json:"treeSha"`
	ManifestSHA256       string    `json:"manifestSha256"`
	OldExpiresAt         time.Time `json:"oldExpiresAt"`
	StartsAt             time.Time `json:"startsAt"`
	ExpiresAt            time.Time `json:"expiresAt"`
	NextEpoch            int64     `json:"nextEpoch,omitempty"`
}

func (p PricingPolicyWindow) epoch() int64 {
	if p.NextEpoch == 0 {
		return 2 // Original pinned rollover configuration.
	}
	return p.NextEpoch
}

func (p PricingPolicyWindow) valid(now time.Time) bool {
	return (p.epoch() == 2 || p.epoch() == 3) && canonicalUUID(p.RunID) && canonicalUUID(p.OperationID) && canonicalUUID(p.HistoricalEvidenceID) && canonicalUUID(p.ProducerAttemptID) && isLowerHex(p.SourceFingerprint, 64) && isLowerHex(p.CandidateSHA, 40) && isLowerHex(p.TreeSHA, 40) && isLowerHex(p.ManifestSHA256, 64) && !p.OldExpiresAt.IsZero() && !p.OldExpiresAt.After(p.StartsAt) && !now.Before(p.StartsAt) && now.Add(10*time.Minute).Before(p.ExpiresAt) && p.ExpiresAt.Sub(p.StartsAt) > 0 && p.ExpiresAt.Sub(p.StartsAt) <= 6*time.Hour
}
func (p PricingPolicyWindow) reference() string {
	return "vn-t16:pricing-policy-window:" + p.OperationID + ":" + contractHash([]string{p.RunID, p.OperationID, p.HistoricalEvidenceID, p.ProducerAttemptID, p.SourceFingerprint, p.CandidateSHA, p.TreeSHA, p.ManifestSHA256, p.OldExpiresAt.UTC().Format(time.RFC3339Nano), p.StartsAt.UTC().Format(time.RFC3339Nano), p.ExpiresAt.UTC().Format(time.RFC3339Nano), strconv.FormatInt(p.epoch(), 10)})
}

// checkPricingWindowCandidate is shared by precheck and the locked state change.
// It never consumes a task/model permit or alters immutable historical evidence.
func (s *Store) checkPricingWindowCandidate(ctx context.Context, p PricingPolicyWindow) error {
	var old VnT16Candidate
	var body []byte
	var state, source, producer string
	var version, epoch, calls, tokens int64
	var now time.Time
	err := s.db.QueryRowContext(ctx, `SELECT r.state,r.run_version,r.policy_epoch,r.source_fingerprint_sha256,c.producer_attempt_id::text,c.request_json,p.model_calls_reserved,p.model_tokens_reserved,clock_timestamp()
 FROM orchestration.workflow_runs r JOIN orchestration.controlled_candidate_evidence c USING(run_id) JOIN orchestration.workflow_slice_profiles p USING(run_id)
 WHERE r.run_id=$1::uuid AND r.policy_id=$2 AND c.evidence_id=$3::uuid AND c.revoked_at IS NULL AND c.issued_by='asep_orch_authority'
 AND p.expires_at<=clock_timestamp() AND c.expires_at<=clock_timestamp()
 AND r.gitlab_project_id='87786140' AND r.target_branch='main'
 AND NOT EXISTS(SELECT 1 FROM orchestration.workflow_runs other WHERE other.policy_id=r.policy_id AND other.run_id<>r.run_id
 AND other.state NOT IN ('COMPLETED_DRAFT_MR','BLOCKED','ESCALATED','FAILED','CANCELLED','SUPERSEDED'))
 AND EXISTS(SELECT 1 FROM orchestration.stage_attempts a JOIN orchestration.task_deliveries t ON t.attempt_id=a.attempt_id AND t.run_id=a.run_id
 WHERE a.run_id=r.run_id AND a.attempt_id=c.producer_attempt_id AND a.stage='IMPLEMENTING' AND a.state='SUCCEEDED'
 AND t.task_id=c.producer_task_id AND t.status='COMPLETED' AND t.claimant_id='protected-candidate-controller' AND t.lease_epoch=1
 AND a.semantic_attempt_no=(SELECT max(latest.semantic_attempt_no) FROM orchestration.stage_attempts latest WHERE latest.run_id=r.run_id AND latest.stage='IMPLEMENTING'))
 AND NOT EXISTS(SELECT 1 FROM orchestration.delivery_authorizations a WHERE a.run_id=r.run_id)
 AND NOT EXISTS(SELECT 1 FROM orchestration.delivery_review_evidence e WHERE e.run_id=r.run_id)
 AND ($4=2 OR EXISTS(SELECT 1 FROM orchestration.workflow_transitions w WHERE w.run_id=r.run_id
 AND w.prior_run_version=5 AND w.from_state='REVIEWING' AND w.to_state='REVIEWING'
 AND w.budget_debit=0 AND w.evidence_ref LIKE $5))
 AND EXISTS(SELECT 1 FROM orchestration.task_deliveries t JOIN orchestration.stage_attempts a ON a.attempt_id=t.attempt_id WHERE t.run_id=r.run_id AND t.stage='REVIEWING' AND t.status='QUEUED' AND t.lease_epoch=0 AND t.delivery_count=0 AND a.state='PENDING')`, p.RunID, VnT16ExecutionPolicy, p.HistoricalEvidenceID, p.epoch(), "vn-t16:pricing-policy-window:"+p.OperationID+":%").Scan(&state, &version, &epoch, &source, &producer, &body, &calls, &tokens, &now)
	if err != nil || json.Unmarshal(body, &old) != nil || !old.valid() || old.RunID != p.RunID || !p.valid(now) || state != "REVIEWING" || version != epoch+4 || (epoch != p.epoch()-1 && epoch != p.epoch()) || calls != 3 || tokens != 3072 || source != p.SourceFingerprint || producer != p.ProducerAttemptID || old.AttemptID != producer || old.PolicyEpoch != 1 || old.CommitSHA != p.CandidateSHA || old.TreeSHA != p.TreeSHA || old.ManifestSHA256 != p.ManifestSHA256 || old.SourceFingerprint != source {
		return ErrDeliveryDenied
	}
	return nil
}

func (s *Store) CheckPricingPolicyWindow(ctx context.Context, p PricingPolicyWindow) error {
	return s.checkPricingWindowCandidate(ctx, p)
}

// Only the existing authority login can pass the database policy trigger. A
// policy-only success fences epoch1 until RebindPricingPolicy commits; it cannot
// authorize any old evidence. Exact policy replay performs no further update.
func (i *ReviewIssuer) AdvancePricingPolicyWindow(ctx context.Context, p PricingPolicyWindow) error {
	var now time.Time
	if i.db.QueryRowContext(ctx, `SELECT clock_timestamp()`).Scan(&now) != nil || !p.valid(now) {
		return ErrDeliveryDenied
	}
	result, err := i.db.ExecContext(ctx, `UPDATE orchestration.delivery_policies SET policy_epoch=$5,expires_at=$2
 WHERE policy_id=$1 AND policy_epoch=$5-1 AND enabled AND expires_at=$3
 AND project_id=87786140 AND repository_path='qhung-13/asep-m01-sandbox' AND target_branch='main'
 AND clock_timestamp()>=$4 AND clock_timestamp()+interval '10 minutes'<$2`, VnT16ExecutionPolicy, p.ExpiresAt, p.OldExpiresAt, p.StartsAt, p.epoch())
	if err != nil {
		return err
	}
	if n, _ := result.RowsAffected(); n == 1 {
		return nil
	}
	var matches bool
	if i.db.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM orchestration.delivery_policies WHERE policy_id=$1 AND policy_epoch=$3 AND enabled AND expires_at=$2 AND project_id=87786140 AND repository_path='qhung-13/asep-m01-sandbox' AND target_branch='main')`, VnT16ExecutionPolicy, p.ExpiresAt, p.epoch()).Scan(&matches) != nil || !matches {
		return ErrDeliveryDenied
	}
	return nil
}

func (s *Store) RebindPricingPolicy(ctx context.Context, p PricingPolicyWindow) error {
	if s.checkPricingWindowCandidate(ctx, p) != nil {
		return ErrDeliveryDenied
	}
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	nextEpoch := p.epoch()
	priorVersion := nextEpoch + 3
	expires, err := lockDeliveryPolicy(ctx, tx, VnT16ExecutionPolicy, nextEpoch)
	if err != nil || !expires.Equal(p.ExpiresAt) {
		return ErrDeliveryDenied
	}
	var state, source string
	var version, epoch int64
	var now time.Time
	if tx.QueryRowContext(ctx, `SELECT state,run_version,policy_epoch,source_fingerprint_sha256,clock_timestamp() FROM orchestration.workflow_runs WHERE run_id=$1::uuid AND policy_id=$2 FOR UPDATE`, p.RunID, VnT16ExecutionPolicy).Scan(&state, &version, &epoch, &source, &now) != nil || !p.valid(now) || state != "REVIEWING" || source != p.SourceFingerprint {
		return ErrDeliveryDenied
	}
	if version == priorVersion+1 && epoch == nextEpoch {
		var replay bool
		if tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM orchestration.workflow_transitions WHERE run_id=$1::uuid AND prior_run_version=$3 AND from_state='REVIEWING' AND to_state='REVIEWING' AND evidence_ref=$2 AND budget_debit=0)`, p.RunID, p.reference(), priorVersion).Scan(&replay) != nil || !replay {
			return ErrDeliveryDenied
		}
		return tx.Commit()
	}
	if version != priorVersion || epoch != nextEpoch-1 {
		return ErrDeliveryDenied
	}
	// Recheck source/evidence/task revocation while the run lock excludes a
	// concurrent stage claim. The evidence row lock prevents concurrent revocation.
	var body []byte
	if tx.QueryRowContext(ctx, `SELECT c.request_json FROM orchestration.controlled_candidate_evidence c WHERE c.run_id=$1::uuid AND c.evidence_id=$2::uuid AND c.producer_attempt_id=$3::uuid AND c.revoked_at IS NULL FOR SHARE`, p.RunID, p.HistoricalEvidenceID, p.ProducerAttemptID).Scan(&body) != nil {
		return ErrDeliveryDenied
	}
	var old VnT16Candidate
	if json.Unmarshal(body, &old) != nil || !old.valid() || old.RunID != p.RunID || old.AttemptID != p.ProducerAttemptID || old.CommitSHA != p.CandidateSHA || old.TreeSHA != p.TreeSHA || old.ManifestSHA256 != p.ManifestSHA256 || old.SourceFingerprint != p.SourceFingerprint {
		return ErrDeliveryDenied
	}
	var eligible bool
	if tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM orchestration.task_deliveries t JOIN orchestration.stage_attempts a ON a.attempt_id=t.attempt_id WHERE t.run_id=$1::uuid AND t.stage='REVIEWING' AND t.status='QUEUED' AND t.lease_epoch=0 AND t.delivery_count=0 AND a.state='PENDING') AND NOT EXISTS(SELECT 1 FROM orchestration.delivery_authorizations WHERE run_id=$1::uuid) AND NOT EXISTS(SELECT 1 FROM orchestration.delivery_review_evidence WHERE run_id=$1::uuid)`, p.RunID).Scan(&eligible) != nil || !eligible {
		return ErrDeliveryDenied
	}
	if _, err = tx.ExecContext(ctx, `UPDATE orchestration.workflow_runs SET policy_epoch=$2,run_version=$3,updated_at=clock_timestamp() WHERE run_id=$1::uuid`, p.RunID, nextEpoch, priorVersion+1); err != nil {
		return err
	}
	id, err := freshUUID()
	if err != nil {
		return err
	}
	if _, err = tx.ExecContext(ctx, `INSERT INTO orchestration.workflow_transitions(transition_id,run_id,from_state,to_state,prior_run_version,evidence_ref,budget_debit) VALUES($1::uuid,$2::uuid,'REVIEWING','REVIEWING',$4,$3,0)`, id, p.RunID, p.reference(), priorVersion); err != nil {
		return err
	}
	return tx.Commit()
}

func pricingVersion(version, epoch int64) bool {
	return epoch >= 1 && epoch <= 3 && version == epoch+5
}

// Fail-closed rollback never decrements the immutable epoch or resets a run.
func (i *ReviewIssuer) DisablePricingPolicyWindow(ctx context.Context, p PricingPolicyWindow) error {
	if p.epoch() != 2 && p.epoch() != 3 {
		return ErrDeliveryDenied
	}
	result, err := i.db.ExecContext(ctx, `UPDATE orchestration.delivery_policies SET enabled=false WHERE policy_id=$1 AND policy_epoch=$3 AND expires_at=$2 AND enabled`, VnT16ExecutionPolicy, p.ExpiresAt, p.epoch())
	if err != nil {
		return err
	}
	if n, _ := result.RowsAffected(); n == 1 {
		return nil
	}
	var disabled bool
	if i.db.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM orchestration.delivery_policies WHERE policy_id=$1 AND policy_epoch=$3 AND expires_at=$2 AND NOT enabled)`, VnT16ExecutionPolicy, p.ExpiresAt, p.epoch()).Scan(&disabled) != nil || !disabled {
		return ErrDeliveryDenied
	}
	return nil
}
