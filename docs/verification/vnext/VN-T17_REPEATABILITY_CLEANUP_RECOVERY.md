# VN-T17 repeatability, cleanup and recovery runbook

Historical measurements from the VN-T17 review used the VN-T16 baseline.
The publication fixture has a new synthetic Git identity.

[VN-T16 handoff](VN-T16_ACCEPTANCE_ISSUES.md) remains
**local verification PASS / live Draft MR DEFERRED**. No Draft MR or CI pipeline
was observed in that handoff. The `expired-capture` diagnosis remains unconfirmed.
VN-T17 uses only local fixtures. The existing operation, window, credentials,
database and evidence were outside the test targets.

Scope comes from WP-HARDEN in the [roadmap](../../governance/vnext/ROADMAP_PROPOSAL.md),
RF-17/18 and VNX-V02/V04/V05/V06/V08/V11/V13 in
[traceability](TRACEABILITY_AND_RISKS.md), and sections 4–7 of the
[execution contracts](../../architecture/vnext/EXECUTION_CONTRACTS_AND_GATES.md).

## Repeatability

The three numbered rounds ran on the unchanged VN-T16 base. Every round used a
new PostgreSQL fixture and the same controlled Jira response, synthetic proposals,
pricing input, oracle, resource limits and fault switches. Ephemeral IDs, ports
and timestamps vary. Go's verified execution budget is 300 s, three calls at
45/45/75 s, 1,024 output tokens per call and 3,072 reserved in total. The
profile's context ceiling is 8,192 tokens. Fixtures supply responses and exercise
reservations. They perform no inference and have no GPU or model-quality result.
Java's independent Node verifier has a 12 s and 4,096-byte command bound.

| Fixture | VN-T16 baseline | VN-T17 repeated actual result on base |
|---|---|---|
| One-file pricing correction, seal/test order and review handoff | Local cross-component fixture passed. Separately, the installed real-model milestone reached REVIEWING v5 with 8/8 protected tests. | Normal and renewal variants passed 3/3 each. Baseline oracle required three specific failures. Candidate needed 8/8. Go observed four successful attempts/receipts, exactly 3 calls and 3,072 reserved tokens, and no new permit or live grant. |
| Wrong candidate, failed protected tests and bounded failure | Protected tests and the Go safety matrix passed in the fixture. | Failed candidate blocked 3/3. Each run stayed FAILED v4, with zero evidence, VERIFYING task or delivery authorization. Expired execution, model failure and policy revocation also rejected as expected 3/3 each in the Go matrix. |
| Reader/credential scope, stale evidence, ledger reservation, incomplete MR inventory, cleanup ownership | Applicable VN-T16 security and bounds checks passed. | 78/78 executed Java cases per round (234 total), zero failures/errors. One optional real-Docker scavenging case per round was skipped in this selection. Examples include expired Jira fingerprint retirement, rebinding rejection, pagination ambiguity and missing cleanup ownership evidence. |
| Restored database and remote effect surviving backup lag | VN-T16 tested lost response and durable replay in a fixture. This handoff adds a full logical restore. | See RF-18 below. |

No false PASS was observed in the enumerated refusal cases. The checks assert
the required terminal or fenced state, absence of the privileged effect and
the expected command exit.

| Round | Cross-component wall / peak RSS | Security selection wall / peak RSS |
|---|---:|---:|
| 1 | 45.70 s / 487,568 KiB | 15.36 s / 347,876 KiB |
| 2 | 41.68 s / 496,656 KiB | 15.34 s / 355,788 KiB |
| 3 | 41.83 s / 502,808 KiB | 19.09 s / 342,856 KiB |

GNU time measures the harness command, including build/test overhead. Its RSS
excludes external Docker or systemd services. The post-fix cross-component
regression passed in 42.15 s at 494,284 KiB under the same harness. This is
one post-fix observation. VN-T16's protected 21.217 s real-inference window,
361 actual output tokens and 45.6 s terminal rehearsal have different
measurement boundaries.

The workstation ran Linux 7.0.0-44-generic amd64, Java 21.0.13.1, Go 1.27.3,
Python 3.14.4, Git 2.53.0 and Bubblewrap 0.11.1. The pinned oracle ran
Node 20.20.2. The following digests identify the fixture inputs.

- PostgreSQL `sha256:eee6c6e1b0894fa4fe0075eb054af9fd1cf39a35321c2d4110626cfe506411fb`.
- Flyway `sha256:782c5c207ffb5ac6336139fda4f4295bd9991ef63ad36919406d4268740069bb`.
- Node export manifest SHA-256
  `2f68b57bed2dfc01e73f3e86f40ef0cb9eaa8ea2fbb97c82c075312ab9d0f592`.
  Pricing oracle SHA-256
  `23a657af23a3f33b005fdba6a32cabbf5bdea64b262c6b2683aa8325f6c99e12`.

## RF-17 — cleanup, bounded resource failure and partial artifacts

- Packaged Java intake, user systemd and isolated Python passed 1/1 each for
  completion, stop, expiry and real SIGKILL of the unit's main process.
  The fixture confirmed copied issue/prompt contents before interruption.
  Runtime workspace and credential mount were absent after all four cases;
  a surviving cgroup had to report `populated 0`. A restart rejected the
  retired slot before handoff. A wrong dummy credential could not reserve.
  Lab runtime was 8.93 s. The user-service fixture did not access installed
  units or the source credential.
- Go RF-07B exercised actual TERM/KILL, wait/reap, owned workspace removal,
  missing or mismatched cleanup proof, and cancellation finalization. The
  restart/concurrency subset passed five repetitions. RF-06 separately passed
  five SIGKILL-after-COMMIT/before-ACK repetitions without duplicate progress.
  Each PostgreSQL harness reported owned cleanup. RF-07B ran for 70.13 s
  at 244,540 KiB. RF-06 ran for 55.03 s at 234,336 KiB.
- On the base, an 800 ms verifier timeout returned while a harness-owned
  child was still live. The fixture retired that child. Java now stops the
  observed descendant handles before killing the launcher, leaving a bounded
  chance for the launcher to reap them. The regression passes with an actual
  subprocess, a 900 ms timeout and no surviving child.
- Real process-local allocation failure (64 MiB address-space limit with a
  128 MiB allocation) and a one-byte write returning ENOSPC from
  `/dev/full` both rejected otherwise complete apparent PASS output. The
  child exit was checked in each case, with a zero-exit positive control.
  These exercise abort behavior without exhausting workstation RAM or disk.
- Under `umask 077`, the base publication regression saw OWNER_READ only
  where the existing contract required `0444`. The writer now creates
  exclusively with private permissions, writes the complete bytes, and sets
  the allowed final mode with no link following. The regression verifies
  `0600` private import, `0444` publication, exact bytes, no overwrite and
  rejection of unsupported modes. No deployed configuration changed.
- The optional real Docker verifier and restart scavenger passed 2/2 on the
  existing image. The earlier combined attempt correctly denied the harness
  at mode `0600`. The rerun set only the ignored fixture JAR to its required
  read-only mode `0444`. The scavenger removed the owned interrupted job
  and retained the foreign and ambiguous fixtures until their test teardown.

Cleanup inspection covers fixture payloads, children, credential mounts,
fixture containers and the attempt files. A follow-up query found zero
containers under the seven exact harness labels and zero transient intake
units. The two synthetic Jira text canaries were absent from retained logs
and text test reports. The existing retention contract
deletes normalized text/prompt/workspace at termination or 24 h, whichever
comes first. Unit expiry and the four lifecycle outcomes cover early
termination. The clocked attempt test replaces expired metadata with a
text-free spent marker and rejects reuse. It exercises expiration on access,
so it does not prove idle-state scavenging. The 30-day audit policy and separate
retention rule for unresolved ledger entries remain in force. The operator tracks VN-T16 disposition deadlines outside this drill.
The protected-oracle rejection fixture observed retained candidate object
bytes, zero `evidence.json` and refusal to overwrite the batch on replay.
JUnit removed this disposable directory at teardown.

## RF-18 — restore and reconcile a surviving synthetic remote

The opt-in delivery harness uses one owned PostgreSQL container, real
`pg_dump -Fc`, archive TOC checks and two separate databases restored with
`pg_restore --single-transaction --exit-on-error`. Each restored database
must match the fixture name and nonce proof under the runtime role. The
loopback Git/MR fixture remains separate from the database.

1. Archive before the send claims. Run the fixture to one push and one
   Draft MR, then lose the MR reply and hide its read visibility. Confirm
   branch CONFIRMED, MR UNKNOWN and both claims persisted. Archive this
   newer checkpoint.
2. Restore the first archive with writes frozen. The write gate denies
   execution and read-only reconciliation fails closed when the original
   operation ledger is absent. Verify neither send counter increased.
3. Restore the claims-bearing archive and reconcile with writes disabled.
   A complete empty observation still leaves the claimed MR UNKNOWN. Once
   visibility returns, GET confirms the exact original candidate and IID
   and exact replay returns the same result. Both send counters stay at
   one, and the original database remains UNKNOWN. Fixture teardown disposes
   the restored databases, archives and local remote state.

Actual result 1/1, zero skips or errors. The full delivery regression also
passed V1–V8 migration validation, the existing 8/8 successor checks,
five replay and three send-claim CAS repetitions, and owned cleanup.
The complete harness took 114.54 s at 433,880 KiB. This was one synthetic
loopback operation. VN-T16's live delivery verdict is unchanged.

For a future approved recovery, keep the writer disabled across restores.
Check the authorized backup chain, original operation ID/hash, claim
and outbox/callback checkpoint, then reconcile using scoped reads. If the
last ledger or the evidence that binds it is absent, keep delivery frozen
and retain unresolved state. Recover the trusted ledger evidence before
attributing a ref or MR to an original send. A recovered remote fact does
not confer a new write grant. Never replay a send solely because a restored
database or remote listing lacks the operation.

## Reproduce in an isolated checkout

Use Java 21, Go 1.27.3 and the existing local fixture images above. Check
their digests before using either harness. Supply the pinned fixture Node
export directory via `ASEP_VN_T16_NODE_RUNTIME`. It is reused read-only.
Use an active user systemd session for the optional user-unit drill. The
following commands require local Docker permission for the disposable
database harnesses. The capture or credential paths of an existing
operation are not needed.

```bash
export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64
export PATH="$JAVA_HOME/bin:$PATH"
export GOTOOLCHAIN=local GOPROXY=off GOSUMDB=off
docker image inspect --format '{{json .RepoDigests}}' postgres:17-alpine flyway/flyway:11
sha256sum "$ASEP_VN_T16_NODE_RUNTIME/manifest.json" backend/src/test/resources/acceptance/vn-t16/*

security_tests=PricingDeliveryContinuationTest,VnT16PricingControllerTest,GitLabDeliveryAdapterTest,PricingCredentialInspectionTest,VnT16JiraReadScopeTest,VnT16JiraAttemptsTest,IsolatedVerifierRecoveryTest
for round in 1 2 3; do
  /usr/bin/time -f 'elapsed_s=%e user_s=%U system_s=%S peak_rss_kib=%M exit=%x' \
    env ASEP_VN_T10_DISPOSABLE_DB=true ASEP_VN_T11_HARNESS_MODE=vn-t16-execution \
    ASEP_VN_T12_MAVEN_OFFLINE=true bash orchestrator/scripts/ci_verify.sh
  (cd backend && /usr/bin/time -f 'elapsed_s=%e user_s=%U system_s=%S peak_rss_kib=%M exit=%x' \
    ./mvnw --offline --batch-mode --no-transfer-progress "-Dtest=$security_tests" test)
done

(umask 077; cd backend && ./mvnw --offline --batch-mode --no-transfer-progress clean verify)
bash backend/scripts/verify_vn_t16_intake_systemd.sh
for round in 1 2 3; do
  (umask 077; cd backend && ./mvnw --offline --batch-mode --no-transfer-progress \
    -Dtest=IsolatedPricingVerifierTest,PricingContinuationCommandTest,VnT16PricingControllerTest,VnT16JiraAttemptsTest test)
done
verifier_image_id="$(docker image inspect --format '{{.Id}}' flyway/flyway:11)"
chmod 0444 backend/target/asep-backend-0.0.1-SNAPSHOT.jar
(cd backend && ./mvnw --offline --batch-mode --no-transfer-progress \
  -Dasep.delivery.controller.docker=true "-Dasep.delivery.controller.image=${verifier_image_id#sha256:}" \
  '-Dtest=ProtectedCandidateControllerTest#networklessUnprivilegedDockerVerifierRunsActualPinnedHarness,IsolatedVerifierRecoveryTest#restartScavengesOnlyRecordedNonceAndImage' test)
for mode in rf07b rf06-process; do
  ASEP_VN_T10_DISPOSABLE_DB=true ASEP_VN_T11_HARNESS_MODE="$mode" \
    bash orchestrator/scripts/ci_verify.sh
done
ASEP_VN_T17_RESTORE=true ASEP_VN_T13_DISPOSABLE_DB=true \
  ASEP_VN_T13_MAVEN_OFFLINE=true bash backend/scripts/ci_verify_delivery.sh
git diff --check
```

Run the repeated commands on the base to reproduce the baseline-series
measurements. Compare exits, discovered/skipped cases, protected findings,
the exact durable and synthetic remote state, and ownership-scoped cleanup.
Keep raw traces, archives and build outputs outside Git.

The Java full verify discovered 1,265 tests with zero errors/failures and
169 environment-dependent skips. Relevant PostgreSQL and Docker cases ran
separately. The focused post-fix selection passed 16/16 in each of three
rounds, including the partial-object assertion. Wall times were 9.90,
7.52 and 7.59 s and peak RSS values were 446,012, 346,976 and 354,256 KiB.
For the two reproduced faults, the new focused assertions cover the same
conditions on the base and fixed code. Run them with `umask 077` for
publication and use only the short, self-contained child fixture for timeout.

## Open risks and follow-up

| Gap | Reproduction or next evidence |
|---|---|
| No automatic detection of backup rollback or cross-database recovery barrier | Repeat RF-18 with a pre-send archive; the freeze used the existing disabled writer. A trusted restore record and coordinated cross-schema/run/callback recovery need separate design. Keep the writer disabled while proof is missing. |
| Idle expiration and partial sealed/staging artifacts | Fail a protected oracle after writing the candidate, then inspect the isolated evidence directory. The candidate objects can remain with no `evidence.json`, and a same-run retry is refused. Keep this protected pending disposition. Exercise age/owner inventory and prove a scavenger can preserve unresolved evidence before deployment. |
| Larger resource/crash envelope | A launcher can only stop descendants it can still observe. User-systemd cgroup containment covered this fixture's SIGKILL. Reboot/power loss, delegated cgroup OOM, filesystem-wide ENOSPC, and cleanup after killed Docker daemon remain open. |
| Longer-run coverage and retention | Add other approved coding shapes, a soak across cleanup/retention boundaries and comparable resource telemetry. Verify the 30-day disposition process separately with authorized test metadata and protected backups. No live repository, GPU/model quality, CI, MR or MVP status is established here. |
