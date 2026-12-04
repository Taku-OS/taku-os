#!/usr/bin/env python3
"""Offline patch application and executable production frame-adapter tests."""
import argparse
import hashlib
import importlib.util
import json
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import unittest

HERE = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location("pixel_framework_apply", HERE / "apply.py")
adapter = importlib.util.module_from_spec(spec)
spec.loader.exec_module(adapter)
UPSTREAM = None


def blueprint_modules(text):
    """Read module boundaries and their direct properties; retain nested tokens."""
    tokens = [token for token in re.findall(
        r'"(?:[^"\\]|\\.)*"|//[^\n]*|/\*[\s\S]*?\*/|[A-Za-z_]\w*|[^\s]', text)
        if not token.startswith(("//", "/*"))]
    modules = {}
    index = 0
    while index + 1 < len(tokens):
        if tokens[index + 1] != "{":
            index += 1
            continue
        kind, start, depth = tokens[index], index + 2, 1
        end = start
        while depth:
            if tokens[end] == "{": depth += 1
            if tokens[end] == "}": depth -= 1
            end += 1
        body, fields, position = tokens[start:end - 1], {}, 0
        while position < len(body):
            key = body[position]
            if position + 1 >= len(body) or body[position + 1] != ":":
                raise ValueError("Expected a top-level Blueprint property")
            position += 2
            value_start, nesting = position, 0
            while position < len(body):
                token = body[position]
                if token == "," and nesting == 0: break
                if token in ("{", "[", "("): nesting += 1
                if token in ("}", "]", ")"): nesting -= 1
                position += 1
            fields[key] = tuple(body[value_start:position])
            position += 1
        if "name" in fields:
            name = json.loads(fields["name"][0])
            if name in modules: raise ValueError("Duplicate Blueprint module: " + name)
            modules[name] = (kind, fields, body)
        index = end
    return modules


class FrameworkTests(unittest.TestCase):
    def checkout(self, target):
        (target / adapter.DESTINATION).mkdir(parents=True, exist_ok=True)
        lock = json.loads((HERE / "upstream-lock.json").read_text())
        for entry in lock["files"]:
            source = UPSTREAM / entry["path"]
            self.assertEqual(adapter.sha(source), entry["beforeSha256"])
            destination = target / entry["path"]
            destination.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(source, destination)

    def test_real_frozen_patch_and_idempotence(self):
        with tempfile.TemporaryDirectory(prefix="taku-framework-patch-") as tmp:
            checkout = Path(tmp)
            self.checkout(checkout)
            self.assertFalse(adapter.has_integration(checkout))
            blueprint = checkout / "services/camera/libcameraservice/Android.bp"
            upstream_modules = blueprint_modules(blueprint.read_text())
            original = adapter.inspect(checkout, verify_commit=False)
            self.assertEqual(original["state"], "original")
            # inspect runs real git apply --check, then apply executes the actual patch.
            result = adapter.apply(checkout, verify_commit=False)
            self.assertEqual(result["state"], "patched")
            self.assertTrue(adapter.has_integration(checkout))
            modules = blueprint_modules(blueprint.read_text())
            bridge_name = "libtaku_pixel_camera_bridge"
            bridge_literal = json.dumps(bridge_name)
            service_kind, service, _ = modules["libcameraservice"]
            self.assertEqual(service_kind, "cc_library")
            self.assertEqual(service["whole_static_libs"], ("[", bridge_literal, "]"),
                             "The bridge archive must survive libcameraservice's static variant into cameraserver")
            self.assertNotIn(bridge_literal, service.get("static_libs", ()))
            bridge_kind, bridge, _ = modules[bridge_name]
            self.assertEqual(bridge_kind, "cc_library_static")
            self.assertEqual(bridge["srcs"], ("[", '"utils/TakuAiBridge.cpp"', "]"))
            self.assertEqual(bridge["cppflags"], ("[", '"-fexceptions"', "]"))
            for flag in ("-Wall", "-Wextra", "-Werror", "-Wno-pointer-bool-conversion"):
                self.assertIn(json.dumps(flag), bridge["cflags"])
            self.assertEqual(set(modules), set(upstream_modules) | {bridge_name})
            for name, (kind, fields, body) in modules.items():
                if name == bridge_name:
                    continue
                self.assertNotIn('"-fexceptions"', body, name)
                self.assertNotIn('"-Wno-pointer-bool-conversion"', body, name)
                old_kind, old_fields, _ = upstream_modules[name]
                self.assertEqual(kind, old_kind)
                for field in ("cflags", "cppflags", "defaults"):
                    self.assertEqual(fields.get(field), old_fields.get(field), (name, field))
            lock = json.loads((HERE / "upstream-lock.json").read_text())
            for entry in lock["files"]:
                self.assertEqual(adapter.sha(checkout / entry["path"]), entry["afterSha256"])
            for name, source in adapter.overlays().items():
                self.assertEqual(adapter.sha(checkout / adapter.DESTINATION / name), adapter.sha(source))
            again = adapter.apply(checkout, verify_commit=False)
            self.assertEqual(again["state"], "patched")
            subprocess.run(["git", "-C", str(checkout), "apply", "--reverse", "--check",
                            str(HERE / "pixel-camera-framework.patch")], check=True)
            for name in adapter.overlays():
                (checkout / adapter.DESTINATION / name).unlink()
            self.assertTrue(adapter.has_integration(checkout))

    def test_different_existing_source_and_overlay_are_preserved(self):
        with tempfile.TemporaryDirectory(prefix="taku-framework-preserve-") as tmp:
            checkout = Path(tmp)
            self.checkout(checkout)
            destination = checkout / adapter.DESTINATION / "TakuPixelCamera.cpp"
            destination.write_text("existing user change\n")
            with self.assertRaises(ValueError):
                adapter.apply(checkout, verify_commit=False)
            self.assertEqual(destination.read_text(), "existing user change\n")
            first = json.loads((HERE / "upstream-lock.json").read_text())["files"][0]
            self.assertEqual(adapter.sha(checkout / first["path"]), first["beforeSha256"])
            destination.unlink()
            original = checkout / first["path"]
            original.write_text("different framework input\n")
            with self.assertRaises(ValueError):
                adapter.apply(checkout, verify_commit=False)
            self.assertEqual(original.read_text(), "different framework input\n")

    def test_frame_adapter_executes(self):
        with tempfile.TemporaryDirectory(prefix="taku-framework-cpp-") as tmp:
            binary = Path(tmp) / "frame-adapter-test"
            subprocess.run(["clang++", "-std=c++17", "-pthread", "-Wall", "-Wextra", "-Werror",
                            "-I", str(HERE), str(HERE / "tests/frame_adapter_test.cpp"),
                            "-o", str(binary)], check=True)
            subprocess.run([str(binary)], check=True)

    def test_production_platform_adapter_compiles_and_executes(self):
        with tempfile.TemporaryDirectory(prefix="taku-framework-platform-") as tmp:
            root = Path(tmp)
            # Compile the actual before/after queue allocation statements, not a
            # handwritten imitation of the new set_usage callsite.
            checkout = root / "framework"
            self.checkout(checkout)
            adapter.apply(checkout, verify_commit=False)
            output_name = Path("services/camera/libcameraservice/device3/Camera3OutputStream.cpp")
            for filename, text, start_token in (
                    ("TakuQueueAllocationBefore.inc", (UPSTREAM / output_name).read_text(),
                     "    res = native_window_set_usage(mConsumer.get(), mUsage);"),
                    ("TakuQueueAllocation.inc", (checkout / output_name).read_text(),
                     "    uint64_t allocationUsage = mUsage;")):
                method = text.index("status_t Camera3OutputStream::configureConsumerQueueLocked(")
                start = text.index(start_token, method)
                end = text.index("    res = native_window_set_scaling_mode(", start)
                self.assertGreater(start, text.index("mConsumer->connect(", method))
                (root / filename).write_text(text[start:end])
            text = (checkout / output_name).read_text()
            start = text.index("    if (mTakuPixelStream && !wrongSurfaceId")
            end = text.index(" else {\n        if (mTraceFirstBuffer", start)
            (root / "TakuReturnBuffer.inc").write_text(text[start:end] + "\n")
            includes = ["binder/IBinder.h", "binder/Binder.h", "ui/Fence.h", "utils/StrongPointer.h",
                        "android-base/properties.h", "android/binder_ibinder.h",
                        "android/binder_ibinder_platform.h", "android/binder_auto_utils.h",
                        "android/binder_libbinder.h",
                        "cutils/native_handle.h", "system/graphics.h", "ui/GraphicBuffer.h",
                        "ui/GraphicBufferMapper.h", "utils/Log.h"]
            for name in includes:
                header = root / name
                header.parent.mkdir(parents=True, exist_ok=True)
                header.write_text('#include "android_host.h"\n')
            shutil.copyfile(HERE / "tests/android_host.h", root / "android_host.h")
            binary = root / "platform-adapter-test"
            subprocess.run(["clang++", "-std=c++17", "-pthread", "-Wall", "-Wextra", "-Werror",
                            "-I", str(root), "-I", str(HERE),
                            "-I", str(HERE.parent / "native"),
                            "-I", str(adapter.PIPELINE / "ai-effect/native"),
                            str(HERE / "TakuPixelCamera.cpp"),
                            str(HERE / "tests/platform_adapter_test.cpp"),
                            "-o", str(binary)], check=True)
            result = subprocess.run([str(binary)], check=True, capture_output=True, text=True)
            status_lines = [line[len("STATUS_JSON="):] for line in result.stdout.splitlines()
                            if line.startswith("STATUS_JSON=")]
            self.assertEqual(len(status_lines), 1)
            status = json.loads(status_lines[0])
            self.assertEqual(status["schema"], "taku.pixel-camera-status.v1")
            self.assertEqual(status["profile"], "pixel9-framework-v1")
            self.assertTrue(status["effectsEnabled"])
            self.assertEqual((status["maxWidth"], status["maxHeight"]), (1280, 960))
            self.assertFalse(status["sensorRotationVerified"])
            diagnostics = status["frameDiagnostics"]
            self.assertEqual(diagnostics["schemaVersion"], 1)
            self.assertTrue(diagnostics["cumulative"])
            self.assertGreater(diagnostics["processEntered"], diagnostics["processYuvReached"])
            self.assertGreater(diagnostics["resumeEntered"], 0)
            self.assertGreater(diagnostics["queueResumed"], 0)
            self.assertEqual(diagnostics["lastRejectedBuffer"], {
                "available": True, "observed": True, "width": 640, "height": 480,
                "layers": 1, "format": 35, "usageHex": "0x3"})
            print("\n".join(line for line in result.stdout.splitlines()
                            if not line.startswith("STATUS_JSON=")))
            exhausted = root / "allocation-exhaustion-test"
            subprocess.run(["clang++", "-std=c++17", "-pthread", "-Wall", "-Wextra", "-Werror",
                            "-I", str(root), "-I", str(HERE),
                            "-I", str(HERE.parent / "native"),
                            "-I", str(adapter.PIPELINE / "ai-effect/native"),
                            str(HERE / "tests/allocation_exhaustion_test.cpp"),
                            "-o", str(exhausted)], check=True)
            subprocess.run([str(exhausted)], check=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--upstream", type=Path, required=True,
                        help="Offline exact frameworks/av source subset or full checkout")
    args, remaining = parser.parse_known_args()
    UPSTREAM = args.upstream
    unittest.main(argv=[__file__, *remaining])
