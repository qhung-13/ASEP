package workflow

import (
	"context"
	"database/sql"
	"encoding/json"
	"strconv"
	"time"
)

const pricingSuccessorSchedule = "one-bounded-jira-read-before-each-first-send;withhold-mr-201-and-one-observation;get-only-reconcile"

// PricingSuccessor is the exact human approval subject. A request or hash is
// never evidence. The protected authority still independently validates proof.
type PricingSuccessor struct {
	OriginalRequestHash string          `json:"originalRequestHash"`
	LedgerRevision      int64           `json:"ledgerRevision"`
	Request             DeliveryRequest `json:"request"`
	EnrollmentSHA256    string          `json:"enrollmentSha256"`
	ReviewSHA256        string          `json:"reviewSha256"`
	ExpiresAt           time.Time       `json:"expiresAt"`
}

func (s PricingSuccessor) Hash() (string, error) {
	requestHash, err := s.Request.Hash()
	if err != nil || !isLowerHex(s.OriginalRequestHash, 64) || s.OriginalRequestHash == requestHash ||
		!isLowerHex(s.EnrollmentSHA256, 64) || !isLowerHex(s.ReviewSHA256, 64) || s.LedgerRevision < 2 || s.ExpiresAt.IsZero() {
		return "", ErrDeliveryDenied
	}
	return contractHash([]string{"asep.vn-t16.pricing-delivery-successor.v1", s.OriginalRequestHash,
		strconv.FormatInt(s.LedgerRevision, 10), requestHash, s.EnrollmentSHA256, s.ReviewSHA256,
		strconv.FormatInt(s.ExpiresAt.Unix(), 10), strconv.Itoa(s.ExpiresAt.Nanosecond()), pricingSuccessorSchedule}), nil
}

func (s PricingSuccessor) matches(original DeliveryRequest) bool {
	h, err := original.Hash()
	if err != nil || h != s.OriginalRequestHash || !pricingVersion(original.RunVersion, original.PolicyEpoch) {
		return false
	}
	r := s.Request
	if r.PolicyEpoch != original.PolicyEpoch && r.PolicyEpoch-1 != original.PolicyEpoch {
		return false
	}
	if r.OwnerGrantID == original.OwnerGrantID ||
		r.SealReceiptID == original.SealReceiptID || r.SealReceiptID == original.VerificationReceiptID ||
		r.VerificationReceiptID == original.SealReceiptID || r.VerificationReceiptID == original.VerificationReceiptID {
		return false
	}
	r.OwnerGrantID = original.OwnerGrantID
	r.SealReceiptID = original.SealReceiptID
	r.VerificationReceiptID = original.VerificationReceiptID
	r.PolicyEpoch = original.PolicyEpoch
	return r == original
}

type PricingSuccessorWindow struct {
	OperationID         string    `json:"operationId"`
	RunID               string    `json:"runId"`
	OriginalRequestHash string    `json:"originalRequestHash"`
	CandidateSHA        string    `json:"candidateSha"`
	PreviousExpiry      time.Time `json:"previousExpiry"`
	Epoch               int64     `json:"epoch"`
	StartsAt            time.Time `json:"startsAt"`
	ExpiresAt           time.Time `json:"expiresAt"`
}

// Append a delivery-only policy period. No live run, original policy, evidence
// or authority row is updated. The protected Owner bridge owns the confirmation.
func (w PricingSuccessorWindow) valid() bool {
	return canonicalUUID(w.OperationID) && canonicalUUID(w.RunID) && isLowerHex(w.OriginalRequestHash, 64) &&
		isLowerHex(w.CandidateSHA, 40) && w.Epoch >= 2 && w.ExpiresAt.After(w.StartsAt) &&
		w.ExpiresAt.Sub(w.StartsAt) <= 90*time.Minute && w.StartsAt.After(w.PreviousExpiry)
}

func (i *ReviewIssuer) OpenPricingSuccessorWindow(ctx context.Context, w PricingSuccessorWindow) error {
	if !w.valid() {
		return ErrDeliveryDenied
	}
	const insert = `INSERT INTO orchestration.pricing_successor_windows(operation_id,original_request_hash,policy_epoch,starts_at,expires_at)
        SELECT operation_id,request_hash,$6,$7,$8 FROM orchestration.pricing_successor_context
        WHERE operation_id=$1::uuid AND run_id=$2::uuid AND request_hash=$3 AND request_json->>'candidateCommitSha'=$4
        AND policy_expires_at=$5 AND policy_expires_at<clock_timestamp() AND policy_epoch=run_policy_epoch
        AND policy_epoch+1=$6 AND $7::timestamptz<=clock_timestamp() AND clock_timestamp()<$8::timestamptz
        AND NOT EXISTS(SELECT 1 FROM orchestration.pricing_successor_proofs WHERE operation_id=$1::uuid)`
	res, err := i.db.ExecContext(ctx, insert, w.OperationID, w.RunID, w.OriginalRequestHash, w.CandidateSHA, w.PreviousExpiry, w.Epoch, w.StartsAt, w.ExpiresAt)
	return oneCancellationRow(res, err)
}

// OpenPricingSuccessorReplacementWindow leaves the timed-out window intact.
// A primary key serializes concurrent or repeated replacements.
func (i *ReviewIssuer) OpenPricingSuccessorReplacementWindow(ctx context.Context, w PricingSuccessorWindow) error {
	if !w.valid() {
		return ErrDeliveryDenied
	}
	const insert = `INSERT INTO orchestration.pricing_successor_replacement_windows(operation_id,starts_at,expires_at)
        SELECT x.operation_id,$7,$8 FROM orchestration.pricing_successor_context x
        JOIN orchestration.pricing_successor_windows w USING(operation_id)
        WHERE x.operation_id=$1::uuid AND x.run_id=$2::uuid AND x.request_hash=$3
        AND x.request_json->>'candidateCommitSha'=$4 AND x.policy_expires_at=$5
        AND x.policy_epoch=x.run_policy_epoch AND x.policy_epoch+1=$6
        AND w.original_request_hash=x.request_hash AND w.policy_epoch=$6
        AND w.expires_at<=clock_timestamp() AND w.expires_at<=$7
        AND $7::timestamptz<=clock_timestamp() AND clock_timestamp()<$8::timestamptz
        AND NOT EXISTS(SELECT 1 FROM orchestration.pricing_successor_proofs WHERE operation_id=x.operation_id)`
	res, err := i.db.ExecContext(ctx, insert, w.OperationID, w.RunID, w.OriginalRequestHash, w.CandidateSHA, w.PreviousExpiry, w.Epoch, w.StartsAt, w.ExpiresAt)
	return oneCancellationRow(res, err)
}

type pricingSuccessorContext struct {
	authority        DeliveryAuthority
	original         DeliveryRequest
	historicalID     string
	candidate        VnT16Candidate
	seal             CandidateSeal
	now              time.Time
	replacementStart sql.NullTime
}

type successorQuery interface {
	QueryRowContext(context.Context, string, ...any) *sql.Row
}

func readPricingSuccessorContext(ctx context.Context, db successorQuery, operation string, successorEpoch int64) (pricingSuccessorContext, error) {
	var result pricingSuccessorContext
	var originalJSON, candidateJSON, sealJSON []byte
	var originalHash string
	a := &result.authority
	err := db.QueryRowContext(ctx, `SELECT x.request_hash,x.request_json,x.historical_evidence_id,x.historical_candidate,x.historical_seal,
        x.state,x.run_id::text,x.run_version,x.policy_id,COALESCE(w.policy_epoch,x.policy_epoch),
        COALESCE(replacement.expires_at,w.expires_at,x.policy_expires_at),clock_timestamp(),replacement.starts_at
        FROM orchestration.pricing_successor_context x
        LEFT JOIN orchestration.pricing_successor_windows w ON w.operation_id=x.operation_id AND w.original_request_hash=x.request_hash
          AND w.policy_epoch=x.policy_epoch+1 AND w.starts_at<=clock_timestamp()
        LEFT JOIN orchestration.pricing_successor_replacement_windows replacement ON replacement.operation_id=w.operation_id
          AND replacement.starts_at>=w.expires_at AND replacement.starts_at<=clock_timestamp()
        WHERE x.operation_id=$1::uuid AND x.policy_epoch=x.run_policy_epoch
          AND COALESCE(w.policy_epoch,x.policy_epoch)=$2`, operation, successorEpoch).
		Scan(&originalHash, &originalJSON, &result.historicalID, &candidateJSON, &sealJSON,
			&a.State, &a.RunID, &a.RunVersion, &a.PolicyID, &a.PolicyEpoch, &a.ValidUntil, &result.now, &result.replacementStart)
	if err != nil || json.Unmarshal(candidateJSON, &result.candidate) != nil || json.Unmarshal(sealJSON, &result.seal) != nil {
		return result, ErrDeliveryDenied
	}
	result.original, err = decodeDeliveryRequest(originalJSON)
	hash, hashErr := result.original.Hash()
	r := result.original
	if err != nil || hashErr != nil || hash != originalHash || r.OperationID != operation || r.RunID != a.RunID ||
		r.RunVersion != a.RunVersion || r.PolicyID != a.PolicyID ||
		(r.PolicyEpoch != a.PolicyEpoch && r.PolicyEpoch+1 != a.PolicyEpoch) ||
		!a.ValidUntil.After(result.now) {
		return result, ErrDeliveryDenied
	}
	a.OperationID, a.AttemptID = operation, r.AttemptID
	a.ProjectID, a.TargetBranch = 87786140, "main"
	a.BaseSHA, a.TargetHeadSHA = r.BaseSHA, r.ExpectedTargetSHA
	return result, nil
}

func (c pricingSuccessorContext) validate(s PricingSuccessor, proof PricingContinuationProof) error {
	if c.replacementStart.Valid && (proof.Seal.SealedAt.Before(c.replacementStart.Time) ||
		proof.Verification.IssuedAt.Before(c.replacementStart.Time) || proof.OwnerReview.ReviewedAt.Before(c.replacementStart.Time)) {
		return ErrDeliveryDenied
	}
	if !s.matches(c.original) || !s.ExpiresAt.After(c.now) || s.ExpiresAt.After(c.now.Add(300*time.Second)) ||
		s.ExpiresAt.After(c.authority.ValidUntil) || proof.Request != s.Request || proof.HistoricalEvidenceID != c.historicalID ||
		proof.OwnerReview.Hash() != s.ReviewSHA256 || !proof.Seal.WriterStoppedAt.Equal(c.seal.WriterStoppedAt) ||
		s.ExpiresAt.After(proof.Seal.ExpiresAt) || s.ExpiresAt.After(proof.Verification.ExpiresAt) {
		return ErrDeliveryDenied
	}
	return validateFreshPricingProof(proof, c.candidate, c.now)
}

// RegisterPricingSuccessor is issued independently through protected publication.
// Neither the original review, delivery transition nor outbox is replayed.
func (i *ReviewIssuer) RegisterPricingSuccessor(ctx context.Context, s PricingSuccessor, proof PricingContinuationProof) error {
	hash, err := s.Hash()
	if err != nil {
		return err
	}
	c, err := readPricingSuccessorContext(ctx, i.db, s.Request.OperationID, s.Request.PolicyEpoch)
	if err != nil || c.validate(s, proof) != nil {
		return ErrDeliveryDenied
	}
	body, err := json.Marshal(s)
	if err != nil {
		return ErrDeliveryDenied
	}
	evidence, err := json.Marshal(proof)
	if err != nil {
		return ErrDeliveryDenied
	}
	_, err = i.db.ExecContext(ctx, `INSERT INTO orchestration.pricing_successor_proofs(operation_id,successor_hash,successor_json,proof_json)
        VALUES($1::uuid,$2,$3::jsonb,$4::jsonb)`, s.Request.OperationID, hash, string(body), string(evidence))
	if err != nil {
		return ErrDeliveryDenied
	}
	return nil
}

// CurrentPricingSuccessorAuthority revalidates the original Go checkpoint and
// fresh proof for the exact successor on every query. It grants no Owner authority.
func (s *Store) CurrentPricingSuccessorAuthority(ctx context.Context, operation, run, producer, hash string) (DeliveryAuthority, error) {
	started := time.Now().UTC()
	if !canonicalUUID(operation) || !canonicalUUID(run) || !canonicalUUID(producer) || !isLowerHex(hash, 64) {
		return DeliveryAuthority{}, ErrDeliveryDenied
	}
	tx, err := s.db.BeginTx(ctx, &sql.TxOptions{Isolation: sql.LevelRepeatableRead, ReadOnly: true})
	if err != nil {
		return DeliveryAuthority{}, ErrDeliveryDenied
	}
	defer tx.Rollback()
	successor, proof, err := readPricingSuccessor(ctx, tx, operation, hash)
	if err != nil {
		return DeliveryAuthority{}, ErrDeliveryDenied
	}
	c, err := readPricingSuccessorContext(ctx, tx, operation, successor.Request.PolicyEpoch)
	if err != nil || c.authority.RunID != run || c.authority.AttemptID != producer ||
		c.validate(successor, proof) != nil || !successor.ExpiresAt.After(time.Now()) {
		return DeliveryAuthority{}, ErrDeliveryDenied
	}
	a := c.authority
	a.AuthorizedRequestHash, _ = successor.Request.Hash()
	a.ValidUntil = successor.ExpiresAt
	a.ObservedAt = started
	a.DeliveryPolicyApproved = true
	if tx.Commit() != nil {
		return DeliveryAuthority{}, ErrDeliveryDenied
	}
	return a, nil
}

func readPricingSuccessor(ctx context.Context, db successorQuery, operation, hash string) (PricingSuccessor, PricingContinuationProof, error) {
	var successor PricingSuccessor
	var proof PricingContinuationProof
	var body, evidence []byte
	err := db.QueryRowContext(ctx, `SELECT successor_json,proof_json FROM orchestration.pricing_successor_proofs
        WHERE operation_id=$1::uuid AND successor_hash=$2`, operation, hash).Scan(&body, &evidence)
	if err != nil || json.Unmarshal(body, &successor) != nil || json.Unmarshal(evidence, &proof) != nil {
		return successor, proof, ErrDeliveryDenied
	}
	exactHash, err := successor.Hash()
	if err != nil || exactHash != hash {
		return successor, proof, ErrDeliveryDenied
	}
	return successor, proof, nil
}
