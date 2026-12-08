#!/usr/bin/env bash
# Seeds the projects of an operator walk of the planner: walk-shared, walk-host and walk-local, each a local Git
# repository holding the planner's settings for the local directory tracker (project.yml, planner.yml and
# stories/work.yml, whose rules give the build, its reading and its rework to the stub agent) and, beside it, the
# items directory with one story of three issues in Backlog, in the form the planner's local store reads. The
# author's order has two lines: the stub sleeps, then pushes, so that its work lands and the readers follow.
#
# It is used before a walk, on the host and on the laptop, to make the projects' content. Placing a project where the
# planner reaches it (publishing walk-shared through the organization, serving a repository the planner clones) is
# not part of it, and neither is the planner's choice of the items directory: the planner keeps a local project's
# items outside the repository, by default in $XDG_DATA_HOME/porelo-planner/items/<project>/, so the items directory
# made here is copied there (as the account alone) or chosen as the project's items directory.
#
# It needs no network, no token and no GitHub, and writes nothing outside the target folder. It refuses to overwrite:
# when a project's folder or items directory exists, or the items folder is a link, it stops non-zero, naming it,
# before making anything. A project is made in a folder of its own beside the target's content and moved into place
# at its end, so a seed that fails leaves no half project; it removes what it made of the failed project.
#
#   walk-seed.sh [--central-base <https address>] <target folder> [walk-shared|walk-host|walk-local]...
#
# The target holds <name>/ (the repository, one commit on main) and items/<name>/ (the items) for each project made.
# The central address project.yml names is <central base>/<name>.git, its default https://walk.invalid/walk; the
# planner takes the project's name from it, so a repository served elsewhere is given its address when it is given.
set -euo pipefail

unset DISPLAY WAYLAND_DISPLAY SSH_AUTH_SOCK
export SSH_ASKPASS_REQUIRE=never GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_NOSYSTEM=1 GIT_TERMINAL_PROMPT=0

ALL=(walk-shared walk-host walk-local)
usage="usage: walk-seed.sh [--central-base <https address>] <target folder> [walk-shared|walk-host|walk-local]..."

die() {
    echo "walk-seed: $*" >&2
    exit 1
}

central_base=https://walk.invalid/walk
while [[ $# -gt 0 ]]; do
    case $1 in
    --central-base)
        [[ $# -ge 2 ]] || {
            echo "$usage" >&2
            exit 64
        }
        central_base=${2%/}
        shift 2
        ;;
    -h | --help)
        echo "$usage"
        exit 0
        ;;
    -*)
        echo "$usage" >&2
        exit 64
        ;;
    *) break ;;
    esac
done
[[ $# -ge 1 ]] || {
    echo "$usage" >&2
    exit 64
}
target=$1
shift
[[ -n $target ]] || {
    echo "$usage" >&2
    exit 64
}
[[ $central_base =~ ^https://[A-Za-z0-9][A-Za-z0-9.-]*(:[0-9]{1,5})?(/[A-Za-z0-9_~][A-Za-z0-9._~-]*)*$ ]] ||
    die "the central base is no https address of plain characters"

names=("$@")
[[ ${#names[@]} -gt 0 ]] || names=("${ALL[@]}")
for name in "${names[@]}"; do
    known=
    for each in "${ALL[@]}"; do
        [[ $name == "$each" ]] && known=1
    done
    [[ -n $known ]] || die "'$name' is none of: ${ALL[*]}"
done
for ((first = 0; first < ${#names[@]}; first++)); do
    for ((second = first + 1; second < ${#names[@]}; second++)); do
        [[ ${names[first]} != "${names[second]}" ]] || die "'${names[first]}' is given twice"
    done
done

# Everything is checked before anything is made: one existing project refuses the whole call.
# The items folder is where the items files are written, so a link there would lead them elsewhere.
if [[ -L $target/items || (-e $target/items && ! -d $target/items) ]]; then
    die "$target/items is a link or no folder; it is never written through"
fi
for name in "${names[@]}"; do
    for path in "$target/$name" "$target/items/$name" "$target/.walk-seed.$name.tmp"; do
        if [[ -e $path || -L $path ]]; then
            die "$path exists; it is never overwritten"
        fi
    done
done

# What is made is the account's alone, as the planner requires of an items directory.
umask 077

work_yml='roles:
  author: {end: push, workspace: own, rights: [push, reply]}
  reader: {end: findings, workspace: readOnly, readLanded: true, rights: [report]}
work:
  Implementing:
    from: [Backlog, Rework]
    done: Review
    then: Reading
    per: repository
    modes: [UNATTENDED, AGENT]
    order: |-
      stub sleeps 300
      stub pushes
    models: {stub: stub-large}
    role: author
  Reading:
    from: [Implementing, Reworking, Review]
    done: Review
    blocked: Reworking
    per: repository
    modes: [UNATTENDED]
    order: "stub sleeps 300"
    models: {stub: stub-large}
    role: reader
  Reworking:
    from: [Reading]
    done: Review
    then: Reading
    per: repository
    modes: [UNATTENDED, AGENT]
    order: |-
      stub sleeps 300
      stub pushes
    models: {stub: stub-large}
    role: author
'

item() { # NAME NUMBER KIND TITLE HEAD-EXTRA BODY
    local name=$1 number=$2 kind=$3 title=$4 extra=$5 body=$6 items=$stage/items
    printf '```json\n{\n  "format": "local-item-1",\n  "kind": "%s",\n  "title": "%s",\n  "repository": "%s",\n  "number": %s,\n%s\n}\n```\n\n%s\n' \
        "$kind" "$title" "$name" "$number" "$extra" "$body" >"$items/$name-$number.md"
}

seed() { # NAME
    local name=$1
    stage=$target/.walk-seed.$name.tmp
    local repo=$stage/repo items=$stage/items
    mkdir -p "$repo" "$items"
    # Porelo requires the security class and the image; the stub agent writes its own tool into any base image.
    printf 'project:\n    name: "%s"\n    security_class: "guarded"\n    central: "%s/%s.git"\nimage:\n    from: "ubuntu:24.04"\nrepositories: {}\n' \
        "$name" "$central_base" "$name" >"$repo/project.yml"
    printf 'tracker:\n    kind: local\n' >"$repo/planner.yml"
    mkdir -p "$repo/stories"
    printf '%s' "$work_yml" >"$repo/stories/work.yml"
    printf '# %s\n\nThe operator walk'"'"'s project, seeded with the local directory tracker.\n' "$name" >"$repo/README.md"
    git -C "$repo" init -q -b main
    git -C "$repo" add -A
    git -C "$repo" -c commit.gpgsign=false -c user.name=walk-seed -c user.email=walk-seed@localhost \
        commit -q -m "Seed the walk project"
    item "$name" 1 story "Walk through the planner" \
        "  \"parent\": null,
  \"issues\": [\"$name#2\", \"$name#3\", \"$name#4\"],
  \"blockedBy\": [],
  \"Priority\": \"High\"" \
        "The story the operator walks: three issues the stub agent takes in one task that sleeps five minutes."
    item "$name" 2 issue "First walk issue" \
        "  \"parent\": \"$name#1\",
  \"issues\": [],
  \"blockedBy\": [],
  \"Status\": \"Backlog\",
  \"Size\": \"S\",
  \"Priority\": \"Medium\",
  \"Worker\": \"Agent\",
  \"Rank\": 1" \
        "**What must be true.** The first issue is built by the stub agent."
    item "$name" 3 issue "Second walk issue" \
        "  \"parent\": \"$name#1\",
  \"issues\": [],
  \"blockedBy\": [],
  \"Status\": \"Backlog\",
  \"Size\": \"S\",
  \"Priority\": \"Medium\",
  \"Worker\": \"Agent\",
  \"Rank\": 2" \
        "**What must be true.** The second issue is built by the stub agent."
    item "$name" 4 issue "Third walk issue" \
        "  \"parent\": \"$name#1\",
  \"issues\": [],
  \"blockedBy\": [],
  \"Status\": \"Backlog\",
  \"Size\": \"S\",
  \"Priority\": \"Medium\",
  \"Worker\": \"Agent\",
  \"Rank\": 3" \
        "**What must be true.** The third issue is built by the stub agent."
    mkdir -p "$target/items"
    mv "$repo" "$target/$name"
    mv "$items" "$target/items/$name"
    rmdir "$stage"
    echo "seeded $name: repository $target/$name, items $target/items/$name"
}

# A seed that fails removes the folder it was making; what an earlier project of the call finished stays, whole.
stage=
cleanup() {
    if [[ -n $stage && -d $stage ]]; then
        rm -rf -- "$stage"
        echo "walk-seed: failed; removed $stage" >&2
    fi
}
trap cleanup EXIT

for name in "${names[@]}"; do
    seed "$name"
    stage=
done
