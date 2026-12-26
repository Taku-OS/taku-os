#!/usr/bin/env python3
"""Check ROM patch bytes offline. Applying to upstream and verifying outputs stays in the build."""
import hashlib
import json
from pathlib import Path
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]


def check_manifest(manifest, patch_dir):
    data = json.loads(manifest.read_text(encoding="utf-8"))
    patches = set()
    records = data.get("repositories", [data])
    if not records:
        raise ValueError(f"{manifest}: empty patch manifest")
    for record in records:
        if "patch" in record:
            name = record["patch"]
            if not isinstance(name, str) or Path(name).name != name or not name.endswith(".patch"):
                raise ValueError(f"{manifest}: invalid patch name {name!r}")
            patch = patch_dir / name
        else:
            # Older single-patch manifests only record the digest.
            choices = list(patch_dir.glob("*.patch"))
            if len(choices) != 1:
                raise ValueError(f"{manifest}: expected one .patch in {patch_dir}, found {len(choices)}")
            patch = choices[0]
        if patch.is_symlink() or not patch.is_file():
            raise ValueError(f"{manifest}: missing or symlinked patch {patch}")
        expected = record.get("patchSha256")
        actual = hashlib.sha256(patch.read_bytes()).hexdigest()
        if actual != expected:
            raise ValueError(f"{manifest}: patchSha256={expected} but {patch} has SHA-256 {actual}")
        patches.add(patch)
    return patches


class ImagePatchDigests(unittest.TestCase):
    def test_rom_patches(self):
        image = ROOT / "image"
        camera = ROOT / "system/camera-pipeline/pixel/framework"
        seedvault = ROOT / "system/seedvault"
        manifests = sorted(image.glob("*/*manifest.json")) + [camera / "upstream-lock.json"]
        covered = set()
        for manifest in manifests:
            directory = seedvault if manifest.parent == image / "seedvault-setup" else manifest.parent
            covered.update(check_manifest(manifest, directory))

        # mixed-build is a manual host tool workaround, not a ROM source patch.
        required = {p for p in image.glob("*/*.patch") if p.parent != image / "mixed-build"}
        required.update([seedvault / "seedvault.patch", camera / "pixel-camera-framework.patch"])
        self.assertSetEqual(required, covered, "ROM patch files and manifest references differ")

    def test_patch_drift(self):
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            patch = directory / "clock-provider.patch"
            manifest = directory / "manifest.json"
            patch.write_bytes(b"original\n")
            digest = hashlib.sha256(patch.read_bytes()).hexdigest()
            manifest.write_text(json.dumps({"patchSha256": digest}))
            self.assertEqual(check_manifest(manifest, directory), {patch})
            # #368 changed only the digest. The inverse (edited patch) must fail too.
            manifest.write_text(json.dumps({"patchSha256": "0" * 64}))
            with self.assertRaisesRegex(ValueError, "patchSha256.*clock-provider.patch"):
                check_manifest(manifest, directory)
            manifest.write_text(json.dumps({"repositories": [
                {"patch": patch.name, "patchSha256": digest},
            ]}))
            patch.write_bytes(b"changed\n")
            with self.assertRaisesRegex(ValueError, "patchSha256.*clock-provider.patch"):
                check_manifest(manifest, directory)


if __name__ == "__main__":
    unittest.main()
