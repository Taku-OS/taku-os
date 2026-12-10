#!/system/bin/sh
# Install as the owner of /data/local/agentos or as root on a development image.
set -eu
export LC_ALL=C
umask 022
kit=$(CDPATH= cd "$(dirname "$0")" && pwd)
lock=$kit/toolchain.device.lock
root=${TAKU_AGENTOS_ROOT:-/data/local/agentos}
active=$root/toolchain
fail() { echo "app-kit: $*" >&2; exit 1; }
usage() { echo "Usage: sh $0 --check | --verify | --install [--archive FILE|-]" >&2; exit 2; }
action=${1:-}
case "$action:$#" in
  --check:1|--verify:1|--install:1) archive= ;;
  --install:3) [ "$2" = --archive ] && [ -n "$3" ] || usage; archive=$3 ;;
  *) usage ;;
esac
read -r archive_sha archive_size abi url < "$lock"
[ "$(getprop ro.product.cpu.abi)" = "$abi" ] || fail "This toolchain requires $abi"
[ ! -L "$root" ] || fail "Unexpected symlink at $root"

# Bind the installed files to the ROM inventory, including the complete tree and
# executable bits. Check node types before opening any path through a symlink.
verify_tree() (
  cd "$1" || exit 1
  invalid=$(find . ! \( -type f -links 1 \) ! \( -type d \( -path . -o -path ./native \
    -o -path ./native/lib -o -path ./notices \) \) -print) || exit 1
  [ -z "$invalid" ] || exit 1
  names=$(find . -type f -print) || exit 1
  actual=$(printf '%s\n' "$names" | sed 's,^\./,,' | sort)
  expected=$(awk 'NR > 1 {print $2}' "$lock")
  [ "$actual" = "$expected" ] || exit 1
  for exe in native/aapt native/aapt2 native/zipalign; do [ -x "$exe" ] || exit 1; done
  sed '1d' "$lock" | sha256sum -c - >/dev/null
)

# Only follow the link this installer publishes. The two slots share a filesystem
# with the public path, so readers see a complete old or new installation.
current_slot() {
  readlink "$active" 2>/dev/null || return 1
}
ready() {
  if [ -d "$active" ] && [ ! -L "$active" ]; then verify_tree "$active"; return; fi
  slot=$(current_slot) || return 1
  case "$slot" in .toolchain-a|.toolchain-b) ;; *) return 1 ;; esac
  [ ! -L "$root/$slot" ] && [ -d "$root/$slot" ] && verify_tree "$root/$slot"
}
if ready; then echo 'APP_KIT_TOOLCHAIN=ready'; exit 0; fi
[ "$action" = --install ] || { echo 'APP_KIT_TOOLCHAIN=missing_or_invalid' >&2; exit 69; }
[ -d "$root" ] || fail "Missing trusted install directory: $root"
# Lock the directory inode. The kernel releases the lock even if this process dies.
exec 9<"$root"
flock -x 9 9>&9 || fail "Cannot lock $root"
if ready; then echo 'APP_KIT_TOOLCHAIN=ready'; exit 0; fi
previous=$(current_slot) || previous=
case "$previous" in
  .toolchain-a) next=.toolchain-b ;;
  .toolchain-b) next=.toolchain-a ;;
  '') [ ! -e "$active" ] || fail "Unmanaged directory at $active"; next=.toolchain-a ;;
  *) fail "Unmanaged link at $active" ;;
esac
stage=$root/.toolchain-stage
rm -rf "$stage"
mkdir -m 700 "$stage"
trap 'rm -rf "$stage"' EXIT
trap 'exit 1' HUP INT TERM
case "$archive" in
  '') command -v curl >/dev/null || fail 'Install offline with --archive on images without curl'
      if ! http_status=$(curl -q --fail --location --silent --show-error --proto '=https' --proto-redir '=https' \
        --max-time 300 --max-filesize "$archive_size" --write-out '%{http_code}' -o "$stage/package" "$url"); then
        reason='Release download failed'
        [ "$http_status" != 404 ] || reason='Release asset not found (HTTP 404). The release may not be published yet'
        fail "$reason. Use --archive FILE for offline provisioning."
      fi ;;
  -) head -c "$((archive_size + 1))" > "$stage/package" ;;
  *) [ -f "$archive" ] && [ ! -L "$archive" ] || fail "Expected a regular archive: $archive"
     [ "$(stat -c %s "$archive")" -eq "$archive_size" ] || fail 'Archive size mismatch'
     # Bound the read as well: the file can grow after stat.
     head -c "$((archive_size + 1))" < "$archive" > "$stage/package" ;;
esac
[ "$(wc -c < "$stage/package")" -eq "$archive_size" ] || fail 'Archive size mismatch'
(cd "$stage" && printf '%s  package\n' "$archive_sha" | sha256sum -c - >/dev/null) || fail 'Archive SHA-256 mismatch'

# The producer emits only regular ustar members in inventory order. Reject extra,
# duplicate, absolute and parent-relative names, links and special files before extraction.
tar -tzf "$stage/package" > "$stage/names"
awk 'NR > 1 {print $2}' "$lock" > "$stage/expected"
cmp -s "$stage/names" "$stage/expected" || fail 'Unexpected archive paths'
tar -tvzf "$stage/package" > "$stage/types"
awk 'substr($0,1,1) != "-" || / -> | link to / {exit 1}' "$stage/types" || fail 'Unexpected archive member type'
mkdir "$stage/tree"
tar -oxzf "$stage/package" -C "$stage/tree"
verify_tree "$stage/tree" || fail 'Installed file verification failed'
# A root adb prewarm must remain maintainable by the system-owned runtime.
if [ "$(id -u)" = 0 ]; then chown -R "$(stat -c %u "$root")" "$stage/tree"; fi
ln -s "$next" "$stage/link"
rm -rf "$root/$next"
mv "$stage/tree" "$root/$next"
# Toybox mv -T refuses to replace a link to an existing directory. Exchange
# the two links with renameat2 on updates; the first install uses rename.
publish=-T
[ -z "$previous" ] || publish=-xT
if ! mv "$publish" "$stage/link" "$active"; then
  rm -rf "$root/$next"
  fail 'Could not publish the verified toolchain'
fi
[ -z "$previous" ] || rm -rf "$root/$previous"
echo 'APP_KIT_TOOLCHAIN=installed'
