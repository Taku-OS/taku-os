#!/system/bin/sh
set -eu
umask 077
payload=/system_ext/etc/taku-acp
cache=/data/local/agentos/acp-modules
IFS= read -r digest < "$payload/modules.sha256"
dest="$cache/$digest"
[ -d "$dest" ] && exit 0
mkdir -p "$cache"

stage=$(mktemp -d "$cache/.install.XXXXXXXX")
trap 'rm -rf "$stage"' EXIT
umask 022
# Only the broker writes the cache. Publishing the whole tree makes an interrupted
# extraction invisible to runtime processes.
tar -xozf "$payload/modules.tar.gz" -C "$stage"
chmod 0755 "$stage"
mv -Tn "$stage" "$dest"
