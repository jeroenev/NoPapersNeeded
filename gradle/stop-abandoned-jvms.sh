#!/bin/sh
# Stops the build JVMs in the Gradle slice (NPN_GRADLE_SLICE, docs/DEV_MEMORY.md) that no build can
# use any more. `gradle/build-slot.sh` runs it before each build. Left alone they stay for days and
# fill the swap:
#
#   - a test worker or PIT minion whose parent is gone. When the kernel kills a Gradle daemon for
#     memory, its test workers can deadlock on their way out, and a minion that left a thread
#     running never exits.
#   - a Kotlin daemon stuck in its last session. A newer daemon replaced it, so it takes no new
#     sessions, and in that state it skips its idle check: when the client of its last session was
#     killed, it never stops. It counts as stuck once its log shows nothing but refusals for
#     half an hour; a compile that is still running logs far more often.
#
# Anything else is left alone, and so is a process this script cannot read: a Kotlin release that
# words its log differently only means that stuck daemons stay, as they did before.
#
# Usage: gradle/stop-abandoned-jvms.sh [--dry-run]
#   NPN_PROC  the proc file system to read, for the test (default /proc).
set -eu

dry_run=false
[ "${1-}" != --dry-run ] || dry_run=true
proc=${NPN_PROC:-/proc}
slice=${NPN_GRADLE_SLICE-}
[ -n "$slice" ] && [ -d "$proc" ] || exit 0

worker='worker.org.gradle.process.internal.worker.GradleWorkerMain'
minion='org.pitest.mutationtest.execute.MutationTestMinion'
kotlin='org.jetbrains.kotlin.daemon.KotlinCompileDaemon'

# A process whose parent ended is handed to init or to the user's systemd.
is_orphan() {
    parent=$(awk '/^PPid:/ { print $2 }' "$1/status" 2>/dev/null) || return 1
    [ -n "$parent" ] || return 1
    [ "$parent" != 1 ] || return 0
    [ "$(cat "$proc/$parent/comm" 2>/dev/null)" = systemd ]
}

# The log a Kotlin daemon has open (`<name>.00.log`, with older ones beside it as .01 and .02).
kotlin_log() {
    for fd in "$1"/fd/*; do
        target=$(readlink "$fd" 2>/dev/null) || continue
        case $target in
        */kotlin-daemon.*.00.log)
            echo "$target"
            return 0
            ;;
        esac
    done
    return 1
}

is_stuck() {
    log=$(kotlin_log "$1") || return 1
    tail -n 4 "$log" 2>/dev/null | grep -q 'requested state: Alive > actual: LastSession' || return 1
    cutoff=$(date -d '30 minutes ago' '+%Y-%m-%d %H:%M:%S' 2>/dev/null) || return 1
    # The logs must reach back past the cutoff, with only refusals and clients looking for a daemon
    # since. Timestamps sort as text.
    cat "${log%.00.log}".0?.log 2>/dev/null | awk -v cutoff="$cutoff" '
        !/^20[0-9][0-9]-[0-9][0-9]-[0-9][0-9] / { next }
        { at = substr($0, 1, 19) }
        at < cutoff { covered = 1; next }
        /Cannot perform operation, requested state: / || /getDaemonJVMOptions: / { next }
        { active = 1; exit }
        END { exit !(covered && !active) }'
}

for file in $(grep -alF -e "$worker" -e "$minion" -e "$kotlin" "$proc"/[0-9]*/cmdline 2>/dev/null || true); do
    dir=${file%/cmdline}
    [ "$(cat "$dir/comm" 2>/dev/null)" = java ] || continue
    grep -qF "/$slice/" "$dir/cgroup" 2>/dev/null || continue
    if grep -qaF "$kotlin" "$file" 2>/dev/null; then
        is_stuck "$dir" || continue
        what='a Kotlin daemon stuck in its last session'
    else
        is_orphan "$dir" || continue
        what='a test process whose build is gone'
    fi
    pid=${dir##*/}
    if [ "$dry_run" = true ]; then
        echo "gradlew: would stop $what (pid $pid)" >&2
    elif kill "$pid" 2>/dev/null; then
        echo "gradlew: stopped $what (pid $pid)" >&2
    fi
done
