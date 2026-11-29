package deliveryapi

import (
	"context"
	"encoding/json"
	"os"
	"time"

	"github.com/qhung-13/ASEP/orchestrator/internal/workflow"
)

// Fixed protected executable/config only; no HTTP, agent or generic SQL route.
func RunPricingPolicyWindow(action string) error {
	const installed = "/opt/asep/vn-t16-continuation/asep-orchestrator"
	var cfg struct {
		BinarySHA256 string                       `json:"binarySha256"`
		ServiceUID   uint32                       `json:"serviceUid"`
		Window       workflow.PricingPolicyWindow `json:"window"`
	}
	var deployment protectedSettings
	body, err := privateFile("/etc/asep/vn-t16-continuation/policy-window.json", 0, false, 8192)
	if err != nil || !strictJSON(body, &cfg) || cfg.ServiceUID != 990 {
		return errDeployment
	}
	status, err := os.ReadFile("/proc/self/status")
	if err != nil || !pricingUIDsMatch(status, cfg.ServiceUID) {
		return errDeployment
	}
	executable, err := os.Executable()
	if err != nil || executable != installed {
		return errDeployment
	}
	binary, err := privateFile(installed, 0, false, 67108864)
	if err != nil || !hashMatches(binary, cfg.BinarySHA256) {
		return errDeployment
	}
	body, err = privateFile("/etc/asep/delivery-authority.json", 0, false, 8192)
	if err != nil || !strictJSON(body, &deployment) || deployment.ServiceUID != cfg.ServiceUID {
		return errDeployment
	}
	if _, err = privateFile(deployment.DatabaseCA, 0, false, 65536); err != nil {
		return errDeployment
	}
	dsn, err := vnT16DatabaseURL(deployment.RuntimeDSNFile, "asep_orch_runtime", deployment)
	if err != nil {
		return errDeployment
	}
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	store, err := workflow.Open(ctx, dsn)
	if err != nil {
		return errDeployment
	}
	defer store.Close()
	if store.ValidateDeliveryRuntime(ctx) != nil || store.CheckVnT16RuntimeTLS(ctx) != nil {
		return errDeployment
	}
	if action == "pricing-policy-window-status" {
		result, err := store.PricingContinuationStatus(ctx, cfg.Window.RunID, cfg.Window.OperationID)
		if err != nil {
			return err
		}
		return json.NewEncoder(os.Stdout).Encode(result)
	}
	if action != "pricing-policy-window-disable" && (action != "pricing-policy-window-apply" || store.CheckPricingPolicyWindow(ctx, cfg.Window) != nil) {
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
	if issuer.CheckVnT16IssuerTLS(ctx) != nil {
		return errDeployment
	}
	if action == "pricing-policy-window-disable" {
		if err = issuer.DisablePricingPolicyWindow(ctx, cfg.Window); err != nil {
			return err
		}
		return json.NewEncoder(os.Stdout).Encode(map[string]string{"policy": "configured epoch disabled; run/history/ledger preserved"})
	}
	if err = issuer.AdvancePricingPolicyWindow(ctx, cfg.Window); err != nil {
		return err
	}
	// A failed/unknown second commit leaves the run fenced, not authorized. Query
	// status before recovery; the audited exact replay never debits model budget.
	if err = store.RebindPricingPolicy(ctx, cfg.Window); err != nil {
		return err
	}
	result, err := store.PricingContinuationStatus(ctx, cfg.Window.RunID, cfg.Window.OperationID)
	if err != nil {
		return err
	}
	return json.NewEncoder(os.Stdout).Encode(result)
}
