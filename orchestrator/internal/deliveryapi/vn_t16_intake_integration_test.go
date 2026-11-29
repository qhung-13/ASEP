//go:build integration

package deliveryapi

import (
	"bytes"
	"context"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/qhung-13/ASEP/orchestrator/internal/testsupport"
	"github.com/qhung-13/ASEP/orchestrator/internal/workflow"
)

func TestVnT16ControlledJiraAdmission(t *testing.T) {
	dsn := testsupport.DatabaseURL(t)
	store, err := workflow.Open(t.Context(), dsn)
	if err != nil {
		t.Fatal("open verified fixture database")
	}
	defer store.Close()
	if err := store.ValidateDeliveryRuntime(t.Context()); err != nil {
		t.Fatal("fixture runtime identity")
	}
	db := testsupport.Database(t)
	dir := t.TempDir()
	socket := filepath.Join(dir, "admission.sock")
	listener, err := net.Listen("unix", socket)
	if err != nil {
		t.Fatal(err)
	}
	var submissions atomic.Int32
	var approved atomic.Value
	approved.Store("")
	done := make(chan struct{})
	go func() {
		defer close(done)
		for {
			conn, err := listener.Accept()
			if err != nil {
				return
			}
			_ = conn.SetDeadline(time.Now().Add(6 * time.Second))
			body, err := io.ReadAll(io.LimitReader(conn, 1025))
			if err == nil {
				var output io.Writer = conn
				if bytes.Contains(body, []byte(`"admit"`)) {
					submissions.Add(1)
					output = io.Discard // Commit and intentionally lose the response.
				}
				if err := exchangeVnT16Intake(t.Context(), store, bytes.NewReader(body), output, approved.Load().(string)); err != nil {
					t.Error("production Go intake exchange failed")
				}
			}
			_ = conn.Close()
		}
	}()
	defer func() { _ = listener.Close(); <-done }()

	var reads atomic.Int32
	var eligible atomic.Bool
	jira := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		reads.Add(1)
		if r.Method != "GET" || r.URL.Path != "/ex/jira/00000000-0000-4000-8000-000000001001/rest/api/3/issue/FIXTURE-47" ||
			r.URL.RawQuery != "fields=project,issuetype,status,summary,description&updateHistory=false" ||
			r.Header.Get("Authorization") != "Bearer dummy-vn-t16-jira" {
			t.Error("Jira request exceeded the approved scope")
			w.WriteHeader(http.StatusForbidden)
			return
		}
		status := "Done"
		if eligible.Load() {
			status = "To Do"
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = fmt.Fprintf(w, `{"key":"FIXTURE-47","id":"91142","fields":{"project":{"id":"91002","key":"FIXTURE"},"issuetype":{"id":"1","name":"Bug","subtask":false},"status":{"id":"2","name":%q},"summary":"Synthetic private summary","description":null}}`, status)
	}))
	defer jira.Close()

	classpath, err := os.ReadFile(os.Getenv("ASEP_VN_T12_JAVA_CLASSPATH_FILE"))
	if err != nil || len(classpath) == 0 {
		t.Fatal("Java fixture classpath unavailable")
	}
	runJava := func(address, state string, wantCode int, investigation ...string) string {
		t.Helper()
		ctx, cancel := context.WithTimeout(t.Context(), 30*time.Second)
		defer cancel()
		args := []string{"-cp", string(classpath),
			"io.github.qhung13.asep.integration.internal.jira.VnT16AdmissionFixture",
			address, state, fmt.Sprint(jira.Listener.Addr().(*net.TCPAddr).Port)}
		cmd := exec.CommandContext(ctx, os.Getenv("ASEP_VN_T12_JAVA_BIN"), append(args, investigation...)...)
		cmd.Env = []string{"LANG=C.UTF-8", "TZ=UTC"}
		output, err := cmd.Output()
		if wantCode == 0 && err != nil {
			t.Fatal("Java admission fixture failed")
		}
		if wantCode != 0 {
			exit, ok := err.(*exec.ExitError)
			if !ok || exit.ExitCode() != wantCode {
				t.Fatal("Java did not deny unavailable or ineligible intake")
			}
		}
		return strings.TrimSpace(string(output))
	}
	runJava(filepath.Join(dir, "absent.sock"), t.TempDir(), 3)
	if reads.Load() != 0 {
		t.Fatal("Jira read before Go readiness")
	}
	runJava(socket, t.TempDir(), 3)
	if reads.Load() != 1 || submissions.Load() != 0 {
		t.Fatal("ineligible issue escaped the Java gate")
	}
	eligible.Store(true)
	state := t.TempDir()
	run := runJava(socket, state, 0)
	if run == "" || runJava(socket, state, 0) != run || reads.Load() != 2 || submissions.Load() != 1 {
		t.Fatal("lost reply or process replay repeated the admission or Jira read")
	}
	var phase, site, project, issue, fingerprint string
	var count, tasks, outbox, authorizations int
	err = db.QueryRowContext(t.Context(), `SELECT state,jira_site_id,jira_project_id,jira_issue_id,source_fingerprint_sha256,
		(SELECT count(*) FROM orchestration.workflow_runs WHERE subject_key='vn-t16:FIXTURE-47'),
		(SELECT count(*) FROM orchestration.task_deliveries WHERE run_id=r.run_id),
		(SELECT count(*) FROM orchestration.workflow_outbox WHERE run_id=r.run_id),
		(SELECT count(*) FROM orchestration.delivery_authorizations WHERE run_id=r.run_id)
		FROM orchestration.workflow_runs r WHERE run_id=$1::uuid`, run).
		Scan(&phase, &site, &project, &issue, &fingerprint, &count, &tasks, &outbox, &authorizations)
	if err != nil || phase != "ADMITTED" || site != "00000000-0000-4000-8000-000000001001" ||
		project != "91002" || issue != "91142" || len(fingerprint) != 64 || count != 1 || tasks != 0 || outbox != 0 || authorizations != 0 {
		t.Fatal("unexpected Go admission, task, outbox or delivery state")
	}
	if marker, err := os.ReadFile(filepath.Join(state, "jira-attempts")); err != nil ||
		!strings.HasPrefix(string(marker), "1 false ") || !strings.HasSuffix(string(marker), " "+fingerprint+"\n") {
		t.Fatal("intake did not preserve exactly one confirmed reservation")
	}
	if os.Getenv("ASEP_VN_T16_INVESTIGATION") != "true" {
		return
	}
	approved.Store(run)
	var rejected bytes.Buffer
	wrong := fmt.Sprintf(`{"action":"start-investigation","runId":%q,"fingerprint":%q}`, run, strings.Repeat("0", 64))
	if err := exchangeVnT16Intake(t.Context(), store, strings.NewReader(wrong), &rejected, run); err == nil || rejected.Len() != 0 {
		t.Fatal("mismatched fingerprint obtained an investigation permit")
	}
	runtime, err := os.MkdirTemp("/dev/shm", "asep-vn-t16-investigation-fixture-")
	if err != nil {
		t.Fatal(err)
	}
	defer os.RemoveAll(runtime)
	supervisor, err := filepath.Abs("../../../agent-runtime/asep_agent/vn_t16_investigate.py")
	if err != nil {
		t.Fatal(err)
	}
	source := filepath.Join(dir, "pricing.js")
	if err := os.WriteFile(source, []byte(`
export function calculateDiscountedPrice(price, discountPercent) {
  if (price < 0) {
    throw new Error("Price cannot be negative");
  }

  if (discountPercent < 0 || discountPercent > 100) {
    throw new Error("Invalid discount percentage");
  }

  return price - price * discountPercent;
}
`), 0400); err != nil {
		t.Fatal(err)
	}
	if runJava(socket, state, 0, run, runtime, supervisor, source) != "INVESTIGATED" {
		t.Fatal("bounded worker did not complete")
	}
	runJava(socket, state, 3, run, runtime, supervisor, source)
	if reads.Load() != 3 || submissions.Load() != 1 {
		t.Fatal("investigation repeated Jira read or admission")
	}
	if _, err := os.Stat(filepath.Join(runtime, "jira-payload")); !os.IsNotExist(err) {
		t.Fatal("normalized payload survived investigation")
	}
	var outcome, taskStatus string
	var version, used, elapsed int
	err = db.QueryRowContext(t.Context(), `SELECT r.state,r.run_version,r.budget_used,a.state,t.status,
	    extract(epoch from t.lease_expires_at-x.created_at)::int
	    FROM orchestration.workflow_runs r JOIN orchestration.stage_attempts a USING(run_id)
	    JOIN orchestration.task_deliveries t USING(run_id,attempt_id)
	    JOIN orchestration.workflow_transitions x USING(run_id,attempt_id)
	    WHERE r.run_id=$1::uuid AND x.prior_run_version=0 AND t.delivery_count=1 AND t.lease_epoch=1`, run).
		Scan(&phase, &version, &used, &outcome, &taskStatus, &elapsed)
	if err != nil || phase != "INVESTIGATING" || version != 1 || used != 1 || outcome != "SUCCEEDED" || taskStatus != "COMPLETED" || elapsed != 45 {
		t.Fatal("unexpected investigation transition, budget or task outcome")
	}
	if _, err := store.ClaimForRun(t.Context(), run, "generic-worker", 30); err == nil {
		t.Fatal("generic worker could claim the reserved live investigation")
	}
}
