#!/usr/bin/env python3
"""Inspect or explicitly apply the exact Pixel 9 framework camera integration."""
from __future__ import annotations
import argparse
import hashlib
import json
from pathlib import Path
import subprocess

HERE = Path(__file__).resolve().parent
PIPELINE = HERE.parents[1]
CAMERA_SERVICE = Path("services/camera/libcameraservice")
DESTINATION = CAMERA_SERVICE / "utils"
HOOK_FILES = (
    "Android.bp",
    "CameraService.cpp",
    "common/Camera2ClientBase.cpp",
    "device3/Camera3Device.cpp",
    "device3/Camera3Device.h",
    "device3/Camera3OutputStream.cpp",
    "device3/Camera3OutputStream.h",
)
HOOK_MARKERS = (b"TakuPixel", b"taku_pixel", b"TakuAiBridge", b'"taku-pixel"')


def sha(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def safe_child(root: Path, relative: Path) -> Path:
    if relative.is_absolute() or ".." in relative.parts:
        raise ValueError("Unsafe integration path")
    current = root
    for part in relative.parts:
        current = current / part
        if current.is_symlink():
            raise ValueError("Symlinked integration path; preserving it")
    return current


def overlays() -> dict[str, Path]:
    return {
        "TakuPixelCamera.cpp": HERE / "TakuPixelCamera.cpp",
        "TakuPixelCamera.h": HERE / "TakuPixelCamera.h",
        "TakuPixelFrameAdapter.h": HERE / "TakuPixelFrameAdapter.h",
        "TakuPixelStreamPolicy.h": HERE.parent / "native/TakuPixelStreamPolicy.h",
        "TakuAiBridge.cpp": PIPELINE / "ai-effect/native/TakuAiBridge.cpp",
        "TakuAiBridge.h": PIPELINE / "ai-effect/native/TakuAiBridge.h",
        "TakuYuvLayout.h": PIPELINE / "ai-effect/native/TakuYuvLayout.h",
    }


def has_integration(framework: Path) -> bool:
    """Detect bridge residue without depending on the opt-in compatibility lock."""
    if framework.is_symlink():
        raise ValueError("Symlinked frameworks/av checkout")
    if any(safe_child(framework, DESTINATION / name).exists() for name in overlays()):
        return True
    for name in HOOK_FILES:
        path = safe_child(framework, CAMERA_SERVICE / name)
        if path.is_file():
            data = path.read_bytes()
            if any(marker in data for marker in HOOK_MARKERS):
                return True
    return False


def inspect(framework: Path, verify_commit: bool = True) -> dict:
    lock = json.loads((HERE / "upstream-lock.json").read_text())
    if sha(HERE / "pixel-camera-framework.patch") != lock["patchSha256"]:
        raise ValueError("Framework patch differs from its reviewed lock")
    if framework.is_symlink() or not framework.is_dir():
        raise ValueError("Expected a real frameworks/av checkout")
    if verify_commit:
        head = subprocess.check_output(
            ["git", "-C", str(framework), "rev-parse", "HEAD"], text=True).strip()
        if head != lock["commit"]:
            raise ValueError("frameworks/av commit differs from the Pixel 9 baseline")
    states = []
    for item in lock["files"]:
        path = safe_child(framework, Path(item["path"]))
        if path.is_symlink() or not path.is_file():
            raise ValueError("Missing or symlinked framework input: " + item["path"])
        actual = sha(path)
        if actual == item["beforeSha256"]:
            states.append("original")
        elif actual == item["afterSha256"]:
            states.append("patched")
        else:
            raise ValueError("Framework input differs; preserving it: " + item["path"])
    if len(set(states)) != 1:
        raise ValueError("Partially applied framework patch; preserve and inspect")
    files = []
    for name, source in overlays().items():
        if source.is_symlink() or not source.is_file():
            raise ValueError("Missing integration source: " + name)
        destination = safe_child(framework, DESTINATION / name)
        if destination.is_symlink() or destination.exists() and (
                not destination.is_file() or sha(destination) != sha(source)):
            raise ValueError("Existing integration input differs; preserving it: " + name)
        files.append({"source": str(source), "destination": str(DESTINATION / name),
                      "sha256": sha(source), "bytes": source.stat().st_size})
    if states[0] == "original":
        subprocess.run(["git", "-C", str(framework), "apply", "--check",
                        str(HERE / "pixel-camera-framework.patch")], check=True)
    return {"schema": "taku.pixel-camera-framework.integration.v1",
            "frameworkCommit": lock["commit"], "state": states[0],
            "frameworkCommitVerified": verify_commit,
            "patchSha256": lock["patchSha256"], "overlays": files,
            "androidBuildVerified": False, "physicalDeviceVerified": False}


def apply(framework: Path, verify_commit: bool = True) -> dict:
    report = inspect(framework, verify_commit)
    # Inspect every destination before the first mutation; never overwrite a
    # different file, native binary, vendor APEX, image, signing key, or device.
    if report["state"] == "original":
        subprocess.run(["git", "-C", str(framework), "apply",
                        str(HERE / "pixel-camera-framework.patch")], check=True)
    for name, source in overlays().items():
        destination = safe_child(framework, DESTINATION / name)
        if not destination.exists():
            with destination.open("xb") as stream:
                stream.write(source.read_bytes())
    report["state"] = "patched"
    return report


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source-root", required=True, type=Path)
    parser.add_argument("--apply", action="store_true", help="Without this flag, inspect only")
    args = parser.parse_args()
    framework = args.source_root / "frameworks/av"
    report = apply(framework) if args.apply else inspect(framework)
    print(json.dumps(report, indent=2))


if __name__ == "__main__":
    main()
