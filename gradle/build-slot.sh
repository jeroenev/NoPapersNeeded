#!/bin/sh
# Runs `gradlew` while holding one of this machine's Gradle build slots, so parallel agents and
# worktrees queue for a slot instead of starting builds together until the machine runs out of
# memory (a build peaks at a Gradle daemon, a Kotlin daemon and up to four test JVMs). `gradlew`
# calls it first thing and is run again from here with NPN_GRADLE_SLOT_HELD set, which a nested
# call (a build that runs gradlew) inherits and so never waits for its own slot.
#
# A light build, one that only formats or lints sources or reports on the build (the pre-commit
# hook's `spotlessCheck detekt checkLocalization checkFieldTypeBranches`, `tasks`, `--dry-run`),
# compiles none of the modules and runs no tests. It takes a slot of a separate, smaller pool, so it
# never waits behind a test run or a mutation run, while many of them at once still queue.
#
#   NPN_GRADLE_SLOTS        how many builds may run at once; 0 turns the queue off. The default is
#                           one per 16 GiB of memory, at least one; a machine within 4 GiB of the next
#                           multiple counts as that multiple, as a 32 GB machine reports about 30 GiB.
#   NPN_GRADLE_LIGHT_SLOTS  how many light builds may run at once besides those (default 2).
#   NPN_GRADLE_SLOT_DIR     where the slots' lock files live (default ~/.cache/npn/gradle-slots).
#
# The kernel releases a slot when the process holding it exits, however it ends, so no slot outlives
# its build. Each slot's file names the build that last held it.
#
# Usage: gradle/build-slot.sh <path to gradlew> [gradle arguments...]
set -eu

gradlew=$1
shift
NPN_GRADLE_SLOT_HELD=1
export NPN_GRADLE_SLOT_HELD

# Commands that only talk to the daemons, and builds that keep running until someone stops them
# (the app run from source, hot reload, continuous builds), which would hold a slot for hours.
# Every other argument that is no option must be a light task for the build to be light; an
# option's value (`--tests X`, `-x task`) counts as a task, which errs towards the full queue.
light=true
dry_run=false
for arg in "$@"; do
    case $arg in
    --stop | --status | --version | -v | --help | -h | --continuous | -t | run | :run* | *:run* | *hotRun*)
        exec "$gradlew" "$@"
        ;;
    --dry-run | -m)
        dry_run=true
        ;;
    -*) ;;
    *)
        case ${arg##*:} in
        spotlessCheck | spotlessApply | detekt | checkLocalization | checkFieldTypeBranches) ;;
        help | tasks | projects | properties | dependencies | dependencyInsight | buildEnvironment) ;;
        *) light=false ;;
        esac
        ;;
    esac
done
[ "$dry_run" = false ] || light=true
# CI, where a runner does one build at a time anyway.
if [ "${CI-}" = true ] || ! command -v flock >/dev/null 2>&1; then
    exec "$gradlew" "$@"
fi

slots=${NPN_GRADLE_SLOTS-}
if [ -z "$slots" ]; then
    mem_kib=$(awk '/^MemTotal:/ { print $2 }' /proc/meminfo 2>/dev/null || true)
    slots=$(((${mem_kib:-0} + 4 * 1024 * 1024) / (16 * 1024 * 1024)))
    [ "$slots" -ge 1 ] || slots=1
fi
light_slots=${NPN_GRADLE_LIGHT_SLOTS:-2}
for n in "$slots" "$light_slots"; do
    case $n in
    '' | *[!0-9]*)
        echo "gradlew: NPN_GRADLE_SLOTS and NPN_GRADLE_LIGHT_SLOTS must be numbers, not '$n'" >&2
        exit 2
        ;;
    esac
done
[ "$slots" -gt 0 ] || exec "$gradlew" "$@"
if [ "$light" = true ]; then
    pool=light
    size=$light_slots
    [ "$size" -ge 1 ] || size=1
else
    pool=slot
    size=$slots
fi

dir=${NPN_GRADLE_SLOT_DIR:-${XDG_CACHE_HOME:-$HOME/.cache}/npn/gradle-slots}
mkdir -p "$dir"

# Take the pool's first free slot, keeping its lock on descriptor 9; poll until one frees up.
waiting=false
while :; do
    i=1
    while [ "$i" -le "$size" ]; do
        slot="$dir/$pool-$i"
        exec 9>>"$slot"
        if flock -n 9; then
            break 2
        fi
        exec 9>&-
        i=$((i + 1))
    done
    if [ "$waiting" = false ]; then
        waiting=true
        if [ "$pool" = light ]; then
            echo "gradlew: waiting for a light Gradle build slot; this machine allows $size light" \
                "builds at once (NPN_GRADLE_LIGHT_SLOTS), and these hold them:" >&2
        else
            echo "gradlew: waiting for a Gradle build slot; this machine allows $size at once" \
                "(NPN_GRADLE_SLOTS), and these builds hold them:" >&2
        fi
        j=1
        while [ "$j" -le "$size" ]; do
            sed 's/^/  /' "$dir/$pool-$j" >&2 2>/dev/null || true
            j=$((j + 1))
        done
    fi
    sleep 1
done
if [ "$waiting" = true ]; then
    echo "gradlew: got a build slot" >&2
fi

echo "pid $$ in $(pwd) since $(date '+%Y-%m-%d %H:%M:%S'): gradlew $*" >"$slot"

# The build itself gets no copy of descriptor 9, so the slot frees when this script ends, even if a
# Gradle daemon the build started outlives it.
status=0
"$gradlew" "$@" 9>&- || status=$?
exit "$status"
