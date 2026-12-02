# shellcheck shell=bash
# Reads an index Artifactory keeps, for the steps that publish. Sourced, not run.

. "${BASH_SOURCE[0]%/*}/../actions/porelo-fetch/pinned.sh" || return 1

# index_read URL FILE: the index into FILE by the rule of pinned_retry; an index that does not exist (404) leaves FILE
# empty, and every other answer fails once the rule gives up, so an outage never reads as "not listed". A statement of
# its own, never a condition: pinned_retry asks for that of a function.
index_read() {
    pinned_retry --attempt "${INDEX_ATTEMPT:-120}" "$1" index_attempt "$1" "$2"
}

index_attempt() {
    local code
    code=$(curl -sSL --proto '=https' --proto-redir '=https' --connect-timeout 30 --speed-limit 1024 --speed-time 60 \
        -o "$2" -w '%{http_code}' "$1") || return $?
    case $code in
        200) ;;
        404) : > "$2" ;;
        *)
            echo "::warning::$1 answered HTTP $code" >&2
            return 1
            ;;
    esac
}
