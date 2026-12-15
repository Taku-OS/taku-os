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

# Parses one JSON-RPC request and prints "<action> <raw id>". The whole line must be
# valid JSON with no repeated keys, and each value is looked up by its exact path, so
# text elsewhere in the message cannot select a method, a tool or a state.
PARSER='
function fail() { bad = 1; return "" }
function skip() { sub(/^[ \t\r\n]+/, "", rest) }
function take(text) {
  skip()
  if (substr(rest, 1, length(text)) != text) return 0
  rest = substr(rest, length(text) + 1)
  return 1
}
function hex(digits,  i, n) {
  n = 0
  for (i = 1; i <= 4; i++) n = n * 16 + index("0123456789abcdef", substr(digits, i, 1)) - 1
  return n
}
# Reads a string and returns it decoded. Escapes outside printable ASCII stay as written.
function text(  out, c, n) {
  if (!take("\"")) return fail()
  out = ""
  while (rest != "") {
    c = substr(rest, 1, 1)
    if (c == "\"") { rest = substr(rest, 2); return out }
    if (index(control, c)) return fail()
    if (c != "\\") { out = out c; rest = substr(rest, 2); continue }
    c = substr(rest, 2, 1)
    if (c == "u") {
      c = tolower(substr(rest, 3, 4))
      if (c !~ /^[0-9a-f][0-9a-f][0-9a-f][0-9a-f]$/) return fail()
      n = hex(c)
      out = out (n >= 32 && n < 127 ? sprintf("%c", n) : "\\u" c)
      rest = substr(rest, 7)
    } else {
      if (c == "" || !index("\"\\/bfnrt", c)) return fail()
      out = out (index("\"\\/", c) ? c : "\\" c)
      rest = substr(rest, 3)
    }
  }
  return fail()
}
# Records the type, raw text, decoded value and member count of everything under path.
function value(path,  c, key, start, n) {
  skip()
  start = rest
  c = substr(rest, 1, 1)
  n = 0
  if (c == "{") {
    type[path] = "object"
    take("{")
    if (!take("}")) {
      do {
        key = text()
        if (bad || !take(":")) return fail()
        if ((path SEP key) in type) return fail()
        value(path SEP key)
        if (bad) return
        n++
      } while (take(","))
      if (!take("}")) return fail()
    }
  } else if (c == "[") {
    type[path] = "array"
    take("[")
    if (!take("]")) {
      do {
        value(path SEP n)
        if (bad) return
        n++
      } while (take(","))
      if (!take("]")) return fail()
    }
  } else if (c == "\"") {
    type[path] = "string"
    val[path] = text()
  } else if (match(rest, /^(true|false|null)/)) {
    val[path] = substr(rest, 1, RLENGTH)
    type[path] = val[path] == "null" ? "null" : "boolean"
    rest = substr(rest, RLENGTH + 1)
  } else if (match(rest, /^-?(0|[1-9][0-9]*)([.][0-9]+)?([eE][-+]?[0-9]+)?/)) {
    type[path] = "number"
    rest = substr(rest, RLENGTH + 1)
  } else return fail()
  size[path] = n
  raw[path] = substr(start, 1, length(start) - length(rest))
}
function action(  method, params, args, tool) {
  method = val[SEP "method"]
  if (method == "initialize") return "initialize"
  if (method == "tools/list") return "list"
  if (method != "tools/call") return "unknown-method"
  params = SEP "params"
  args = params SEP "arguments"
  tool = params SEP "name"
  if (type[params] != "object" || type[tool] != "string") return "unknown-tool"
  if (val[tool] == "get_focus_mode") {
    if (!(args in type) || (type[args] == "object" && size[args] == 0)) return "get"
    return "bad-get"
  }
  if (val[tool] != "set_focus_mode") return "unknown-tool"
  if (type[args] != "object" || size[args] != 1 || type[args SEP "enabled"] != "boolean") return "bad-set"
  return val[args SEP "enabled"] == "true" ? "on" : "off"
}
BEGIN {
  SEP = sprintf("%c", 1)
  for (i = 1; i < 32; i++) control = control sprintf("%c", i)
}
{
  rest = $0
  value("")
  skip()
  id = SEP "id"
  if (bad || rest != "") print "malformed null"
  else if (type[""] != "object" || val[SEP "jsonrpc"] != "2.0" || type[SEP "method"] != "string") print "invalid null"
  else if (!(id in type)) print "notification null"
  else if (type[id] != "number" && type[id] != "string") print "invalid null"
  else print action(), raw[id]
  exit
}'

error() { # id, code, message
  printf '{"jsonrpc":"2.0","id":%s,"error":{"code":%s,"message":"%s"}}\n' "$1" "$2" "$3"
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
  [ -n "$line" ] || continue
  request=$(printf '%s\n' "$line" | awk "$PARSER" 2>/dev/null)
  id=${request#* }

  case "${request%% *}" in
    notification) ;;
    initialize)
      printf '{"jsonrpc":"2.0","id":%s,"result":{"protocolVersion":"2024-11-05","capabilities":{"tools":{}},"serverInfo":{"name":"taku-focus-mode","version":"1.0.0"}}}\n' "$id"
      ;;
    list)
      printf '{"jsonrpc":"2.0","id":%s,"result":{"tools":[{"name":"get_focus_mode","description":"Read whether Do Not Disturb (Focus Mode) is on or off.","inputSchema":{"type":"object","properties":{},"additionalProperties":false},"annotations":{"readOnlyHint":true}},{"name":"set_focus_mode","description":"Turn Do Not Disturb (Focus Mode) on or off. Returns the real state read back from the system.","inputSchema":{"type":"object","properties":{"enabled":{"type":"boolean","description":"true to turn Do Not Disturb on, false to turn it off"}},"required":["enabled"],"additionalProperties":false},"annotations":{"readOnlyHint":false,"destructiveHint":false,"idempotentHint":true}}]}}\n' "$id"
      ;;
    get) s=$(state); reply "$id" "Do Not Disturb is $s." "$s" ;;
    on) set_focus_mode "$id" on ;;
    off) set_focus_mode "$id" off ;;
    bad-get) error "$id" -32602 "get_focus_mode takes no arguments" ;;
    bad-set) error "$id" -32602 "enabled must be true or false" ;;
    unknown-tool) error "$id" -32602 "Unknown tool" ;;
    unknown-method) error "$id" -32601 "Method not found" ;;
    malformed) error null -32700 "Malformed JSON or repeated key" ;;
    invalid) error null -32600 "Invalid request" ;;
    *) error null -32603 "Could not parse the request" ;;
  esac
done
