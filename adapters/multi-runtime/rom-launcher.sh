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

case "${0##*/}" in
    claude)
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
exec /system_ext/bin/taku-node "/data/local/agentos/acp-modules/$digest/$entry" "$@"
