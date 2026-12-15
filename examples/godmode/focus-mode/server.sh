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

# Prints "on" or "off" only when the arguments object is exactly {"enabled": true|false}.
requested_state() { # request line
  args=$(printf '%s' "$1" | sed -n 's/.*"arguments"[[:space:]]*:[[:space:]]*\({[^{}]*}\).*/\1/p' | tr -d '[:space:]')
  case "$args" in
    '{"enabled":true}') echo "on" ;;
    '{"enabled":false}') echo "off" ;;
  esac
}

set_reply() { # id, requested, state, isError, text
  printf '{"jsonrpc":"2.0","id":%s,"result":{"content":[{"type":"text","text":"%s"}],"structuredContent":{"requested":"%s","doNotDisturb":"%s"},"isError":%s}}\n' "$1" "$5" "$2" "$3" "$4"
}

set_focus_mode() { # id, requested
  if ! cmd notification set_dnd "$2" >/dev/null 2>&1; then
    s=$(state)
    set_reply "$1" "$2" "$s" true "The Do Not Disturb command failed. State is $s (requested $2)."
    return
  fi
  # The change is applied asynchronously: poll every 250 ms, up to 12 times (about 3 s).
  tries=0
  s=$(state)
  while [ "$s" != "$2" ] && [ "$tries" -lt 12 ]; do
    sleep 0.25
    tries=$((tries + 1))
    s=$(state)
  done
  if [ "$s" = "$2" ]; then
    set_reply "$1" "$2" "$s" false "Do Not Disturb is now $s (read back from the system)."
  else
    set_reply "$1" "$2" "$s" true "Do Not Disturb is still $s (requested $2)."
  fi
}

while IFS= read -r line; do
  id=$(printf '%s' "$line" | sed -n 's/.*"id"[[:space:]]*:[[:space:]]*\([0-9][0-9]*\).*/\1/p')
  [ -n "$id" ] || continue

  case "$line" in
    *'"initialize"'*)
      printf '{"jsonrpc":"2.0","id":%s,"result":{"protocolVersion":"2024-11-05","capabilities":{"tools":{}},"serverInfo":{"name":"taku-focus-mode","version":"1.0.0"}}}\n' "$id"
      ;;
    *'"tools/list"'*)
      printf '{"jsonrpc":"2.0","id":%s,"result":{"tools":[{"name":"get_focus_mode","description":"Read whether Do Not Disturb (Focus Mode) is on or off.","inputSchema":{"type":"object","properties":{},"additionalProperties":false},"annotations":{"readOnlyHint":true}},{"name":"set_focus_mode","description":"Turn Do Not Disturb (Focus Mode) on or off. Returns the real state read back from the system.","inputSchema":{"type":"object","properties":{"enabled":{"type":"boolean","description":"true to turn Do Not Disturb on, false to turn it off"}},"required":["enabled"],"additionalProperties":false},"annotations":{"readOnlyHint":false,"destructiveHint":false,"idempotentHint":true}}]}}\n' "$id"
      ;;
    *'"tools/call"'*)
      case "$line" in
        *'"get_focus_mode"'*)
          s=$(state); reply "$id" "Do Not Disturb is $s." "$s"
          ;;
        *'"set_focus_mode"'*)
          want=$(requested_state "$line")
          if [ -n "$want" ]; then
            set_focus_mode "$id" "$want"
          else
            printf '{"jsonrpc":"2.0","id":%s,"error":{"code":-32602,"message":"enabled must be true or false"}}\n' "$id"
          fi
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
