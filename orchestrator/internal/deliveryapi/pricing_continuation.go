package deliveryapi

import (
	"context"
	"encoding/json"
	"github.com/qhung-13/ASEP/orchestrator/internal/workflow"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"time"
)

type pricingContinuationSettings struct {
	BinarySHA256         string    `json:"binarySha256"`
	ServiceUID           uint32    `json:"serviceUid"`
	OperationID          string    `json:"operationId"`
	RunID                string    `json:"runId"`
	CandidateSHA         string    `json:"candidateSha"`
	HistoricalEvidenceID string    `json:"historicalEvidenceId"`
	ExpiresAt            time.Time `json:"expiresAt"`
	PublicationPath      string    `json:"publicationPath"`
	Enabled              bool      `json:"enabled"`
}

type pricingReviewPublication struct {
	Schema         string                            `json:"schema"`
	Proof          workflow.PricingContinuationProof `json:"proof"`
	SourceOwnerUID uint32                            `json:"sourceOwnerUid"`
	DecisionSHA256 string                            `json:"decisionSha256"`
}

type pricingSuccessorSettings struct {
	workflow.PricingSuccessorWindow
	LedgerRevision int64  `json:"ledgerRevision"`
	GrantID        string `json:"grantId"`
}

type pricingSuccessorPublication struct {
	Schema         string                            `json:"schema"`
	Successor      workflow.PricingSuccessor         `json:"successor"`
	Proof          workflow.PricingContinuationProof `json:"proof"`
	SourceOwnerUID uint32                            `json:"sourceOwnerUid"`
}

func pricingUIDsMatch(status []byte, want uint32) bool {
	for _, line := range strings.Split(string(status), "\n") {
		if strings.HasPrefix(line, "Uid:") {
			ids := strings.Fields(strings.TrimPrefix(line, "Uid:"))
			if len(ids) != 4 {
				return false
			}
			for _, text := range ids {
				id, e := strconv.ParseUint(text, 10, 32)
				if e != nil || uint32(id) != want {
					return false
				}
			}
			return want != 0
		}
	}
	return false
}

// Fixed root-pinned installed command only. There is no agent HTTP/socket route,
// caller-selected config, development DB fallback, or caller-supplied PASS flag.
func RunPricingContinuation(action string) error {
	const installed = "/opt/asep/vn-t16-continuation/asep-orchestrator"
	var cfg pricingContinuationSettings
	var deployment protectedSettings
	data, err := privateFile("/etc/asep/vn-t16-continuation/authority.json", 0, false, 8192)
	if err != nil || !strictJSON(data, &cfg) || cfg.ServiceUID != 990 || uint32(os.Getuid()) != cfg.ServiceUID || uint32(os.Geteuid()) != cfg.ServiceUID {
		return errDeployment
	}
	status, err := os.ReadFile("/proc/self/status")
	if err != nil || !pricingUIDsMatch(status, cfg.ServiceUID) {
		return errDeployment
	}
	exe, err := os.Executable()
	if err != nil || exe != installed {
		return errDeployment
	}
	binary, err := privateFile(installed, 0, false, 67108864)
	if err != nil || !hashMatches(binary, cfg.BinarySHA256) {
		return errDeployment
	}
	old, err := privateFile("/etc/asep/delivery-authority.json", 0, false, 8192)
	if err != nil || !strictJSON(old, &deployment) || deployment.ServiceUID != cfg.ServiceUID {
		return errDeployment
	}
	if _, err = privateFile(deployment.DatabaseCA, 0, false, 65536); err != nil {
		return errDeployment
	}
	dsn, err := vnT16DatabaseURL(deployment.RuntimeDSNFile, "asep_orch_runtime", deployment)
	if err != nil {
		return errDeployment
	}
	ctx, cancel := context.WithTimeout(context.Background(), 12*time.Second)
	defer cancel()
	store, err := workflow.Open(ctx, dsn)
	if err != nil {
		return errDeployment
	}
	defer store.Close()
	if store.ValidateDeliveryRuntime(ctx) != nil {
		return errDeployment
	}
	if action == "pricing-review-status" {
		result, err := store.PricingContinuationStatus(ctx, cfg.RunID, cfg.OperationID)
		if err != nil {
			return err
		}
		return json.NewEncoder(os.Stdout).Encode(result)
	}
	if action == "pricing-successor-window" || action == "pricing-successor-replacement-window" || action == "pricing-successor-register" {
		return runPricingSuccessor(ctx, action, cfg, deployment)
	}
	if action != "pricing-review-authorize" || !cfg.Enabled || !cfg.ExpiresAt.After(time.Now()) || !filepath.IsAbs(cfg.PublicationPath) || filepath.Clean(cfg.PublicationPath) != cfg.PublicationPath {
		return errDeployment
	}
	// The publication itself must be root-owned with safe ancestors. SourceOwnerUid
	// is an audit cross-check, not the provenance boundary; the installed root
	// publisher verified the operator-owned file before this immutable snapshot.
	publication, err := privateFile(cfg.PublicationPath, 0, false, 32768)
	if err != nil {
		return errDeployment
	}
	var p pricingReviewPublication
	if !strictJSON(publication, &p) || p.Schema != "asep.vn-t16.protected-review-publication.v1" || p.SourceOwnerUID != 992 {
		return errDeployment
	}
	proof := p.Proof
	r := proof.Request
	if proof.OwnerReview.Hash() != p.DecisionSHA256 || r.OperationID != cfg.OperationID || r.RunID != cfg.RunID || r.CandidateCommitSHA != cfg.CandidateSHA || proof.HistoricalEvidenceID != cfg.HistoricalEvidenceID {
		return errDeployment
	}
	scope := workflow.PricingReviewScope{Request: r, HistoricalEvidenceID: cfg.HistoricalEvidenceID, ExpiresAt: cfg.ExpiresAt}
	observed, err := store.PricingContinuationStatus(ctx, cfg.RunID, cfg.OperationID)
	if err != nil {
		return err
	}
	return authorizePricingReview(ctx, deployment, store, scope, proof, observed)
}

func runAsep48Review(ctx context.Context, action string, execution workflow.VnT16ExecutionScope, deployment protectedSettings, store *workflow.Store) error {
	run, err := store.VnT16ExecutionStatus(ctx, execution)
	if err != nil || run.RunID == "" {
		return errDeployment
	}
	observed, err := store.Asep48ReviewStatus(ctx, run.RunID, asep48Operation)
	if err != nil {
		return err
	}
	if action == "pricing-review-status" {
		return json.NewEncoder(os.Stdout).Encode(observed)
	}
	if !execution.Valid(time.Now()) || !observed.PolicyEnabled || observed.PolicyEpoch != 1 ||
		observed.RunPolicyEpoch != 1 || !observed.PolicyExpiresAt.Equal(execution.ExpiresAt) {
		return errDeployment
	}
	body, err := privateFile(asep48Publication, 0, false, 32768)
	var publication pricingReviewPublication
	if err != nil || !strictJSON(body, &publication) || publication.Schema != "asep.vn-t16.protected-review-publication.v1" ||
		publication.SourceOwnerUID != 992 || publication.Proof.OwnerReview.Hash() != publication.DecisionSHA256 {
		return errDeployment
	}
	proof := publication.Proof
	r := proof.Request
	if r.OperationID != asep48Operation || r.OwnerGrantID != asep48Grant || r.RunID != run.RunID ||
		r.PolicyID != workflow.MvpPricingExecutionPolicy || r.PolicyEpoch != 1 || r.RunVersion != 6 ||
		proof.SourceFingerprint != run.Fingerprint {
		return errDeployment
	}
	scope := workflow.PricingReviewScope{Request: r, HistoricalEvidenceID: proof.HistoricalEvidenceID, ExpiresAt: execution.ExpiresAt}
	return authorizePricingReview(ctx, deployment, store, scope, proof, observed)
}

func authorizePricingReview(ctx context.Context, deployment protectedSettings, store *workflow.Store, scope workflow.PricingReviewScope, proof workflow.PricingContinuationProof, observed workflow.PricingContinuationStatus) error {
	r := scope.Request
	if observed.State == "DELIVERY_PENDING" {
		authority, err := store.AuthorizeDelivery(ctx, r.OperationID)
		if err != nil {
			return err
		}
		return json.NewEncoder(os.Stdout).Encode(authority)
	}
	issuerDSN, err := vnT16DatabaseURL(deployment.IssuerDSNFile, "asep_orch_authority", deployment)
	if err != nil {
		return errDeployment
	}
	issuer, err := workflow.OpenReviewIssuer(ctx, issuerDSN)
	if err != nil {
		return errDeployment
	}
	defer issuer.Close()
	if _, err = store.ClaimPricingReview(ctx, scope); err != nil {
		return err
	}
	if err = issuer.RegisterPricingReview(ctx, scope, proof); err != nil {
		return err
	}
	authority, err := store.AuthorizeDelivery(ctx, r.OperationID)
	if err != nil {
		return err
	}
	return json.NewEncoder(os.Stdout).Encode(authority)
}

func runPricingSuccessor(ctx context.Context, action string, original pricingContinuationSettings, deployment protectedSettings) error {
	data, err := privateFile("/etc/asep/vn-t16-continuation/successor.json", 0, false, 4096)
	var cfg pricingSuccessorSettings
	if err != nil || !strictJSON(data, &cfg) || cfg.OperationID != original.OperationID || cfg.RunID != original.RunID ||
		cfg.CandidateSHA != original.CandidateSHA || cfg.Epoch != 4 || cfg.LedgerRevision < 2 ||
		!cfg.PreviousExpiry.Equal(time.Date(2026, 11, 26, 18, 30, 0, 0, time.UTC)) ||
		time.Now().Before(cfg.StartsAt) || !cfg.ExpiresAt.After(time.Now()) {
		return errDeployment
	}
	issuerDSN, err := vnT16DatabaseURL(deployment.IssuerDSNFile, "asep_orch_authority", deployment)
	if err != nil {
		return errDeployment
	}
	issuer, err := workflow.OpenReviewIssuer(ctx, issuerDSN)
	if err != nil {
		return errDeployment
	}
	defer issuer.Close()
	if action == "pricing-successor-window" {
		if err := issuer.OpenPricingSuccessorWindow(ctx, cfg.PricingSuccessorWindow); err != nil {
			return err
		}
		return json.NewEncoder(os.Stdout).Encode(map[string]any{"successorPolicyEpoch": cfg.Epoch, "endsAt": cfg.ExpiresAt})
	}
	if action == "pricing-successor-replacement-window" {
		if err := issuer.OpenPricingSuccessorReplacementWindow(ctx, cfg.PricingSuccessorWindow); err != nil {
			return err
		}
		return json.NewEncoder(os.Stdout).Encode(map[string]any{"successorPolicyEpoch": cfg.Epoch, "replacement": true, "endsAt": cfg.ExpiresAt})
	}
	data, err = privateFile("/var/lib/asep-vn-t16-continuation/successor/public/successor.json", 0, false, 32768)
	var publication pricingSuccessorPublication
	if err != nil || !strictJSON(data, &publication) || publication.Schema != "asep.vn-t16.protected-successor-publication.v1" ||
		publication.SourceOwnerUID != 992 || publication.Successor.OriginalRequestHash != cfg.OriginalRequestHash ||
		publication.Successor.LedgerRevision != cfg.LedgerRevision || publication.Successor.Request.PolicyEpoch != cfg.Epoch ||
		publication.Successor.Request.OwnerGrantID != cfg.GrantID || publication.Successor.Request.OperationID != cfg.OperationID ||
		publication.Successor.ExpiresAt.After(cfg.ExpiresAt) || publication.Proof.HistoricalEvidenceID != original.HistoricalEvidenceID {
		return errDeployment
	}
	if err := issuer.RegisterPricingSuccessor(ctx, publication.Successor, publication.Proof); err != nil {
		return err
	}
	hash, err := publication.Successor.Hash()
	if err != nil {
		return err
	}
	return json.NewEncoder(os.Stdout).Encode(map[string]string{"successorHash": hash})
}
