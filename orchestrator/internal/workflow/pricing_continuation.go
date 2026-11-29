package workflow

// A separately authorized REVIEWING purpose, not a renewed model execution.
// Only the protected installed bridge may supply Owner-publication and controller
// proof. Agent task/result and the generic intake sockets expose no such action.
import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"strconv"
	"strings"
	"time"
)

const PricingReviewRubric = "asep.vn-t16.pricing-owner-review.v1"
const PricingVerifierProfile = "a745d9952b75ec71f69ce82055de779d0e37e619c7974c8bacc6c3fc813f6e40"
const pricingHarness = "23a657af23a3f33b005fdba6a32cabbf5bdea64b262c6b2683aa8325f6c99e12"
const pricingImage = "fb4cd12c85ee03686f6af5362a0b0d56d50c58a04632e6c0fb8363f609372293"

type PricingOwnerReview struct {
	Schema      string    `json:"schema"`
	RequestHash string    `json:"requestHash"`
	Rubric      string    `json:"rubric"`
	Principal   string    `json:"principal"`
	ReviewerUID int64     `json:"reviewerUid"`
	ReviewedAt  time.Time `json:"reviewedAt"`
	Checks      []string  `json:"checks"`
}

func (o PricingOwnerReview) Hash() string {
	fields := []string{o.Schema, o.RequestHash, o.Rubric, o.Principal, strconv.FormatInt(o.ReviewerUID, 10), strconv.FormatInt(o.ReviewedAt.Unix(), 10), strconv.Itoa(o.ReviewedAt.Nanosecond())}
	return contractHash(append(fields, o.Checks...))
}

var pricingChecks = []string{"exact-candidate-and-scope", "percentage-arithmetic", "input-guards-preserved", "protected-tests", "security-and-authority-boundaries"}

type PricingContinuationProof struct {
	Schema                   string                `json:"schema"`
	HistoricalEvidenceID     string                `json:"historicalEvidenceId"`
	HistoricalManifestSHA256 string                `json:"historicalManifestSha256"`
	SourceFingerprint        string                `json:"sourceFingerprint"`
	BlobSHA                  string                `json:"blobSha"`
	ContentSHA256            string                `json:"contentSha256"`
	Request                  DeliveryRequest       `json:"request"`
	Seal                     CandidateSeal         `json:"seal"`
	Verification             CandidateVerification `json:"verification"`
	OwnerReview              PricingOwnerReview    `json:"ownerReview"`
}

type PricingReviewScope struct {
	Request              DeliveryRequest `json:"request"`
	HistoricalEvidenceID string          `json:"historicalEvidenceId"`
	ExpiresAt            time.Time       `json:"expiresAt"` // explicit root-reviewed continuation limit
}

func pricingReviewVersion(r DeliveryRequest) bool {
	switch r.PolicyID {
	case MvpPricingExecutionPolicy:
		return r.RunVersion == 6 && r.PolicyEpoch == 1
	case VnT16ExecutionPolicy:
		return pricingVersion(r.RunVersion, r.PolicyEpoch)
	default:
		return false
	}
}

func (s PricingReviewScope) valid(now time.Time) bool {
	h, e := s.Request.Hash()
	return e == nil && h != "" && pricingReviewVersion(s.Request) &&
		s.Request.BaseSHA == vnT16Base && s.Request.VerifierProfileSHA256 == PricingVerifierProfile &&
		canonicalUUID(s.HistoricalEvidenceID) && s.HistoricalEvidenceID != s.Request.OperationID && s.ExpiresAt.After(now) && !s.ExpiresAt.After(now.Add(time.Hour))
}

// ClaimPricingReview claims only Go's already queued independent-review task.
// The old model deadline is not modified or used to grant another model permit.
func (s *Store) ClaimPricingReview(ctx context.Context, scope PricingReviewScope) (TaskLease, error) {
	var lease TaskLease
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return lease, err
	}
	defer tx.Rollback()
	r := scope.Request
	hash, err := r.Hash()
	if err != nil {
		return lease, ErrDeliveryDenied
	}
	var now time.Time
	var candidate []byte
	var state, policy, producer string
	var version, epoch int64
	err = tx.QueryRowContext(ctx, `SELECT r.state,r.run_version,r.policy_id,r.policy_epoch,c.request_json,c.producer_attempt_id::text
 FROM orchestration.workflow_runs r JOIN orchestration.controlled_candidate_evidence c ON c.run_id=r.run_id
 WHERE r.run_id=$1::uuid AND c.evidence_id=$2::uuid AND c.revoked_at IS NULL FOR UPDATE OF r`, r.RunID, scope.HistoricalEvidenceID).Scan(&state, &version, &policy, &epoch, &candidate, &producer)
	var old VnT16Candidate
	if err != nil || json.Unmarshal(candidate, &old) != nil || !old.valid() || state != "REVIEWING" || version != r.RunVersion-1 || policy != r.PolicyID || epoch != r.PolicyEpoch || producer != r.AttemptID || old.PolicyID != r.PolicyID || old.CommitSHA != r.CandidateCommitSHA || old.TreeSHA != r.CandidateTreeSHA {
		return lease, ErrDeliveryDenied
	}
	if !pricingReviewVersion(r) {
		return lease, ErrDeliveryDenied
	}
	if epoch > 1 {
		var bound bool
		if tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM orchestration.workflow_transitions WHERE run_id=$1::uuid AND prior_run_version=$3 AND from_state='REVIEWING' AND to_state='REVIEWING' AND budget_debit=0 AND evidence_ref LIKE $2)`, r.RunID, "vn-t16:pricing-policy-window:"+r.OperationID+":%", version-1).Scan(&bound) != nil || !bound {
			return lease, ErrDeliveryDenied
		}
	}
	policyExpiry, err := lockDeliveryPolicy(ctx, tx, policy, epoch)
	if err != nil {
		return lease, err
	}
	if tx.QueryRowContext(ctx, `SELECT clock_timestamp()`).Scan(&now) != nil || !scope.valid(now) || scope.ExpiresAt.After(policyExpiry) {
		return lease, ErrDeliveryDenied
	}
	claimant := "pricing-owner-review:" + hash
	lease.RunID = r.RunID
	lease.Stage = "REVIEWING"
	lease.ClaimantID = claimant
	var status string
	err = tx.QueryRowContext(ctx, `SELECT task_id::text,attempt_id::text,status,COALESCE(claimant_id,''),lease_epoch,delivery_count,lease_expires_at
 FROM orchestration.task_deliveries WHERE run_id=$1::uuid AND stage='REVIEWING' FOR UPDATE`, r.RunID).Scan(&lease.TaskID, &lease.AttemptID, &status, &lease.ClaimantID, &lease.LeaseEpoch, &lease.DeliveryCount, new(sql.NullTime))
	if err != nil {
		return lease, ErrDeliveryDenied
	}
	if status == "LEASED" {
		if lease.ClaimantID != claimant || lease.LeaseEpoch != 1 || lease.DeliveryCount != 1 || tx.QueryRowContext(ctx, `SELECT lease_expires_at FROM orchestration.task_deliveries WHERE task_id=$1::uuid AND lease_expires_at>clock_timestamp()`, lease.TaskID).Scan(&lease.ExpiresAt) != nil {
			return lease, ErrDeliveryDenied
		}
		return lease, tx.Commit()
	}
	if status != "QUEUED" || lease.LeaseEpoch != 0 || lease.DeliveryCount != 0 {
		return lease, ErrDeliveryDenied
	}
	lease.ClaimantID = claimant
	err = tx.QueryRowContext(ctx, `UPDATE orchestration.task_deliveries SET status='LEASED',claimant_id=$2,lease_epoch=1,delivery_count=1,
 lease_expires_at=LEAST(clock_timestamp()+interval '120 seconds',$3::timestamptz),updated_at=clock_timestamp()
 WHERE task_id=$1::uuid RETURNING lease_expires_at`, lease.TaskID, claimant, scope.ExpiresAt).Scan(&lease.ExpiresAt)
	if err != nil {
		return lease, ErrDeliveryDenied
	}
	result, err := tx.ExecContext(ctx, `UPDATE orchestration.stage_attempts SET state='RUNNING' WHERE attempt_id=$1::uuid AND state='PENDING'`, lease.AttemptID)
	if err = oneCancellationRow(result, err); err != nil {
		return lease, ErrDeliveryDenied
	}
	lease.LeaseEpoch = 1
	lease.DeliveryCount = 1
	if err = tx.Commit(); err != nil {
		return lease, &resultUnknownError{err}
	}
	return lease, nil
}

func validatePricingProof(p PricingContinuationProof, old VnT16Candidate, now time.Time) error {
	if !pricingReviewVersion(p.Request) {
		return ErrDeliveryDenied
	}
	return validateFreshPricingProof(p, old, now)
}

func validateFreshPricingProof(p PricingContinuationProof, old VnT16Candidate, now time.Time) error {
	r, s, v, o := p.Request, p.Seal, p.Verification, p.OwnerReview
	hash, err := r.Hash()
	if err != nil || p.Schema != "asep.vn-t16.pricing-continuation.v1" || !old.valid() || r.PolicyID != old.PolicyID || r.VerifierProfileSHA256 != PricingVerifierProfile ||
		r.RunID != old.RunID || r.AttemptID != old.AttemptID || r.BaseSHA != old.BaseSHA || r.CandidateCommitSHA != old.CommitSHA || r.CandidateTreeSHA != old.TreeSHA || p.SourceFingerprint != old.SourceFingerprint || p.HistoricalManifestSHA256 != old.ManifestSHA256 || !isLowerHex(p.BlobSHA, 40) || !isLowerHex(p.ContentSHA256, 64) {
		return ErrDeliveryDenied
	}
	fields := []string{"asep.vn-t16.pricing-delivery-manifest.v1", "87786140", r.RunID, r.AttemptID, r.BaseSHA, r.ExpectedTargetSHA, r.CandidateCommitSHA, r.CandidateTreeSHA, "src/pricing.js", "100644", p.BlobSHA, p.ContentSHA256, pricingHarness, pricingImage}
	if r.ManifestSHA256 != contractHash(fields) {
		return ErrDeliveryDenied
	}
	fresh := func(start, end time.Time) bool {
		return !start.IsZero() && !start.After(now) && end.After(now) && end.After(start) && end.Sub(start) <= 300*time.Second && now.Sub(start) <= 300*time.Second
	}
	if s.ReceiptID != r.SealReceiptID || s.RunID != r.RunID || s.AttemptID != r.AttemptID || s.BaseSHA != r.BaseSHA || s.CommitSHA != r.CandidateCommitSHA || s.TreeSHA != r.CandidateTreeSHA || s.ManifestSHA256 != r.ManifestSHA256 || s.WriterStoppedAt.IsZero() || s.WriterStoppedAt.After(s.SealedAt) || !fresh(s.SealedAt, s.ExpiresAt) ||
		v.ReceiptID != r.VerificationReceiptID || v.RunID != r.RunID || v.AttemptID != r.AttemptID || v.SealReceiptID != s.ReceiptID || v.ManifestSHA256 != r.ManifestSHA256 || v.ProfileSHA256 != PricingVerifierProfile || v.HarnessSHA256 != pricingHarness || v.ImageSHA256 != pricingImage || !isLowerHex(v.LogsSHA256, 64) || v.Discovered != 8 || v.Executed != 8 || v.Skipped != 0 || v.Failed != 0 || v.ExitCode != 0 || v.TimedOut || v.IssuedAt.Before(s.SealedAt) || !fresh(v.IssuedAt, v.ExpiresAt) {
		return ErrDeliveryDenied
	}
	if o.Schema != "asep.vn-t16.owner-pricing-review.v1" || o.RequestHash != hash || o.Rubric != PricingReviewRubric || o.Principal != "asep_owner_fixture" || o.ReviewerUID != 992 || o.ReviewedAt.Before(v.IssuedAt) || o.ReviewedAt.After(now) || len(o.Checks) != len(pricingChecks) {
		return ErrDeliveryDenied
	}
	for n, check := range pricingChecks {
		if o.Checks[n] != check {
			return ErrDeliveryDenied
		}
	}
	return nil
}

// RegisterPricingReview consumes trusted protected-file provenance at the bridge,
// then independently checks Go state/lease/policy/historical identity here. A
// caller-supplied boolean or old receipt ID is never enough.
func (i *ReviewIssuer) RegisterPricingReview(ctx context.Context, scope PricingReviewScope, p PricingContinuationProof) error {
	r := p.Request
	hash, err := r.Hash()
	if err != nil || scope.Request != r || scope.HistoricalEvidenceID != p.HistoricalEvidenceID {
		return ErrDeliveryDenied
	}
	tx, err := i.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	var oldJSON []byte
	var state, source, base, head, policy, claimant, producer, review, task, windowReference string
	var version, epoch, lease int64
	var leaseExpires, policyExpires, now time.Time
	var revoked sql.NullTime
	err = tx.QueryRowContext(ctx, `SELECT x.historical_candidate,x.state,x.run_version,x.source_fingerprint_sha256,x.repository_base_sha,x.observed_target_head_sha,x.policy_id,x.policy_epoch,x.claimant_id,
 x.producer_attempt_id::text,x.review_attempt_id::text,x.review_task_id::text,x.lease_epoch,x.lease_expires_at,x.historical_revoked_at,p.expires_at,clock_timestamp(),COALESCE(x.policy_window_reference,'')
 FROM orchestration.pricing_review_context x JOIN orchestration.delivery_policies p ON p.policy_id=x.policy_id AND p.policy_epoch=x.policy_epoch
 WHERE x.run_id=$1::uuid AND x.historical_evidence_id=$2::uuid AND x.review_attempt_state='RUNNING' AND x.review_task_status='LEASED'
 AND x.gitlab_project_id='87786140' AND x.target_branch='main' AND p.enabled FOR SHARE OF p`, r.RunID, p.HistoricalEvidenceID).Scan(&oldJSON, &state, &version, &source, &base, &head, &policy, &epoch, &claimant, &producer, &review, &task, &lease, &leaseExpires, &revoked, &policyExpires, &now, &windowReference)
	var old VnT16Candidate
	if err != nil || json.Unmarshal(oldJSON, &old) != nil || state != "REVIEWING" || version != r.RunVersion-1 || source != p.SourceFingerprint || base != r.BaseSHA || head != r.ExpectedTargetSHA || policy != r.PolicyID || epoch != r.PolicyEpoch || producer != r.AttemptID || claimant != "pricing-owner-review:"+hash || lease != 1 || revoked.Valid || !leaseExpires.After(now) || !scope.valid(now) || scope.ExpiresAt.After(policyExpires) || validatePricingProof(p, old, now) != nil {
		return ErrDeliveryDenied
	}
	if epoch > 1 {
		if !strings.HasPrefix(windowReference, "vn-t16:pricing-policy-window:"+r.OperationID+":") {
			return ErrDeliveryDenied
		}
	}
	// The existing writer-stop instant is historical and may not be rewritten.
	var original []byte
	if tx.QueryRowContext(ctx, `SELECT seal_json FROM orchestration.controlled_candidate_evidence WHERE evidence_id=$1::uuid`, p.HistoricalEvidenceID).Scan(&original) != nil {
		return ErrDeliveryDenied
	}
	var historicalSeal CandidateSeal
	if json.Unmarshal(original, &historicalSeal) != nil || !historicalSeal.WriterStoppedAt.Equal(p.Seal.WriterStoppedAt) {
		return ErrDeliveryDenied
	}
	expires := p.Seal.ExpiresAt
	for _, end := range []time.Time{p.Verification.ExpiresAt, scope.ExpiresAt, policyExpires, leaseExpires} {
		if end.Before(expires) {
			expires = end
		}
	}
	body, _ := json.Marshal(r)
	proof, _ := json.Marshal(p)
	_, err = tx.ExecContext(ctx, `INSERT INTO orchestration.delivery_review_evidence(evidence_id,run_id,producer_attempt_id,review_attempt_id,task_id,claimant_id,lease_epoch,expected_run_version,policy_id,policy_epoch,request_hash,request_json,expires_at,continuation_json)
 VALUES($1::uuid,$2::uuid,$3::uuid,$4::uuid,$5::uuid,$6,1,$12,$7,$13,$8,$9::jsonb,$10,$11::jsonb) ON CONFLICT DO NOTHING`, r.OperationID, r.RunID, r.AttemptID, review, task, claimant, r.PolicyID, hash, string(body), expires, string(proof), version, epoch)
	if err != nil {
		return ErrDeliveryDenied
	}
	var matches bool
	if tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM orchestration.delivery_review_evidence WHERE evidence_id=$1::uuid AND request_hash=$2 AND continuation_json=$3::jsonb AND revoked_at IS NULL AND expires_at>clock_timestamp())`, r.OperationID, hash, string(proof)).Scan(&matches) != nil || !matches {
		return ErrDeliveryDenied
	}
	return tx.Commit()
}

// Keep canonical manifest hashing shared with Java's length-prefixed codec.
func contractHash(fields []string) string {
	hash := sha256.New()
	for _, field := range fields {
		_ = binary.Write(hash, binary.BigEndian, uint32(len([]byte(field))))
		_, _ = hash.Write([]byte(field))
	}
	return hex.EncodeToString(hash.Sum(nil))
}

type PricingContinuationStatus struct {
	PolicyEnabled         bool      `json:"policyEnabled"`
	PolicyEpoch           int64     `json:"policyEpoch"`
	RunPolicyEpoch        int64     `json:"runPolicyEpoch"`
	PolicyExpiresAt       time.Time `json:"policyExpiresAt"`
	RunID                 string    `json:"runId"`
	State                 string    `json:"state"`
	Version               int64     `json:"version"`
	ReviewTask            string    `json:"reviewTaskStatus"`
	ReviewEvidencePresent bool      `json:"reviewEvidencePresent"`
	DeliveryAuthorized    bool      `json:"deliveryAuthorized"`
}

// This historical status does not require a fresh lease/policy/receipt and cannot
// create authority. It is the first recovery action after any lost response.
func (s *Store) PricingContinuationStatus(ctx context.Context, run, operation string) (PricingContinuationStatus, error) {
	return s.pricingContinuationStatus(ctx, run, operation, VnT16ExecutionPolicy)
}

func (s *Store) Asep48ReviewStatus(ctx context.Context, run, operation string) (PricingContinuationStatus, error) {
	return s.pricingContinuationStatus(ctx, run, operation, MvpPricingExecutionPolicy)
}

func (s *Store) pricingContinuationStatus(ctx context.Context, run, operation, policy string) (PricingContinuationStatus, error) {
	var result PricingContinuationStatus
	if !canonicalUUID(run) || !canonicalUUID(operation) {
		return result, ErrDeliveryDenied
	}
	err := s.db.QueryRowContext(ctx, `SELECT r.run_id::text,r.state,r.run_version,t.status,r.policy_epoch,
 EXISTS(SELECT 1 FROM orchestration.delivery_review_evidence e WHERE e.evidence_id=$2::uuid AND e.run_id=r.run_id),
 EXISTS(SELECT 1 FROM orchestration.delivery_authorizations a WHERE a.operation_id=$2::uuid AND a.run_id=r.run_id),COALESCE(p.enabled,false),COALESCE(p.policy_epoch,0),COALESCE(p.expires_at,'1970-01-01'::timestamptz)
 FROM orchestration.workflow_runs r JOIN orchestration.task_deliveries t ON t.run_id=r.run_id AND t.stage='REVIEWING' LEFT JOIN orchestration.delivery_policies p ON p.policy_id=r.policy_id
 WHERE r.run_id=$1::uuid AND r.policy_id=$3`, run, operation, policy).Scan(&result.RunID, &result.State, &result.Version, &result.ReviewTask, &result.RunPolicyEpoch, &result.ReviewEvidencePresent, &result.DeliveryAuthorized, &result.PolicyEnabled, &result.PolicyEpoch, &result.PolicyExpiresAt)
	return result, err
}
