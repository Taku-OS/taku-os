#!/usr/bin/env python3
"""Build and replace a standalone L3 APK, preserving app data."""
import argparse
import fcntl
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import time
from pathlib import Path
from typing import NamedTuple, Optional

ROOT = Path(__file__).resolve().parents[1]


class Component(NamedTuple):
    package: str
    builder: tuple
    artifact: str
    env: dict = {}
    # Builder honours this variable as its versionCode; set it to the installed
    # code so manifests without a fixed versionCode never become a downgrade.
    version_env: Optional[str] = None


# Pure APK components only: every entry builds one signed APK that Android installs
# as a data-partition update of the same package. Native sidecars, init services,
# jars and framework modules are L2/L1 work and are deliberately absent.
COMPONENTS = {
    "agent-app": Component("org.agentos.agent", ("system/agent-app/scripts/build-android.sh",),
                           "system/agent-app/out/TakuAgent.apk"),
    "assistant": Component("org.agentos.assistant", ("system/assistant/build.sh", "--apk-only"),
                           "system/assistant/out/AgentOSAssistant.apk"),
    "audio-engine": Component("org.agentos.audio", ("system/audio-engine/build.sh",),
                              "system/audio-engine/out/TakuAudioEngine.apk"),
    "memory": Component("org.agentos.memory", ("system/memory/build.sh",),
                        "system/memory/out/TakuMemory.apk", version_env="TAKU_MEMORY_VERSION_CODE"),
    "notebook": Component("org.agentos.memory", ("system/memory/build.sh",),
                          "system/memory/out/TakuMemory.apk", version_env="TAKU_MEMORY_VERSION_CODE"),
    # The ROM variant relies on /system_ext JNI sidecars; a data update must carry
    # its own extractable libraries, so push the standalone packaging.
    "inputmethod": Component("org.agentos.inputmethod", ("system/inputmethod/build.sh", "arm64-v8a"),
                             "out/inputmethod/TakuInputMethod-arm64-v8a.apk",
                             {"TAKU_IME_ROM_PREINSTALL": "0"}),
    "surfaces": Component("org.agentos.surfaces", ("system/surfaces/build.sh",),
                          "system/surfaces/out/TakuSurfaces.apk"),
    "desktop-widgets/clock": Component("org.taku.widgets", ("system/desktop-widgets/build.sh",),
                                       "system/desktop-widgets/out/TakuClock.apk"),
    "desktop-widgets/weather": Component("org.taku.weather", ("system/desktop-widgets/build.sh",),
                                         "system/desktop-widgets/out/TakuWeather.apk"),
    "environment-signals/arrival": Component(
        "org.agentos.environment.arrival", ("system/environment-signals/arrival/build.sh",),
        "system/environment-signals/arrival/out/TakuArrival.apk"),
    "plugins": Component("org.taku.plugins.ui", ("system/plugins/build-android.sh",),
                         "system/plugins/out/TakuGodMode.apk",
                         version_env="TAKU_GODMODE_VERSION_CODE"),
}
SYSTEM_PREFIXES = ("/system/", "/system_ext/", "/product/", "/vendor/", "/odm/")


def run(*args, capture=True, env=None):
    return subprocess.run(args, cwd=ROOT, check=True, text=True,
                          env=None if env is None else {**os.environ, **env},
                          stdout=subprocess.PIPE if capture else None).stdout


def android_tools():
    output = run("bash", "-ec", 'source scripts/android-env.sh; printf "%s\\n" "$ADB" "$TOOLS" "$JDK"')
    adb, tools, jdk = output.splitlines()
    os.environ["JAVA_HOME"] = jdk
    return adb, Path(tools)


def checksum(apk):
    digest = hashlib.sha256()
    with apk.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def inspect(apk, package, tools):
    badging = run(tools / "aapt2", "dump", "badging", apk)
    identity = re.search(r"^package: name='([^']+)' versionCode='([0-9]+)'", badging, re.M)
    if not identity or identity[1] != package or int(identity[2]) < 1:
        raise ValueError(f"Invalid package or versionCode in {apk}; expected {package}")
    report = run(tools / "apksigner", "verify", "--print-certs", apk)
    signers = sorted(re.findall(r"^Signer #\d+ certificate SHA-256 digest: ([a-fA-F0-9]{64})$",
                                report, re.M))
    if not signers:
        raise ValueError(f"No verified signing certificate in {apk}")
    return {"versionCode": int(identity[2]), "signers": signers, "sha256": checksum(apk)}


def installed_path(adb, package):
    paths = run(*adb, "shell", "pm", "path", "--user", "0", package).splitlines()
    if len(paths) != 1 or not paths[0].startswith("package:/"):
        raise ValueError(f"{package} must already be installed as a single APK for user 0")
    return paths[0].removeprefix("package:")


def pull(adb, package, target):
    path = installed_path(adb, package)
    run(*adb, "pull", path, target)
    return path


def restore_system(args, adb, package, started):
    """Drop every data-partition update and fall back to the image's own APK."""
    current = installed_path(adb, package)
    if current.startswith(SYSTEM_PREFIXES):
        print(f"{package} already runs from the system image at {current}; nothing to remove")
        return
    output = run(*adb, "shell", "pm", "uninstall-system-updates", package)
    if "Success" not in output:
        raise ValueError(f"pm uninstall-system-updates failed: {output.strip()}")
    current = installed_path(adb, package)
    if not current.startswith(SYSTEM_PREFIXES):
        raise ValueError(f"{package} still resolves to {current} after removing updates")
    print(f"{package} restored to system image copy {current} "
          f"after {time.monotonic() - started:.2f}s")


def require_notebook_bridge(adb):
    # Replacing an APK changes the code for every user, including stopped profiles.
    users = re.findall(r"UserInfo\{(\d+):", run(*adb, "shell", "pm", "list", "users"))
    if not users:
        raise ValueError("Cannot determine Android users before the Memory upgrade")
    package = "org.agentos.notebook"
    details = run(*adb, "shell", "dumpsys", "package", package)
    for user in users:
        packages = run(*adb, "shell", "pm", "list", "packages", "-u", "--user", user, package)
        if "package:" + package not in packages.splitlines():
            continue
        state = re.search(rf"User {user}: (.*installed=.*)", details)
        version = re.search(r"versionCode=(\d+)", details)
        if not (state and "installed=true" in state[1] and "hidden=false" in state[1]
                and re.search(r"\benabled=[01]\b", state[1]) and version and int(version[1]) >= 53
                and "[org.agentos.notebook.transfer]:" in details):
            raise ValueError(f"User {user} requires the enabled signed Notebook transfer APK "
                             "before installing Memory. See system/notebook/transfer/README.md")


def deploy(args, started):
    component = COMPONENTS[args.component]
    package, builder, artifact = component.package, component.builder, component.artifact
    backup = args.backup_dir.resolve()
    saved = backup / "previous.apk"
    manifest = backup / "backup.json"
    if args.dry_run:
        if args.restore_system:
            print(f"Would run pm uninstall-system-updates {package} on {args.serial} "
                  f"and confirm it resolves to the system image")
        elif args.rollback:
            print(f"Would verify {saved} for {package} and restore it on {args.serial} with adb install -r")
        else:
            how = f"reuse {artifact}" if args.no_build else f"build with {' '.join(builder)}"
            print(f"Would {how}, verify {artifact}, back up {package} from "
                  f"{args.serial} to {backup}, and replace it with adb install -r")
        return

    adb_path, tools = android_tools()
    adb = (adb_path, "-s", args.serial)
    if args.restore_system:
        restore_system(args, adb, package, started)
        return
    if package == "org.agentos.memory" and not args.rollback:
        require_notebook_bridge(adb)
    if args.rollback:
        candidate = saved
        metadata = json.loads(manifest.read_text())
        expected = inspect(candidate, package, tools)
        if metadata != {"serial": args.serial, "package": package, **expected}:
            raise ValueError("Backup metadata, APK, or target does not match")
    elif backup.exists():
        raise ValueError(f"Backup directory already exists: {backup}")

    timings = {}
    with tempfile.TemporaryDirectory(prefix="taku-l3-") as directory:
        current = Path(directory) / "current.apk"
        pull(adb, package, current)
        installed = inspect(current, package, tools)
        if not args.rollback:
            phase = time.monotonic()
            if not args.no_build:
                env = dict(component.env)
                if component.version_env:
                    env[component.version_env] = str(installed["versionCode"])
                run("bash", *builder, capture=False, env=env)
            timings["build"] = time.monotonic() - phase
            candidate = ROOT / artifact
            expected = inspect(candidate, package, tools)
        if expected["signers"] != installed["signers"]:
            raise ValueError("Candidate and installed APK signing certificates differ")
        downgrade = expected["versionCode"] < installed["versionCode"]
        if downgrade and not args.rollback:
            raise ValueError("Push would downgrade versionCode; use a newer build")
        if not args.rollback:
            backup.mkdir(mode=0o700, parents=True, exist_ok=False)
            with saved.open("xb") as output, current.open("rb") as source:
                shutil.copyfileobj(source, output)
            if checksum(saved) != installed["sha256"]:
                raise ValueError("Backup checksum mismatch")
            manifest.write_text(json.dumps({"serial": args.serial, "package": package,
                                            **installed}, indent=2) + "\n")
            print(f"Backup saved to {backup}", flush=True)

        flags = ["-r", "--user", "0"]
        if downgrade:
            flags.append("-d")
        phase = time.monotonic()
        run(*adb, "install", *flags, candidate, capture=False)
        visible = Path(directory) / "visible.apk"
        pull(adb, package, visible)
        if checksum(visible) != expected["sha256"]:
            raise ValueError("Installed APK readback differs from the requested APK")
        timings["install_and_readback"] = time.monotonic() - phase
        elapsed = time.monotonic() - started
        print(f"{package} versionCode={expected['versionCode']} visible to package manager "
              f"after {elapsed:.2f}s (including installed APK readback)")
        print("TIMING " + json.dumps({"component": args.component, "package": package,
                                      "rollback": args.rollback, "total": round(elapsed, 3),
                                      **{k: round(v, 3) for k, v in timings.items()}}))

def main():
    started = time.monotonic()
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("component", choices=COMPONENTS)
    parser.add_argument("--serial", required=True, help="explicit adb serial")
    parser.add_argument("--backup-dir", type=Path)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--rollback", action="store_true",
                      help="reinstall the APK saved in --backup-dir")
    mode.add_argument("--restore-system", action="store_true",
                      help="remove data-partition updates (pm uninstall-system-updates)")
    mode.add_argument("--no-build", action="store_true",
                      help="push the existing build artifact without rebuilding it")
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args()
    if not re.fullmatch(r"[A-Za-z0-9_][A-Za-z0-9_.:\[\]-]*", args.serial):
        parser.error("invalid adb serial")
    if args.backup_dir is None and not args.restore_system:
        parser.error("--backup-dir is required unless --restore-system is used")
    if args.backup_dir is None:
        args.backup_dir = ROOT / "out/l3-backups/unused"
    try:
        if args.dry_run:
            deploy(args, started)
        else:
            lock_path = ROOT / "out/l3-apk.lock"
            lock_path.parent.mkdir(exist_ok=True)
            with lock_path.open("a") as lock:
                fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
                deploy(args, started)
    except BlockingIOError:
        parser.exit(1, "Another L3 APK operation is running in this checkout\n")
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        parser.exit(1, f"{error}\n")


if __name__ == "__main__":
    main()
