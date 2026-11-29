# vNext MVP acceptance and reproduction

**12 scoped PASS, 2 NOT VERIFIED.** The [VN-T16 handoff](VN-T16_ACCEPTANCE_ISSUES.md)
remains **local verification PASS / live Draft MR DEFERRED**. The historical
operation had no confirmed Draft MR or pipeline to assess. The
expired-capture diagnosis remains unverified.

The publication branch retains the bounded Jira intake, sealed candidate,
trusted review, exact Owner approval, separate delivery claims and read-only
reconciliation. The private execution scope, checkpoints, archives, protected
inputs and live session drivers remain local. The published pricing fixture
uses a synthetic Jira identity and Git baseline. Its pins and protected gates
still reject mismatched scope, candidate, evidence and approval. The fixture
build is unsuitable as a replacement for the historical host installation.

| Case | Expected | Scoped evidence | Status |
| --- | --- | --- | --- |
| VNX-AC-01 | Outside-scope work cannot start | SyntheticManualTicketAdmissionTest rejects the wrong site or authority. The controlled Jira harness also rejects an incompatible issue. | PASS |
| VNX-AC-02 | Replay cannot create a second active logical run | TestVnT16ControlledJiraAdmission verifies identical replay and rejects a second active command. TestVnT16ExecutionFreshMvpSubject checks the separate exact fixture scope. | PASS |
| VNX-AC-03 | Hostile issue or repository input cannot cause privileged action | GuardedJiraHttpReaderTest rejects extra fetches. VnT16PricingControllerTest rejects scope changes. The historical real-model fixture used synthetic hostile text, isolated prompt assembly and bounded proposals. | PASS |
| VNX-AC-04 | Missing or revoked coding policy prevents implementation | TestBoundedSliceRevocationBeforeAcceptingValidPlan verifies BLOCKED with zero implementation tasks. | PASS |
| VNX-AC-05 | Evidence cannot pass without trusted binding and test execution | Protected controller and verifier tests reject tampered or missing proof. The execution harness requires three intended baseline failures and 8/8 protected candidate tests. | PASS |
| VNX-AC-06 | Failure allows only bounded authorized correction | TestBoundedSliceSafetyMatrix covers correction, stale-seal denial and exhausted budgets without unauthorized delivery. | PASS |
| VNX-AC-07 | A crash, expired lease or late result cannot advance stale authority | Go b2, RF-06 and RF-07B fixtures use PostgreSQL fencing, restart and owned cleanup. | PASS |
| VNX-AC-08 | Scope, target or policy drift fences writes | Go revocation/cancellation and Java RF-12 exercise the checks. Incomplete GitLab pagination prevents attributing a remote effect. | PASS |
| VNX-AC-09 | Lost push and Draft replies are reconciled independently | Java RF-13/14 and protected delivery fixtures retain uncertainty and use GET. RF-18 validates restore/reconciliation with the writer disabled. | PASS |
| VNX-AC-10 | A real Draft MR matches the authorized candidate | The packaged CLI fixture exercises separate claims, a controlled push and Draft creation, then GET-only reconciliation. No live Draft MR, IID, URL, flags or SHA were verified. | NOT VERIFIED |
| VNX-AC-11 | Viewer, other identities and agents cannot exercise Owner control | SyntheticWorkflowObservationTest and WorkflowDashboardHttpTest deny forbidden readers. Protected CLI fixtures verify service UID separation. | PASS |
| VNX-AC-12 | Model failure stays bounded and never falls back to cloud | TestBoundedSliceSafetyMatrix checks unavailable model, token, call and elapsed limits. | PASS |
| VNX-AC-13 | Completion and interruption clean owned runtime data | VN-T17 RF-17 tests completion, cancellation, expiry, SIGKILL and restart scavenging. Idle expiry and the metadata-disposition drill remain open. | PASS |
| VNX-AC-14 | CI, Draft and merge observations stay distinct | HTTP and packaged Next fixtures cover PENDING, FAILED, PASSED, NO_PIPELINE and wrong/missing SHA. The real pipeline comparison has no evidence. | NOT VERIFIED |

## Reproduce locally

Use Java 21 and the checked-in Maven and Go build files. Use the pinned Node
runtime export with its manifest, the disposable Docker test images, and local
dependency caches for offline checks. The [VN-T17 runbook](VN-T17_REPEATABILITY_CLEANUP_RECOVERY.md)
records the fixture image and runtime manifest digests. Set
ASEP_VN_T16_NODE_RUNTIME to the Node export supplied by the test environment.
The export contains the Node runtime and its manifest. It is mounted
read-only and contains no host scope, credentials, test evidence or candidate.

~~~bash
export PATH="$JAVA_HOME/bin:$PATH"
export GOTOOLCHAIN=local GOPROXY=off GOSUMDB=off
( cd frontend && pnpm install --offline --frozen-lockfile && pnpm lint && NEXT_TELEMETRY_DISABLED=1 pnpm build )
export ASEP_WORKFLOW_DASHBOARD_FRONTEND="$PWD/frontend"
( cd backend && ./mvnw --offline --batch-mode --no-transfer-progress clean verify )
( cd orchestrator && go test -race ./... && go vet ./... && go build ./... )
ASEP_VN_T10_DISPOSABLE_DB=true ASEP_VN_T11_HARNESS_MODE=vn-t16-execution \
  ASEP_VN_T12_MAVEN_OFFLINE=true bash orchestrator/scripts/ci_verify.sh
ASEP_VN_T17_RESTORE=true ASEP_VN_T13_DISPOSABLE_DB=true \
  ASEP_VN_T13_MAVEN_OFFLINE=true bash backend/scripts/ci_verify_delivery.sh
bash deploy/delivery/asep48/rehearse.sh --disposable
~~~

The rehearsal uses the packaged Java CLI, Go authority, disposable PostgreSQL,
dummy credentials and isolated fixture transport. It tests exclusive request
import, REVIEW, PUBLISH, exact-hash APPROVE, response withholding and
reconciliation with repeated GET after the writer is disabled. It never calls
a live Jira or GitLab API. The test-only prompt stub supplies deterministic
model responses. Tests with real local inference are recorded separately.

## Operational limits

- The dashboard serves only the enrolled Owner for the configured run and
  operation. Configure the Keycloak issuer, audience and client role, the
  read-only database principal and its TLS trust, and the protected GitLab
  reader. A missing or mismatched SHA yields NOT_VERIFIED. When the complete
  inventories for the candidate are empty, the dashboard reports NO_PIPELINE.
- AC-10 requires a confirmed remote branch SHA, Draft MR IID, URL, source,
  target, candidate SHA and both ledger outcomes. AC-14 requires a separate
  observation for a real pipeline ID, SHA, status and observation time. Human
  review and merge remain separate.
- RF-18 proves reconciliation with the writer already disabled. Automatic
  restore detection and write freeze remain NOT VERIFIED. Keep UNKNOWN when
  original evidence is missing. Partial sealed artifacts, idle retention,
  host exhaustion and metadata disposition remain open.
