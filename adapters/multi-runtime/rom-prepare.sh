#!/system/bin/sh
set -eu
umask 077

payload=/system_ext/etc/taku-acp
cache=/data/local/agentos/acp-modules

prune=0
repair=0
case "${1:-}" in
    '') ;;
    --repair)
        [ -f "$payload/downloads.txt" ] || exit 64
        repair=1
        ;;
    --prune)
        prune=1
        ;;
    *)
        echo "Usage: ${0##*/} [--prune|--repair]" >&2
        exit 64
        ;;
esac
if [ "$#" -gt 1 ]; then
    echo "Usage: ${0##*/} [--prune|--repair]" >&2
    exit 64
fi

if [ -L "$payload/modules.sha256" ] || [ ! -f "$payload/modules.sha256" ]; then
    echo "Missing ACP modules digest file: $payload/modules.sha256" >&2
    exit 1
fi

IFS= read -r digest < "$payload/modules.sha256"
case "$digest" in
    *[!0-9a-f]*|'')
        echo "Invalid ACP modules digest" >&2
        exit 1
        ;;
esac
if [ "${#digest}" -ne 64 ]; then
    echo "Invalid ACP modules digest length" >&2
    exit 1
fi

# An on-demand host has a private cache. Only the host may repair a bad
# extraction. The preinstalled profile below retains its boot-time pruning.
if [ -f "$payload/downloads.txt" ]; then
    [ "$prune" -eq 0 ] || exit 64
    cache=/data/user/0/org.taku.acphost/no_backup/acp/modules
    archive=/data/user/0/org.taku.acphost/no_backup/acp/$digest
    dest="$cache/$digest"
    [ ! -L "$cache" ] && [ ! -L "$dest" ] || exit 126
    if [ -e "$dest" ]; then
        /system_ext/bin/taku-acp-verify-tree "$dest" && exit 0
        [ "$repair" -eq 1 ] || exit 126
        rm -rf "$dest"
    fi
    [ -f "$archive" ] && [ ! -L "$archive" ] || exit 126
    actual=$(sha256sum "$archive")
    [ "${actual%% *}" = "$digest" ] || { echo RUNTIME_INTEGRITY_FAILED >&2; exit 126; }
    mkdir -p "$cache"
    stage=$(mktemp -d "$cache/.install.XXXXXXXX")
    trap 'rm -rf "$stage"' EXIT
    umask 022
    tar -xozf "$archive" -C "$stage"
    /system_ext/bin/taku-acp-verify-tree "$stage" || exit 126
    chmod 0755 "$stage"
    mv -Tn "$stage" "$dest"
    exit 0
fi

my_uid=$(id -u)
dest="$cache/$digest"

# Refuse symlinks on the cache root or destination before touching anything.
if [ -L "$cache" ] || { [ -e "$cache" ] && [ ! -d "$cache" ]; }; then
    echo "Refusing unsafe ACP cache root: $cache" >&2
    exit 1
fi
if [ -L "$dest" ]; then
    echo "Refusing symlink at ACP cache destination: $dest" >&2
    exit 1
fi

# Fast cache-hit path for normal launches (non-prune) without lock overhead.
if [ "$prune" -eq 0 ] && [ -d "$dest" ]; then
    if (cd -P "$dest" 2>/dev/null && [ "$(pwd -P)" = "$dest" ] && [ "$(stat -c %u .)" = "$my_uid" ]); then
        exit 0
    fi
    echo "Unsafe or foreign-owned ACP cache directory: $dest" >&2
    exit 1
fi

stage=
lock_fd_open=0
cleanup() {
    if [ -n "$stage" ] && [ -e "./$stage" ] && [ ! -L "./$stage" ]; then
        rm -rf "./$stage" || true
    fi
    if [ "$lock_fd_open" -eq 1 ]; then
        flock -u 9 9>&9 2>/dev/null || true
        exec 9<&- 2>/dev/null || true
    fi
}
trap cleanup EXIT

# Lock the read-only, AVB-verified ROM digest file with O_RDONLY (<) so acquiring
# the lock can never create or truncate any file across SELinux domains (e.g. broker
# vs worker sharing system UID). Both taku_broker and taku_agent_worker allow
# system_file:file lock. Explicit 9>&9 clears Android mksh's FD_CLOEXEC for flock.
exec 9<"$payload/modules.sha256"
lock_fd_open=1
flock -x 9 9>&9

# Ensure cache root exists, pin CWD to its verified physical directory inode, and
# perform all subsequent staging/publish/prune operations strictly relative to `.`.
mkdir -p "$cache"
cd -P "$cache"
if [ "$(pwd -P)" != "$cache" ] || [ "$(stat -c %u .)" != "$my_uid" ]; then
    echo "Unsafe or foreign-owned ACP cache root: $cache" >&2
    exit 1
fi

if [ -L "./$digest" ]; then
    echo "Refusing symlink at ACP cache destination: $cache/$digest" >&2
    exit 1
fi
if [ -e "./$digest" ] && [ ! -d "./$digest" ]; then
    echo "Refusing non-directory at ACP cache destination: $cache/$digest" >&2
    exit 1
fi
if [ -d "./$digest" ]; then
    if [ "$(stat -c %u "./$digest")" != "$my_uid" ]; then
        echo "Unexpected owner for ACP cache directory: $cache/$digest" >&2
        exit 1
    fi
else
    stage_path=$(mktemp -d ./.install.XXXXXXXX)
    stage="${stage_path#./}"
    (
        umask 022
        cd -P "./$stage"
        [ "$(pwd -P)" = "$cache/$stage" ] || exit 1
        # Only the broker/worker writes the cache. Publishing the whole tree
        # atomically keeps an interrupted extraction invisible to runtime processes.
        tar -xozf "$payload/modules.tar.gz"
        chmod 0755 .
    )
    mv -Tn "./$stage" "./$digest"
    if [ -L "./$digest" ] || [ ! -d "./$digest" ] || [ "$(stat -c %u "./$digest")" != "$my_uid" ]; then
        echo "Failed to publish verified ACP cache directory: $cache/$digest" >&2
        exit 1
    fi
    stage=
fi

if [ "$prune" -eq 1 ]; then
    # Clean up abandoned staging directories relative to the pinned cache directory.
    for entry in ./.install.*; do
        [ -e "$entry" ] || [ -L "$entry" ] || continue
        base="${entry#./}"
        if [ -L "./$base" ]; then
            echo "Warning: skipping symlink during ACP cache prune: $base" >&2
            continue
        fi
        if [ "$(stat -c %u "./$base")" = "$my_uid" ]; then
            rm -rf "./$base" || echo "Warning: failed to prune stale ACP staging dir: $base" >&2
        fi
    done
    # Remove superseded 64-hex digest directories; warn-only on cleanup errors.
    for entry in ./*; do
        [ -e "$entry" ] || [ -L "$entry" ] || continue
        base="${entry#./}"
        [ "$base" = "$digest" ] && continue
        case "$base" in
            *[!0-9a-f]*|'') continue ;;
        esac
        [ "${#base}" -eq 64 ] || continue
        if [ -L "./$base" ] || [ ! -d "./$base" ]; then
            echo "Warning: skipping non-directory during ACP cache prune: $base" >&2
            continue
        fi
        if [ "$(stat -c %u "./$base")" != "$my_uid" ]; then
            echo "Warning: skipping foreign-owned ACP cache dir: $base" >&2
            continue
        fi
        rm -rf "./$base" || echo "Warning: failed to prune old ACP cache dir: $base" >&2
    done
fi
