#!/bin/sh
# Runs `gradlew` while holding one of this machine's Gradle build slots, so parallel agents and
# worktrees queue for a slot instead of starting builds together until the machine runs out of
# memory (a build peaks at a Gradle daemon, a Kotlin daemon and up to eight test JVMs). `gradlew`
# calls it first thing and is run again from here with NPN_GRADLE_SLOT_HELD set, which a nested
# call (a build that runs gradlew) inherits and so never waits for its own slot.
#
#   NPN_GRADLE_SLOTS     how many builds may run at once; 0 turns the queue off. The default is one
#                        per 16 GiB of memory, at least one.
#   NPN_GRADLE_SLOT_DIR  where the slots' lock files live (default ~/.cache/npn/gradle-slots).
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
for arg in "$@"; do
    case $arg in
    --stop | --status | --version | -v | --help | -h | --continuous | -t | run | :run* | *:run* | *hotRun*)
        exec "$gradlew" "$@"
        ;;
    esac
done
# CI, where a runner does one build at a time anyway.
if [ "${CI-}" = true ] || ! command -v flock >/dev/null 2>&1; then
    exec "$gradlew" "$@"
fi

slots=${NPN_GRADLE_SLOTS-}
if [ -z "$slots" ]; then
    mem_kib=$(awk '/^MemTotal:/ { print $2 }' /proc/meminfo 2>/dev/null || true)
    slots=$((${mem_kib:-0} / (16 * 1024 * 1024)))
    [ "$slots" -ge 1 ] || slots=1
fi
case $slots in
'' | *[!0-9]*)
    echo "gradlew: NPN_GRADLE_SLOTS must be a number, not '$slots'" >&2
    exit 2
    ;;
esac
[ "$slots" -gt 0 ] || exec "$gradlew" "$@"

dir=${NPN_GRADLE_SLOT_DIR:-${XDG_CACHE_HOME:-$HOME/.cache}/npn/gradle-slots}
mkdir -p "$dir"

# Take the first free slot, keeping its lock on descriptor 9; poll until one frees up.
waiting=false
while :; do
    i=1
    while [ "$i" -le "$slots" ]; do
        slot="$dir/slot-$i"
        exec 9>>"$slot"
        if flock -n 9; then
            break 2
        fi
        exec 9>&-
        i=$((i + 1))
    done
    if [ "$waiting" = false ]; then
        waiting=true
        echo "gradlew: waiting for a Gradle build slot; this machine allows $slots at once" \
            "(NPN_GRADLE_SLOTS), and these builds hold them:" >&2
        j=1
        while [ "$j" -le "$slots" ]; do
            sed 's/^/  /' "$dir/slot-$j" >&2 2>/dev/null || true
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
