#!/usr/bin/env bash
# Refuses to publish anything but one .deb and one .rpm of each architecture named, all at the version given, so a
# channel never holds one architecture of a version without the other.
# usage: packages-complete.sh <directory> <version> <architecture>... (as Debian names them; the directory holds a
# folder of each)
set -euo pipefail
shopt -s nullglob dotglob

fail() {
    echo "::error::$*; nothing is published" >&2
    exit 1
}

[ "$#" -ge 3 ] || fail "usage: packages-complete.sh <directory> <version> <architecture>..."
root=$1
version=$2
shift 2
[[ $version =~ ^[0-9]+\.[0-9]+\.[0-9]+(~snapshot\.[0-9]+)?$ ]] ||
    fail "the version '$version' is not x.y.z or x.y.z~snapshot.N"
for found in "$root"/*; do
    case " $* " in *" ${found##*/} "*) ;; *) fail "$found was not expected" ;; esac
done
for arch in "$@"; do
    case "$arch" in
    amd64) rpm_arch=x86_64 ;;
    arm64) rpm_arch=aarch64 ;;
    *) fail "the architecture '$arch' is unknown" ;;
    esac
    deb=porelo-planner_${version}_$arch.deb
    rpm=porelo-planner-$version-1.$rpm_arch.rpm
    for found in "$root/$arch"/*.deb "$root/$arch"/*.rpm; do
        case "${found##*/}" in "$deb" | "$rpm") ;; *) fail "$found was not expected, only $deb and $rpm" ;; esac
    done
    [ -f "$root/$arch/$deb" ] || fail "$root/$arch holds no $deb"
    [ -f "$root/$arch/$rpm" ] || fail "$root/$arch holds no $rpm"
    got=$(dpkg-deb -f "$root/$arch/$deb" Package)/$(dpkg-deb -f "$root/$arch/$deb" Architecture)
    got=$got/$(dpkg-deb -f "$root/$arch/$deb" Version)
    [ "$got" = "porelo-planner/$arch/$version" ] || fail "$deb is $got, not porelo-planner/$arch/$version"
    echo "  OK    $deb and $rpm"
done
