# Owner closeout of stuck runs

**Owner decision, 2026-12-29:** add one Owner command that closes every kind of
stuck run, with tests and without touching GitLab. Implemented and tested on
disposable PostgreSQL only. **Not installed; no real run has been closed.**

## Why

A run holds its Jira issue's single active slot until it reaches a terminal
state. A crash, a lost reply, a delivery cancellation or a reconciliation race
could leave it in a state that no component can advance, which blocked every
later run for that issue.

## What each state becomes

| Current state | Result | Required first |
|---|---|---|
| `ADMITTED` | `BLOCKED` | 330 seconds since admission |
| `INVESTIGATING`, `PLANNING` | `ESCALATED` | Run deadline passed |
| `IMPLEMENTING` | `FAILED` | Run deadline passed |
| `VERIFYING` | `BLOCKED` | Run deadline passed |
| `REVIEWING`, `DELIVERY_PENDING`, controller-probe `IMPLEMENTING` | `CANCEL_REQUESTED`, then `CANCELLED` | See below |
| `CANCEL_REQUESTED` from a delivery cancellation | `CANCELLED` | See below |
| `RECONCILIATION_REQUIRED` | `BLOCKED` | See below |

A live lease always blocks closeout. Terminal runs, synthetic slices and RF-07
cancellations are refused; the last two keep their own evidence-bearing stops.

If a delivery was ever authorized, the run is fenced first. The Owner then waits
300 seconds, checks the Java delivery ledger and GitLab read-only, and records
one of these with the time of that check:

- `NO_SEND`: nothing was sent. Refused if Go has any record of a claim, branch
  head or MR.
- `MAY_EXIST`: a branch or Draft MR may exist. Use this whenever unsure.

Go cannot see a claim that Java never reported, so `NO_SEND` depends on the
Owner checking the Java ledger. Closing never marks a run completed, deletes a
remote resource or resolves an `UNKNOWN` step. Later authenticated callbacks are
still stored, and they cannot reactivate the closed run.

## Use

Prerequisites: apply orchestration migration V21 after a verified backup, and
install the reviewed binary at `/opt/asep/run-closeout/asep-orchestrator`.

`/etc/asep/run-closeout/closeout.json`, root-owned and not writable by others:

```json
{
  "binarySha256": "<sha256 of the installed binary>",
  "closeout": {
    "runId": "<run id>",
    "state": "DELIVERY_PENDING",
    "runVersion": 9
  }
}
```

Run both commands as the orchestrator service user, as with the other protected
commands.

1. `asep-orchestrator run-closeout-status` is read-only. `next` is `WAIT`,
   `CANCEL`, `CLOSE`, `CLOSED` or `UNSUPPORTED`. Only `runId` is needed.
2. Set `state` and `runVersion` to the reported values, then run
   `asep-orchestrator run-closeout-apply`.
3. If the result is `CANCEL_REQUESTED`, wait until `closeableAfter` and make the
   remote check. Keep `state` and `runVersion` unchanged, add `remoteOutcome`
   and `remoteCheckedAt` (UTC, for example `2026-12-29T08:00:00Z`), and apply
   again.

After a lost response, run status, then repeat the identical command. An exact
replay returns the recorded result.

## Verification

`ASEP_VN_T10_DISPOSABLE_DB=true ASEP_VN_T11_HARNESS_MODE=run-closeout bash
orchestrator/scripts/ci_verify.sh` migrates V1-V21 and runs `TestRunCloseout*`.
CI runs the same mode. The protected installation path (service UID, TLS and
root-owned files) is not covered by these tests.
