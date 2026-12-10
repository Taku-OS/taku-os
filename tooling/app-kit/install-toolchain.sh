#!/system/bin/sh
# Install as the owner of /data/local/agentos or as root on a development image.
set -eu
umask 022
kit=$(CDPATH= cd "$(dirname "$0")" && pwd)
. "$kit/toolchain.sh"
usage() { echo "Usage: sh $0 --check | --verify | --install [--archive FILE|-]" >&2; exit 2; }
action=${1:-}
case "$action:$#" in
  --check:1|--verify:1|--install:1) archive= ;;
  --install:3) [ "$2" = --archive ] && [ -n "$3" ] || usage; archive=$3 ;;
  *) usage ;;
esac
if [ "$action" != --install ]; then
  lock_toolchain "$kit" -s
  if select_toolchain && verify_tree "$toolchain_dir"; then
    echo 'APP_KIT_TOOLCHAIN=ready'
    exit 0
  fi
  echo 'APP_KIT_TOOLCHAIN=missing_or_invalid' >&2
  exit 69
fi

lock_toolchain "$kit" -x
select_toolchain || fail "Unmanaged link at $active"
stage=$root/.toolchain-stage
# Recover either side of an interrupted exchange, even on an idempotent install.
rm -rf "$stage"
for candidate in .toolchain-a .toolchain-b; do
  [ "$candidate" = "$slot" ] || rm -rf "$root/$candidate"
done
if verify_tree "$toolchain_dir"; then
  probe_compiler "$toolchain_dir"
  echo 'APP_KIT_TOOLCHAIN=ready'
  exit 0
fi
case "$slot" in
  .toolchain-a) next=.toolchain-b ;;
  .toolchain-b) next=.toolchain-a ;;
  '') [ ! -e "$active" ] || fail "Unmanaged directory at $active"; next=.toolchain-a ;;
esac
mkdir -m 700 "$stage"
trap 'rm -rf "$stage"' EXIT
trap 'exit 1' HUP INT TERM
# Copy a ROM executable so the kernel checks the same data label and mount as
# the future compiler, under the caller's own UID and SELinux domain.
cp /system/bin/toybox "$stage/toybox"
chmod 700 "$stage/toybox"
probe_native "$stage/toybox" true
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
probe_compiler "$stage/tree"
# A root adb prewarm must remain maintainable by the system-owned runtime.
if [ "$(id -u)" = 0 ]; then chown -R "$(stat -c %u "$root")" "$stage/tree"; fi
ln -s "$next" "$stage/link"
mv "$stage/tree" "$root/$next"
# Toybox mv -T refuses to replace a link to an existing directory. Exchange
# the two links with renameat2 on updates; the first install uses rename.
publish=-T
[ -z "$slot" ] || publish=-xT
if ! mv "$publish" "$stage/link" "$active"; then
  rm -rf "$root/$next"
  fail 'Could not publish the verified toolchain'
fi
[ -z "$slot" ] || rm -rf "$root/$slot"
echo 'APP_KIT_TOOLCHAIN=installed'
