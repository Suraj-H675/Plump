#!/usr/bin/env bash
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
work="$root/app/build/p4-d-branch-publication"
sdk="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/Android/Sdk}}"
android_jar="$sdk/platforms/android-35/android.jar"
test -f "$android_jar" || { echo 'Android SDK Platform 35 is required to compile the branch probes.' >&2; exit 1; }

# Compile the current store dependency graph, not a stale hand-picked file list.
# android.jar supplies compile-time types only; each restart below is a host JVM.
mkdir -p "$work"
classes="$(mktemp -d "$work/classes-XXXXXXXX")"
javac --release 17 -cp "$android_jar" -sourcepath "$root/app/src/main/java" -d "$classes" \
    "$root/tests/host/BranchPublicationProbe.java" \
    "$root/tests/host/TimelineRecoveryHardKillProbe.java"

for point in AFTER_MACHINE AFTER_JOURNAL BEFORE_PUBLISH AFTER_PUBLISH AFTER_READBACK; do
    dir="$(mktemp -d "$work/death-$point-XXXXXXXX")"
    java -cp "$classes" dev.plump.emulator.BranchPublicationProbe prepare "$dir"
    rc=0
    java -cp "$classes" dev.plump.emulator.BranchPublicationProbe kill "$dir" "$point" || rc=$?
    if [[ "$rc" -ne 87 ]]; then
        echo "FAIL: JVM hard exit at $point gave $rc, not 87" >&2
        exit 1
    fi
    java -cp "$classes" dev.plump.emulator.BranchPublicationProbe verify "$dir" "$point"
done
echo 'PASS P4-D: 5/5 separate-process hard exits preserve all canonical PLSV files and verified checkpoint pairs'

points=(BEFORE_BRANCH_SELECTION AFTER_BRANCH_PUBLICATION AFTER_SELECTOR_PREPARED BEFORE_CORE_INIT \
    AFTER_CORE_INIT AFTER_NATIVE_RESTORE AFTER_MACHINE_RESTORE BEFORE_RESUMABLE_COMMITTED \
    AFTER_RESUMABLE_COMMITTED DURING_SUBSEQUENT_JOURNAL_WRITE)
for point in "${points[@]}"; do
    dir="$(mktemp -d "$work/timeline-$point-XXXXXXXX")"
    java -cp "$classes" dev.plump.emulator.TimelineRecoveryHardKillProbe prepare "$dir" -
    rc=0
    java -cp "$classes" dev.plump.emulator.TimelineRecoveryHardKillProbe kill "$dir" "$point" || rc=$?
    if [[ "$rc" -ne 87 ]]; then
        echo "FAIL: JVM hard exit at $point gave $rc, not 87" >&2
        exit 1
    fi
    java -cp "$classes" dev.plump.emulator.TimelineRecoveryHardKillProbe verify "$dir" "$point"
done
echo 'PASS P4-D: 10/10 fresh-JVM hard exits recover classifications and preserve canonical PLSV/checkpoint evidence'
