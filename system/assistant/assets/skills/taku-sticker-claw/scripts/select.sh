#!/system/bin/sh
# Pass a matched candidate once per distinct observed CHAT MESSAGE, newest first.
set -eu
umask 077
export LC_ALL=C
export PATH=/system/bin
work=/data/local/agentos/work
fail(){ echo "$1" >&2;exit 1; }
game=0
if [ "${1:-}" = --game ]; then game=1;shift;fi
[ "$#" -ge 2 ] && [ "$#" -le 33 ] || fail 'USAGE select.sh FOLDER NEWEST_INDEX [OLDER_INDEX ...]'
d="$1";shift
multi=0
if [ "$d" = --files ]; then multi=1; else
case "$d" in "$work"/wa.????????) ;; *) fail BAD_FOLDER;;esac
[ "${d%/*}" = "$work" ] || fail BAD_FOLDER
[ "$(realpath "$d")" = "$d" ] && [ -f "$d/candidates.tsv" ] && [ ! -L "$d/candidates.tsv" ] || fail BAD_FOLDER
case "${d##*/}" in *[!a-zA-Z0-9.]* ) fail BAD_FOLDER;;esac
fi
[ -d "$work" ] && [ "$(realpath "$work")" = "$work" ] || fail WORKSPACE_REQUIRED
tmp=$(mktemp -d "$work/pick.XXXXXXXX")
cleanup(){ rm -f "$tmp"/seen "$tmp"/ordered; rmdir "$tmp" 2>/dev/null || true; }
trap cleanup EXIT
for n in "$@";do
 if [ "$multi" = 1 ]; then
  case "$n" in "$work"/wa.????????/candidate-*.png) ;; *) fail BAD_PATH;;esac
  d=${n%/*}
  [ "${d%/*}" = "$work" ] || fail BAD_PATH
  case "${d##*/}" in *[!a-zA-Z0-9.]* ) fail BAD_FOLDER;;esac
  [ "$(realpath "$d")" = "$d" ] && [ -f "$d/candidates.tsv" ] && [ ! -L "$d/candidates.tsv" ] || fail BAD_FOLDER
  p="$n";n=${n##*/candidate-};n=${n%.png}
  [ "$p" = "$d/candidate-$n.png" ] || fail BAD_PATH
 fi
 case "$n" in [1-9]|[12][0-9]|3[012]) ;; *) fail BAD_INDEX;;esac
 f="$d/candidate-$n.png"
 [ -f "$f" ] && [ ! -L "$f" ] || fail MISSING_IMAGE
 expected=$(awk -v n="$n" '$1==n {print $4}' "$d/candidates.tsv")
 sum=$(sha256sum <"$f");sum=${sum%% *}
 [ "${#sum}" = 64 ] && [ "$expected" = "$sum" ] || fail IMAGE_CHANGED
 printf '%s %s\n' "$f" "$sum" >>"$tmp/seen"
done
awk '{v=$2;if(!(v in freq)){pos[v]=NR;idx[v]=$1};freq[v]++} END{for(i in freq) print freq[i],pos[i],idx[i]}' "$tmp/seen" | sort -k1,1nr -k2,2n >"$tmp/ordered"
unique=$(wc -l <"$tmp/ordered" |tr -d '[:space:]')
observed="$#"
set --
n=0;sep="";paths="";counts=''
while read -r count pos idx;do
 [ "$n" -lt 8 ] || break
 n=$((n+1))
 set -- "$@" "$idx"
 paths="$paths$sep\\\"$idx\\\""
 counts="$counts$sep$count"
 sep=,
done <"$tmp/ordered"
[ "$n" -gt 0 ] || fail EMPTY
if [ "$game" = 1 ]; then
 sh "$(dirname "$(realpath "$0")")/game.sh" prepare-observed "$unique" "$observed" "$counts" "$@"
 exit
fi
printf '{"count":%d,"unique":%d,"observed":%d,"frequencies":[%s],"max_credits":%d,"images_json":"[%s]"}\n' "$n" "$unique" "$observed" "$counts" "$((n*108))" "$paths"
