#!/system/bin/sh
# Focus Mode: a tiny MCP server that lets the Taku Agent read and switch Do Not Disturb.

state() {
  z=$(settings get global zen_mode 2>/dev/null)
  case "$z" in
    0) echo "off" ;;
    1|2|3) echo "on" ;;
    *) echo "unknown" ;;
  esac
}

reply() { # id, text, enabled
  printf '{"jsonrpc":"2.0","id":%s,"result":{"content":[{"type":"text","text":"%s"}],"structuredContent":{"doNotDisturb":"%s"}}}\n' "$1" "$2" "$3"
}

while IFS= read -r line; do
  id=$(printf '%s' "$line" | sed -n 's/.*"id"[[:space:]]*:[[:space:]]*\([0-9][0-9]*\).*/\1/p')
  [ -n "$id" ] || continue

  case "$line" in
    *'"initialize"'*)
      printf '{"jsonrpc":"2.0","id":%s,"result":{"protocolVersion":"2024-11-05","capabilities":{"tools":{}},"serverInfo":{"name":"taku-focus-mode","version":"1.0.0"}}}\n' "$id"
      ;;
    *'"tools/list"'*)
      printf '{"jsonrpc":"2.0","id":%s,"result":{"tools":[{"name":"get_focus_mode","description":"Read whether Do Not Disturb (Focus Mode) is on or off.","inputSchema":{"type":"object","properties":{},"additionalProperties":false}},{"name":"set_focus_mode","description":"Turn Do Not Disturb (Focus Mode) on or off. Returns the real state read back from the system.","inputSchema":{"type":"object","properties":{"enabled":{"type":"boolean","description":"true to turn Do Not Disturb on, false to turn it off"}},"required":["enabled"],"additionalProperties":false}}]}}\n' "$id"
      ;;
    *'"tools/call"'*)
      case "$line" in
        *'"get_focus_mode"'*)
          s=$(state); reply "$id" "Do Not Disturb is $s." "$s"
          ;;
        *'"set_focus_mode"'*)
          if printf '%s' "$line" | grep -q '"enabled"[[:space:]]*:[[:space:]]*true'; then
            cmd notification set_dnd on >/dev/null 2>&1
          else
            cmd notification set_dnd off >/dev/null 2>&1
          fi
          sleep 1
          s=$(state); reply "$id" "Do Not Disturb is now $s (read back from the system)." "$s"
          ;;
        *)
          printf '{"jsonrpc":"2.0","id":%s,"error":{"code":-32602,"message":"Unknown tool"}}\n' "$id"
          ;;
      esac
      ;;
    *)
      printf '{"jsonrpc":"2.0","id":%s,"error":{"code":-32601,"message":"Method not found"}}\n' "$id"
      ;;
  esac
done
