#!/system/bin/sh
set -eu
umask 077
payload=/system_ext/etc/taku-acp
cache=/data/local/agentos/acp-modules
IFS= read -r digest < "$payload/modules.sha256"
archive="$payload/modules.tar.gz"
if [ -f "$payload/downloads.txt" ]; then
    cache=/data/user/0/org.taku.acphost/no_backup/acp/modules
    archive=/data/user/0/org.taku.acphost/no_backup/acp/$digest
    actual=$(sha256sum "$archive")
    [ "${actual%% *}" = "$digest" ] || { echo RUNTIME_INTEGRITY_FAILED >&2; exit 126; }
fi
dest="$cache/$digest"
[ -d "$dest" ] && exit 0
mkdir -p "$cache"

stage=$(mktemp -d "$cache/.install.XXXXXXXX")
trap 'rm -rf "$stage"' EXIT
umask 022
# The runtime owner writes the cache. Publishing the whole tree makes an interrupted
# extraction invisible to runtime processes.
tar -xozf "$archive" -C "$stage"
chmod 0755 "$stage"
mv -Tn "$stage" "$dest"
