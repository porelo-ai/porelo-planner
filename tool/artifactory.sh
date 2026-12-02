# shellcheck shell=bash
# shellcheck disable=SC2154 # base and JF_ACCESS_TOKEN are the caller's.
# What the publishing steps of the Build and the Windows workflow share, sourced by each: asking whether a file is
# published, uploading one, and reading back the digest of what is stored, which runs jq and needs no token.
# Curl alone runs beside the token, no downloaded tool; the token reaches curl as config on standard input, so
# neither a file nor a command line holds it. The caller sets 'base', the Artifactory address ending in /artifactory,
# and JF_ACCESS_TOKEN before it calls put, or JF_CLEANUP_TOKEN before it calls listed_once or deleted_once.

# Every call is tried again by the shared rule for pinned downloads, on no answer or a 408, 429 or 5xx alone; any other
# status is an answer and ends the asking. 'pinned_retry' stands as a statement of its own, never in a condition, where
# the rule does not hold; the callers run under 'set -e', so its failure ends the step.
. .github/actions/porelo-fetch/pinned.sh

# Prints the status, or fails when asking again may help.
artifactory_answered() { # <what> <status>
    case "$2" in
    408 | 429 | 5?? | 000)
        echo "Artifactory answered $2 to $1" >&2
        return 1
        ;;
    esac
    printf '%s' "$2"
}

# A published release is never replaced, as on Central: each file is asked for where it would be stored, so one
# uploaded by a run that failed before its index was written counts too. Anything but a 404 stops the release, since
# whether it is published is then unknown. Anonymous, so the redirect Artifactory answers a stored file with may be
# followed.
absent_once() { # <url>
    local status
    status="$(curl -sSL -o /dev/null -w '%{http_code}' --proto =https --proto-redir =https --connect-timeout 30 "$1")" ||
        return 1
    artifactory_answered "asking for $1" "$status"
}

absent() { # <path under base>
    local status
    status="$(pinned_retry --attempt 60 "asking for $1" absent_once "$base/$1")"
    case "$status" in
    404) ;;
    200)
        echo "::error::$1 is published already"
        exit 1
        ;;
    *)
        echo "::error::asking for $1 answered $status, so whether it is published is unknown"
        exit 1
        ;;
    esac
}

# Assigned first, so a checksum that cannot be computed stops here instead of sending an empty header, which curl drops;
# Artifactory checks the bytes against both. Only a 2xx is an upload, and a redirect is not followed, so the token stays
# with this host. No -f: a refusal such as 401 is reported with its status at once. An upload whose answer was lost is
# sent again: the same bytes to the same path.
put_once() { # <file> <url> <sha1> <sha256>
    local status
    status="$(printf 'header = "Authorization: Bearer %s"\n' "$JF_ACCESS_TOKEN" |
        curl -sS --proto =https --connect-timeout 30 -K - -o /dev/null -w '%{http_code}' -T "$1" \
            -H "X-Checksum-Sha1: $3" -H "X-Checksum-Sha256: $4" "$2")" || return 1
    artifactory_answered "the upload of $2" "$status"
}

put() { # <file> <directory under base, ending in /> [<matrix parameters>]
    local sha1 sha256 status
    sha1="$(sha1sum "$1" | cut -d' ' -f1)"
    sha256="$(sha256sum "$1" | cut -d' ' -f1)"
    echo "  put   $2$(basename "$1")"
    status="$(pinned_retry --attempt 120 "the upload of $(basename "$1")" \
        put_once "$1" "$base/$2$(basename "$1")${3:+;$3}" "$sha1" "$sha256")"
    case "$status" in
    2??) ;;
    *)
        echo "::error::Artifactory answered $status to the upload of $(basename "$1"), not a 2xx"
        exit 1
        ;;
    esac
}

# The digest of what is stored and that it is served, not the bytes served: Artifactory's own SHA-256 of the file from
# its storage API and a HEAD of the file's download address, so no body moves. Anonymous, as a reader without a token
# asks; a redirect is followed for the same reason as in 'absent'. Nothing is printed unless both answered. Called in a
# command substitution, it returns 1 instead of leaving, so the caller may try again.
stored_sha256() { # <path under base>
    local answer status sha256
    answer="$(curl -sSfL --proto =https --proto-redir =https --max-time 60 "$base/api/storage/$1")" || return 1
    sha256="$(printf '%s' "$answer" | jq -er '.checksums.sha256 | select(test("^[0-9a-f]{64}$"))')" || {
        echo "the storage answer for $1 has no sha256" >&2
        return 1
    }
    status="$(curl -sSIL -o /dev/null -w '%{http_code}' --proto =https --proto-redir =https --max-time 60 \
        "$base/$1")" || return 1
    [ "$status" = 200 ] || {
        echo "the HEAD of $1 answered $status, not 200" >&2
        return 1
    }
    printf '%s\n' "$sha256"
}

# The clean-up's calls, with its own token.
listed_once() { # <url> <file>
    local status
    status="$(printf 'header = "Authorization: Bearer %s"\n' "$JF_CLEANUP_TOKEN" |
        curl -sS --proto =https --connect-timeout 30 -K - -o "$2" -w '%{http_code}' "$1")" || return 1
    artifactory_answered "the listing" "$status"
}

deleted_once() { # <url>
    local status
    status="$(printf 'header = "Authorization: Bearer %s"\n' "$JF_CLEANUP_TOKEN" |
        curl -sS --proto =https --connect-timeout 30 -K - -o /dev/null -w '%{http_code}' \
            -X DELETE "$1")" || return 1
    artifactory_answered "deleting $1" "$status"
}

# An index read once, without a token; the caller tries again in a loop of its own.
index_read() { # <seconds> <url> [<file>]
    curl -sSfL --proto =https --proto-redir =https --max-time "$1" -o "${3:--}" "$2"
}
