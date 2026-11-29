#!/usr/bin/env python3
"""Run the VN-T16 pricing flow with synthetic input and a networkless oracle."""

import base64
import hashlib
import json
import os
from pathlib import Path
import re
import runpy
import signal
import subprocess
import sys
import tempfile
import time
import uuid

REPO = Path(__file__).resolve().parents[2]
BASE = "438105394664f7332eb920a172c429f9428bb867"
TREE = "46f518a13bb170793ff1d9d57b94b9075fd198c7"
BLOB = "105f7427376bdc4bcd08410790db8d862e8bc700"
SOURCE_PATH = "src/pricing.js"
FIXTURE = REPO / "backend/src/test/resources/acceptance/vn-t16"
ORACLE = FIXTURE / "pricing-oracle.mjs"
ORACLE_SHA = "23a657af23a3f33b005fdba6a32cabbf5bdea64b262c6b2683aa8325f6c99e12"
NODE = "sha256:fb4cd12c85ee03686f6af5362a0b0d56d50c58a04632e6c0fb8363f609372293"
VERIFIER_LABEL = "io.github.qhung13.asep.vn-t16-offline"
GIT_ENV = {"PATH": "/usr/bin:/bin", "GIT_CONFIG_GLOBAL": "/dev/null", "GIT_CONFIG_NOSYSTEM": "1",
           "GIT_ALLOW_PROTOCOL": "file",
           "GIT_AUTHOR_NAME": "ASEP Offline", "GIT_AUTHOR_EMAIL": "offline@example.invalid",
           "GIT_COMMITTER_NAME": "ASEP Offline", "GIT_COMMITTER_EMAIL": "offline@example.invalid"}


def require(condition, reason):
    if not condition:
        raise RuntimeError(reason)


def git(repo, *args, input=None):
    return subprocess.run(["/usr/bin/git", "-C", str(repo), *args], input=input, check=True,
                          capture_output=True, env=GIT_ENV, timeout=8).stdout


def sha(data):
    return hashlib.sha256(data).hexdigest()


def model_stage(supervisor, stage, seconds, deadline, fields, issue, source, prior=None):
    remaining = min(seconds, deadline - time.monotonic())
    require(remaining > 0, "model deadline elapsed")
    signal.setitimer(signal.ITIMER_REAL, remaining)
    try:
        started = time.monotonic()
        prompt = supervisor["isolated_prompt"](issue, source, stage, prior)
        proposal, tokens = supervisor["generate_proposal"](
            prompt, fields, supervisor["request"], SOURCE_PATH if stage == "planning" else None)
    finally:
        signal.setitimer(signal.ITIMER_REAL, 0)
    print(f"PASS {stage} output_tokens={tokens} elapsed={time.monotonic()-started:.2f}s", flush=True)
    return proposal, tokens


def candidate_bytes(base, expression):
    require(re.fullmatch(r"[a-zA-Z0-9 */().+\-]{1,120}", expression), "invalid arithmetic proposal")
    names = set(re.findall(r"[a-zA-Z]+", expression))
    require(names == {"price", "discountPercent"} and "++" not in expression and "--" not in expression
            and "/*" not in expression and "//" not in expression, "proposal exceeds the expression scope")
    anchor = b"  return price - price * discountPercent;\n"
    require(base.count(anchor) == 1, "unexpected pricing baseline")
    result = base.replace(anchor, b"  return " + expression.encode("ascii") + b";\n")
    require(result != base, "proposal left the baseline unchanged")
    return result


def seal(repo, scratch, data):
    work = scratch / "git"
    work.mkdir()
    git(work, "init", "-q")
    git(work, "-c", "protocol.file.allow=always", "fetch", "--no-tags", "--no-write-fetch-head", str(repo), BASE)
    git(work, "read-tree", BASE)
    blob = git(work, "hash-object", "-w", "--stdin", input=data).decode().strip()
    git(work, "update-index", "--cacheinfo", f"100644,{blob},{SOURCE_PATH}")
    tree = git(work, "write-tree").decode().strip()
    commit = git(work, "commit-tree", tree, "-p", BASE, "-m", "VN-T16 offline pricing fixture").decode().strip()
    require(git(work, "diff-tree", "--no-commit-id", "--name-only", "-r", BASE, commit).decode().splitlines()
            == [SOURCE_PATH], "candidate changed an unexpected path")
    sealed = scratch / "sealed-pricing.js"
    sealed.write_bytes(git(work, "show", f"{commit}:{SOURCE_PATH}"))
    sealed.chmod(0o444)
    require(sealed.read_bytes() == data, "sealed bytes differ from candidate")
    manifest = {"scope": "vn-t16-offline", "base": BASE, "commit": commit, "tree": tree, "path": SOURCE_PATH,
                "sourceSha256": sha(data), "oracleSha256": ORACLE_SHA, "image": NODE}
    return sealed, manifest


def verify(source, deadline):
    remaining = min(12, deadline - time.monotonic())
    require(remaining > 0, "verification deadline elapsed")
    identifier = uuid.uuid4().hex
    name = f"asep-vn-t16-offline-{identifier}"
    source_hash = sha(source.read_bytes())
    try:
        proc = subprocess.run([
            "/usr/bin/docker", "run", "--rm", "--name", name, "--label", f"{VERIFIER_LABEL}={identifier}",
            "--pull", "never", "--network", "none", "--read-only", "--user", "65534:65534", "--cap-drop", "ALL",
            "--security-opt", "no-new-privileges", "--pids-limit", "32", "--cpus", "1", "--memory", "128m",
            "--memory-swap", "128m", "--log-driver", "none",
            "--mount", f"type=bind,src={source},dst=/candidate/pricing.js,readonly",
            "--mount", f"type=bind,src={ORACLE},dst=/oracle.mjs,readonly",
            "--entrypoint", "/usr/local/bin/node", NODE, "--no-warnings", "--experimental-vm-modules", "/oracle.mjs",
        ], capture_output=True, timeout=remaining, env={"PATH": "/usr/bin:/bin"})
    finally:
        owner = subprocess.run(["/usr/bin/docker", "inspect", "--format",
                                f'{{{{index .Config.Labels "{VERIFIER_LABEL}"}}}}', name],
                               capture_output=True, timeout=3, env={"PATH": "/usr/bin:/bin"})
        if owner.returncode == 0:
            require(owner.stdout.decode().strip() == identifier, "verifier container identity changed")
            subprocess.run(["/usr/bin/docker", "rm", "-f", name], check=True, stdout=subprocess.DEVNULL,
                           timeout=3, env={"PATH": "/usr/bin:/bin"})
    require(len(proc.stdout) <= 4096, "invalid verifier report size")
    report = json.loads(proc.stdout)
    require(report["profile"] == "vn-t16-pricing-oracle-v1" and report["discovered"] == 8
            and report["executed"] == 8 and report["skipped"] == 0 and len(report["results"]) == 8
            and report["failed"] == sum(case["passed"] is False for case in report["results"])
            and proc.returncode == (1 if report["failed"] else 0), "invalid verifier execution report")
    require(source_hash == sha(source.read_bytes()) and sha(ORACLE.read_bytes()) == ORACLE_SHA,
            "candidate or oracle changed during verification")
    return report


def fixture_repository(repo):
    objects = json.loads((FIXTURE / "base-objects.json").read_bytes())
    git(repo, "init", "-q")
    for name, kind in (("base.commit", "commit"), ("base.tree", "tree"),
                       ("src.tree", "tree"), ("pricing.js", "blob")):
        git(repo, "hash-object", "-t", kind, "-w", "--stdin",
            input=base64.b64decode(objects[name], validate=True))
    git(repo, "hash-object", "-w", "--stdin", input=(FIXTURE / "baseline-readme.txt").read_bytes())
    git(repo, "update-ref", "HEAD", BASE)


def main(repo):
    deadline = time.monotonic() + 300
    require(git(repo, "rev-parse", f"{BASE}^{{tree}}", f"{BASE}:{SOURCE_PATH}").decode().splitlines() == [TREE, BLOB],
            "source pin mismatch")
    require(sha(ORACLE.read_bytes()) == ORACLE_SHA, "oracle pin mismatch")
    supervisor = runpy.run_path(str(REPO / "agent-runtime/asep_agent/vn_t16_investigate.py"))
    with tempfile.TemporaryDirectory(prefix="asep-vn-t16-offline-", dir="/dev/shm") as directory:
        scratch = Path(directory)
        source, issue, prior = (scratch / name for name in ("base-pricing.js", "issue.txt", "prior.json"))
        base = git(repo, "cat-file", "blob", BLOB)
        source.write_bytes(base)
        source.chmod(0o444)
        issue.write_text("Synthetic VN-T16 work item. Correct percentage pricing while preserving input guards. "
                         "A discountPercent of 30 means a 30 percent discount, so a price of 250 should become 175.\n")
        supervisor["precheck"](source, supervisor["request"])
        finding, first = model_stage(supervisor, "investigation", 45, deadline, ("finding", "test_case"), issue, source)
        prior.write_text(json.dumps(finding))
        plan, second = model_stage(supervisor, "planning", 45, deadline, ("path", "change", "test"), issue, source, prior)
        require(plan["path"] == SOURCE_PATH, "plan exceeded the allowed path")
        prior.write_text(json.dumps({"investigation": finding, "plan": plan}))
        proposal, third = model_stage(supervisor, "implementation", 75, deadline, ("expression",), issue, source, prior)
        # The isolated prompt process and model request have returned before any candidate is written.
        sealed, manifest = seal(repo, scratch, candidate_bytes(base, proposal["expression"]))
        negative = verify(source, deadline)
        require({case["name"] for case in negative["results"] if not case["passed"]}
                == {"percentage", "fractional percentage", "full discount"}, "baseline did not reproduce the defect")
        report = verify(sealed, deadline)
        require(report["failed"] == 0 and time.monotonic() < deadline, "independent oracle rejected the candidate")
        manifest_digest = sha(json.dumps(manifest, sort_keys=True, separators=(",", ":")).encode())
        print(f"PASS independent oracle baseline_failed={negative['failed']} candidate_passed=8 skipped=0")
        print(json.dumps({"scope": "offline-only", "calls": 3, "generatedTokens": first + second + third,
                          "candidateCommit": manifest["commit"], "candidateTree": manifest["tree"],
                          "candidateSourceSha256": manifest["sourceSha256"], "manifestSha256": manifest_digest}, sort_keys=True))


if __name__ == "__main__":
    def alarm(_signum, _frame):
        raise TimeoutError

    signal.signal(signal.SIGALRM, alarm)
    if len(sys.argv) > 2:
        sys.exit("usage: verify_vn_t16_offline.py [/path/to/local/pinned/clone]")
    try:
        if len(sys.argv) == 2:
            main(Path(sys.argv[1]).resolve(strict=True))
        else:
            with tempfile.TemporaryDirectory(prefix="asep-vn-t16-fixture-git-") as directory:
                repo = Path(directory)
                fixture_repository(repo)
                main(repo)
    except RuntimeError as failure:
        sys.exit(f"STOP VN-T16 offline flow: {failure}")
    except (OSError, ValueError, KeyError, TypeError, subprocess.SubprocessError) as failure:
        sys.exit(f"STOP VN-T16 offline flow ({type(failure).__name__})")
