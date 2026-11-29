//go:build integration && deliveryauthority

package deliveryapi

import (
	"context"
	"database/sql"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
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

func TestVnT16ExecutionAcrossJavaGoPython(t *testing.T) {
	testVnT16ExecutionAcross(t, false, false, false)
}
func TestVnT16ExecutionProtectedTestsBlock(t *testing.T) {
	testVnT16ExecutionAcross(t, true, false, false)
}
func TestVnT16ExecutionAcrossJavaGoPythonRenewal(t *testing.T) {
	testVnT16ExecutionAcross(t, false, true, false)
}
func TestVnT16ExecutionFreshMvpSubject(t *testing.T) {
	testVnT16ExecutionAcross(t, false, false, true)
}

func testVnT16ExecutionAcross(t *testing.T, failedTests, renew, freshScope bool) {
	ctx := t.Context()
	dsn := testsupport.DatabaseURL(t)
	store, err := workflow.Open(ctx, dsn)
	if err != nil {
		t.Fatal(err)
	}
	defer store.Close()
	u, err := url.Parse(dsn)
	if err != nil {
		t.Fatal(err)
	}
	password := os.Getenv("ASEP_DELIVERY_AUTHORITY_TEST_PASSWORD")
	if len(password) != 64 {
		t.Fatal("scoped fixture role missing")
	}
	u.User = url.UserPassword("asep_orch_authority", password)
	db, err := sql.Open("pgx", u.String())
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	issuer, err := workflow.OpenReviewIssuer(ctx, u.String())
	if err != nil {
		t.Fatal("issuer separation", err)
	}
	defer issuer.Close()
	policyID, issueKey, issueID := workflow.VnT16ExecutionPolicy, "FIXTURE-47", "91142"
	if freshScope {
		policyID, issueKey, issueID = workflow.MvpPricingExecutionPolicy, "FIXTURE-48", "91150"
	}
	expiry := time.Now().Add(time.Hour).Truncate(time.Second)
	_ = db.QueryRowContext(ctx, `SELECT expires_at FROM orchestration.delivery_policies WHERE policy_id=$1`, policyID).Scan(&expiry)
	command := "64161016-0047-4cd1-8220-000000091142"
	if renew {
		command = "64161016-0047-4cd1-8221-000000091142"
	}
	scenario := "success"
	if failedTests {
		command = "64161016-0047-4cd1-8330-000000091142"
		scenario = "failed-tests"
	}
	scope := workflow.VnT16ExecutionScope{CommandID: command, ExpiresAt: expiry}
	if freshScope {
		scope.CommandID = "64161016-0048-4cd1-8220-000000091150"
		scope.IssueKey = issueKey
		outside := scope
		outside.IssueKey = "FIXTURE-47"
		if issuer.ConfigureVnT16Verification(ctx, outside) == nil {
			t.Fatal("fresh scope accepted an explicit historical Jira issue")
		}
	}
	if err = issuer.ConfigureVnT16Verification(ctx, scope); err != nil {
		t.Fatal("configure protected policy", err)
	}
	if err = issuer.ConfigureVnT16Verification(ctx, scope); err != nil {
		t.Fatal("policy replay", err)
	}
	short := scope
	short.ExpiresAt = time.Now().Add(time.Minute)
	if _, e := store.VnT16ExecutionStatus(ctx, short); e == nil {
		t.Fatal("near-expiry scope reported READY before read")
	}
	if _, e := store.AdmitVnT16Execution(ctx, short, strings.Repeat("a", 64)); e == nil {
		t.Fatal("near-expiry scope admitted")
	}
	changed := scope
	changed.ExpiresAt = changed.ExpiresAt.Add(time.Minute)
	if issuer.ConfigureVnT16Verification(ctx, changed) == nil {
		t.Fatal("policy expiry refreshed")
	}

	defer func() {
		if status, e := store.VnT16ExecutionStatus(ctx, scope); e == nil && status.RunID != "" {
			_, _ = testsupport.Database(t).ExecContext(ctx, `UPDATE orchestration.workflow_runs SET state='ESCALATED' WHERE run_id=$1::uuid`, status.RunID)
		}
	}()
	scratch := t.TempDir()
	socket := filepath.Join(scratch, "go.sock")
	listener, err := net.Listen("unix", socket)
	if err != nil {
		t.Fatal(err)
	}
	done := make(chan struct{})
	var submissions atomic.Int32
	go func() {
		defer close(done)
		for {
			conn, e := listener.Accept()
			if e != nil {
				return
			}
			_ = conn.SetDeadline(time.Now().Add(7 * time.Second))
			if e = exchangeVnT16Execution(ctx, store, issuer, scope, conn, conn); e != nil {
				t.Errorf("production Go execution exchange: %v", e)
			}
			_ = conn.Close()
		}
	}()
	defer func() { listener.Close(); <-done }()
	jira := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		submissions.Add(1)
		if r.Method != "GET" || r.URL.EscapedPath() != "/ex/jira/00000000-0000-4000-8000-000000001001/rest/api/3/issue/"+issueKey || r.URL.RawQuery != "fields=project,issuetype,status,summary,description&updateHistory=false" || r.Header.Get("Authorization") != "Basic ZHVtbXk=" {
			t.Error("controlled request exceeded approved scope")
			w.WriteHeader(403)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		fmt.Fprintf(w, `{"id":%q,"key":%q,"fields":{"project":{"id":"91002","key":"FIXTURE"},"issuetype":{"id":"1","name":"Bug","subtask":false},"status":{"id":"2","name":"To Do"},"summary":"DUMMY_ONLY percentage pricing","description":null}}`, issueID, issueKey)
	}))
	defer jira.Close()
	runtime, err := os.MkdirTemp("/dev/shm", "asep-vn-t16-execution-test-")
	if err != nil {
		t.Fatal(err)
	}
	defer os.RemoveAll(runtime)
	classpath, err := os.ReadFile(os.Getenv("ASEP_VN_T12_JAVA_CLASSPATH_FILE"))
	if err != nil {
		t.Fatal(err)
	}
	repo, err := filepath.Abs("../../..")
	if err != nil {
		t.Fatal(err)
	}
	node := os.Getenv("ASEP_VN_T16_NODE_RUNTIME")
	if node == "" {
		t.Fatal("pinned exported Node runtime required")
	}
	address := jira.URL + "/ex/jira/00000000-0000-4000-8000-000000001001/rest/api/3/issue/" + issueKey + "?fields=project,issuetype,status,summary,description&updateHistory=false"
	processCtx, cancel := context.WithTimeout(ctx, 75*time.Second)
	defer cancel()
	cmd := exec.CommandContext(processCtx, os.Getenv("ASEP_VN_T12_JAVA_BIN"), "-cp", string(classpath), "io.github.qhung13.asep.admission.VnT16ExecutionFixture", socket, scratch, runtime, repo, node, address, scenario, issueKey)
	cmd.Env = []string{"PATH=/usr/bin:/bin"} // no DB, fixture authority, token or cloud credential reaches Java/Python
	output, e := cmd.CombinedOutput()
	if e != nil {
		t.Fatalf("Java/Python/oracle boundary: %v\n%s", e, output)
	}
	label := "VERIFIED SYNTHETIC:"
	if failedTests {
		label = "BLOCKED SYNTHETIC:"
	}
	if !strings.Contains(string(output), label) || submissions.Load() != 1 {
		t.Fatal("missing boundary proof or repeated Jira read")
	}
	if failedTests {
		status, e := store.VnT16ExecutionStatus(ctx, scope)
		if e != nil || status.State != "FAILED" || status.Version != 4 {
			t.Fatal("protected tests did not stop implementation", e)
		}
		var evidence, verifying, authorizations int
		if testsupport.Database(t).QueryRowContext(ctx, `SELECT (SELECT count(*) FROM orchestration.controlled_candidate_evidence WHERE run_id=$1::uuid),(SELECT count(*) FROM orchestration.task_deliveries WHERE run_id=$1::uuid AND stage='VERIFYING'),(SELECT count(*) FROM orchestration.delivery_authorizations WHERE run_id=$1::uuid)`, status.RunID).Scan(&evidence, &verifying, &authorizations) != nil || evidence != 0 || verifying != 0 || authorizations != 0 {
			t.Fatal("failed candidate produced authority or successor")
		}
		t.Log(strings.TrimSpace(string(output)))
		return
	}
	status, e := store.VnT16ExecutionStatus(ctx, scope)
	if e != nil || status.State != "REVIEWING" || status.Version != 5 {
		t.Fatal("verification not committed", e)
	}
	runtimeDB := testsupport.Database(t)
	var attempts, results, calls, tokens, delivery int
	var ordered bool
	e = runtimeDB.QueryRowContext(ctx, `SELECT
 (SELECT count(*) FROM orchestration.stage_attempts WHERE run_id=r.run_id AND state='SUCCEEDED'),
 (SELECT count(*) FROM orchestration.workflow_result_receipts WHERE run_id=r.run_id),p.model_calls_reserved,p.model_tokens_reserved,
 (SELECT count(*) FROM orchestration.delivery_authorizations WHERE run_id=r.run_id),
 (SELECT (e.seal_json->>'writerStoppedAt')::timestamptz<=(e.seal_json->>'sealedAt')::timestamptz AND e.issued_at<=x.created_at
 FROM orchestration.controlled_candidate_evidence e JOIN orchestration.workflow_transitions x ON x.run_id=e.run_id AND x.from_state='IMPLEMENTING' AND x.to_state='VERIFYING' WHERE e.run_id=r.run_id)
 FROM orchestration.workflow_runs r JOIN orchestration.workflow_slice_profiles p USING(run_id) WHERE r.run_id=$1::uuid`, status.RunID).Scan(&attempts, &results, &calls, &tokens, &delivery, &ordered)
	if e != nil || attempts != 4 || results != 4 || calls != 3 || tokens != 3072 || delivery != 0 || !ordered {
		t.Fatalf("durable bound ordering/results: %v", e)
	}
	// No further permit can be dispatched under the completed verification state.
	if _, e = store.ReserveVnT16Stage(ctx, scope, status.RunID, status.Fingerprint, 5); e == nil {
		t.Fatal("unexpected extra call")
	}
	var out strings.Builder
	if e = exchangeVnT16Execution(ctx, store, issuer, scope, strings.NewReader(`{"action":"closeout-apply"}`), &out); e == nil {
		t.Fatal("socket gained Owner closeout capability")
	}
	if _, e = os.Stat(filepath.Join(runtime, "jira-payload")); !os.IsNotExist(e) {
		t.Fatal("normalized text not removed")
	}
	if freshScope {
		var actualIssue, actualPolicy string
		if e = runtimeDB.QueryRowContext(ctx, `SELECT jira_issue_id,policy_id FROM orchestration.workflow_runs WHERE run_id=$1::uuid`, status.RunID).Scan(&actualIssue, &actualPolicy); e != nil || actualIssue != issueID || actualPolicy != policyID {
			t.Fatal("fresh admission was not bound to the exact issue and policy")
		}
		duplicate := scope
		duplicate.CommandID = "64161016-0048-4cd1-8221-000000091150"
		if next, err := store.VnT16ExecutionStatus(ctx, duplicate); err != nil || next.State != "BLOCKED_ACTIVE" {
			t.Fatal("fresh scope admitted another active run", err)
		}
		if _, err := store.AdmitVnT16Execution(ctx, duplicate, status.Fingerprint); err == nil {
			t.Fatal("direct duplicate admission bypassed the fresh scope")
		}
	}
	exerciseJavaPricingContinuation(t, store, issuer, status.RunID, scratch, node, string(classpath), renew, policyID)
	t.Log(strings.TrimSpace(string(output)))
}
