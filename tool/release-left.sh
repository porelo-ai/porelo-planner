#!/usr/bin/env bash
# Says which files of a version are still to be uploaded, one a line in the order they are uploaded, by the shared rule
# of 'porelo-release artifactory left': a release whose upload broke off is finished by "Re-run failed jobs", a
# published file is never replaced by other bytes, and a version published whole is refused. A snapshot's packages are
# uploaded each time; its executable, which other repositories pin, is held to the rule as a release's.
# usage: release-left.sh [--first] <releases|snapshots> <directory> <version>
# --first refuses a version of which anything is published, for what must run before the first upload. The directory is
# the one packages-complete.sh checked, with the executable named for its version. JF_URL names the channel,
# target/release-classpath the shared build tools; no token is needed.
set -euo pipefail

fail() {
    echo "::error::$*" >&2
    exit 1
}

first=
if [ "${1:-}" = --first ]; then
    first=true
    shift
fi
[ "$#" = 3 ] || fail "usage: release-left.sh [--first] <releases|snapshots> <directory> <version>"
channel=$1
root=$2
version=$3
executable=$root/amd64/porelo-planner-$version-linux-x86_64
debs=("$root"/*/*.deb)
rpms=("$root"/*/*.rpm)
for file in "${debs[@]}" "${rpms[@]}" "$executable"; do
    [ -f "$file" ] || fail "$file is not there"
done
artifactory() { "$JAVA_HOME/bin/java" -cp "$(cat target/release-classpath)" org.fuin.porelo.release.Main artifactory "$@"; }

pairs=()
case $channel in
releases)
    for deb in "${debs[@]}"; do pairs+=("$deb" porelo-dist-deb/pool/main/p/porelo-planner/); done
    for rpm in "${rpms[@]}"; do pairs+=("$rpm" porelo-dist-rpm/releases/); done
    ;;
snapshots) ;;
*) fail "the channel '$channel' is unknown" ;;
esac
pairs+=("$executable" "porelo-files/porelo-planner/$version/")

# A refusal ends the run here with the command's own words and status.
left=$(artifactory left "${pairs[@]}")
if [ "$channel" = snapshots ]; then
    printf '%s\n' "${debs[@]}" "${rpms[@]}"
elif [ "$(wc -l <<<"$left")" = "$((${#pairs[@]} / 2))" ]; then
    # Nothing of it is there yet, so no other package of this version may be either, whatever its file is called.
    artifactory unreleased "${debs[@]}" >&2
elif [ -n "$first" ]; then
    fail "a part of $version is published already. It is finished by \"Re-run failed jobs\" of the run that built it"
fi
printf '%s\n' "$left"
