package deliveryapi

import (
	"context"
	"encoding/json"
	"github.com/qhung-13/ASEP/orchestrator/internal/workflow"
	"io"
	"net/url"
	"os"
	"time"
)

type vnT16RecoverySettings struct {
	BinarySHA256 string                       `json:"binarySha256"`
	Scope        workflow.VnT16ExecutionScope `json:"scope"`
	Closeout     struct {
		RunID    string    `json:"runId"`
		Deadline time.Time `json:"deadline"`
	} `json:"closeout"`
}

// The separate Owner command is deliberately not an intake socket action.
func RunVnT16Recovery(action string) error {
	return runVnT16Recovery(action, false)
}

const asep48Install = "/opt/asep/mvp-asep48/asep-orchestrator"
const asep48Command = "00000000-0000-4000-8000-000000003001"
const asep48Operation = "00000000-0000-4000-8000-000000003002"
const asep48Grant = "00000000-0000-4000-8000-000000003003"
const asep48Publication = "/var/lib/asep-mvp-asep48/public/review.json"

func RunAsep48(action string) error {
	switch action {
	case "execution-status", "configure-verification", "check-runtime", "serve-vn-t16-execution",
		"pricing-review-status", "pricing-review-authorize":
		return runVnT16Recovery(action, true)
	default:
		return errDeployment
	}
}

func runVnT16Recovery(action string, asep48 bool) error {
	var installation protectedSettings
	var cfg vnT16RecoverySettings
	settings, err := privateFile("/etc/asep/delivery-authority.json", 0, false, 8192)
	if err != nil || !strictJSON(settings, &installation) || installation.ServiceUID == 0 || uint32(os.Getuid()) != installation.ServiceUID || uint32(os.Geteuid()) != installation.ServiceUID {
		return errDeployment
	}
	config, installed := "/etc/asep/vn-t16-recovery/recovery.json", "/opt/asep/vn-t16-recovery/asep-orchestrator"
	if asep48 {
		config, installed = "/etc/asep/mvp-asep48/recovery.json", asep48Install
	}
	body, err := privateFile(config, 0, false, 8192)
	if err != nil || !strictJSON(body, &cfg) {
		return errDeployment
	}
	if asep48 && (installation.ServiceUID != 990 || cfg.Scope.IssueKey != "FIXTURE-48" || cfg.Scope.CommandID != asep48Command ||
		cfg.Closeout.RunID != "" || !cfg.Closeout.Deadline.IsZero()) || !asep48 && cfg.Scope.IssueKey != "" {
		return errDeployment
	}
	executable, err := os.Executable()
	if err != nil || executable != installed {
		return errDeployment
	}
	binary, err := privateFile(executable, 0, false, 67108864)
	if err != nil || !hashMatches(binary, cfg.BinarySHA256) {
		return errDeployment
	}
	if _, err = privateFile(installation.DatabaseCA, 0, false, 65536); err != nil {
		return errDeployment
	}
	dsn, err := vnT16DatabaseURL(installation.RuntimeDSNFile, "asep_orch_runtime", installation)
	if err != nil {
		return errDeployment
	}
	ctx, cancel := context.WithTimeout(context.Background(), 7*time.Second)
	defer cancel()
	store, err := workflow.Open(ctx, dsn)
	if err != nil {
		return errDeployment
	}
	defer store.Close()
	if store.ValidateDeliveryRuntime(ctx) != nil {
		return errDeployment
	}
	switch action {
	case "pricing-review-status", "pricing-review-authorize":
		if !asep48 {
			return errDeployment
		}
		return runAsep48Review(ctx, action, cfg.Scope, installation, store)
	case "closeout-status", "closeout-apply":
		fingerprint, err := store.VnT16CloseoutFingerprint(ctx, cfg.Closeout.RunID, cfg.Closeout.Deadline)
		if err != nil {
			return err
		}
		state, err := store.VnT16CloseoutStatus(ctx, cfg.Closeout.RunID, fingerprint, cfg.Closeout.Deadline)
		if err != nil {
			return err
		}
		if action == "closeout-apply" && state == "INVESTIGATING" {
			if err = store.CloseExpiredVnT16Investigation(ctx, cfg.Closeout.RunID, fingerprint, cfg.Closeout.Deadline); err != nil {
				return err
			}
			state, err = store.VnT16CloseoutStatus(ctx, cfg.Closeout.RunID, fingerprint, cfg.Closeout.Deadline)
			if err != nil {
				return err
			}
		}
		return json.NewEncoder(os.Stdout).Encode(map[string]string{"state": state, "runId": cfg.Closeout.RunID})
	case "execution-status":
		status, err := store.VnT16ExecutionStatus(ctx, cfg.Scope)
		if err != nil {
			return err
		}
		return json.NewEncoder(os.Stdout).Encode(status)
	case "serve-vn-t16-execution", "configure-verification", "check-runtime":
		issuerDSN, err := vnT16DatabaseURL(installation.IssuerDSNFile, "asep_orch_authority", installation)
		if err != nil {
			return errDeployment
		}
		issuer, err := workflow.OpenReviewIssuer(ctx, issuerDSN)
		if err != nil {
			return errDeployment
		}
		defer issuer.Close()
		if action == "check-runtime" {
			if store.CheckVnT16RuntimeTLS(ctx) != nil || issuer.CheckVnT16IssuerTLS(ctx) != nil {
				return errDeployment
			}
			return json.NewEncoder(os.Stdout).Encode(map[string]string{"verified": "actual runtime and authority roles over TLSv1.3 verify-full; no writes"})
		}
		if action == "configure-verification" {
			if err = issuer.ConfigureVnT16Verification(ctx, cfg.Scope); err != nil {
				return err
			}
			return json.NewEncoder(os.Stdout).Encode(map[string]string{"configuration": "local verification only; no grant or run issued"})
		}
		return exchangeVnT16Execution(ctx, store, issuer, cfg.Scope, os.Stdin, os.Stdout)
	default:
		return errDeployment
	}
}

func exchangeVnT16Execution(ctx context.Context, store *workflow.Store, issuer *workflow.ReviewIssuer, scope workflow.VnT16ExecutionScope, input io.Reader, output io.Writer) error {
	var req struct {
		Action      string                  `json:"action"`
		RunID       string                  `json:"runId,omitempty"`
		Fingerprint string                  `json:"fingerprint,omitempty"`
		Version     int64                   `json:"version,omitempty"`
		Advance     *workflow.SliceAdvance  `json:"advance,omitempty"`
		Evidence    *workflow.VnT16Evidence `json:"evidence,omitempty"`
	}
	body, err := io.ReadAll(io.LimitReader(input, 16385))
	if err != nil || len(body) > 16384 || !strictJSON(body, &req) {
		return errDeployment
	}
	status, err := store.VnT16ExecutionStatus(ctx, scope)
	if err != nil {
		return err
	}
	var result any
	switch req.Action {
	case "status":
		if req.RunID != "" || req.Fingerprint != "" || req.Version != 0 || req.Advance != nil || req.Evidence != nil {
			return errDeployment
		}
		result = status
	case "admit":
		if req.RunID != "" || req.Version != 0 || req.Advance != nil || req.Evidence != nil || !scope.Valid(time.Now()) {
			return errDeployment
		}
		result, err = store.AdmitVnT16Execution(ctx, scope, req.Fingerprint)
	case "reserve":
		if req.RunID != status.RunID || req.Advance != nil || req.Evidence != nil {
			return errDeployment
		}
		result, err = store.ReserveVnT16Stage(ctx, scope, req.RunID, req.Fingerprint, req.Version)
	case "advance", "stop":
		if req.RunID != "" || req.Fingerprint != "" || req.Version != 0 || req.Advance == nil || req.Evidence != nil || req.Advance.Lease.RunID != status.RunID {
			return errDeployment
		}
		if req.Action == "advance" {
			if !scope.Valid(time.Now()) {
				return errDeployment
			}
			result, err = store.AdvanceVnT16Execution(ctx, *req.Advance)
		} else {
			result, err = store.StopVnT16Execution(ctx, *req.Advance)
		}
	case "evidence":
		if req.RunID != "" || req.Fingerprint != "" || req.Version != 0 || req.Advance != nil || req.Evidence == nil || req.Evidence.Candidate.RunID != status.RunID || !scope.Valid(time.Now()) || issuer == nil {
			return errDeployment
		}
		err = issuer.SubmitVnT16Evidence(ctx, *req.Evidence)
		result = map[string]string{"evidenceId": req.Evidence.EvidenceID}
	default:
		return errDeployment
	}
	if err != nil {
		return err
	}
	return json.NewEncoder(output).Encode(result)
}

// Recovery must never attach to the development database on port 55432.
func vnT16DatabaseURL(path, role string, settings protectedSettings) (string, error) {
	dsn, err := databaseURL(path, role, settings)
	if err != nil {
		return "", err
	}
	if !vnT16Target(dsn, settings.DatabaseCA) {
		return "", errDeployment
	}
	return dsn, nil
}
func vnT16Target(dsn, ca string) bool {
	parsed, err := url.Parse(dsn)
	return err == nil && parsed.Hostname() == "127.0.0.1" && parsed.Port() == "55433" && parsed.Path == "/asep" && ca == "/etc/asep/pki/postgres-ca.crt"
}
