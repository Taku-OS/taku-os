#!/system/bin/sh
# Offline packager for Android 36. Inputs are data; only the pinned local shell is executable.
set -eu
umask 077
export LC_ALL=C
export PATH=/system/bin
error() { printf 'ERROR %s\n' "$*" >&2; exit 1; }
[ "$#" -eq 2 ] || error 'Usage: sh assemble.sh INPUT_DIRECTORY NEW_FILE.html'
case "$2" in *.html) ;; *) error OUTPUT_HTML_REQUIRED;; esac
case "$1" in -*) error BAD_INPUT_PATH;; esac
case "$2" in -*) error BAD_OUTPUT_PATH;; esac
[ -d "$1" ] && [ ! -L "$1" ] || error INPUT_DIRECTORY_REQUIRED
root=$(realpath "$1")
bundle=$(dirname "$(realpath "$0")")
parent=$(realpath "$(dirname "$2")")
out="$parent/$(basename "$2")"
[ -d "$parent" ] || error OUTPUT_PARENT_REQUIRED
[ ! -e "$out" ] && [ ! -L "$out" ] || error OUTPUT_EXISTS
scratch=$(mktemp -d "$parent/.claw-pack-XXXXXXXX") || error NO_TEMP_DIRECTORY
trap 'rm -rf "$scratch"' 0
trap 'exit 1' INT HUP TERM

# Copy once before verification. Metadata never supplies a path or a shell expression.
snapshot() {
  [ -f "$1" ] && [ ! -L "$1" ] || error "MISSING_OR_UNSAFE_FILE $(basename "$1")"
  size=$(wc -c < "$1")
  [ "$size" -gt 0 ] && [ "$size" -le "$3" ] || error "INVALID_SIZE $(basename "$1")"
  cp "$1" "$2"
  [ "$(wc -c < "$2")" -eq "$size" ] || error FILE_CHANGED
}
claw_sha() {
  line=$(sha256sum < "$1")
  printf %s "${line%% *}"
}

snapshot "$bundle/shell.html" "$scratch/shell" 1048576
[ "$(claw_sha "$scratch/shell")" = b527f8930e240464c628e1a7413053fd61ed3269f4132c9d3a09cd41be0e4c87 ] || error TEMPLATE_HASH_MISMATCH
snapshot "$root/pairs.txt" "$scratch/pairs" 8192
cd "$scratch"
# Reject NUL, CR, tabs, control bytes and HTML/JSON delimiters before interpolation.
od -An -v -t u1 pairs > ascii
awk '{for (i=1;i<=NF;i++) if (($i<32 && $i!=10) || $i==127) exit 1}' ascii || error UNSAFE_CONTROL_CHAR
awk -F '[|]' '
  function fail(code) { print code,NR > "reason"; bad=1; exit 1 }
  function sha(s) { return length(s)==64 && s !~ /[^0-9a-f]/ }
  function label(s) { return length(s)<=48 && s !~ /[<>&"\\@]/ }
  NR==1 {
    if(NF!=4 || $1!="claw-v1" || !length($2) || !label($2) ||
       !length($3) || length($3)>18 || $3 ~ /[^A-Za-z0-9 ._-]/ ||
       !length($4) || length($4)>8 || $4 ~ /[^1-8]/) fail("INVALID_HEADER")
    order=$4
    print $2 > "title"
    print $3 > "marquee"
    print order > "lineup"
    next
  }
  {
    if(NR>9 || NF!=5 || length($1)!=1 || $1!~/^[1-8]$/ || $1!=NR-1) fail("INVALID_INDEX")
    if(!sha($2) || !sha($3)) fail("INVALID_DIGEST")
    if(images[$2]++ || models[$3]++) fail("DUPLICATE_SLOT")
    if(!label($4) || !label($5)) fail("UNSAFE_LABEL")
    name=length($4)?$4:("玩偶 " $1)
    printf "%s|%s|%s|%s|%s\n",$1,$2,$3,name,$5 > "items"
  }
  END {
    if (bad) exit 1
    if (NR<2 || length(order)!=NR-1) fail("INVALID_COUNT")
    for(i=1;i<NR;i++) if(!index(order,i)) fail("INVALID_LINEUP")
    print NR-1 > "count"
  }
' pairs || error "$(cat reason 2>/dev/null || echo INVALID_MANIFEST)"
n=$(cat count)
title=$(cat title)
marquee=$(cat marquee)
lineup=$(cat lineup)
id=$(claw_sha pairs)
total=0
while IFS='|' read -r i image_sha model_sha name mood; do
  snapshot "$root/$i.png" "$i.png" 4194304
  [ "$(claw_sha "$i.png")" = "$image_sha" ] || error "PNG_HASH_MISMATCH $i"
  [ "$(xxd -p -l 16 "$i.png")" = 89504e470d0a1a0a0000000d49484452 ] || error "INVALID_PNG $i"
  [ "$(tail -c 8 "$i.png" | xxd -p)" = 49454e44ae426082 ] || error "INVALID_PNG_END $i"
  total=$((total+size))
  snapshot "$root/$i.glb" "$i.glb" 50331648
  [ "$(claw_sha "$i.glb")" = "$model_sha" ] || error "GLB_HASH_MISMATCH $i"
  [ "$(xxd -p -l 8 "$i.glb")" = 676c544602000000 ] || error "INVALID_GLB $i"
  [ "$(od -An -t u4 -j 8 -N 4 "$i.glb")" -eq "$size" ] || error "GLB_LENGTH_MISMATCH $i"
  [ "$(xxd -p -s 16 -l 4 "$i.glb")" = 4a534f4e ] || error "INVALID_GLB_JSON $i"
  # Admit the supported embedded-buffer GLB subset only. Do not follow URI references.
  jsbytes=$(od -An -t u4 -j 12 -N 4 "$i.glb" |tr -d '[:space:]')
  [ "$jsbytes" -gt 0 ] && [ "$jsbytes" -le 4194304 ] && [ $((jsbytes+28)) -le "$size" ] && [ $((jsbytes%4)) -eq 0 ] || error "INVALID_GLB_JSON $i"
  tail -c +21 "$i.glb" | head -c "$jsbytes" > chunk
  [ "$(wc -c < chunk)" -eq "$jsbytes" ] || error "INVALID_GLB_JSON $i"
  if grep -Fq '"uri"' chunk || grep -Fq '\u' chunk; then error "GLB_REQUIRES_REVIEW $i"; fi
  [ "$(xxd -p -s "$((jsbytes+24))" -l 4 "$i.glb")" = 42494e00 ] || error "MISSING_GLB_BINARY $i"
  binbytes=$(od -An -t u4 -j "$((jsbytes+20))" -N 4 "$i.glb")
  [ "$binbytes" -gt 0 ] && [ $((binbytes+jsbytes+28)) -eq "$size" ] || error "GLB_LENGTH_MISMATCH $i"
  total=$((total+size))
  [ "$total" -le 100663296 ] || error ASSET_BUDGET_EXCEEDED
done < items

# Stream the payload. Raw paths, URLs and HTML from input never enter the document.
{
  awk -v title="$title" -v count="$n" '
    { gsub(/@@TITLE@@/,title); gsub(/@@COUNT@@/,count); gsub(/@@ICON@@/,"data:,") }
    index($0,"@@DATA@@"){printf "%s",substr($0,1,index($0,"@@DATA@@")-1);exit}
    {print}
  ' shell
  printf '{"title":"%s","marquee":"%s","lineup":"%s","id":"%s","toys":[' "$title" "$marquee" "$lineup" "$id"
  sep=''
  while IFS='|' read -r i image_sha model_sha name mood; do
    printf '%s{"name":"%s","mood":"%s","yaw":0,"image":"data:image/png;base64,' "$sep" "$name" "$mood"
    base64 -w 0 "$i.png"
    printf '","embedded":"'
    base64 -w 0 "$i.glb"
    printf '"}'
    sep=','
  done < items
  printf ']}'
  awk 'found{print;next} index($0,"@@DATA@@"){print substr($0,index($0,"@@DATA@@")+8);found=1}' shell
} > game.html
result_sha=$(claw_sha game.html)
[ ! -e "$out" ] && [ ! -L "$out" ] || error OUTPUT_EXISTS
mv -n game.html "$out"
[ ! -e game.html ] && [ -f "$out" ] && [ ! -L "$out" ] || error OUTPUT_EXISTS
printf 'OK count=%s sha256=%s\n' "$n" "$result_sha"
