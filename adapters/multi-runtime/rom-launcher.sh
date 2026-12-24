#!/system/bin/sh
set -eu
export HOME="${HOME:-/data/local/agentos/home}"
export TMPDIR="${TMPDIR:-/data/local/agentos/tmp}"
export SSL_CERT_FILE=/system_ext/etc/codex/cacert.pem
export NODE_EXTRA_CA_CERTS="$SSL_CERT_FILE"
export SHELL=/system/bin/sh
export PATH=/system_ext/bin:/system/bin:/vendor/bin
export LD_LIBRARY_PATH=/system_ext/etc/taku-acp/lib
export CLAUDE_CONFIG_DIR=/data/local/agentos/home/.claude
export CLAUDE_CODE_EXECUTABLE=/system_ext/bin/claude

payload=/system_ext/etc/taku-acp
runner=/system_ext/bin/taku-node
cache=/data/local/agentos/acp-modules
if [ -f "$payload/downloads.txt" ]; then
    export CLAUDE_CONFIG_DIR="$HOME/.claude"
    runner=/system_ext/bin/taku-acp-run
    cache=/data/user/0/org.taku.acphost/no_backup/acp/modules
    id=${0##*/}
    [ -f "/data/user/0/org.taku.acphost/no_backup/acp/${id%-acp}.installed" ] || exit 126
fi
if [ -n "${TAKU_RUNTIME_SLOT:-}" ]; then
    case "$TAKU_RUNTIME_SLOT" in *[!a-f0-9]*) exit 126 ;; esac
    [ "${#TAKU_RUNTIME_SLOT}" -eq 64 ] || exit 126
    id=${0##*/}
    export TAKU_RUNTIME_ID="${id%-acp}"
    base=/data/local/agentos
    if [ -f "$payload/downloads.txt" ]; then base=/data/user/0/org.taku.acphost/no_backup; fi
    runner=/system_ext/bin/taku-acp-run
    cache="$base/runtime-updates/$TAKU_RUNTIME_ID/$TAKU_RUNTIME_SLOT/modules"
    if [ "${TAKU_RUNTIME_PROBE:-}" = 1 ]; then export CLAUDE_CONFIG_DIR="$HOME/.claude"; fi
fi
case "${0##*/}" in
    claude)
        if [ "$runner" = /system_ext/bin/taku-acp-run ]; then
            exec "$runner" --taku-claude "$@"
        fi
        exec /system_ext/bin/ld-musl --library-path "$LD_LIBRARY_PATH" /system_ext/bin/taku-claude "$@"
        ;;
    claude-acp) entry=node_modules/@agentclientprotocol/claude-agent-acp/dist/index.js ;;
    dsh|dsh-acp)
        entry=node_modules/@deepseek-ai/dsh/lib/bin.js
        # Load the ROM's read-only addon directly instead of copying it to the data partition.
        export NARB_DISABLE_NATIVE_CACHE=1
        if [ "${0##*/}" = dsh-acp ]; then
            set -- --profile acp "$@"
        fi
        ;;
    *) exit 64 ;;
esac
if [ -n "${TAKU_RUNTIME_SLOT:-}" ]; then
    exec "$runner" "$cache/$entry" "$@"
fi
/system_ext/bin/taku-prepare-acp

IFS= read -r digest < /system_ext/etc/taku-acp/modules.sha256
exec "$runner" "$cache/$digest/$entry" "$@"
