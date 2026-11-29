package deliveryapi

import (
	"context"
	"encoding/json"
	"io"
	"os"
	"time"

	"github.com/qhung-13/ASEP/orchestrator/internal/workflow"
)

// RunVnT16Intake serves a single connection accepted by the protected systemd
// Unix socket. The socket group is the service boundary. No TCP listener or
// issuer role is used.
func RunVnT16Intake() error {
	var settings protectedSettings
	body, err := privateFile("/etc/asep/delivery-authority.json", 0, false, 8192)
	if err != nil || !strictJSON(body, &settings) || settings.ServiceUID == 0 ||
		uint32(os.Getuid()) != settings.ServiceUID || uint32(os.Geteuid()) != settings.ServiceUID {
		return errDeployment
	}
	binary, err := os.Executable()
	if err != nil || binary != "/opt/asep/vn-t16-live/asep-orchestrator" {
		return errDeployment
	}
	if _, err := privateFile(binary, 0, false, 67108864); err != nil {
		return errDeployment
	}
	if _, err := privateFile(settings.DatabaseCA, 0, false, 65536); err != nil {
		return errDeployment
	}
	dsn, err := databaseURL(settings.RuntimeDSNFile, "asep_orch_runtime", settings)
	if err != nil {
		return errDeployment
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	store, err := workflow.Open(ctx, dsn)
	if err != nil {
		return errDeployment
	}
	defer store.Close()
	if err := store.ValidateDeliveryRuntime(ctx); err != nil {
		return errDeployment
	}
	return exchangeVnT16Intake(ctx, store, os.Stdin, os.Stdout, os.Getenv("ASEP_VN_T16_INVESTIGATION_RUN"))
}

func exchangeVnT16Intake(ctx context.Context, store *workflow.Store, input io.Reader, output io.Writer, approvedRun string) error {
	var request struct {
		Action      string `json:"action"`
		Fingerprint string `json:"fingerprint,omitempty"`
		RunID       string `json:"runId,omitempty"`
		AttemptID   string `json:"attemptId,omitempty"`
		TaskID      string `json:"taskId,omitempty"`
		Outcome     string `json:"outcome,omitempty"`
	}
	body, err := io.ReadAll(io.LimitReader(input, 1025))
	if err != nil || len(body) > 1024 || !strictJSON(body, &request) {
		return errDeployment
	}
	noAttempt := request.AttemptID == "" && request.TaskID == "" && request.Outcome == ""
	var status any
	switch {
	case request.Action == "status" && request.Fingerprint == "" && request.RunID == "" && noAttempt:
		status, err = store.VnT16IntakeStatus(ctx)
	case request.Action == "admit" && request.RunID == "" && noAttempt:
		status, err = store.AdmitVnT16(ctx, request.Fingerprint)
	case request.Action == "start-investigation" && approvedRun != "" && request.RunID == approvedRun && noAttempt:
		status, err = store.StartVnT16Investigation(ctx, request.RunID, request.Fingerprint)
	case request.Action == "finish-investigation" && approvedRun != "" && request.RunID == approvedRun && request.Fingerprint == "":
		err = store.FinishVnT16Investigation(ctx, request.RunID, request.TaskID, request.AttemptID, request.Outcome)
		status = map[string]string{"outcome": request.Outcome}
	default:
		return errDeployment
	}
	if err != nil {
		return err
	}
	return json.NewEncoder(output).Encode(status)
}
