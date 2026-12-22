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
case "${0##*/}" in
    claude)
        if [ -f "$payload/downloads.txt" ]; then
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
/system_ext/bin/taku-prepare-acp

IFS= read -r digest < /system_ext/etc/taku-acp/modules.sha256
exec "$runner" "$cache/$digest/$entry" "$@"
