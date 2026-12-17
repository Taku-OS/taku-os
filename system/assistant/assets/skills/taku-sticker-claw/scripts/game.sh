#!/system/bin/sh
# Private per-batch workspace. No network, billing, publishing or permission changes.
set -eu
umask 077
export LC_ALL=C
export PATH=/system/bin
work=/data/local/agentos/work
lib=$(dirname "$(realpath "$0")")
. "$lib/runtime.sh"
fail(){ echo "$1" >&2; exit 1; }
[ -d "$work" ] && [ "$(realpath "$work")" = "$work" ] || fail WORKSPACE_REQUIRED
[ "$#" -ge 2 ] || fail 'USAGE game.sh prepare|vinyl-plan|vinyl-record|existing|finish ...'
action=$1;shift
staging=''
discard=''
cleanup(){
 if [ -n "$staging" ];then rm -rf "$staging";fi
 if [ -n "$discard" ];then rm -rf "$discard";fi
}
trap cleanup EXIT
trap 'exit 1' HUP INT TERM
digest(){ h=$(sha256sum <"$1"); printf '%s' "${h%% *}"; }
safe_file(){
 case "$1" in "$work"/*) ;; *) fail PRIVATE_INPUT_REQUIRED;; esac
 [ -f "$1" ] && [ ! -L "$1" ] && [ "$(realpath "$1")" = "$1" ] || fail UNSAFE_INPUT
 len=$(wc -c <"$1")
 [ "$len" -gt 0 ] && [ "$len" -le "$2" ] || fail INPUT_SIZE
}
new_workspace(){
 ws=$(mktemp -d "$work/claw.XXXXXXXX") || fail NO_WORKDIR
 discard=$ws
 claw_runtime ClawJobs init "$ws" || fail ACCOUNT_REQUIRED
 mkdir "$ws/input" "$ws/models"
 n=0
}
add_png(){
 safe_file "$1" 4194304
 n=$((n+1))
 f="$ws/input/$n.png"
 cp "$1" "$f"
 [ "$(xxd -p -l 16 "$f")" = 89504e470d0a1a0a0000000d49484452 ] &&
 [ "$(tail -c 8 "$f" |od -An -v -tx1 |tr -d '[:space:]')" = 49454e44ae426082 ] || fail EXPECTED_PNG
 sum=$(digest "$f")
 if [ -f "$ws/input.tsv" ] && grep -Fq "$sum" "$ws/input.tsv"; then fail DUPLICATE_IMAGE;fi
 printf '%d\t%s\n' "$n" "$sum" >> "$ws/input.tsv"
}
open_workspace(){
 ws=$1
 case "$ws" in "$work"/claw.????????) ;; *) fail BAD_WORKSPACE;; esac
 case "${ws##*/}" in *[!a-zA-Z0-9.]* ) fail BAD_WORKSPACE;;esac
 [ "${ws%/*}" = "$work" ] && [ -d "$ws" ] && [ "$(realpath "$ws")" = "$ws" ] || fail BAD_WORKSPACE
 for folder in input models; do
  [ -d "$ws/$folder" ] && [ ! -L "$ws/$folder" ] || fail BAD_WORKSPACE
 done
 safe_file "$ws/input.tsv" 640
 n=$(wc -l <"$ws/input.tsv" | tr -d '[:space:]')
 case "$n" in [1-8]) ;; *) fail BAD_COUNT;; esac
 awk 'NF!=2||$1!=NR||length($2)!=64||$2~/[^a-f0-9]/||seen[$2]++{exit 1}' "$ws/input.tsv" || fail INVALID_INPUT_INDEX
 while read -r i sum; do
  safe_file "$ws/input/$i.png" 4194304
  [ "$(digest "$ws/input/$i.png")" = "$sum" ] || fail IMAGE_CHANGED
 done < "$ws/input.tsv"
}
check_tasks(){
 # The unique index and task id are from returned receipts, never completion order.
 awk -v n="$n" '
   NF!=2 || length($1)!=1 || $1!~/^[1-8]$/ || $1>n || length($2)>160 ||
   $2!~/^[A-Za-z0-9_-][A-Za-z0-9._-]*$/ || seen[$2]++ || idx[$1]++ {exit 1}
   END {if(NR!=n)exit 1}' "$1" || fail BAD_RECEIPT_MAP
}
case "$action" in
 prepare|prepare-observed)
  history=''
  if [ "$action" = prepare-observed ]; then
   [ "$#" -ge 4 ] || fail BAD_OBSERVATIONS
   case "$1:$2:$3" in *[!0-9:,]*) fail BAD_OBSERVATIONS;; esac
   awk -v u="$1" -v k="$2" -v counts="$3" -v n="$(($#-3))" 'BEGIN {
    if (u!~/^[1-9][0-9]?$/||k!~/^[1-9][0-9]?$/||u>k+0||k>32||n!=(u+0<8?u+0:8))exit 1
    if(split(counts,v,",")!=n)exit 1
    for(i=1;i<=n;i++){if(v[i]!~/^[1-9][0-9]?$/ || (i>1&&v[i]+0>v[i-1]+0))exit 1; s+=v[i]}
    if(s+u-n>k || (n==u && s!=k))exit 1
   }' || fail BAD_OBSERVATIONS
   history=$(printf ',"unique":%d,"observed":%d,"frequencies":[%s]' "$1" "$2" "$3")
   shift 3
  fi
  [ "$#" -le 8 ] || fail BAD_COUNT
  new_workspace
  for f in "$@";do add_png "$f";done
  # init only binds the owner. A narrowed selection must have its own
  # generation ID before any planner/cache lookup. Only discard the staging
  # copy, never the caller's inputs or the fork returned to the caller.
  fresh=$(claw_runtime ClawJobs fork "$ws" all) || fail REMAKE_REQUIRED
  open_workspace "$fresh"
  [ "$(cut -f1 "$ws/generation.tsv")" = all ] || fail REMAKE_REQUIRED
  srcs='';sep=''
  while read -r i sum;do
   srcs="$srcs$sep\\\"$ws/input/$i.png\\\"";sep=,
  done < "$ws/input.tsv"
  printf '{"workspace":"%s","mode":"all","count":%d,"max_credits":%d,"credits_scope":"rodin_only","images_json":"[%s]"%s}\n' "$ws" "$n" "$((n*108))" "$srcs" "$history"
  exit 0;;
 vinyl-plan|vinyl-record)
  claw_runtime ClawJobs "$action" "$@"
  exit 0;;
 existing)
  # Local-only path. Explicit user-approved pairs, never zip two independent directory listings.
  [ "$#" -ge 2 ] && [ "$#" -le 16 ] && [ $(($#%2)) -eq 0 ] || fail EXPECTED_PAIRS
  new_workspace
  while [ "$#" -gt 0 ];do
   add_png "$1"
   safe_file "$2" 50331648
   mkdir "$ws/models/local-$n"
   cp "$2" "$ws/models/local-$n/model.glb"
   printf '%s\tlocal-%s\n' "$n" "$n" >>"$ws/tasks.tsv"
   shift 2
  done;;
 finish)
  open_workspace "$1";shift
  result=$(claw_runtime ClawJobs vinyl-plan "$ws") || fail PLAN_REQUIRED
  case "$result" in *'"stage":"finish"'*) ;; *) printf '%s\n' "$result"; fail MODEL_NOT_READY;; esac
  [ "$#" = 0 ] || [ "$#" = "$n" ] || fail EXPECTED_TOY_LABELS;;
 *) fail BAD_ACTION;;
esac
safe_file "$ws/tasks.tsv" 1400
check_tasks "$ws/tasks.tsv"
[ ! -e "$ws/game.html" ] && [ ! -L "$ws/game.html" ] && [ ! -e "$ws/artifact.sha256" ] && [ ! -L "$ws/artifact.sha256" ] || fail OUTPUT_EXISTS
staging=$(mktemp -d "$ws/.pack.XXXXXXXX")
lineup=$(printf '%s' 12345678 | head -c "$n")
printf 'claw-v1|表情娃娃机|CLAW CLUB|%s\n' "$lineup" > "$staging/pairs.txt"
i=0
while read -r idx id;do
 i=$((i+1))
 [ "$idx" = "$i" ] || fail BAD_RECEIPT_MAP
 dir="$ws/models/$id"
 [ -d "$dir" ] && [ ! -L "$dir" ] || fail MODEL_NOT_READY
 model=''
 for item in "$dir"/*.[Gg][Ll][Bb];do
  [ -f "$item" ] || continue
  if [ -n "$model" ]; then
   safe_file "$item" 50331648
   safe_file "$model" 50331648
   [ "$(digest "$item")" = "$(digest "$model")" ] || fail AMBIGUOUS_MODEL
   continue
  fi
  model=$item
 done
 [ -n "$model" ] || fail MODEL_NOT_READY
 safe_file "$model" 50331648
 if [ "$(wc -c <"$model")" -gt 5242880 ]; then
  sh "$lib/compact.sh" "$model" "$staging/$i.glb"
 else
  cp "$model" "$staging/$i.glb"
 fi
 cp "$ws/input/$i.png" "$staging/$i.png"
 sum=$(digest "$staging/$i.png")
 [ "$sum" = "$(awk -v i="$i" '$1==i {print $2}' "$ws/input.tsv")" ] || fail IMAGE_CHANGED
 hash=$(digest "$staging/$i.glb")
 if grep -Fq "|$hash|" "$staging/pairs.txt";then fail DUPLICATE_MODEL;fi
 label=''
 if [ "$#" -gt 0 ];then
  label=$1;shift
  case "$label" in *'|'*|*'
'*) fail UNSAFE_LABEL;; esac
 fi
 printf '%s|%s|%s|%s|\n' "$i" "$sum" "$hash" "$label" >> "$staging/pairs.txt"
done <"$ws/tasks.tsv"
[ "$i" = "$n" ] || fail INCOMPLETE_RECEIPTS
log=$(sh "$lib/game/assemble.sh" "$staging" "$ws/game.html") || fail PACK_FAILED
digest=$(digest "$ws/game.html")
[ "$log" = "OK count=$n sha256=$digest" ] || fail OUTPUT_CHANGED
printf '%s\n' "$digest" > "$staging/artifact"
mv -n "$staging/artifact" "$ws/artifact.sha256"
[ ! -e "$staging/artifact" ] || fail OUTPUT_EXISTS
printf '{"workspace":"%s","count":%d,"html":"%s/game.html","sha256":"%s","published":false}\n' "$ws" "$n" "$ws" "$digest"
discard=''
