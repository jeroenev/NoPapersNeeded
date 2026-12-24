#!/usr/bin/env bash
# Starts the app from every package built so far with -XX:AOTMode=on, which makes the JVM exit when it
# cannot use the package's AOT cache. A user's app would start without it and say nothing, only slower:
# the JVM refuses the cache when a jar's size or time is not the recorded one, which is up to the
# packaging tools (AotCache in buildSrc). Run after the package tasks; from Git Bash on Windows.
set -euo pipefail

cd "$(git rev-parse --show-toplevel)"
expected=$(sed -n 's/^npn\.version=//p' gradle.properties)
packages=desktopApp/build
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
checked=0

# check <package> <command...>: the command starts the package's launcher.
check() {
    local package=$1 output
    shift
    # _JAVA_OPTIONS is read after the launcher's own options, so it wins from them.
    if ! output=$(_JAVA_OPTIONS="-XX:AOTMode=on -Xlog:aot=warning" "$@" version 2>&1); then
        echo "::error::$package does not start on its AOT cache:"
        echo "$output"
        exit 1
    fi
    # The Windows launcher has no console to print the version to.
    if [ "${OS-}" != Windows_NT ] && ! grep -qx "$expected" <<<"$output"; then
        echo "::error::$package printed no version $expected:"
        echo "$output"
        exit 1
    fi
    echo "$package starts on its AOT cache"
    checked=$((checked + 1))
}

for deb in "$packages"/compose/binaries/main/deb/*.deb; do
    [ -e "$deb" ] || continue
    dpkg-deb -x "$deb" "$work/deb"
    check "${deb##*/}" "$work/deb/opt/no-papers-needed/bin/no-papers-needed"
done

for rpm in "$packages"/compose/binaries/main/rpm/*.rpm; do
    [ -e "$rpm" ] || continue
    mkdir "$work/rpm"
    rpm2cpio "$rpm" | (cd "$work/rpm" && cpio -idm --quiet)
    check "${rpm##*/}" "$work/rpm/opt/no-papers-needed/bin/no-papers-needed"
done

for appimage in "$packages"/appimage/*.AppImage; do
    [ -e "$appimage" ] || continue
    APPIMAGE_EXTRACT_AND_RUN=1 check "${appimage##*/}" "$appimage"
done

# Installed for this check only, in a directory of its own; the runtime comes from the machine's
# installation that package-flatpak built with.
for bundle in "$packages"/flatpak/*.flatpak; do
    [ -e "$bundle" ] || continue
    app=io.github.jeroenev.NoPapersNeeded
    export FLATPAK_USER_DIR="$work/flatpak"
    flatpak install --user --noninteractive --no-deps --bundle "$bundle"
    location=$(flatpak info --user --show-location "$app")
    # Where flatpak checks the files out, with the times the app sees; the bundled runtime runs on the host.
    check "${bundle##*/}" "$location/files/lib/no-papers-needed/bin/no-papers-needed"
    unset FLATPAK_USER_DIR
done

# Installs the app, so only on a CI runner. The .exe installer wraps this same .msi. A cabinet stores
# local times without their zone, so the install happens in another time zone than the build: a user's
# is rarely the runner's.
for msi in "$packages"/compose/binaries/main/msi/*.msi; do
    [ -e "$msi" ] || continue
    if [ -z "${CI-}" ]; then
        echo "${msi##*/} is only checked in CI, where it can be installed" >&2
        continue
    fi
    tzutil.exe //s "Tokyo Standard Time"
    msiexec.exe //i "$(cygpath -w "$msi")" //qn //norestart
    check "${msi##*/}" "$(cygpath "$PROGRAMFILES")/no-papers-needed/no-papers-needed.exe"
done

if [ "$checked" = 0 ]; then
    echo "::error::No package to check in $packages"
    exit 1
fi
