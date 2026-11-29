"""Run only in the owned, disconnected rehearsal container."""

from datetime import datetime, timedelta, timezone
from hashlib import sha256
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import pty
import re
import select
import shutil
import socket
import subprocess
import threading
import time
from urllib.parse import unquote, urlsplit

assert os.getuid() == 0 and Path("/.dockerenv").is_file() and set(name for _, name in socket.if_nameindex()) == {"lo"}
FIX = Path("/fixture")
INSTALL = Path("/opt/asep/mvp-asep48")
CONFIG = Path("/etc/asep/mvp-asep48")
STATE = Path("/var/lib/asep-mvp-asep48")
OLD = Path("/opt/asep/vn-t16-recovery")
HOME = Path("/var/lib/asep/operator/private")
INPUT = HOME / "review/mvp-asep48"
JAVA = "/usr/lib/jvm/java-21-openjdk-amd64/bin/java"
OPERATION = "00000000-0000-4000-8000-000000003002"
COMMAND = "00000000-0000-4000-8000-000000003001"
BASE = "438105394664f7332eb920a172c429f9428bb867"
POLICY = "vnext-mvp-pricing-fixture-v1"
SOURCE = "test/vn-t14/" + OPERATION
PROFILE = "a745d9952b75ec71f69ce82055de779d0e37e619c7974c8bacc6c3fc813f6e40"
HARNESS = "23a657af23a3f33b005fdba6a32cabbf5bdea64b262c6b2683aa8325f6c99e12"
IMAGE = "fb4cd12c85ee03686f6af5362a0b0d56d50c58a04632e6c0fb8363f609372293"
ISSUE = {"id": "91150", "key": "FIXTURE-48", "fields": {"project": {"id": "91002", "key": "FIXTURE"},
    "issuetype": {"id": "1", "name": "Bug", "subtask": False}, "status": {"id": "2", "name": "To Do"},
    "summary": "DUMMY_ONLY percentage pricing", "description": None}}


def stamp():
    return datetime.now(timezone.utc).isoformat()


def encode(value):
    return json.dumps(value, separators=(",", ":")).encode()


def digest(data):
    return sha256(data).hexdigest()


def directory(path, uid=0, mode=0o755):
    path.mkdir(parents=True, exist_ok=True)
    os.chown(path, uid, 969 if uid else 0)
    path.chmod(mode)


def put(path, value, uid=0, mode=0o444):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(value if isinstance(value, bytes) else encode(value))
    os.chown(path, uid, 969 if uid else 0)
    path.chmod(mode)


def process(uid, args, **kwargs):
    return subprocess.Popen(args, cwd=INSTALL, user=uid, group=969 if uid else 0, extra_groups=[],
                            env={"PATH": "/usr/bin:/bin", "LANG": "C.UTF-8"}, umask=0o077, **kwargs)


def result(uid, args, expected=0):
    with process(uid, args, stdout=subprocess.PIPE, stderr=subprocess.PIPE) as job:
        out, err = job.communicate(timeout=30)
        assert job.returncode == expected, (args[-2:], job.returncode, out[-1000:], err[-1000:])
        return out


def go(action):
    return [str(INSTALL / "asep-orchestrator"), "asep48-" + action]


def java(main, *args, fixture=False):
    argv = [JAVA, "-Dloader.home=" + str(INSTALL)]
    if fixture:
        argv.append("-Dloader.path=/opt/fixture/test-classes")
    return [*argv, "-Dloader.main=io.github.qhung13.asep." + main, "-cp", str(INSTALL / "asep-backend.jar"),
            "org.springframework.boot.loader.launch.PropertiesLauncher", *map(str, args)]


def command(mode):
    return java("codedelivery.Asep48DeliveryCommand", mode)


def owner(uid, mode, label, pause):
    master, slave = pty.openpty()
    with process(uid, command(mode), stdin=slave, stdout=slave, stderr=slave) as job:
        os.close(slave)
        try:
            seen = b""
            end = time.monotonic() + 15
            pattern = rb"Type " + label.encode() + rb" ([0-9a-f]{64})"
            while not (match := re.search(pattern, seen)) and time.monotonic() < end:
                if select.select([master], [], [], .2)[0]:
                    try:
                        seen += os.read(master, 8192)
                    except OSError:
                        break
            assert match, seen[-2000:]
            time.sleep(pause)
            os.write(master, label.encode() + b" " + match[1] + b"\n")
            assert job.wait(timeout=15) == 0, (label, seen[-1200:])
            return match[1].decode()
        finally:
            os.close(master)


def start_bridge():
    def serve(server):
        while True:
            conn, _ = server.accept()
            with conn, process(990, go("serve-vn-t16-execution"), stdin=conn, stdout=conn,
                               stderr=subprocess.DEVNULL) as proc:
                proc.wait(timeout=10)
    listener = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    path = Path("/run/asep-mvp-asep48.sock")
    listener.bind(str(path))
    os.chown(path, 0, 969)
    path.chmod(0o660)
    listener.listen()
    threading.Thread(target=serve, args=(listener,), daemon=True).start()


class Remote(BaseHTTPRequestHandler):
    push = 0
    draft = 0
    mr = None
    candidate = ""

    def log_message(self, *args):
        return

    def reply(self, code, body=b"", media="application/json", page=False):
        self.send_response(code)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Content-Type", media)
        if page:
            for key, value in {"X-Page": 1, "X-Per-Page": 100, "X-Total": int(self.mr is not None),
                               "X-Total-Pages": 1, "X-Next-Page": ""}.items():
                self.send_header(key, str(value))
        self.end_headers()
        self.wfile.write(body)

    @staticmethod
    def packet(text):
        data = text.encode()
        return f"{len(data)+4:04x}".encode() + data

    def do_GET(self):
        path = urlsplit(self.path).path
        if path == "/ex/jira/00000000-0000-4000-8000-000000001001/rest/api/3/issue/FIXTURE-48":
            assert self.headers["Authorization"] == "Basic ZHVtbXk="
            return self.reply(200, encode(ISSUE))
        if path.endswith("/info/refs"):
            return self.reply(200, self.packet("# service=git-receive-pack\n")+b"0000"+
                              self.packet(BASE+" refs/heads/main\0report-status\n")+b"0000",
                              "application/x-git-receive-pack-advertisement")
        if path == "/api/v4/projects/87786140":
            return self.reply(200, encode({"id": 87786140, "path_with_namespace": "qhung-13/asep-m01-sandbox",
                "default_branch": "main", "archived": False, "visibility": "private", "builds_access_level": "disabled",
                "shared_runners_enabled": False, "permissions": {"project_access": {"access_level": 30}}}))
        if "/repository/branches/" in path:
            branch = unquote(path.rsplit("/", 1)[1])
            if branch == "main" or branch == SOURCE and self.push:
                return self.reply(200, encode({"name": branch, "protected": branch == "main", "can_push": branch != "main",
                     "commit": {"id": BASE if branch == "main" else self.candidate}}))
            return self.reply(404)
        if path.endswith("/merge_requests"):
            return self.reply(200, encode([self.mr] if self.mr else []), page=True)
        raise AssertionError("GET outside the fixture boundary")

    def do_POST(self):
        body = self.rfile.read(int(self.headers["Content-Length"]))
        cls = type(self)
        if self.path.endswith("/git-receive-pack"):
            assert cls.push == cls.draft == 0 and self.candidate
            command_bytes = self.packet("0"*40+" "+self.candidate+" refs/heads/"+SOURCE+"\0report-status\n")+b"0000"
            assert body.startswith(command_bytes+b"PACK\x00\x00\x00\x02\x00\x00\x00\x04")
            cls.push += 1
            return self.reply(200, self.packet("unpack ok\n")+self.packet("ok refs/heads/"+SOURCE+"\n")+b"0000",
                              "application/x-git-receive-pack-result")
        if self.path.endswith("/merge_requests"):
            assert cls.push == 1 and cls.draft == 0
            request = json.loads(body)
            assert request["source_branch"] == SOURCE and request["target_branch"] == "main"
            cls.draft += 1
            cls.mr = dict(project_id=87786140, source_project_id=87786140, target_project_id=87786140,
                          iid=1, source_branch=SOURCE, target_branch="main", sha=self.candidate, draft=True,
                          state="opened", title=request["title"], description=request["description"])
            return self.reply(201, encode(cls.mr))
        raise AssertionError("POST outside the fixture boundary")


def configure():
    for role, uid in (("executor", 991), ("operator", 992), ("controller", 993), ("orchestrator", 990)):
        with open("/etc/passwd", "a") as f:
            f.write(f"asep-{role}:x:{uid}:969:fixture:/nonexistent:/bin/sh\n")
    with open("/etc/group", "a") as f:
        f.write("asep-fixture:x:969:\n")
    for path in (INSTALL,CONFIG,STATE,STATE/"public",STATE/"enrollment",
                 STATE/"enrollment/evidence",STATE/"enrollment/audit"):
        directory(path)
    directory(STATE/"evidence",993,0o2750)
    for name in ("faults","credentials","freshness"):
        directory(STATE/name,991,0o700)
    for path in (HOME, HOME/"review"):
        directory(path,992,0o700)
    directory(Path("/candidate"),993,0o700)
    directory(Path("/run/fixture"),993,0o700)
    directory(Path("/scratch"),993,0o700)
    directory(Path("/opt/fixture"))
    shutil.copytree(FIX/"test-classes","/opt/fixture/test-classes")
    shutil.copytree(FIX/"repo","/opt/fixture/repo")
    for folder, _, files in os.walk("/opt/fixture"):
        Path(folder).chmod(0o755)
        for name in files:
            (Path(folder)/name).chmod(0o444)
    shutil.copytree("/baseline/base",OLD/"base")
    shutil.copytree("/baseline/node",OLD/"node",symlinks=True)
    put(OLD/"pricing-oracle.mjs",Path("/baseline/pricing-oracle.mjs").read_bytes())
    jar=(FIX/"asep-backend.jar").read_bytes()
    binary=(FIX/"asep-orchestrator").read_bytes()
    put(INSTALL/"asep-backend.jar",jar)
    put(INSTALL/"asep-orchestrator",binary,mode=0o555)
    put(Path("/usr/bin/python3"),b'#!/bin/sh\nexec /usr/local/bin/python3 "$@"\n',mode=0o555)
    put(Path("/usr/bin/bwrap"),(FIX/"fixture-bwrap.py").read_bytes(),mode=0o555)
    start=datetime.now(timezone.utc).replace(microsecond=0)
    expiry=(start+timedelta(minutes=30)).isoformat()
    put(CONFIG/"scope.json",dict(jarSha256=digest(jar),startsAt=start.isoformat(),expiresAt=expiry))
    put(CONFIG/"recovery.json",dict(binarySha256=digest(binary),scope=dict(commandId=COMMAND,issueKey="FIXTURE-48",expiresAt=expiry)))
    pki=Path("/etc/asep/pki")
    ca=(FIX/"certs/ca.crt").read_bytes()
    go_cert=(FIX/"certs/go.crt").read_bytes()
    put(pki/"postgres-ca.crt",ca)
    put(pki/"go.crt",go_cert)
    put(pki/"ca.crt",ca)
    put(pki/"executor.crt",(FIX/"certs/executor.crt").read_bytes())
    private=STATE/"credentials"
    put(private/"executor.key",(FIX/"certs/executor.key").read_bytes(),991,0o600)
    put(STATE/"go.key",(FIX/"certs/go.key").read_bytes(),990,0o600)
    for kind,user,word in (("runtime","asep_orch_runtime","ORCHESTRATION"),("issuer","asep_orch_authority","AUTHORITY")):
        put(STATE/(kind+".dsn"),f"postgres://{user}:DUMMY_ONLY_{word}@127.0.0.1:55433/asep?sslmode=verify-full&sslrootcert=/etc/asep/pki/postgres-ca.crt\n".encode(),990,0o600)
    listener=dict(bind="127.0.0.1:9446",serviceUid=990,agentUid=994,controllerUid=993,executorUid=991,operatorUid=992,
        binarySha256=digest(binary),serverCertificate=str(pki/"go.crt"),serverCertificateSha256=digest(go_cert),
        serverKey=str(STATE/"go.key"),clientCa=str(pki/"ca.crt"),clientCaSha256=digest(ca),databaseCa=str(pki/"postgres-ca.crt"),
        runtimeDsnFile=str(STATE/"runtime.dsn"),issuerDsnFile=str(STATE/"issuer.dsn"))
    put(CONFIG/"listener.json",listener)
    put(Path("/etc/asep/delivery-authority.json"),listener)
    der=b"".join(go_cert.splitlines()[1:-1])
    import base64
    properties=dict(role="delivery-executor",serviceUid=991,agentUid=994,controllerUid=993,operatorUid=992,executorUid=991,
        orchestratorUid=990,installedJarSha256=digest(jar),goOrigin="https://127.0.0.1:9446",
        goServerCertificateSha256=digest(base64.b64decode(der)),clientCertificate=str(pki/"executor.crt"),
        clientKey=str(private/"executor.key"),authorityCa=str(pki/"ca.crt"),evidenceRoot=str(STATE/"evidence"),
        enrollmentRoot=str(STATE/"enrollment"),profileSha256=PROFILE,harnessSha256=HARNESS,imageSha256=IMAGE,minimumTests=8,
        maximumReceiptAgeSeconds=300,databaseUrl="jdbc:postgresql://127.0.0.1:55433/asep",databasePassword=str(private/"delivery.password"),
        databaseCa=str(pki/"postgres-ca.crt"),readCredential=str(private/"gitlab-read.credential"),
        writeCredential=str(private/"gitlab-write.credential"),liveWritesEnabled=False)
    put(CONFIG/"delivery-executor.json",properties)
    put(private/"delivery.password",b"DUMMY_ONLY_DELIVERY",991,0o600)
    put(private/"gitlab-read.credential",b"dummy-fixture-read",991,0o600)
    put(private/"gitlab-write.credential",b"dummy-fixture-write",991,0o600)
    put(HOME/"owner.password",b"DUMMY_ONLY_OWNER",992,0o600)
    put(CONFIG/"operator.properties",f"""operator_uid=992
agent_uid=994
database_login=asep_owner_fixture
database_url=jdbc:postgresql://127.0.0.1:55433/asep
password_file={HOME}/owner.password
database_ca={pki}/postgres-ca.crt
evidence_root={STATE}/evidence
evidence_uid=993
profile_sha256={PROFILE}
harness_sha256={HARNESS}
image_sha256={IMAGE}
minimum_tests=8
maximum_receipt_age_seconds=300
installed_jar_sha256={digest(jar)}
""".encode())
    return properties


def stage_dummy_enrollment(request_hash):
    raw=encode({"fixture":"DUMMY_ONLY","requestHash":request_hash})
    source=digest(raw)
    put(INPUT/"raw"/source,raw,992,0o600)
    now=stamp()
    subjects={}
    names=("project-namespace-permissions","inherited-group-compliance","pipeline-security-policies",
        "candidate-ci-includes","auto-devops","project-group-instance-runners","runner-execution-protection",
        "variable-metadata-all-levels","protected-branches","environments-deployment-capabilities",
        "hooks-integrations-deploy-keys-tokens","job-token-capabilities","source-push-ci-behavior","draft-mr-ci-behavior",
        "isolated-controller-verifier","isolated-operator-executor","credential-lifecycle-revocation-plan","controlled-fault-window")
    for name in names:
        collector="synthetic owned collector"
        subjects[name]={"status":"VERIFIED", "observation":dict(subject=name,collector=collector,method="GET",httpStatus=200,
            complete=True,assessment="SAFE_FOR_EXACT_PROBE",startedAt=now,completedAt=now,itemCount=int(name=="protected-branches"),
            requestHash=request_hash), "review":dict(collector=collector,rationale="Synthetic local observation of an owned fixture.",sources=[source])}
    request=json.loads((INPUT/"request.json").read_bytes())
    permit=dict(requestHash=request_hash,projectId=87786140,repositoryPath="qhung-13/asep-m01-sandbox",sourceBranch=SOURCE,
        targetBranch="main",safeCiProfileSha256=request["safeCiProfileSha256"],readCredentialSha256=digest(b"dummy-fixture-read"),
        writeCredentialSha256=digest(b"dummy-fixture-write"),writeAccessLevel=30,writeScopes=["api","write_repository"],
        credentialExpiresAt=(datetime.now(timezone.utc)+timedelta(minutes=20)).isoformat(),inspectionStartedAt=now,
        inspectionCompletedAt=now,expiresAt=(datetime.fromisoformat(now)+timedelta(seconds=300)).isoformat())
    put(INPUT/"assessment.json",dict(permit=permit,subjects=subjects),992,0o600)


def main():
    config=configure()
    result(990,go("check-runtime"))
    result(990,go("configure-verification"))
    assert json.loads(result(990,go("execution-status")))["state"]=="READY"
    start_bridge()
    remote=ThreadingHTTPServer(("127.0.0.1",0),Remote)
    threading.Thread(target=remote.serve_forever,daemon=True).start()
    origin=f"http://127.0.0.1:{remote.server_port}"
    origin_jira=origin+"/ex/jira/00000000-0000-4000-8000-000000001001/rest/api/3/issue/FIXTURE-48?fields=project,issuetype,status,summary,description&updateHistory=false"
    result(994,command("initialize"),expected=1)
    result(991,command("check-executor"))
    started=time.monotonic()
    result(993,java("admission.VnT16ExecutionFixture","/run/asep-mvp-asep48.sock","/scratch","/run/fixture",
                    "/opt/fixture/repo",OLD/"node",origin_jira,"success","FIXTURE-48",OLD/"pricing-oracle.mjs",fixture=True))
    assert not Path("/run/fixture/jira-payload").exists()
    Path("/scratch/evidence").rename(STATE/"candidate")
    run=json.loads(result(990,go("execution-status")))
    assert run["state"]=="REVIEWING" and run["version"]==5
    result(992,command("initialize"))
    prepared=result(993,command("prepare")).decode().strip().split()
    assert prepared[0]=="PREPARED"
    request_hash=prepared[1]
    result(0,command("import-request"))
    result(0,command("import-request"),expected=1)
    assert owner(992,"review","REVIEW",20)==request_hash
    result(0,command("publish-review"))
    stage_dummy_enrollment(request_hash)
    result(992,command("stage-enrollment"))
    assert owner(0,"publish-enrollment","PUBLISH",4)==request_hash
    assert owner(992,"approve","APPROVE",10)==request_hash
    assert json.loads(result(990,go("pricing-review-authorize")))["authorizedRequestHash"]==request_hash
    request=json.loads((INPUT/"request.json").read_bytes())
    Remote.candidate=request["candidateCommitSha"]
    put(Path("/opt/fixture/jira.json"),ISSUE)
    with process(990,go("serve-delivery"),stdout=subprocess.DEVNULL,stderr=subprocess.PIPE) as listener:
        try:
            for _ in range(40):
                with socket.socket() as connection:
                    if connection.connect_ex(("127.0.0.1",9446))==0:
                        break
                assert listener.poll() is None
                time.sleep(.1)
            put(CONFIG/"delivery-executor.json",{**config,"liveWritesEnabled":True})
            try:
                uncertain=json.loads(result(991,java("codedelivery.Asep48DeliveryRehearsal","once",origin,fixture=True)))
                result(991,java("codedelivery.Asep48DeliveryRehearsal","once",origin,fixture=True),expected=1)
            finally:
                put(CONFIG/"delivery-executor.json",config)
            assert uncertain["mergeRequest"]=="MANUAL_RECONCILIATION_REQUIRED" and not uncertain["exactRemoteCandidateObserved"]
            (STATE/"credentials/gitlab-write.credential").unlink()
            for _ in range(2):
                confirmed=json.loads(result(991,java("codedelivery.Asep48DeliveryRehearsal","reconcile",origin,fixture=True)))
                assert confirmed["push"]==confirmed["mergeRequest"]=="CONFIRMED"
                assert confirmed["exactRemoteCandidateObserved"] and confirmed["knownMrIids"]==[1]
            assert Remote.push==Remote.draft==1 and Remote.mr["sha"]==Remote.candidate and Remote.mr["draft"]
            assert {p.name for p in (STATE/"freshness"/OPERATION).iterdir()}=={"PUSH.reserved","PUSH.confirmed","DRAFT.reserved","DRAFT.confirmed"}
        finally:
            listener.terminate()
            listener.wait(timeout=8)
    print(f"PASS FIXTURE-48 packaged CLI: admission, REVIEW, PUBLISH, APPROVE, withheld response, GET twice with one push and Draft in {time.monotonic()-started:.1f}s")


if __name__=="__main__":
    main()
