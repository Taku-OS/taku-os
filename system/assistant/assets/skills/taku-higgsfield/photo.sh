#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
set -euo pipefail

die() {
    printf '%s\n' "$1" >&2
    exit 1
}

mode=${1:-}
android_user=${2:-}
photo_id=${3:-}
expected_size=${4:-}
mime=${5:-}
[[ $android_user =~ ^[0-9]{1,10}$ && $photo_id =~ ^[0-9]{1,19}$ ]] || die PHOTO_INVALID_ID
[[ $expected_size =~ ^[1-9][0-9]{0,7}$ ]] && (( expected_size <= 67108864 )) || die PHOTO_INVALID_SIZE

headers=()
case "$mode" in
    preview) ;;
    upload)
        [[ $mime =~ ^image/[a-zA-Z0-9.+-]+$ ]] || die PHOTO_INVALID_MIME_TYPE
        IFS= read -r -t 10 upload_url || die HIGGSFIELD_UPLOAD_URL_MISSING
        # Exact HTTPS authorities, including the production S3 input bucket
        # from Higgsfield's CLI repository (higgsfield-ai/cli#65).
        case "$upload_url" in
            https://upload.higgsfield.ai/*|https://fast-and-furious-input-prod-20250325165756276100000002.s3.amazonaws.com/*) ;;
            *) die HIGGSFIELD_UPLOAD_HOST_UNRECOGNIZED ;;
        esac
        [[ $upload_url != *[[:space:][:cntrl:]\"\\]* ]] || die HIGGSFIELD_UPLOAD_URL_INVALID
        headers=(--header "Content-Type: $mime")
        if IFS= read -r -t 1 tagging && [[ -n $tagging ]]; then
            [[ $tagging != *[[:cntrl:]]* ]] || die HIGGSFIELD_UPLOAD_HEADER_INVALID
            headers+=(--header "x-amz-tagging: $tagging")
        fi
        ;;
    *) die PHOTO_INVALID_MODE ;;
esac

umask 077
staged=$(mktemp "${TMPDIR:-/data/local/agentos/tmp}/higgsfield-photo.XXXXXXXX")
trap 'rm -f -- "$staged"' EXIT
trap 'exit 1' HUP INT TERM
exec 3<>"$staged"
rm -- "$staged"
trap - EXIT

# Same-UID consumers can read the descriptor for the life of this command.
# There is no named file containing photo bytes, even after an abrupt stop.
photo="/proc/$$/fd/3"
content read --user "$android_user" --uri "content://org.agentos.assistant.photos/images/$photo_id" >&3
[[ $(stat -Lc %s -- "$photo") == "$expected_size" ]] || die PHOTO_READ_SIZE_MISMATCH

if [[ $mode == preview ]]; then
    printf '%s\n' "$photo"
    IFS= read -r -t 90 _ || true
else
    # Send the URL via curl config stdin so the signed query stays out of argv.
    http_code=$(printf 'url = "%s"\n' "$upload_url" |
        curl -q --config - --globoff --proto '=https' --proto-redir '=https' --max-redirs 0 \
            --silent --fail --connect-timeout 15 --max-time 120 --output /dev/null \
            --write-out '%{http_code}' --request PUT "${headers[@]}" --data-binary "@$photo") ||
        die HIGGSFIELD_UPLOAD_FAILED
    [[ $http_code == 200 ]] || die HIGGSFIELD_UPLOAD_UNEXPECTED_STATUS
    printf 'HTTP %s\n' "$http_code"
fi
