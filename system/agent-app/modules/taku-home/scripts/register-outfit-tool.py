#!/usr/bin/env python3
"""Register the signed Home APK's local try-on tool with the on-device Agent."""

import argparse
import json
import os
import shlex
import subprocess

SERVER = "taku_outfit"
TOOL = "try_on_outfit"
# Transport only. Android's trusted ContentProvider handles MCP, authorization and
# the typed tool. The line is one quoted argument, never a command or file name.
LAUNCH = """set -e
while IFS= read -r line; do
  raw=$(/system/bin/content call --uri content://org.agentos.agent.home-assistant --method assistant/outfit-mcp --arg "$line" </dev/null)
  case "$raw" in
    'Result: Bundle[{mcp='*'}]') body=${raw#*mcp=}; printf '%s\\n' "${body%??}" ;;
    'Result: Bundle[{}]'|'Result: Bundle[EMPTY_PARCEL]') ;;
    *) exit 1 ;;
  esac
done"""


def shell(serial, *argv, data=None):
    proc = subprocess.run([os.environ.get("ADB", "adb"), "-s", serial, "shell", "-T",
                           shlex.join(argv)], input=data, capture_output=True, text=True,
                          timeout=60, check=True)
    return proc.stdout.strip()


def gateway(serial, method, params):
    raw = shell(serial, "content", "call", "--uri", "content://org.agentos.assistant.open-access",
                "--method", method, "--arg", json.dumps(params, separators=(",", ":")))
    envelope = json.JSONDecoder().raw_decode(raw.split("result=", 1)[1])[0]
    if not envelope.get("ok"):
        raise RuntimeError(f"{method} failed: {envelope.get('code')}")
    if "resultUri" in envelope:
        uri = envelope["resultUri"]
        if not uri.startswith("content://org.agentos.assistant.open-access/result/"):
            raise RuntimeError("Unexpected result authority")
        payload = json.loads(shell(serial, "content", "read", "--uri", uri))
        return payload.get("result", payload)
    return envelope.get("result", {})


def installed(serial, repair=False):
    params = {"limit": 50, "detail": "toolsAndAuthOnly"}
    while True:
        page = gateway(serial, "mcpServerStatus/list", params)
        for item in page["data"]:
            if item["name"] == SERVER:
                if TOOL not in item["tools"]:
                    if repair:
                        return False
                    raise RuntimeError("Existing taku_outfit registration did not export try_on_outfit")
                return True
        if not page.get("nextCursor"):
            return False
        params["cursor"] = page["nextCursor"]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--check", action="store_true", help="Only check discovery")
    mode.add_argument("--repair", action="store_true", help="Replace an unavailable taku_outfit registration")
    args = parser.parse_args()
    serial = args.serial
    if shell(serial, "am", "get-current-user") != "0":
        raise RuntimeError("Only Android user 0 is supported")
    output = shell(serial, "/system/bin/sh", "-c", LAUNCH,
                   data='{"jsonrpc":"2.0","method":"notifications/initialized"}\n'
                        '{"jsonrpc":"2.0","id":1,"method":"tools/list"}\n')
    if [t["name"] for t in json.loads(output)["result"]["tools"]] != [TOOL]:
        raise RuntimeError("Home APK lacks the native outfit tool")
    if not installed(serial, repair=args.repair):
        if args.check:
            raise RuntimeError("Tool is not registered")
        # The runtime inherits a restricted environment. Pass only Android's
        # runtime paths required for the platform content client.
        names = ["ANDROID_ROOT", "ANDROID_DATA", "ANDROID_ART_ROOT", "ANDROID_I18N_ROOT",
                 "ANDROID_TZDATA_ROOT", "BOOTCLASSPATH", "DEX2OATBOOTCLASSPATH"]
        env = {name: shell(serial, "printenv", name) for name in names}
        config = {"command": "/system/bin/sh", "args": ["-c", LAUNCH], "env": env, "enabled": True}
        gateway(serial, "config/value/write", {"keyPath": "mcp_servers." + SERVER,
                                              "mergeStrategy": "replace", "value": config})
        gateway(serial, "config/mcpServer/reload", {})
        if not installed(serial):
            raise RuntimeError("Registration was not visible to the Agent")
    print("Verified local MCP tool taku_outfit.try_on_outfit")


if __name__ == "__main__":
    main()
