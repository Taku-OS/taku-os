# SPDX-License-Identifier: Apache-2.0
"""Device checks of dedicated NSH windows, launched by the paired Taku Assistant."""
import base64
import json
import os
import shlex
import subprocess
import time
import uuid

from examples import EXAMPLES, REPO, project_files

ADB = os.environ.get("ADB", "adb")
SERIAL = os.environ.get("ANDROID_SERIAL", "emulator-5680")
ASSISTANT = "org.agentos.assistant.open-access"
HOST = "org.agentos.nshgenui.host"


def adb(*args, stdin=None):
    res = subprocess.run([ADB, "-s", SERIAL, *args], input=stdin, capture_output=True, text=True)
    if res.returncode != 0:
        raise RuntimeError(f"adb {' '.join(args)} failed: {res.stderr.strip()} {res.stdout.strip()}")
    return res.stdout.strip()


def call_provider(authority, method, payload=None):
    # The font example exceeds the adb shell command length. Pipe JSON without a PTY or device file.
    body = json.dumps(payload if payload is not None else {}, separators=(",", ":"))
    command = f'content call --uri content://{authority} --method {shlex.quote(method)} --arg "$(cat)"'
    out = adb("shell", "-T", command, stdin=body)
    _, found, raw = out.partition("result=")
    if not found:
        raise RuntimeError(f"Unexpected output from {authority}/{method}: {out}")
    data, _ = json.JSONDecoder().raw_decode(raw.lstrip())
    if not data.get("ok"):
        raise RuntimeError(f"{authority}/{method} failed: {data}")
    return data["result"]


def load_example(name):
    files = {}
    assets = {}
    for rel, p in project_files(EXAMPLES / name).items():
        if p.suffix.lower() in {".svg", ".png", ".jpg", ".jpeg", ".webp", ".ttf", ".otf", ".woff2"}:
            assets[rel] = base64.b64encode(p.read_bytes()).decode("ascii")
        else:
            files[rel] = p.read_text(encoding="utf-8")
    return files, assets


def submit_example(name, ref_prefix, params=None, *, cold=False):
    files, assets = load_example(name)
    run_id = uuid.uuid4().hex
    if cold:
        # Assistant derives the cache key from the source, independently of the request ID.
        files["App.tsx"] += f"\n// Cold compile {run_id}\n"
    build = call_provider(ASSISTANT, "genui/builds/submit", {
        "requestId": run_id,
        "presentationRef": f"{ref_prefix}:{run_id}",
        "expectedProjectRevision": 0,
        "project": {"purpose": name, "entry": "App.tsx", "files": files, "assets": assets},
        "params": params or {},
    })
    if build["state"] != "compiled":
        raise RuntimeError(f"{name} did not compile: {build}")
    return build


def send(build, method, message):
    """Calls the render host for the view that shows this very build; it sends nothing to any other."""
    target = {field: build[field] for field in ("presentationRef", "projectId", "projectRevision", "artifactKey", "buildId")}
    return call_provider(HOST, method, {**target, **message})


def open_and_wait(build, timeout_s=10.0):
    # A direct am start hides the launch UID from the isolated Activity. Assistant shares its
    # identity with RenderActivity and owns the binding (including params) for this build.
    ref = build["presentationRef"]
    opened = call_provider(ASSISTANT, "genui/builds/open", {"buildId": build["buildId"]})
    if opened.get("status") != "opening" or opened.get("presentationRef") != ref:
        raise RuntimeError(f"Unexpected open result: {opened}")
    deadline = time.monotonic() + timeout_s
    last = None
    while time.monotonic() < deadline:
        last = call_provider(HOST, "view/get", {"presentationRef": ref})
        if last.get("buildId") == build["buildId"]:
            if last.get("mountOutcome") == "failed":
                raise RuntimeError(f"View failed to mount: {last}")
            if (last.get("mountOutcome") == "mounted" and last.get("visible")
                    and last.get("firstFrameMs", -1) >= 0 and last.get("stateRevision", 0) > 0):
                return last
        time.sleep(0.4)
    raise RuntimeError(f"Timed out waiting for mount of {ref}: {last}")
