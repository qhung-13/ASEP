#!/bin/bash
# Owned rehearsal with its own network namespace, PostgreSQL and private keys.
set -euo pipefail
umask 077
here=$(cd -- "$(dirname -- "$0")" && pwd -P)
repo=$(cd -- "$here/../../.." && pwd -P)
[[ "${1:-}" == --disposable && -n "${JAVA_HOME:-}" && "$JAVA_HOME" == /usr/lib/jvm/java-21-openjdk-amd64 ]]
if [[ ! -v ASEP_VN_T16_NODE_RUNTIME ]]; then
    echo 'Set ASEP_VN_T16_NODE_RUNTIME to the pinned exported Node runtime' >&2
    exit 2
fi
node_runtime=$(realpath -e -- "$ASEP_VN_T16_NODE_RUNTIME")
[[ -d "$node_runtime/rootfs" && -f "$node_runtime/manifest.json" ]]
printf '%s  %s\n' '2f68b57bed2dfc01e73f3e86f40ef0cb9eaa8ea2fbb97c82c075312ab9d0f592' "$node_runtime/manifest.json" |
    sha256sum --check --strict --status
fixture=$(mktemp -d /tmp/asep48-packaged.XXXXXXXX)
label=io.github.qhung13.asep.asep48-rehearsal
tag=$(basename "$fixture")
pg=
cli=
cleanup() {
    local rc=$? cid
    trap - EXIT
    for cid in "$cli" "$pg"; do
        if [[ -z "$cid" ]]; then continue; fi
        if [[ $(docker inspect --format "{{index .Config.Labels \"$label\"}}" "$cid" 2>/dev/null) == "$tag" ]]; then
            docker rm -fv "$cid" >/dev/null || rc=1
        else
            rc=1
        fi
    done
    if ((rc != 0)); then
        printf 'Fixture failed. Restricted diagnostics in %s\n' "$fixture" >&2
    else
        rm -r -- "$fixture"
        echo 'CLEANED: owned isolated PostgreSQL, packaged CLI container and dummy keys'
    fi
    exit "$rc"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
(
    cd "$repo/backend"
    ./mvnw --offline --batch-mode --no-transfer-progress -DskipTests package
) >"$fixture/maven.log" 2>&1
(cd "$repo/orchestrator" && go build -trimpath -o "$fixture/asep-orchestrator" ./cmd/asep-orchestrator)
cp "$repo/backend/target/asep-backend-0.0.1-SNAPSHOT.jar" "$fixture/asep-backend.jar"
mkdir -p "$fixture/repo/"{backend/src/test/resources/acceptance,agent-runtime/asep_agent} "$fixture/certs"
cp -r "$repo/backend/src/test/resources/acceptance/vn-t16" "$fixture/repo/backend/src/test/resources/acceptance/"
cp "$repo/agent-runtime/asep_agent/vn_t16_investigate.py" "$fixture/repo/agent-runtime/asep_agent/"
cp -r "$repo/backend/target/test-classes" "$fixture/test-classes"
cp "$here/"{rehearse.py,fixture-bwrap.py} "$fixture/"
python3 -I -B - "$fixture" <<'PYBASE'
import base64
import json
from pathlib import Path
import sys

fixture = Path(sys.argv[1])
data = fixture / "repo/backend/src/test/resources/acceptance/vn-t16"
base = fixture / "base"
base.mkdir()
objects = json.loads((data / "base-objects.json").read_bytes())
assert set(objects) == {"base.commit", "base.tree", "src.tree", "pricing.js"}
for name, encoded in objects.items():
    path = base / name
    path.write_bytes(base64.b64decode(encoded, validate=True))
    path.chmod(0o444)
base.chmod(0o755)
(fixture / "pricing-oracle.mjs").write_bytes((data / "pricing-oracle.mjs").read_bytes())
PYBASE
certs="$fixture/certs"
openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -days 1 \
    -subj /CN=ASEP48-fixture-only -keyout "$certs/ca.key" -out "$certs/ca.crt" >"$fixture/cert.log" 2>&1
for kind in postgres go executor; do
    case "$kind" in
        postgres|go) extension=$'subjectAltName=IP:127.0.0.1\nextendedKeyUsage=serverAuth' ;;
        executor) extension=$'subjectAltName=URI:spiffe://asep.local/code-delivery\nextendedKeyUsage=clientAuth' ;;
    esac
    printf '%s\n' "$extension" >"$fixture/extensions"
    openssl req -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -subj "/CN=$kind-fixture" \
        -keyout "$certs/$kind.key" -out "$fixture/$kind.csr" >>"$fixture/cert.log" 2>&1
    openssl x509 -req -in "$fixture/$kind.csr" -CA "$certs/ca.crt" -CAkey "$certs/ca.key" \
        -CAcreateserial -out "$certs/$kind.crt" -days 1 -extfile "$fixture/extensions" >>"$fixture/cert.log" 2>&1
done
pg=$(docker run -d --pull=never --network none --label "$label=$tag" \
    --memory=768m --pids-limit=128 -e POSTGRES_PASSWORD=DUMMY_ONLY_PG_PASSWORD -e POSTGRES_DB=asep \
    --mount "type=bind,src=$certs,dst=/fixture-certs,readonly" \
    --entrypoint /bin/sh postgres:17-alpine -c '
       mkdir -m 700 /tmp/tls
       cp /fixture-certs/postgres.crt /fixture-certs/postgres.key /tmp/tls/
       chmod 600 /tmp/tls/postgres.key
       chown -R postgres:postgres /tmp/tls
       exec docker-entrypoint.sh postgres -p 55433 -c ssl=on -c ssl_cert_file=/tmp/tls/postgres.crt -c ssl_key_file=/tmp/tls/postgres.key')
for _ in {1..60}; do
    if docker exec "$pg" pg_isready -h 127.0.0.1 -p 55433 -q -U postgres -d asep; then break; fi
    sleep .2
done
sql() { docker exec -i -e PGPORT=55433 "$pg" psql -XqAt -U postgres -d asep -v ON_ERROR_STOP=1; }
sql >"$fixture/sql.log" 2>&1 <<'SQL'
CREATE ROLE asep_orch_migrator;
CREATE ROLE asep_orch_runtime LOGIN PASSWORD 'DUMMY_ONLY_ORCHESTRATION';
CREATE ROLE asep_orch_authority LOGIN PASSWORD 'DUMMY_ONLY_AUTHORITY';
CREATE ROLE asep_delivery_migrator;
CREATE ROLE asep_delivery_runtime LOGIN PASSWORD 'DUMMY_ONLY_DELIVERY';
CREATE ROLE asep_delivery_issuer;
CREATE ROLE asep_owner_fixture LOGIN PASSWORD 'DUMMY_ONLY_OWNER';
GRANT asep_delivery_issuer TO asep_owner_fixture;
REVOKE CREATE ON SCHEMA public FROM PUBLIC;
CREATE SCHEMA orchestration AUTHORIZATION asep_orch_migrator;
CREATE SCHEMA code_delivery AUTHORIZATION asep_delivery_migrator;
SQL
for version in {1..20}; do
    { printf '%s\n' 'SET ROLE asep_orch_migrator; SET search_path=orchestration;'
      cat "$repo"/orchestrator/db/migrations/V"$version"__*.sql; } | sql >>"$fixture/sql.log" 2>&1
done
for version in {1..9}; do
    { printf '%s\n' 'SET ROLE asep_delivery_migrator; SET search_path=code_delivery;'
      cat "$repo"/backend/db/migrations/V"$version"__*.sql; } | sql >>"$fixture/sql.log" 2>&1
done
cli=$(docker run -d --pull=never --network "container:$pg" --memory=1g --pids-limit=128 --label "$label=$tag" \
    --tmpfs /run:mode=755 --mount "type=bind,src=$fixture,dst=/fixture,readonly" \
    --mount "type=bind,src=$fixture/base,dst=/baseline/base,readonly" \
    --mount "type=bind,src=$node_runtime,dst=/baseline/node,readonly" \
    --mount "type=bind,src=$fixture/pricing-oracle.mjs,dst=/baseline/pricing-oracle.mjs,readonly" \
    --mount type=bind,src=/usr/lib/jvm/java-21-openjdk-amd64,dst=/usr/lib/jvm/java-21-openjdk-amd64,readonly \
    --mount type=bind,src=/etc/java-21-openjdk,dst=/etc/java-21-openjdk,readonly \
    python:3.12-slim /usr/local/bin/python3 -I -B /fixture/rehearse.py)
status=$(timeout 140 docker wait "$cli")
docker logs "$cli"
[[ "$status" == 0 ]]
check=$(sql <<'SQL'
SELECT r.state || ':' || p.model_calls_reserved FROM orchestration.workflow_runs r JOIN orchestration.workflow_slice_profiles p USING(run_id) WHERE r.jira_issue_id='91150' AND r.policy_id='vnext-mvp-pricing-fixture-v1';
SELECT push_state || ':' || mr_state || ':' || push_claimed::text || ':' || mr_claimed::text FROM code_delivery.vn_t14_operations WHERE operation_id='00000000-0000-4000-8000-000000003002';
SELECT count(*) FROM orchestration.workflow_runs WHERE jira_issue_id='91142';
SELECT count(*) FROM code_delivery.owner_grants WHERE issued_by='asep_owner_fixture';
SQL
)
[[ "$check" == $'COMPLETED_DRAFT_MR:3\nCONFIRMED:CONFIRMED:true:true\n0\n1' ]]
echo 'PASS FIXTURE-48 exact durable completion and three model reservations; legacy run absent from fixture'
