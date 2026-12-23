#!/system/bin/sh
# One model in, one newly created copy out. Only in the agent's private workspace.
set -eu
umask 077
export PATH=/system/bin
export LC_ALL=C
fail(){ printf '%s\n' "$1" >&2;exit 1; }
lib=$(dirname "$(realpath "$0")")
. "$lib/runtime.sh"
run_filter(){ claw_runtime ClawCompact "$@"; }
if [ "$#" -eq 1 ] && [ "$1" = --probe ];then
 result=$(run_filter --probe) || fail COMPACT_UNAVAILABLE
 [ "$result" = CLAW_COMPACT_OK ] || fail UNEXPECTED_FILTER_OUTPUT
 echo "$result"
 exit 0
fi
[ "$#" -eq 2 ] || fail 'Usage: sh compact.sh --probe | INPUT.glb NEW.glb'
work=/data/local/agentos/work
case "$1" in "$work"/*) ;; *) fail PRIVATE_INPUT_REQUIRED;; esac
case "$2" in "$work"/*.glb) ;; *) fail PRIVATE_OUTPUT_REQUIRED;; esac
[ -f "$1" ] && [ ! -L "$1" ] && [ "$(realpath "$1")" = "$1" ] || fail BAD_INPUT
size=$(wc -c <"$1")
[ "$size" -ge 32 ] && [ "$size" -le 50331648 ] || fail BAD_SIZE
dir=$(dirname "$2")
[ -d "$dir" ] && [ "$(realpath "$dir")" = "$dir" ] || fail BAD_DESTINATION
[ ! -e "$2" ] && [ ! -L "$2" ] || fail OUTPUT_EXISTS
temp=$(mktemp "$dir/.compact.XXXXXXXX") || fail TEMPORARY_FILE_REQUIRED
trap 'rm -f "$temp"' EXIT
trap 'exit 1' HUP INT TERM
run_filter <"$1" >"$temp" || fail COMPACT_FAILED
[ "$(xxd -p -l 8 "$temp")" = 676c544602000000 ] || fail BAD_GLB
[ "$(wc -c <"$temp")" -le 15728640 ] && [ "$(od -An -t u4 -j 8 -N 4 "$temp")" -eq "$(wc -c <"$temp")" ] || fail BAD_LENGTH
mv -n "$temp" "$2"
[ ! -e "$temp" ] || fail OUTPUT_EXISTS
