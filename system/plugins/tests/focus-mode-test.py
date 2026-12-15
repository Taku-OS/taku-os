#!/usr/bin/env python3
"""Offline protocol test for examples/godmode/focus-mode.

Android's `settings` and `cmd` are replaced by small stubs that keep the
Do Not Disturb state in a temporary file, so this runs without a device.
"""
import json
import os
import pathlib
import subprocess
import tempfile

root = pathlib.Path(__file__).resolve().parents[3]
plugin = root / "examples/godmode/focus-mode"
manifest = json.loads((plugin / "manifest.json").read_text())

assert manifest["id"] == "org.taku.focus-mode"
assert manifest["type"] == "tool-provider"
assert manifest["mcp"]["command"] == "/system/bin/sh"
assert manifest["mcp"]["args"] == ["server.sh"]
assert manifest["skills"] == ["skills/focus-mode/SKILL.md"]
assert (plugin / manifest["skills"][0]).is_file()

with tempfile.TemporaryDirectory() as tmp:
    bin_dir = pathlib.Path(tmp)
    state = bin_dir / "zen_mode"
    state.write_text("0")
    (bin_dir / "settings").write_text(f'#!/bin/sh\n[ "$1 $2 $3" = "get global zen_mode" ] && cat "{state}"\n')
    (bin_dir / "cmd").write_text(
        f'#!/bin/sh\n[ "$1 $2" = "notification set_dnd" ] || exit 1\n'
        f'case "$3" in on) echo 1 > "{state}" ;; off) echo 0 > "{state}" ;; *) exit 1 ;; esac\n'
    )
    for stub in ("settings", "cmd"):
        (bin_dir / stub).chmod(0o755)

    def call(requests):
        process = subprocess.run(
            ["/bin/sh", str(plugin / "server.sh")],
            input="\n".join(json.dumps(item) for item in requests) + "\n",
            text=True,
            capture_output=True,
            timeout=15,
            check=True,
            env={**os.environ, "PATH": f"{bin_dir}:{os.environ['PATH']}"},
        )
        return [json.loads(line) for line in process.stdout.splitlines() if line.strip()]

    def tool(id_, name, arguments):
        return {"jsonrpc": "2.0", "id": id_, "method": "tools/call", "params": {"name": name, "arguments": arguments}}

    replies = call([
        {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2024-11-05", "capabilities": {}, "clientInfo": {"name": "focus-mode-test", "version": "1"}}},
        {"jsonrpc": "2.0", "method": "notifications/initialized", "params": {}},
        {"jsonrpc": "2.0", "id": 2, "method": "tools/list", "params": {}},
        tool(3, "get_focus_mode", {}),
        tool(4, "set_focus_mode", {"enabled": True}),
        tool(5, "get_focus_mode", {}),
        tool(6, "set_focus_mode", {"enabled": False}),
        tool(7, "unknown_tool", {}),
        {"jsonrpc": "2.0", "id": 8, "method": "resources/list", "params": {}},
    ])

    assert [reply["id"] for reply in replies] == [1, 2, 3, 4, 5, 6, 7, 8]
    assert replies[0]["result"]["serverInfo"]["name"] == "taku-focus-mode"
    tools = {item["name"]: item for item in replies[1]["result"]["tools"]}
    assert set(tools) == {"get_focus_mode", "set_focus_mode"}
    assert tools["set_focus_mode"]["inputSchema"]["required"] == ["enabled"]
    assert replies[2]["result"]["structuredContent"] == {"doNotDisturb": "off"}
    assert tools["get_focus_mode"]["annotations"] == {"readOnlyHint": True}
    assert tools["set_focus_mode"]["annotations"] == {"readOnlyHint": False, "destructiveHint": False, "idempotentHint": True}
    assert replies[3]["result"]["structuredContent"] == {"requested": "on", "doNotDisturb": "on"}
    assert replies[3]["result"]["isError"] is False
    assert replies[4]["result"]["structuredContent"] == {"doNotDisturb": "on"}
    assert replies[5]["result"]["structuredContent"] == {"requested": "off", "doNotDisturb": "off"}
    assert replies[5]["result"]["isError"] is False
    assert replies[6]["error"]["code"] == -32602
    assert replies[7]["error"]["code"] == -32601
    assert state.read_text().strip() == "0"

    # Invalid arguments are rejected and never switch Do Not Disturb off.
    state.write_text("1")
    invalid = [{}, {"enabled": "true"}, {"enabled": 1}, {"enabled": None}, {"Enabled": True}, {"enabled": {"enabled": True}}, {"enabled": True, "extra": 1}]
    replies = call([tool(index, "set_focus_mode", arguments) for index, arguments in enumerate(invalid, 1)])
    assert [reply["error"]["code"] for reply in replies] == [-32602] * len(invalid)
    assert state.read_text() == "1"

    # An "enabled" outside the arguments object does not count.
    outside = tool(1, "set_focus_mode", {})
    outside["params"]["_meta"] = {"enabled": True}
    assert call([outside])[0]["error"]["code"] == -32602
    assert state.read_text() == "1"

    # A command that fails, and one that succeeds without changing anything, are both errors.
    state.write_text("0")
    for exit_code in (1, 0):
        (bin_dir / "cmd").write_text(f"#!/bin/sh\nexit {exit_code}\n")
        result = call([tool(1, "set_focus_mode", {"enabled": True})])[0]["result"]
        assert result["isError"] is True
        assert result["structuredContent"] == {"requested": "on", "doNotDisturb": "off"}

    # A change that lands late is still picked up.
    (bin_dir / "cmd").write_text(f'#!/bin/sh\n(sleep 1; echo 1 > "{state}") >/dev/null 2>&1 &\n')
    result = call([tool(1, "set_focus_mode", {"enabled": True})])[0]["result"]
    assert result["isError"] is False
    assert result["structuredContent"] == {"requested": "on", "doNotDisturb": "on"}

print("PASS: Focus Mode plugin protocol")
