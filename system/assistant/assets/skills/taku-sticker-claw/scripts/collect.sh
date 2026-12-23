#!/system/bin/sh
# Only invokes the user-authorized provider. Never uploads or starts a paid request.
set -eu
umask 077
export LC_ALL=C
export PATH=/system/bin
work=/data/local/agentos/work
api=content://org.agentos.assistant.stickers
fail() { echo "$1" >&2; exit 1; }
[ "$#" = 3 ] || fail 'USAGE collect.sh stickers|images FROM_MS BEFORE_MS | latest LIMIT'
case "$1" in stickers|images) ;; *) fail INVALID_KIND;; esac
if [ "$2" = latest ];then
 case "$3" in [1-9]|[12][0-9]|3[012]) ;; *) fail INVALID_LATEST_COUNT;; esac
 source="$api/media?kind=$1&latest=$3"
else
for t in "$2" "$3"; do
 case "$t" in ''|*[!0-9]*|0*) fail BAD_TIME;; esac
 [ "${#t}" -eq 13 ] || fail BAD_TIME
done
awk -v begin="$2" -v end="$3" 'BEGIN {exit !(end>begin && end-begin<=3600000)}' || fail ONE_HOUR_MAX
 source="$api/media?kind=$1&from=$2&before=$3"
fi
[ -d "$work" ] && [ "$(realpath "$work")" = "$work" ] || fail WORKSPACE_REQUIRED
dir=$(mktemp -d "$work/wa.XXXXXXXX") || fail NO_WORKDIR
cleanup() {
 rm -f "$dir"/candidate-*.png "$dir/.rows" "$dir/.warnings" "$dir/.index" "$dir/.tmp" "$dir/candidates.tsv"
 rmdir "$dir" 2>/dev/null || true
}
trap cleanup EXIT
trap 'exit 1' HUP INT TERM
status=0
content query --user 0 --uri "$source" >"$dir/.rows" 2>"$dir/.warnings" || status=$?
if grep -q 'STICKER_GRANT_REQUIRED' "$dir/.rows" "$dir/.warnings"; then fail USER_FOLDER_GRANT_REQUIRED; fi
if grep -Eq 'STICKER_(APP|TARGET|HELPER|COMPANION|CONVERTER)_[A-Z_]+' "$dir/.rows" "$dir/.warnings"; then fail STICKER_APP_UNAVAILABLE; fi
if grep -q 'NARROW_TIME_RANGE' "$dir/.rows" "$dir/.warnings"; then fail NARROW_TIME_RANGE; fi
if grep -Eq 'DeadObjectException|FAILED BINDER TRANSACTION' "$dir/.rows" "$dir/.warnings";then fail PROVIDER_TRANSACTION_FAILED;fi
if grep -Eq 'SecurityException|Permission denied' "$dir/.rows" "$dir/.warnings"; then fail PROVIDER_CALL_DENIED;fi
[ "$status" -eq 0 ] || fail QUERY_FAILED
if grep -Eq 'Exception|Error while accessing provider|Permission denied' "$dir/.warnings";then fail PROVIDER_UNAVAILABLE;fi
sed '/^[[:space:]]*$/d' "$dir/.rows" > "$dir/.tmp"
mv "$dir/.tmp" "$dir/.rows"
if [ "$(wc -l <"$dir/.rows")" -eq 1 ] && grep -Eq '^No result found[.]?[[:space:]]*$' "$dir/.rows";then fail NO_MATCH;fi
sed -n 's/^Row: [0-9]* handle=\([0-9a-f-]*\), modified_ms=\([0-9]*\), source_bytes=\([0-9]*\), source_sha256=\([0-9a-f]*\), extension=\([a-z]*\)$/\1 \2 \3 \4 \5/p' "$dir/.rows" >"$dir/.index"
[ -s "$dir/.index" ] && [ "$(wc -l <"$dir/.index")" -eq "$(wc -l <"$dir/.rows")" ] || fail PROVIDER_UNAVAILABLE
n=0
while read -r id modified size sha ext; do
 [ "${#id}" -eq 36 ] && [ "${#sha}" -eq 64 ] && [ "${#modified}" -eq 13 ] || fail INVALID_METADATA
 n=$((n+1));[ "$n" -le 32 ] || fail NARROW_TIME_RANGE
 same=''
 if [ -s "$dir/candidates.tsv" ];then same=$(awk -v s="$sha" '$3==s{print $1;exit}' "$dir/candidates.tsv");fi
 if [ -n "$same" ];then
  cp "$dir/candidate-$same.png" "$dir/.tmp"
 else
  status=0
  content read --user 0 --uri "$api/png/$id" >"$dir/.tmp" 2>"$dir/.warnings" || status=$?
  if grep -q 'STICKER_GRANT_REQUIRED' "$dir/.warnings";then fail USER_FOLDER_GRANT_REQUIRED;fi
  if grep -q 'HANDLE_EXPIRED' "$dir/.warnings";then fail HANDLE_EXPIRED;fi
  if grep -Eq 'Exception|Error while accessing provider|Permission denied' "$dir/.warnings";then fail DECODE_FAILED;fi
  [ "$status" -eq 0 ] || fail DECODE_FAILED
 fi
 [ "$(head -c 8 "$dir/.tmp" |od -An -v -tx1 |tr -d '[:space:]')" = 89504e470d0a1a0a ] || fail NOT_PNG
 [ "$(tail -c 8 "$dir/.tmp" |od -An -v -tx1 |tr -d '[:space:]')" = 49454e44ae426082 ] || fail TRUNCATED_PNG
 mv "$dir/.tmp" "$dir/candidate-$n.png"
 sum=$(sha256sum <"$dir/candidate-$n.png");sum=${sum%% *}
 printf '%s\t%s\t%s\t%s\t%s\t%s\n' "$n" "$modified" "$sha" "$sum" "$ext" "$size" >>"$dir/candidates.tsv"
done <"$dir/.index"
rm -f "$dir/.rows" "$dir/.warnings" "$dir/.index"
trap - EXIT
printf '{"folder":"%s","candidates":%d,"verified_chat":false}\n' "$dir" "$n"
