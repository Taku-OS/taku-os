#!/system/bin/sh
# Export one verified local artifact. No upload, shell copy to shared storage or implicit resend.
set -eu
umask 077
export LC_ALL=C
export PATH=/system/bin
work=/data/local/agentos/work
api=content://org.agentos.assistant.claw
fail(){ echo "$1" >&2; exit 1; }
[ "$#" = 1 ] || fail 'USAGE export.sh WORKSPACE'
ws=$1
case "$ws" in "$work"/claw.????????) ;; *) fail BAD_WORKSPACE;; esac
case "${ws##*/}" in *[!a-zA-Z0-9.]* ) fail BAD_WORKSPACE;;esac
[ "${ws%/*}" = "$work" ] && [ -d "$ws" ] && [ "$(realpath "$ws")" = "$ws" ] || fail BAD_WORKSPACE
lib=$(dirname "$(realpath "$0")")
. "$lib/runtime.sh"
claw_runtime ClawJobs verify "$ws" || fail ACCOUNT_CHANGED
html="$ws/game.html"
receipt="$ws/artifact.sha256"
for f in "$html" "$receipt";do [ -f "$f" ] && [ ! -L "$f" ] || fail MISSING_ARTIFACT;done
[ "$(wc -c <"$receipt")" -eq 65 ] || fail MISSING_ARTIFACT
sum=$(sha256sum <"$html");sum=${sum%% *}
[ "${#sum}" = 64 ] && [ "$(cat "$receipt")" = "$sum" ] || fail OUTPUT_CHANGED
size=$(wc -c <"$html" | tr -d '[:space:]')
ref="$ws/export.id"
if [ ! -e "$ref" ] && [ ! -L "$ref" ];then
 id=$(od -An -v -tx1 -N8 /dev/urandom |tr -d '[:space:]')
 case "$id" in *[!a-f0-9]*) fail INVALID_EXPORT_ID;;esac
 [ "${#id}" = 16 ] || fail INVALID_EXPORT_ID
 (set -C; printf '%s\n' "$id" > "$ref") || fail ALREADY_EXPORTING
 if ! reply=$(content call --user 0 --uri "$api" --method export --arg "$id" --extra "folder:s:${ws##*/}" --extra "sha256:s:$sum" 2>&1);then
  fail EXPORT_CALL_FAILED
 fi
 case "$reply" in *Exception*|*"Error while accessing"*|*"Permission denied"*) fail EXPORT_CALL_FAILED;;esac
else
 [ -f "$ref" ] && [ ! -L "$ref" ] && [ "$(wc -c <"$ref")" -eq 17 ] || fail INVALID_EXPORT_ID
 id=$(cat "$ref")
fi
case "$id" in *[!a-f0-9]*) fail INVALID_EXPORT_ID;;esac
[ "${#id}" = 16 ] || fail INVALID_EXPORT_ID
n=0
while [ "$n" -lt 90 ];do
 row=$(content query --user 0 --uri "$api/status/$id" 2>&1) || fail EXPORT_QUERY_FAILED
 case "$row" in
  "Row: 0 state=ready, "*)
   name="Taku-Claw-$id.html"
   media=$(printf '%s\n' "$row" |sed -n 's/^Row: 0 state=ready, name=[^,]*, media_id=\([1-9][0-9]*\), sha256=.*/\1/p')
   [ -n "$media" ] && [ "${#media}" -le 19 ] && [ "$row" = "Row: 0 state=ready, name=$name, media_id=$media, sha256=$sum, bytes=$size" ] || fail EXPORT_MISMATCH
   printf '{"state":"ready","name":"%s","media_uri":"content://media/external/file/%s","sha256":"%s","bytes":%s,"published":false}\n' "$name" "$media" "$sum" "$size"
   exit 0;;
  "Row: 0 state=failed, "*)
   reason=$(printf '%s\n' "$row"|sed -n 's/.* name=\([A-Z_]*\),.*/\1/p')
   case "$reason" in SIZE_LIMIT|TIMEOUT|SAVE_FAILED|INVALID_HTML) fail "$reason";;*) fail EXPORT_FAILED;;esac;;
  "Row: 0 state=pending,"*|"No result found."|"No result found"|"") ;;
  *) fail EXPORT_QUERY_FAILED;;
 esac
 n=$((n+1))
 sleep 1
done
fail EXPORT_STATUS_TIMEOUT
