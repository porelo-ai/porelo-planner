#!/usr/bin/env bash
# Installs the built packages as a person does and starts what they put down: the .deb on this machine, with sudo, and
# the .rpm in a container of a pinned Fedora of the same architecture, without a network. In each the installed planner
# serves the mock board from folders of its own and must answer with the version its package carries.
# usage: check-installed.sh <.deb> <.rpm> <Fedora image that is loaded> (on a GitHub runner alone)
set -euo pipefail

fail() {
    echo "::error::check-installed: $*" >&2
    exit 1
}

# Stops the planner by its own process id, however the check ended, so none is left running and none holds the job.
ended() { # <pid>
    local waited=0
    kill "$1" 2>/dev/null || true
    while kill -0 "$1" 2>/dev/null; do
        [ "$waited" -lt 40 ] || kill -9 "$1" 2>/dev/null || true
        waited=$((waited + 1))
        sleep 0.5
    done
    wait "$1" 2>/dev/null || true
}

# Starts the installed planner as the account that calls this, asks its health over its socket and stops it.
ask() { # <the version it must answer>
    local want=$1 executable=/usr/libexec/porelo/planner root socket pid answer='' got tries=0
    [ -x "$executable" ] || fail "the package put no executable at $executable"
    root=$(mktemp -d)
    mkdir -m 700 "$root/run" "$root/state" "$root/cache"
    socket=$root/run/porelo-planner/planner.sock
    env -i PATH=/usr/bin:/bin HOME="$root" XDG_RUNTIME_DIR="$root/run" XDG_STATE_HOME="$root/state" \
        XDG_CACHE_HOME="$root/cache" "$executable" --mock >"$root/log" 2>&1 &
    pid=$!
    # shellcheck disable=SC2064 # the values of now
    trap "ended $pid; rm -rf '$root'" EXIT
    while [ "$tries" -lt 60 ]; do
        kill -0 "$pid" 2>/dev/null || break
        if answer=$(curl -sSf --max-time 5 --unix-socket "$socket" http://localhost/health 2>"$root/asked"); then
            break
        fi
        tries=$((tries + 1))
        sleep 0.5
    done
    got=$(grep -o '"version":"[^"]*"' <<<"$answer" | head -n 1 | cut -d'"' -f4) || got=
    if [ "$got" != "$want" ]; then
        cat "$root/log" "$root/asked" >&2
        fail "the installed planner answered '$answer', not the version $want; the lines above are its own and curl's"
    fi
    echo "  OK    $(. /etc/os-release && echo "$PRETTY_NAME") on $(uname -m): the installed planner answers $got"
}

# In the container: as root for the installation, as an account of its own for the planner.
if [ "${1:-}" = --in-container ]; then
    rpm -i /package.rpm
    rpm -V porelo-planner
    useradd --create-home person
    exec chroot --userspec=person / bash /check-installed.sh --ask "$2"
fi
if [ "${1:-}" = --ask ]; then
    ask "$2"
    exit 0
fi

# It would replace the planner of whoever calls it.
[ "${GITHUB_ACTIONS:-}" = true ] || fail "this installs packages on the machine it runs on, a runner's alone"
[ "$#" = 3 ] || fail "usage: check-installed.sh <.deb> <.rpm> <Fedora image that is loaded>"
deb=$(realpath -e "$1")
rpm=$(realpath -e "$2")
image=$3
version=$(dpkg-deb -f "$deb" Version)
[ -n "$version" ] || fail "$deb names no version"

sudo dpkg -i "$deb"
# dpkg -V ends with 0 even where a file differs, and names it.
differs=$(sudo dpkg -V porelo-planner)
! grep -F /usr/libexec/porelo/planner <<<"$differs" || fail "the installed executable is not the package's"
(ask "$version")

if command -v podman >/dev/null; then runtime=podman; else runtime=docker; fi
"$runtime" run --rm --network none --pull never \
    -v "$rpm:/package.rpm:ro" -v "$(realpath -e "${BASH_SOURCE[0]}"):/check-installed.sh:ro" \
    "$image" bash /check-installed.sh --in-container "$version"
