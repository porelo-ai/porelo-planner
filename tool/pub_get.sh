#!/usr/bin/env bash
# The packages the named modules' lock files name. From the pub cache alone where it holds them all: `pub get` asks
# pub.dev for security advisories even then, and ends red while it does not answer. Online otherwise, by the one rule
# for pinned downloads.
#   pub_get.sh <module>...
set -euo pipefail
cd -- "$(dirname -- "$0")/.."
[ $# -gt 0 ] || {
    echo "usage: pub_get.sh <module>..." >&2
    exit 64
}
# shellcheck source=../.github/actions/porelo-fetch/pinned.sh
. .github/actions/porelo-fetch/pinned.sh

for module in "$@"; do
    if flutter pub get --directory "$module" --offline --enforce-lockfile >/dev/null 2>&1; then
        echo "$module: from the pub cache"
        continue
    fi
    pinned_retry --attempt 300 "pub get in $module" flutter pub get --directory "$module" --enforce-lockfile
done
