package deliveryapi

import (
	"context"
	"encoding/json"
	"os"
	"time"

	"github.com/qhung-13/ASEP/orchestrator/internal/workflow"
)

const closeoutInstall = "/opt/asep/run-closeout/asep-orchestrator"
const closeoutConfig = "/etc/asep/run-closeout/closeout.json"

type runCloseoutSettings struct {
	BinarySHA256 string               `json:"binarySha256"`
	Closeout     workflow.RunCloseout `json:"closeout"`
}

// RunCloseout is an Owner command, never a socket, worker or agent action. The
// root-owned file names one exact run, state and version. It needs only the
// runtime database role: no issuer, GitLab, Jira or model credential is opened.
func RunCloseout(action string) error {
	if action != "run-closeout-status" && action != "run-closeout-apply" {
		return errDeployment
	}
	var installation protectedSettings
	body, err := privateFile("/etc/asep/delivery-authority.json", 0, false, 8192)
	if err != nil || !strictJSON(body, &installation) || installation.ServiceUID == 0 ||
		uint32(os.Getuid()) != installation.ServiceUID || uint32(os.Geteuid()) != installation.ServiceUID {
		return errDeployment
	}
	body, err = privateFile(closeoutConfig, 0, false, 8192)
	if err != nil {
		return errDeployment
	}
	settings, err := parseRunCloseout(body)
	if err != nil {
		return err
	}
	executable, err := os.Executable()
	if err != nil || executable != closeoutInstall {
		return errDeployment
	}
	binary, err := privateFile(executable, 0, false, 67108864)
	if err != nil || !hashMatches(binary, settings.BinarySHA256) {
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
	if store.ValidateDeliveryRuntime(ctx) != nil || store.CheckVnT16RuntimeTLS(ctx) != nil {
		return errDeployment
	}
	var status workflow.RunCloseoutStatus
	if action == "run-closeout-status" {
		status, err = store.RunCloseoutStatus(ctx, settings.Closeout.RunID)
	} else {
		status, err = store.CloseStuckRun(ctx, settings.Closeout)
	}
	if err != nil {
		return err
	}
	return json.NewEncoder(os.Stdout).Encode(status)
}

func parseRunCloseout(body []byte) (runCloseoutSettings, error) {
	var settings runCloseoutSettings
	if !strictJSON(body, &settings) || settings.Closeout.RunID == "" {
		return settings, errDeployment
	}
	return settings, nil
}
