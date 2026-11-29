#!/usr/bin/env bash
# Uses only the logged-in user's systemd manager and synthetic fixture data.
set -euo pipefail
cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.."

java="${JAVA_HOME:?Set JAVA_HOME to Java 21}/bin/java"
jar="$PWD/target/asep-backend-0.0.1-SNAPSHOT.jar"
classes="$PWD/target/test-classes"
worker="$PWD/../agent-runtime/asep_agent/worker.py"
runtime="${XDG_RUNTIME_DIR:?An active systemd user session is required}"
test -f "$jar"
test "$(findmnt -n -o FSTYPE -T "$runtime")" = tmpfs
systemctl --user show-environment >/dev/null

scratch="$(mktemp -d /tmp/asep-vn-t16-dummy-XXXXXXXX)"
prefix="asep-vn-t16-dummy-${scratch##*-}"
cleanup() {
    for suffix in check normal stop expiry crash replay wrong-credential; do
        systemctl --user stop "$prefix-$suffix.service" >/dev/null 2>&1 || :
        systemctl --user reset-failed "$prefix-$suffix.service" >/dev/null 2>&1 || :
    done
    rm -r -- "$scratch"
}
trap cleanup EXIT
(umask 077; printf '%s\n' dummy-intake-credential > "$scratch/credential")

common=(--user --quiet --service-type=exec "--working-directory=$scratch"
    --property=RuntimeDirectoryMode=0700 --property=RuntimeDirectoryPreserve=no
    --property=KillMode=control-group --property=UMask=0077 --property=NoNewPrivileges=yes
    --property=StandardOutput=null --property=StandardError=null
    "--property=LoadCredential=jira-read.token:$scratch/credential")
namespace=io.github.qhung13.asep.integration.internal.jira
boot=org.springframework.boot.loader.launch.PropertiesLauncher
systemd-run "${common[@]}" --wait --collect "--unit=$prefix-check" \
    "--property=RuntimeDirectory=$prefix-check" "$java" \
    "-Dloader.main=$namespace.VnT16IntakeCredentialCheck" -cp "$jar" "$boot"
test ! -e "$runtime/$prefix-check"
printf '%s\n' 'PASS LoadCredential in packaged Java credential check'

fixture=("$java" "-Dloader.path=$classes" "-Dloader.main=$namespace.VnT16IntakeLifecycleFixture" -cp "$jar" "$boot")
for suffix in normal stop expiry crash; do
    unit="$prefix-$suffix"
    root="$runtime/$unit"
    state="$scratch/$suffix"
    mkdir -m 0700 -- "$state"
    duration=20s
    if [[ $suffix == expiry ]]; then duration=5s; fi
    options=("${common[@]}" "--unit=$unit" "--property=RuntimeDirectory=$unit" "--property=RuntimeMaxSec=$duration"
        "--property=ExecStopPost=${fixture[*]} retire $state 2026-11-07T00:00:00Z")
    if [[ $suffix == normal ]]; then
        systemd-run "${options[@]}" --wait --collect "${fixture[@]}" handoff return "$state" "$worker"
    else
        systemd-run "${options[@]}" "${fixture[@]}" handoff hold "$state" "$worker"
        for ((attempt=0; attempt<80; attempt++)); do
            if [[ -s $root/jira-payload/workspace/agent-ready ]]; then break; fi
            sleep .05
        done
        payload="$root/jira-payload"
        grep -qx 'vn-t16-handoff-ready' "$payload/workspace/agent-ready"
        cmp -s "$payload/issue.txt" "$payload/workspace/copied-issue.txt"
        tail -n +3 "$payload/prompts/model-input.txt" | cmp -s "$payload/issue.txt" -
        test -r "$runtime/credentials/$unit.service/jira-read.token"
        group=$(systemctl --user show -p ControlGroup --value "$unit.service")
        test -n "$group"
        if [[ $suffix == stop ]]; then
            systemctl --user stop "$unit.service"
        else
            if [[ $suffix == crash ]]; then
                systemctl --user kill --kill-whom=main --signal=SIGKILL "$unit.service"
            fi
            for ((attempt=0; attempt<200; attempt++)); do
                if [[ $(systemctl --user show -p ActiveState --value "$unit.service") == failed ]]; then break; fi
                sleep .05
            done
            if [[ $suffix == crash ]]; then
                test "$(systemctl --user show -p Result --value "$unit.service")" = signal
                test "$(systemctl --user show -p ExecMainStatus --value "$unit.service")" = 9
            else
                test "$(systemctl --user show -p Result --value "$unit.service")" = timeout
            fi
        fi
        if [[ -d /sys/fs/cgroup$group ]]; then
            grep -qx 'populated 0' "/sys/fs/cgroup$group/cgroup.events"
        fi
    fi
    test ! -e "$root"
    test ! -e "$runtime/credentials/$unit.service"
    test "$(cat "$state/jira-attempts")" = retired
    printf 'PASS %s removes agent payload and credential mount and retires the budget\n' "$suffix"
done

unit="$prefix-replay"
if systemd-run "${common[@]}" --wait "--unit=$unit" "--property=RuntimeDirectory=$unit" \
        "${fixture[@]}" handoff return "$scratch/normal" "$worker"; then
    printf '%s\n' 'FAIL handoff replay consumed a second admission' >&2
    exit 1
fi
test "$(systemctl --user show -p ExecMainStatus --value "$unit.service")" = 3
test "$(cat "$scratch/normal/jira-attempts")" = retired
test ! -e "$runtime/$unit"
test ! -e "$runtime/credentials/$unit.service"
printf '%s\n' 'PASS restart with the same ledger rejects replay before the agent handoff'

unit="$prefix-wrong-credential"
mkdir -m 0700 -- "$scratch/wrong-state"
(umask 077; printf '%s\n' another-synthetic-value > "$scratch/wrong-credential")
if systemd-run "${common[@]}" --wait "--unit=$unit" "--property=RuntimeDirectory=$unit" \
        --property=LoadCredential= "--property=LoadCredential=jira-read.token:$scratch/wrong-credential" \
        "${fixture[@]}" handoff return "$scratch/wrong-state" "$worker"; then
    printf '%s\n' 'FAIL smoke accepted a credential other than its dummy value' >&2
    exit 1
fi
test "$(systemctl --user show -p ExecMainStatus --value "$unit.service")" = 1
test ! -e "$scratch/wrong-state/jira-attempts"
test ! -e "$runtime/$unit"
test ! -e "$runtime/credentials/$unit.service"
printf '%s\n' 'PASS smoke rejects any other credential before reserving admission'
