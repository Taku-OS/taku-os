#!/usr/bin/env python3
"""Unit tests for scripts/nightly_pipeline.py and .github/workflows/taku-nightly.yml."""
from __future__ import annotations

from contextlib import contextmanager, redirect_stderr
import hashlib
import http.server
import importlib.util
import io
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import threading
import types
import unittest
from unittest import mock
import urllib.parse

ROOT = Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location("nightly_pipeline", ROOT / "scripts/nightly_pipeline.py")
assert SPEC and SPEC.loader
NP = importlib.util.module_from_spec(SPEC)
sys.modules["nightly_pipeline"] = NP
SPEC.loader.exec_module(NP)

COMMIT_A = "a" * 40
COMMIT_B = "b" * 40


class MockR2Server:
    """In-memory S3/R2 HTTP mock verifying SigV4 headers, multipart lifecycle, and abort."""

    def __init__(self, *, fail_part: int | None = None) -> None:
        self.objects: dict[str, tuple[bytes, dict[str, str]]] = {}
        self.multiparts: dict[str, dict[str, object]] = {}
        self.aborted: list[str] = []
        self.requests: list[tuple[str, str, dict[str, str]]] = []
        self.fail_part = fail_part
        self._next_upload = 1

        outer = self

        class Handler(http.server.BaseHTTPRequestHandler):
            def log_message(self, format, *args):
                return

            def _read_body(self) -> bytes:
                length = int(self.headers.get("Content-Length") or "0")
                return self.rfile.read(length) if length else b""

            def _respond(self, status: int, body: bytes = b"", headers: dict[str, str] | None = None):
                self.send_response(status)
                sent_cl = False
                for k, v in (headers or {}).items():
                    if k.lower() == "content-length":
                        sent_cl = True
                    self.send_header(k, v)
                if not sent_cl:
                    self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                if body and self.command != "HEAD":
                    self.wfile.write(body)

            def do_GET(self):
                self._handle("GET")

            def do_HEAD(self):
                self._handle("HEAD")

            def do_PUT(self):
                self._handle("PUT")

            def do_POST(self):
                self._handle("POST")

            def do_DELETE(self):
                self._handle("DELETE")

            def _handle(self, method: str):
                parsed = urllib.parse.urlsplit(self.path)
                body = self._read_body()
                hdrs = {k.lower(): v for k, v in self.headers.items()}
                outer.requests.append((method, self.path, hdrs))

                # Require SigV4 Authorization + matching x-amz-content-sha256.
                auth = hdrs.get("authorization", "")
                if not auth.startswith("AWS4-HMAC-SHA256 ") or "SignedHeaders=host;x-amz-content-sha256;x-amz-date" not in auth:
                    self._respond(403, b"Missing SigV4")
                    return
                if hdrs.get("x-amz-content-sha256") != hashlib.sha256(body).hexdigest():
                    self._respond(400, b"Bad content sha256")
                    return

                path_parts = [urllib.parse.unquote(p) for p in parsed.path.lstrip("/").split("/") if p]
                if not path_parts:
                    self._respond(404)
                    return
                qs = urllib.parse.parse_qs(parsed.query, keep_blank_values=True)

                if len(path_parts) == 1 and method == "GET" and qs.get("list-type") == ["2"]:
                    prefix = qs.get("prefix", [""])[0]
                    matching = sorted(k for k in outer.objects if k.startswith(prefix))
                    items = "".join(f"<Contents><Key>{k}</Key></Contents>" for k in matching)
                    xml = (
                        '<?xml version="1.0" encoding="UTF-8"?>'
                        '<ListBucketResult xmlns="http://s3.amazonaws.com/doc/2006-03-01/">'
                        f"<IsTruncated>false</IsTruncated>{items}</ListBucketResult>"
                    ).encode("utf-8")
                    self._respond(200, xml, {"Content-Type": "application/xml"})
                    return

                key = "/".join(path_parts[1:])
                if method == "POST" and "uploads" in qs:
                    uid = f"up-{outer._next_upload}"
                    outer._next_upload += 1
                    outer.multiparts[uid] = {"key": key, "parts": {}, "headers": hdrs}
                    xml = f"<InitiateMultipartUploadResult><UploadId>{uid}</UploadId></InitiateMultipartUploadResult>".encode("utf-8")
                    self._respond(200, xml, {"Content-Type": "application/xml"})
                    return

                if method == "PUT" and "uploadId" in qs and "partNumber" in qs:
                    uid = qs["uploadId"][0]
                    part_no = int(qs["partNumber"][0])
                    if outer.fail_part == part_no:
                        self._respond(500, b"Simulated part failure")
                        return
                    outer.multiparts[uid]["parts"][part_no] = body  # type: ignore[index]
                    etag = f'"{hashlib.md5(body).hexdigest()}"'
                    self._respond(200, b"", {"ETag": etag})
                    return

                if method == "POST" and "uploadId" in qs:
                    uid = qs["uploadId"][0]
                    mp = outer.multiparts.pop(uid)
                    ordered = b"".join(mp["parts"][i] for i in sorted(mp["parts"]))  # type: ignore[index]
                    outer.objects[key] = (ordered, dict(mp["headers"]))  # type: ignore[arg-type]
                    self._respond(200, b"<CompleteMultipartUploadResult/>", {"Content-Type": "application/xml"})
                    return

                if method == "DELETE" and "uploadId" in qs:
                    uid = qs["uploadId"][0]
                    outer.multiparts.pop(uid, None)
                    outer.aborted.append(uid)
                    self._respond(204)
                    return

                if method == "PUT":
                    outer.objects[key] = (body, hdrs)
                    self._respond(200, b"", {"ETag": f'"{hashlib.md5(body).hexdigest()}"'})
                    return

                if method in ("GET", "HEAD"):
                    if key not in outer.objects:
                        self._respond(404)
                        return
                    data, stored_hdrs = outer.objects[key]
                    self._respond(
                        200,
                        data if method == "GET" else b"",
                        {
                            "Content-Length": str(len(data)),
                            "Content-Type": stored_hdrs.get("content-type", "application/octet-stream"),
                        },
                    )
                    return

                if method == "DELETE":
                    outer.objects.pop(key, None)
                    self._respond(204)
                    return

                self._respond(400)

        self.server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()

    @property
    def endpoint(self) -> str:
        host, port = self.server.server_address
        return f"http://{host}:{port}"

    def client(self) -> NP.R2Client:
        return NP.R2Client(
            endpoint=self.endpoint,
            bucket="taku-os-nightly",
            access_key="AKIA_TEST",
            secret_key="SECRET_TEST_KEY",
            timeout=5,
        )

    def close(self) -> None:
        self.server.shutdown()
        self.server.server_close()


class NightlyPipelineTests(unittest.TestCase):
    def test_target_validation_rejects_invalid(self):
        self.assertEqual(NP.validate_targets("tokay, emu64a, tokay"), ["tokay", "emu64a"])
        for bad in ("", "unknown", "../etc/passwd", "tokay,bogus"):
            with self.subTest(bad=bad), self.assertRaises(NP.NightlyError):
                NP.validate_targets(bad)

    def test_r2_canonical_query_and_sigv4_headers(self):
        mock = MockR2Server()
        try:
            r2 = mock.client()
            canon_qs, wire_qs = r2._canonical_query([("uploads", "")])
            self.assertEqual(canon_qs, "uploads=")
            self.assertEqual(wire_qs, "uploads")

            r2.put_bytes("control/test.json", b'{"ok":true}\n', content_type="application/json", cache_control="no-store")
            self.assertEqual(r2.get_bytes("control/test.json"), b'{"ok":true}\n')
            hdrs = r2.head_object("control/test.json")
            assert hdrs is not None
            self.assertEqual(hdrs["content-length"], "12")
            self.assertIsNone(r2.get_bytes("missing/object.json"))
        finally:
            mock.close()

    def test_acp_publish_only_pinned_shared_files(self):
        server = MockR2Server()
        try:
            with tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                rows = []
                for name in ("node", "modules.tar.gz"):
                    data = name.encode()
                    (root / name).write_bytes(data)
                    digest = NP.sha256_bytes(data)
                    rows.append(f"{name} {digest} {len(data)} {NP.DEFAULT_PUBLIC_URL}/runtimes/sha256/{digest}/{name}")
                (root / "downloads.txt").write_text("\n".join(rows + ["claude vendor-only"]))
                r2 = server.client()
                NP.publish_acp_downloads(r2, root)
                NP.publish_acp_downloads(r2, root)
                self.assertEqual(len(server.objects), 2)
                self.assertEqual(sum(method == "PUT" for method, _, _ in server.requests), 2)
                (root / "opencode").write_bytes(b"opencode")
                digest = NP.sha256_bytes(b"opencode")
                key = f"runtimes/sha256/{digest}/opencode"
                with (root / "downloads.txt").open("a") as manifest:
                    manifest.write(f"\nopencode {digest} 8 {NP.DEFAULT_PUBLIC_URL}/{key}")
                NP.publish_acp_downloads(r2, root)
                self.assertEqual(server.objects[key][0], b"opencode")
                self.assertEqual(len(server.objects), 3)
                (root / "opencode").write_bytes(b"tampered")
                with self.assertRaisesRegex(NP.NightlyError, "Bad ACP pin for opencode"):
                    NP.publish_acp_downloads(r2, root)
                (root / "opencode").write_bytes(b"opencode")
                (root / "node").write_bytes(b"tampered")
                with self.assertRaises(NP.NightlyError):
                    NP.publish_acp_downloads(r2, root)
                (root / "node").write_bytes(b"node")
                # Stored objects of the right length but the wrong content stop publication, reused or uploaded.
                for name in ("node", "modules.tar.gz"):
                    key = f"runtimes/sha256/{NP.sha256_bytes(name.encode())}/{name}"
                    data, headers = server.objects[key]
                    server.objects[key] = (b"X" * len(data), headers)
                    puts = sum(method == "PUT" for method, _, _ in server.requests)
                    with self.assertRaisesRegex(NP.NightlyError, "does not match its pin"):
                        NP.publish_acp_downloads(r2, root)
                    self.assertEqual(sum(method == "PUT" for method, _, _ in server.requests), puts)
                    server.objects[key] = (data, headers)
                NP.publish_acp_downloads(r2, root)
        finally:
            server.close()

    def test_acp_publish_verifies_uploaded_object(self):
        server = MockR2Server()
        try:
            with tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                rows = []
                for name in ("node", "modules.tar.gz"):
                    (root / name).write_bytes(name.encode())
                    digest = NP.sha256_bytes(name.encode())
                    rows.append(f"{name} {digest} {len(name)} {NP.DEFAULT_PUBLIC_URL}/runtimes/sha256/{digest}/{name}")
                (root / "downloads.txt").write_text("\n".join(rows + ["claude vendor-only"]))
                r2 = server.client()
                original = r2.put_file

                def corrupting_put(key, path, **kwargs):
                    original(key, path, **kwargs)
                    data, headers = server.objects[key]
                    server.objects[key] = (b"X" * len(data), headers)

                r2.put_file = corrupting_put
                with self.assertRaisesRegex(NP.NightlyError, "does not match its pin"):
                    NP.publish_acp_downloads(r2, root)
                self.assertEqual(len(server.objects), 1, "publication stops at the first wrong object")
        finally:
            server.close()

    def test_r2_multipart_upload_and_abort_on_failure(self):
        orig_thresh = NP.MULTIPART_THRESHOLD_BYTES
        orig_part = NP.MULTIPART_PART_BYTES
        NP.MULTIPART_THRESHOLD_BYTES = 100
        NP.MULTIPART_PART_BYTES = 60
        try:
            mock = MockR2Server()
            try:
                r2 = mock.client()
                with tempfile.TemporaryDirectory() as tmp:
                    big = Path(tmp) / "blob.bin"
                    payload = b"A" * 60 + b"B" * 60 + b"C" * 35
                    big.write_bytes(payload)
                    r2.put_file("builds/20261216180000-aaaaaaa/tokay/full.zip", big)
                self.assertEqual(mock.objects["builds/20261216180000-aaaaaaa/tokay/full.zip"][0], payload)
            finally:
                mock.close()

            failing = MockR2Server(fail_part=2)
            try:
                r2 = failing.client()
                with tempfile.TemporaryDirectory() as tmp:
                    big = Path(tmp) / "blob.bin"
                    big.write_bytes(b"X" * 150)
                    with self.assertRaises(NP.NightlyError):
                        r2.put_file("builds/20261216180000-aaaaaaa/tokay/full.zip", big)
                self.assertEqual(failing.aborted, ["up-1"])
            finally:
                failing.close()
        finally:
            NP.MULTIPART_THRESHOLD_BYTES = orig_thresh
            NP.MULTIPART_PART_BYTES = orig_part

    def test_trigger_dedup_guard_and_rollback(self):
        mock = MockR2Server()
        try:
            r2 = mock.client()
            # Existing latest.json for COMMIT_A & tokay,emu64a -> skip when force=False.
            r2.put_bytes("latest.json", json.dumps({
                "schema": "taku.nightly-latest/1",
                "buildId": "20261216180000-aaaaaaa",
                "sourceCommit": COMMIT_A,
                "targets": {"tokay": {}, "emu64a": {}},
            }).encode("utf-8"))

            calls: list[tuple[str, str]] = []

            def fail_if_called(token, method, path, **kw):
                calls.append((method, path))
                raise AssertionError("GCP API should not be called on dedup skip")

            res = NP.trigger_build(
                commit=COMMIT_A, ref="main", targets=["tokay", "emu64a"], force=False,
                run_id="100-1", triggered_by="schedule", public_url="https://nightly.taku.ai",
                r2=r2, token="tok", api_call=fail_if_called,
            )
            self.assertEqual(res["action"], "skipped-unchanged")
            self.assertEqual(calls, [])

            # Requesting extra target gsi_arm64 bypasses dedup; RUNNING VM skips cleanly without writing pending-job.json.
            def vm_running(token, method, path, **kw):
                calls.append((method, path))
                return {"id": NP.INSTANCE_ID, "name": NP.INSTANCE, "status": "RUNNING"}

            res_busy = NP.trigger_build(
                commit=COMMIT_A, ref="main", targets=["tokay", "gsi_arm64"], force=False,
                run_id="101-1", triggered_by="manual", public_url="https://nightly.taku.ai",
                r2=r2, token="tok", api_call=vm_running,
            )
            self.assertEqual(res_busy["action"], "skipped-busy")
            self.assertIsNone(r2.get_bytes("control/pending-job.json"))

            # TERMINATED VM + force=True writes pending-job.json & status.json then calls POST /start.
            def vm_start_ok(token, method, path, **kw):
                calls.append((method, path))
                if method == "GET":
                    return {"id": NP.INSTANCE_ID, "name": NP.INSTANCE, "status": "TERMINATED"}
                self.assertIsNotNone(r2.get_bytes("control/pending-job.json"))
                return {"name": "op-1", "targetId": NP.INSTANCE_ID, "operationType": "start", "status": "PENDING"}

            res_ok = NP.trigger_build(
                commit=COMMIT_A, ref="main", targets=["tokay", "emu64a"], force=True,
                run_id="102-1", triggered_by="jacky", public_url="https://nightly.taku.ai",
                r2=r2, token="tok", api_call=vm_start_ok,
            )
            self.assertEqual(res_ok["action"], "started")
            pending = json.loads(r2.get_bytes("control/pending-job.json").decode("utf-8"))
            self.assertEqual(pending["commit"], COMMIT_A)
            self.assertEqual(pending["targets"], ["tokay", "emu64a"])

            # POST /start failure cleans up ONLY when control/pending-job.json still belongs to run_id.
            def vm_start_fail(token, method, path, **kw):
                if method == "GET":
                    return {"id": NP.INSTANCE_ID, "name": NP.INSTANCE, "status": "TERMINATED"}
                raise NP.NightlyError("Compute API returned HTTP 503")

            with self.assertRaises(NP.NightlyError):
                NP.trigger_build(
                    commit=COMMIT_B, ref="main", targets=["tokay"], force=False,
                    run_id="103-1", triggered_by="jacky", public_url="https://nightly.taku.ai",
                    r2=r2, token="tok", api_call=vm_start_fail,
                )
            self.assertIsNone(r2.get_bytes("control/pending-job.json"))
            status_doc = json.loads(r2.get_bytes("control/status.json").decode("utf-8"))
            self.assertEqual(status_doc["phase"], "trigger-failed")

            # If another concurrent run took over pending-job.json before rollback, keep its job untouched.
            def vm_start_fail_hijacked(token, method, path, **kw):
                if method == "GET":
                    return {"id": NP.INSTANCE_ID, "name": NP.INSTANCE, "status": "TERMINATED"}
                r2.put_bytes("control/pending-job.json", json.dumps({"runId": "other-run-999"}).encode("utf-8"))
                r2.put_bytes("control/status.json", json.dumps({"phase": "starting", "runId": "other-run-999"}).encode("utf-8"))
                raise NP.NightlyError("Compute API returned HTTP 503")

            with self.assertRaises(NP.NightlyError):
                NP.trigger_build(
                    commit=COMMIT_B, ref="main", targets=["tokay"], force=False,
                    run_id="104-1", triggered_by="jacky", public_url="https://nightly.taku.ai",
                    r2=r2, token="tok", api_call=vm_start_fail_hijacked,
                )
            kept = json.loads(r2.get_bytes("control/pending-job.json").decode("utf-8"))
            self.assertEqual(kept["runId"], "other-run-999")

            # Inline GCE error in HTTP 200 operation response also triggers scoped rollback.
            def vm_start_inline_error(token, method, path, **kw):
                if method == "GET":
                    return {"id": NP.INSTANCE_ID, "name": NP.INSTANCE, "status": "TERMINATED"}
                return {
                    "name": "op-err",
                    "targetId": NP.INSTANCE_ID,
                    "operationType": "start",
                    "error": {"errors": [{"code": "QUOTA_EXCEEDED"}]},
                }

            with self.assertRaises(NP.NightlyError):
                NP.trigger_build(
                    commit=COMMIT_B, ref="main", targets=["tokay"], force=False,
                    run_id="105-1", triggered_by="jacky", public_url="https://nightly.taku.ai",
                    r2=r2, token="tok", api_call=vm_start_inline_error,
                )
            self.assertIsNone(r2.get_bytes("control/pending-job.json"))
            status_doc2 = json.loads(r2.get_bytes("control/status.json").decode("utf-8"))
            self.assertEqual(status_doc2["phase"], "trigger-failed")
        finally:
            mock.close()

    def test_python310_subprocess_env_strips_secrets(self):
        fake_base = {
            "PATH": "/usr/bin",
            "TAKU_NIGHTLY_R2_ACCESS_KEY_ID": "key",
            "TAKU_NIGHTLY_R2_SECRET_ACCESS_KEY": "secret",
            "LARK_WEBHOOK_URL": "https://open.larksuite.com/hook/secret",
            "GOOGLE_ACCESS_TOKEN": "ya29.secret",
            "HOME": "/root",
        }
        with NP.python310_subprocess_env(fake_base) as sub_env:
            for secret_key in NP.SECRET_ENV_VARS:
                self.assertNotIn(secret_key, sub_env)
            self.assertEqual(sub_env["HOME"], "/root")
            self.assertTrue((Path(sub_env["PYTHONPATH"].split(os.pathsep)[0]) / "sitecustomize.py").is_file())

    def test_seal_tokay_extra_inputs_seals_audio_and_memory(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            repo = root / "repo"
            snap = root / "snap"
            for rel, content in (
                ("system/audio-engine/models/rom-files.mk", b"PRODUCT_COPY_FILES += foo\n"),
                ("system/audio-engine/prebuilt/Android.bp", b"prebuilt_etc {}\n"),
                ("system/memory/downloads/onnxruntime-android-1.29.0.aar", b"aar-bytes"),
                ("system/memory/downloads/assets/embed/model.onnx", b"onnx-bytes"),
                ("system/memory/downloads/assets/embed/tokenizer.bin", b"tok-bytes"),
            ):
                p = repo / rel
                p.parent.mkdir(parents=True, exist_ok=True)
                p.write_bytes(content)
            (repo / "system/memory/vector-dependencies.json").write_text(
                json.dumps({"assets": [{"path": "system/memory/downloads/onnxruntime-android-1.29.0.aar"}]}),
                encoding="utf-8",
            )
            snap.mkdir(parents=True, exist_ok=True)
            (snap / "Android.bp").write_text("// root\n", encoding="utf-8")
            initial = [{"path": "Android.bp", "sha256": NP.sha256_file(snap / "Android.bp")}]
            (snap / "input-manifest.json").write_text(
                json.dumps({"digest": NP.sha256_bytes(json.dumps(initial, sort_keys=True).encode()), "files": initial}),
                encoding="utf-8",
            )

            new_digest = NP.seal_tokay_extra_inputs(repo, snap)
            manifest = json.loads((snap / "input-manifest.json").read_text(encoding="utf-8"))
            self.assertEqual(manifest["digest"], new_digest)
            paths = {item["path"] for item in manifest["files"]}
            self.assertIn("system/audio-engine/models/rom-files.mk", paths)
            self.assertIn("system/audio-engine/prebuilt/Android.bp", paths)
            self.assertIn("system/memory/downloads/onnxruntime-android-1.29.0.aar", paths)
            self.assertIn("system/memory/downloads/assets/embed/model.onnx", paths)
            self.assertIn("system/memory/downloads/assets/embed/tokenizer.bin", paths)
            for item in manifest["files"]:
                self.assertEqual(NP.sha256_file(snap / item["path"]), item["sha256"])

    def test_verify_abi_accepts_taku_appkit_omission(self):
        import runpy
        import zipfile
        abi_mod = runpy.run_path(str(ROOT / "image/emulator/verify-abi.py"))
        self.assertIn("taku-appkit-native-tools", abi_mod["ARM64_ONLY"])
        with tempfile.TemporaryDirectory() as tmp:
            prod = Path(tmp) / "prod"
            apk = prod / abi_mod["AGENT"]
            apk.parent.mkdir(parents=True)
            with zipfile.ZipFile(apk, "w") as zf:
                zf.writestr("lib/x86_64/libhermes.so", b"\x7fELF\x02\x01\x01" + bytes(11) + (0x3E).to_bytes(2, "little"))
            res = abi_mod["verify"](prod, "x86_64", list(abi_mod["ARM64_ONLY"]))
            self.assertIn("taku-appkit-native-tools", res["omittedArm64OnlyModules"])
            appkit_dir = prod / abi_mod["ARM64_ONLY"]["taku-appkit-native-tools"]
            appkit_dir.mkdir(parents=True)
            with self.assertRaises(ValueError):
                abi_mod["verify"](prod, "x86_64", ["taku-appkit-native-tools"])

    def test_prune_r2_builds_and_ota_feed(self):
        mock = MockR2Server()
        try:
            r2 = mock.client()
            builds = [f"2026120{d}180000-aaaaaaa" for d in range(1, 10)]  # 9 builds
            for bid in builds:
                r2.put_bytes(f"builds/{bid}/manifest.json", b"{}")
                r2.put_bytes(f"builds/{bid}/tokay/full.zip", b"zip")
            r2.put_bytes("logs/20261201180000-aaaaaaa.log", b"log")

            deleted = NP.prune_r2_builds(r2, keep_count=7, retain_id=builds[-1])
            self.assertEqual(
                set(deleted),
                {
                    "builds/20261201180000-aaaaaaa/manifest.json",
                    "builds/20261201180000-aaaaaaa/tokay/full.zip",
                    "builds/20261202180000-aaaaaaa/manifest.json",
                    "builds/20261202180000-aaaaaaa/tokay/full.zip",
                },
            )
            self.assertIsNotNone(r2.get_bytes("logs/20261201180000-aaaaaaa.log"))

            active = {f"2026120{d}180000-aaaaaaa" for d in range(3, 10)}
            feed = NP.build_tokay_ota_feed(
                existing_feed={
                    "response": [
                        {"id": "old-pruned", "url": "https://nightly.taku.ai/builds/20261201180000-aaaaaaa/tokay/full.zip"},
                        {"id": "old-kept", "url": "https://nightly.taku.ai/builds/20261208180000-aaaaaaa/tokay/full.zip"},
                    ]
                },
                tokay_target={
                    "version": "1.4.4",
                    "postTimestamp": 1797400000,
                    "fullOta": {
                        "filename": "TakuOS-nightly-tokay-20261209180000-full.zip",
                        "sha256": "c" * 64,
                        "bytes": 2700000000,
                        "url": "https://nightly.taku.ai/builds/20261209180000-aaaaaaa/tokay/full.zip",
                    },
                },
                active_build_ids=active,
            )
            ids = [entry["id"] for entry in feed["response"]]
            self.assertEqual(ids, ["c" * 64, "old-kept"])
        finally:
            mock.close()

    def test_sync_release_enforces_prerelease_and_sha256(self):
        rec_bytes = b"dummy-recovery-zip"
        rec_sha = hashlib.sha256(rec_bytes).hexdigest()
        build_id = "20261216180000-aaaaaaa"
        manifest = {
            "schema": "taku.nightly-latest/1",
            "buildId": build_id,
            "buildNumber": "20261216180000",
            "publishedAt": "2026-12-16T19:00:00+00:00",
            "sourceCommit": COMMIT_A,
            "manifestUrl": f"https://nightly.taku.ai/builds/{build_id}/manifest.json",
            "sha256SumsUrl": f"https://nightly.taku.ai/builds/{build_id}/SHA256SUMS.txt",
            "logUrl": f"https://nightly.taku.ai/logs/{build_id}.log",
            "targets": {
                "tokay": {
                    "fullOta": {
                        "filename": "TakuOS-nightly-tokay-20261216180000-full.zip",
                        "url": "",
                        "bytes": 123,
                        "sha256": "0" * 64,
                    },
                    "recovery": {
                        "filename": "TakuOS-nightly-tokay-20261216180000-recovery.zip",
                        "url": "",
                        "bytes": len(rec_bytes),
                        "sha256": rec_sha,
                    },
                }
            },
        }

        class PublicHandler(http.server.BaseHTTPRequestHandler):
            def log_message(self, format, *args):
                return

            def do_GET(self):
                path = self.path.split("?", 1)[0]
                if path == "/latest.json" or path == f"/builds/{build_id}/manifest.json":
                    data = json.dumps(manifest).encode("utf-8")
                elif path == f"/builds/{build_id}/SHA256SUMS.txt":
                    data = f"{rec_sha}  tokay/recovery.zip\n".encode("utf-8")
                elif path == f"/builds/{build_id}/tokay/recovery.zip":
                    data = rec_bytes if not corrupt else b"CORRUPTED"
                else:
                    self.send_response(404)
                    self.end_headers()
                    return
                self.send_response(200)
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

        corrupt = False
        server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), PublicHandler)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        try:
            pub_url = f"http://127.0.0.1:{server.server_address[1]}"
            manifest["targets"]["tokay"]["fullOta"]["url"] = f"{pub_url}/builds/{build_id}/tokay/full.zip"
            manifest["targets"]["tokay"]["recovery"]["url"] = f"{pub_url}/builds/{build_id}/tokay/recovery.zip"

            gh_cmds: list[list[str]] = []

            def fake_runner_update(cmd, **kw):
                gh_cmds.append(cmd)
                if cmd[:4] == ["gh", "release", "view", "nightly"]:
                    return subprocess.CompletedProcess(cmd, 0, stdout=json.dumps({
                        "body": "<!-- nightly-build-id: 20261215180000-bbbbbbb -->",
                        "isPrerelease": True,
                        "assets": [{"name": "old.zip"}, {"name": "manifest.json"}],
                    }), stderr="")
                return subprocess.CompletedProcess(cmd, 0, stdout="", stderr="")

            out = NP.sync_github_prerelease(repo="Taku-OS/taku-os", public_url=pub_url, runner=fake_runner_update)
            self.assertEqual(out["status"], "synced")
            edit_cmd = next(c for c in gh_cmds if c[:4] == ["gh", "release", "edit", "nightly"])
            self.assertIn("--prerelease", edit_cmd)
            self.assertIn("--latest=false", edit_cmd)
            del_cmd = next(c for c in gh_cmds if c[:4] == ["gh", "release", "delete-asset", "nightly"])
            self.assertIn("old.zip", del_cmd)

            # Fail closed on corrupted download before touching GitHub.
            corrupt = True
            gh_cmds.clear()
            with self.assertRaises(NP.NightlyError):
                NP.sync_github_prerelease(repo="Taku-OS/taku-os", public_url=pub_url, runner=fake_runner_update)
            self.assertEqual(len(gh_cmds), 1)  # Only `gh release view` ran.
        finally:
            server.shutdown()
            server.server_close()

    def test_workflow_pinned_shas_security_and_release_variant_scan(self):
        wf_text = (ROOT / ".github/workflows/taku-nightly.yml").read_text(encoding="utf-8")
        uses_lines = [line.strip() for line in wf_text.splitlines() if "uses:" in line]
        self.assertTrue(uses_lines)
        for line in uses_lines:
            self.assertRegex(line, r"@[0-9a-f]{40}\b", msg=f"Unpinned action: {line}")
        self.assertNotIn("--latest\n", wf_text)
        # Never checkout unreviewed inputs.ref into the control-plane runner.
        self.assertNotIn("${{ inputs.ref", wf_text.split("id: resolve", 1)[0])
        # Never interpolate workflow inputs directly in run: scripts (env: binding only).
        in_run_block = False
        run_indent = 0
        for line in wf_text.splitlines():
            stripped = line.lstrip()
            indent = len(line) - len(stripped)
            if in_run_block:
                if stripped and indent <= run_indent:
                    in_run_block = False
                else:
                    self.assertNotIn("${{ inputs.", line, f"Unsafe expression in run block: {line}")
            if stripped.startswith("run:"):
                self.assertNotIn("${{ inputs.", line, f"Unsafe expression in run line: {line}")
                if stripped.endswith("|") or stripped.endswith(">") or stripped == "run:":
                    in_run_block = True
                    run_indent = indent
        self.assertIn("group: taku-nightly-trigger-build", wf_text)
        self.assertIn("group: taku-nightly-sync-release", wf_text)
        self.assertIn("compare/{sha}...main", wf_text)
        self.assertLess(wf_text.index("compare/{sha}...main"), wf_text.index("google-github-actions/auth"))
        res = subprocess.run(
            [sys.executable, "-B", str(ROOT / "image/release_variant.py"), "scan", str(ROOT)],
            capture_output=True,
            text=True,
        )
        self.assertEqual(res.returncode, 0, res.stdout + res.stderr)

    def test_python310_ast_compatibility(self):
        src = (ROOT / "scripts/nightly_pipeline.py").read_text(encoding="utf-8")
        self.assertNotIn("datetime.UTC", src)
        self.assertNotRegex(src.split("def _ensure_file_digest", 1)[1].split("def python310_subprocess_env", 1)[1],
                            r"hashlib\.file_digest\(")

    def test_run_host_cmd_tees_output_and_includes_tail_on_error(self):
        buf = io.StringIO()
        orig_stdout = sys.stdout
        sys.stdout = buf
        try:
            NP._run_host_cmd([sys.executable, "-c", "import sys; print('out-ok'); print('err-ok', file=sys.stderr)"])
            self.assertIn("out-ok", buf.getvalue())
            self.assertIn("err-ok", buf.getvalue())

            with self.assertRaises(NP.NightlyError) as ctx:
                NP._run_host_cmd([sys.executable, "-c", "import sys; print('boom-line', file=sys.stderr); sys.exit(2)"])
            self.assertIn("Command failed (2):", str(ctx.exception))
            self.assertIn("boom-line", str(ctx.exception))
        finally:
            sys.stdout = orig_stdout

    def test_cleanup_pending_job_if_owned(self):
        mock = MockR2Server()
        try:
            r2 = NP.R2Client(access_key="ak", secret_key="sk", endpoint=mock.endpoint, bucket="nightly")
            r2.put_bytes("control/pending-job.json", json.dumps({"runId": "run-1"}).encode("utf-8"))
            self.assertFalse(NP._cleanup_pending_job_if_owned(r2, "run-2"))
            self.assertIsNotNone(r2.get_bytes("control/pending-job.json"))
            self.assertTrue(NP._cleanup_pending_job_if_owned(r2, "run-1"))
            self.assertIsNone(r2.get_bytes("control/pending-job.json"))
            self.assertFalse(NP._cleanup_pending_job_if_owned(r2, "run-1"))
        finally:
            mock.close()

    def test_ensure_audio_engine_inputs_fast_path_and_rebuild(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            repo = root / "repo"
            base_dir = root / "base"
            audio_root = repo / "system/audio-engine"
            (audio_root / "models").mkdir(parents=True)
            (audio_root / "prebuilt/models").mkdir(parents=True)
            (audio_root / "prepare-rom.py").write_text("# stub\n", encoding="utf-8")
            (audio_root / "rom-input-lock.json").write_text(json.dumps({"assets": []}), encoding="utf-8")
            (audio_root / "prebuilt/models/manifest.json").write_text(
                json.dumps({"files": [{"path": "tts/model.onnx"}]}),
                encoding="utf-8",
            )
            subprocess.run(["git", "init", "-q"], cwd=repo, check=True)
            subprocess.run(["git", "config", "user.name", "Test"], cwd=repo, check=True)
            subprocess.run(["git", "config", "user.email", "test@example.com"], cwd=repo, check=True)
            subprocess.run(["git", "add", "."], cwd=repo, check=True)
            subprocess.run(["git", "commit", "-qm", "init"], cwd=repo, check=True)

            audio_mod_ok = {
                "model_makefile": lambda names: "PRODUCT_COPY_FILES += foo\n",
                "voice_blueprint": lambda names: "prebuilt_etc {}\n",
                "validate_inputs": mock.Mock(return_value=[]),
            }
            with mock.patch.object(NP.runpy, "run_path", return_value=audio_mod_ok):
                self.assertFalse(NP._ensure_audio_engine_inputs(repo, base_dir, COMMIT_A, dict(os.environ)))
            self.assertTrue((audio_root / "models/rom-files.mk").is_file())
            self.assertTrue((audio_root / "prebuilt/Android.bp").is_file())

            # Missing manifest triggers rebuild path, audio-cache persistence, and lockfile commit.
            (audio_root / "prebuilt/models/manifest.json").unlink()
            (base_dir / "audio-cache/downloads").mkdir(parents=True)
            (base_dir / "audio-cache/downloads/cached.tar.bz2").write_bytes(b"cached")

            seen_cmds = []

            def fake_run_host(cmd, *, cwd=None, env=None):
                seen_cmds.append(cmd)
                if cmd[0] == "git":
                    subprocess.run(cmd, cwd=cwd, env=env, check=True)
                elif cmd[:2] == ["bash", "system/audio-engine/build.sh"]:
                    self.assertTrue((audio_root / "out/downloads/cached.tar.bz2").is_file())
                    (audio_root / "out/network").mkdir(parents=True, exist_ok=True)
                    (audio_root / "out/network/okhttp.jar").write_bytes(b"jar-bytes")
                elif cmd[:3] == [sys.executable, "-B", "system/audio-engine/prepare-rom.py"] and "--write-lock" in cmd:
                    (audio_root / "rom-input-lock.json").write_text(
                        json.dumps({"rebuilt": True, "assets": []}),
                        encoding="utf-8",
                    )

            with mock.patch.object(NP, "_run_host_cmd", side_effect=fake_run_host), \
                 mock.patch.object(NP, "_prepare_audio_build_tools", return_value={"PATH": "/usr/bin"}):
                self.assertTrue(NP._ensure_audio_engine_inputs(repo, base_dir, COMMIT_A, dict(os.environ)))

            self.assertEqual(len(seen_cmds), 5)
            self.assertEqual(seen_cmds[:3][0][:2], ["bash", "system/audio-engine/build.sh"])
            self.assertIn("--write-lock", seen_cmds[1])
            self.assertTrue((base_dir / "audio-cache/network/okhttp.jar").is_file())
            head_msg = subprocess.check_output(["git", "log", "-1", "--pretty=%s"], cwd=repo, text=True).strip()
            self.assertEqual(head_msg, f"nightly: align TakuAudioEngine for {COMMIT_A[:12]}")
            status = subprocess.check_output(
                ["git", "status", "--porcelain", "--", "system/audio-engine/rom-input-lock.json"],
                cwd=repo,
                text=True,
            ).strip()
            self.assertEqual(status, "")

    def test_reset_patched_aosp_repos(self):
        self.assertIn("packages/apps/Updater", NP.PATCHED_AOSP_REPOS_COMMON)
        self.assertIn("frameworks/base", NP.PATCHED_AOSP_REPOS_COMMON)
        for excluded in ("frameworks/av", "build/soong", "build/blueprint", "device/google/caimito-kernels"):
            self.assertNotIn(excluded, NP.PATCHED_AOSP_REPOS_COMMON)
        self.assertIn("frameworks/av", NP.PATCHED_AOSP_REPOS_WITH_AV)

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            merged = root / "merged"
            results_dir = root / "results"
            merged.mkdir()
            with mock.patch.object(NP, "docker_run_checked") as run_docker:
                NP._reset_patched_aosp_repos(
                    merged=merged,
                    builder_image="img:1",
                    container_name="taku-nightly-tokay-reset-1",
                    results_dir=results_dir,
                    repos=NP.PATCHED_AOSP_REPOS_COMMON,
                )
            run_docker.assert_called_once()
            kwargs = run_docker.call_args.kwargs
            self.assertEqual(kwargs["network"], "none")
            self.assertEqual(kwargs["mounts"], [(merged, "/src", False)])
            self.assertEqual(kwargs["log_path"], results_dir / "reset-aosp.log")
            self.assertEqual(kwargs["cmd"][:2], ["bash", "-c"])
            self.assertEqual(kwargs["cmd"][3], "reset-aosp")
            self.assertEqual(tuple(kwargs["cmd"][4:]), NP.PATCHED_AOSP_REPOS_COMMON)

    def test_seal_emulator_input_tools_and_file_digest_polyfill(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            repo = root / "repo"
            prep_script = repo / "image/emulator/prepare-input.py"
            prep_script.parent.mkdir(parents=True)
            prep_script.write_text(
                "import argparse, hashlib, io, json, os, pathlib, sys\n"
                "assert hasattr(hashlib, 'file_digest')\n"
                "digest = hashlib.file_digest(io.BytesIO(b'abc'), 'sha256').hexdigest()\n"
                "p = argparse.ArgumentParser()\n"
                "for flag in ('--arch', '--source', '--agent-build', '--tools', '--cache', '--output'):\n"
                "    p.add_argument(flag)\n"
                "args = p.parse_args()\n"
                "out = pathlib.Path(args.output)\n"
                "out.mkdir(parents=True, exist_ok=True)\n"
                "(out / 'recorded.json').write_text(json.dumps({\n"
                "    'digest': digest,\n"
                "    'tools': args.tools,\n"
                "    'path': os.environ.get('PATH', ''),\n"
                "    'archive': os.environ.get('TAKU_APP_KIT_ARCHIVE', ''),\n"
                "}))\n",
                encoding="utf-8",
            )

            sdk_dir = root / "sdk"
            aapt2 = sdk_dir / "build-tools/36.0.0/aapt2"
            aapt2.parent.mkdir(parents=True)
            aapt2.write_text("stub", encoding="utf-8")
            fake_audio_env = {
                "ANDROID_SDK_ROOT": str(sdk_dir),
                "ANDROID_HOME": str(sdk_dir),
                "JAVA_HOME": str(root / "jdk"),
                "PATH": f"{root / 'jdk/bin'}:/usr/bin:/bin",
            }

            input_dir = root / "out-arm64"
            with mock.patch.object(NP, "_prepare_audio_build_tools", return_value=fake_audio_env):
                returned = NP._seal_emulator_input(
                    repo=repo,
                    base_dir=root / "base",
                    arch="arm64",
                    input_dir=input_dir,
                    asset_cache=root / "cache",
                    appkit_archive="appkit.tar.gz",
                    sub_env=dict(os.environ),
                )
            self.assertEqual(returned, input_dir)
            recorded = json.loads((input_dir / "recorded.json").read_text(encoding="utf-8"))
            self.assertEqual(recorded["digest"], hashlib.sha256(b"abc").hexdigest())
            self.assertEqual(recorded["tools"], str(aapt2.parent))
            self.assertTrue(recorded["path"].startswith(f"/usr/local/bin:{root / 'jdk/bin'}:"))
            self.assertEqual(recorded["archive"], "appkit.tar.gz")

            # Verify fallback to AUDIO_BUILD_TOOLS and Python 3.10 polyfill when file_digest is absent.
            missing_sdk_env = {**fake_audio_env, "ANDROID_SDK_ROOT": str(root / "missing-sdk")}
            captured_cmds = []
            real_run_host_cmd = NP._run_host_cmd

            def run_without_native_file_digest(cmd, *, cwd=None, env=None):
                captured_cmds.append(cmd)
                stripped_cmd = [
                    cmd[0],
                    "-B",
                    "-c",
                    "import hashlib\nif hasattr(hashlib, 'file_digest'): delattr(hashlib, 'file_digest')\n" + cmd[3],
                    *cmd[4:],
                ]
                return real_run_host_cmd(stripped_cmd, cwd=cwd, env=env)

            input_x64 = root / "out-x86_64"
            with mock.patch.object(NP, "_prepare_audio_build_tools", return_value=missing_sdk_env), \
                 mock.patch.object(NP, "_run_host_cmd", side_effect=run_without_native_file_digest):
                NP._seal_emulator_input(
                    repo=repo,
                    base_dir=root / "base",
                    arch="x86_64",
                    input_dir=input_x64,
                    asset_cache=root / "cache",
                    appkit_archive="appkit.tar.gz",
                    sub_env=dict(os.environ),
                )
            rec_x64 = json.loads((input_x64 / "recorded.json").read_text(encoding="utf-8"))
            self.assertEqual(rec_x64["digest"], hashlib.sha256(b"abc").hexdigest())
            self.assertEqual(rec_x64["tools"], str(NP.AUDIO_BUILD_TOOLS))
            self.assertEqual(rec_x64["archive"], "")

    def test_public_http_helpers_send_user_agent(self):
        seen = []
        payload = b'{"ok": true}'

        class FakeResp:
            status = 200

            def __init__(self, data: bytes):
                self._buf = io.BytesIO(data)

            def read(self, n: int = -1) -> bytes:
                return self._buf.read(n)

            def __enter__(self):
                return self

            def __exit__(self, *_exc):
                return False

        def fake_urlopen(req, timeout=30):
            seen.append((req.get_method(), req.get_header("User-agent"), req.get_header("Cache-control")))
            return FakeResp(payload)

        with tempfile.TemporaryDirectory() as tmp, \
             mock.patch.object(NP.urllib.request, "urlopen", side_effect=fake_urlopen):
            self.assertEqual(NP.public_get_json("https://nightly.taku.ai/latest.json"), {"ok": True})
            self.assertTrue(NP.public_head_ok("https://nightly.taku.ai/latest.json"))
            dest = Path(tmp) / "out.json"
            NP._download_checked(
                "https://nightly.taku.ai/latest.json",
                dest,
                expected_bytes=len(payload),
                expected_sha256=hashlib.sha256(payload).hexdigest(),
            )
            self.assertEqual(dest.read_bytes(), payload)

        self.assertEqual(
            seen,
            [
                ("GET", NP.PUBLIC_USER_AGENT, "no-cache"),
                ("HEAD", NP.PUBLIC_USER_AGENT, "no-cache"),
                ("GET", NP.PUBLIC_USER_AGENT, "no-cache"),
            ],
        )

    def test_build_gsi_target_collects_four_dsu_files_and_cleans_upper(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            repo = root / "repo"
            repo.mkdir()
            base_dir = root / "base"
            work_dir = root / "work"
            build_number = "20261217090000"
            dsu_dir = work_dir / "gsi_arm64/results/dsu"

            @contextmanager
            def fake_overlay(bdir: Path, name: str):
                upper = bdir / name / "upper"
                work = bdir / name / "work"
                upper.mkdir(parents=True, exist_ok=True)
                work.mkdir(parents=True, exist_ok=True)
                (upper / "stale.txt").write_text("dirty", encoding="utf-8")
                merged = bdir / name / "merged"
                merged.mkdir(parents=True, exist_ok=True)
                yield merged

            def fake_docker(*, container_name, image, mounts, env, cmd, log_path, network="none", **kw):
                self.assertEqual(env["GOMEMLIMIT"], "80GiB")
                self.assertEqual(env["GOMAXPROCS"], "24")
                self.assertEqual(env["GODEBUG"], "asyncpreemptoff=1")
                self.assertEqual(env["TAKU_GSI_BUILD_NUMBER"], build_number)
                dsu_dir.mkdir(parents=True, exist_ok=True)
                stem = f"taku-gsi-arm64-{build_number}"
                (dsu_dir / f"{stem}-dsu.zip").write_bytes(b"zip-data")
                (dsu_dir / f"{stem}.system.img.gz").write_bytes(b"gz-data")
                (dsu_dir / "dsu-manifest.json").write_text("{}", encoding="utf-8")
                (dsu_dir / "SHA256SUMS").write_text("abcd  file\n", encoding="utf-8")

            with mock.patch.object(NP, "_seal_emulator_input", return_value=root / "emu-input"), \
                 mock.patch.object(NP, "overlay_mount", side_effect=fake_overlay), \
                 mock.patch.object(NP, "_sync_platform_source_if_needed", return_value=False) as mock_sync, \
                 mock.patch.object(NP, "_reset_patched_aosp_repos"), \
                 mock.patch.object(NP, "docker_run_checked", side_effect=fake_docker):
                out = NP.build_gsi_target(
                    repo=repo,
                    base_dir=base_dir,
                    work_dir=work_dir,
                    build_number=build_number,
                    builder_image="img:1",
                    asset_cache=root / "cache",
                    appkit_archive="",
                    sub_env={},
                    status_cb=lambda *_a, **_k: None,
                )

            mock_sync.assert_called_once()
            files = out["files"]
            self.assertEqual(set(files.keys()), {"dsuZip", "systemImgGz", "dsuManifest", "dsuSha256Sums"})
            self.assertEqual(files["dsuSha256Sums"]["r2RelKey"], "gsi_arm64/SHA256SUMS")
            self.assertFalse((base_dir / "gsi_arm64/upper").exists())
            self.assertFalse((base_dir / "gsi_arm64/work").exists())

    def test_merge_latest_targets_and_per_target_dedup(self):
        old_bid = "20261216180700-aaaaaaa"
        new_bid = "20261217090000-bbbbbbb"
        pruned_bid = "20261210000000-0000000"
        existing_latest = {
            "buildId": old_bid,
            "sourceCommit": COMMIT_A,
            "targets": {
                "tokay": {
                    "target": "tokay",
                    "fullOta": {
                        "filename": "TakuOS-nightly-tokay-20261216180700-full.zip",
                        "url": f"https://nightly.taku.ai/builds/{old_bid}/tokay/full.zip",
                        "bytes": 2992721727,
                        "sha256": "5" * 64,
                    },
                    "recovery": {
                        "filename": "TakuOS-nightly-tokay-20261216180700-recovery.zip",
                        "url": f"https://nightly.taku.ai/builds/{old_bid}/tokay/recovery.zip",
                        "bytes": 42023717,
                        "sha256": "6" * 64,
                    },
                },
                "emu64x": {
                    "target": "emu64x",
                    "imagesTarGz": {"url": f"https://nightly.taku.ai/builds/{pruned_bid}/emu64x/images.tar.gz"},
                },
            },
        }
        manifest_doc = {
            "schema": "taku.nightly-latest/1",
            "buildId": new_bid,
            "buildNumber": "20261217090000",
            "publishedAt": "2026-12-17T09:00:00Z",
            "sourceCommit": COMMIT_B,
            "manifestUrl": f"https://nightly.taku.ai/builds/{new_bid}/manifest.json",
            "sha256SumsUrl": f"https://nightly.taku.ai/builds/{new_bid}/SHA256SUMS.txt",
            "logUrl": f"https://nightly.taku.ai/logs/{new_bid}.log",
            "targets": {
                "gsi_arm64": {
                    "target": "gsi_arm64",
                    "sourceCommit": COMMIT_B,
                    "dsuZip": {
                        "filename": "taku-gsi-arm64-20261217090000-dsu.zip",
                        "url": f"https://nightly.taku.ai/builds/{new_bid}/gsi_arm64/taku-gsi-arm64-20261217090000-dsu.zip",
                        "bytes": 10485760,
                        "sha256": "1" * 64,
                    },
                    "systemImgGz": {
                        "filename": "taku-gsi-arm64-20261217090000.system.img.gz",
                        "url": f"https://nightly.taku.ai/builds/{new_bid}/gsi_arm64/taku-gsi-arm64-20261217090000.system.img.gz",
                        "bytes": 5242880,
                        "sha256": "2" * 64,
                    },
                    "dsuManifest": {
                        "filename": "dsu-manifest.json",
                        "url": f"https://nightly.taku.ai/builds/{new_bid}/gsi_arm64/dsu-manifest.json",
                        "bytes": 512,
                        "sha256": "3" * 64,
                    },
                    "dsuSha256Sums": {
                        "filename": "SHA256SUMS",
                        "url": f"https://nightly.taku.ai/builds/{new_bid}/gsi_arm64/SHA256SUMS",
                        "bytes": 128,
                        "sha256": "4" * 64,
                    },
                },
            },
        }
        merged = NP._merge_latest_targets(manifest_doc, existing_latest, {old_bid, new_bid})
        self.assertIn("tokay", merged["targets"])
        self.assertEqual(merged["targets"]["tokay"]["sourceCommit"], COMMIT_A)
        self.assertNotIn("emu64x", merged["targets"])
        self.assertIn("gsi_arm64", merged["targets"])

        notes = NP.render_nightly_release_notes(merged, "Taku-OS/taku-os")
        self.assertIn("taku-gsi-arm64-20261217090000-dsu.zip", notes)
        self.assertIn("taku-gsi-arm64-20261217090000.system.img.gz", notes)
        self.assertIn("dsu-manifest.json", notes)
        self.assertIn("SHA256SUMS", notes)

        srv = MockR2Server()
        try:
            r2 = srv.client()
            r2.put_bytes("latest.json", json.dumps(merged).encode("utf-8"))
            skip_gsi = NP.trigger_build(
                commit=COMMIT_B, ref="main", targets=["gsi_arm64"], force=False,
                run_id="200-1", triggered_by="schedule", public_url="https://nightly.taku.ai",
                r2=r2, token="tok",
            )
            self.assertEqual(skip_gsi["action"], "skipped-unchanged")

            res_tokay = NP.trigger_build(
                commit=COMMIT_B, ref="main", targets=["tokay"], force=False,
                run_id="201-1", triggered_by="schedule", public_url="https://nightly.taku.ai",
                r2=r2, token="tok",
                api_call=lambda *_a, **_k: {"id": NP.INSTANCE_ID, "name": NP.INSTANCE, "status": "RUNNING"},
            )
            self.assertEqual(res_tokay["action"], "skipped-busy")
        finally:
            srv.close()

    def test_public_log_redactor_cross_chunk_pem_and_secrets(self):
        # Construct synthetic credentials dynamically so repo secret scanners never see key-shaped literals.
        pem_begin = "-----BEGIN " + "RSA PRIVATE KEY-----"
        pem_end = "-----END " + "RSA PRIVATE KEY-----"
        fake_gh = "ghp_" + hashlib.sha256(b"synthetic-gh").hexdigest()[:24]
        fake_oauth = "ya29." + hashlib.sha256(b"synthetic-oauth").hexdigest()[:24]
        fake_hook = "https://open.larksuite.com/open-apis/bot/v2/hook/" + hashlib.sha256(b"synthetic-hook").hexdigest()[:24]
        fake_secret = "synval-" + hashlib.sha256(b"synthetic-r2").hexdigest()[:16]
        fake_sig = hashlib.sha256(b"synthetic-sig").hexdigest()[:20]
        fake_bearer = "synbearer-" + hashlib.sha256(b"synthetic-bearer").hexdigest()[:16]

        redactor = NP.PublicLogRedactor(secret_values=[fake_secret])
        stream = (
            f"normal line\n"
            f"Authorization: AWS4-HMAC-SHA256 Credential=SYNID/20261221/auto/s3/aws4_request, Signature={fake_sig}\n"
            f"url=https://user:pass123@example.invalid/path?token={fake_bearer}&keep=1\n"
            f"hook={fake_hook}\n"
            f"tokens={fake_gh} {fake_oauth} env={fake_secret}\n"
            f"prefix {pem_begin}\n"
            f"BODY_LINE_ONE_SHOULD_NOT_APPEAR\n"
            f"BODY_LINE_TWO_SHOULD_NOT_APPEAR\n"
            f"{pem_end} suffix_ok\n"
            f"unclosed {pem_begin}\n"
            f"UNCLOSED_BODY_WITHOUT_END"
        )
        # Feed in awkward 7-char chunks to split headers, PEM markers, and secrets across writes.
        parts = [redactor.feed(stream[i:i + 7]) for i in range(0, len(stream), 7)]
        parts.append(redactor.finalize())
        out = "".join(parts)

        self.assertIn("normal line", out)
        self.assertIn("suffix_ok", out)
        self.assertIn("[REDACTED_PEM_BLOCK]", out)
        self.assertIn("keep=1", out)
        for forbidden in (
            "SYNID/20261221",
            fake_sig,
            "pass123",
            fake_bearer,
            fake_hook.rsplit("/", 1)[-1],
            fake_gh,
            fake_oauth,
            fake_secret,
            "BODY_LINE_ONE_SHOULD_NOT_APPEAR",
            "BODY_LINE_TWO_SHOULD_NOT_APPEAR",
            "UNCLOSED_BODY_WITHOUT_END",
        ):
            self.assertNotIn(forbidden, out, f"Secret leaked into redacted log: {forbidden}")

        # Unknown exceptions never leak raw exception text publicly; NightlyError uses redacted public_message.
        raw_exc = RuntimeError(f"failed calling {fake_hook} with {fake_secret}")
        pub_unknown = NP.public_error_summary(raw_exc, secret_values=[fake_secret])
        self.assertIn("Internal pipeline error (RuntimeError)", pub_unknown)
        self.assertNotIn(fake_hook.rsplit("/", 1)[-1], pub_unknown)
        self.assertNotIn(fake_secret, pub_unknown)

        n_err = NP.NightlyError(
            f"R2 PUT foo returned HTTP 403: <Error>{fake_secret}</Error>",
            public_message="R2 PUT foo returned HTTP 403",
        )
        self.assertEqual(NP.public_error_summary(n_err, secret_values=[fake_secret]),
                         "NightlyError: R2 PUT foo returned HTTP 403")

        # 65,537-char unterminated line with secret spanning the buffer flush cut MUST redact cleanly.
        redactor_long = NP.PublicLogRedactor(secret_values=[fake_secret])
        cut_pos = NP._MAX_PENDING_LINE_CHARS - NP._PENDING_OVERLAP_CHARS - (len(fake_secret) // 2)
        long_line = ("A" * cut_pos) + fake_secret + ("B" * (NP._MAX_PENDING_LINE_CHARS + 100 - cut_pos - len(fake_secret)))
        self.assertGreater(len(long_line), NP._MAX_PENDING_LINE_CHARS)
        out_long = redactor_long.feed(long_line) + redactor_long.finalize()
        self.assertNotIn(fake_secret, out_long)

        # Secret split across two chunks right at the >64 KiB boundary MUST also redact cleanly.
        redactor_split = NP.PublicLogRedactor(secret_values=[fake_secret])
        half_len = len(fake_secret) // 2
        c1 = ("C" * (NP._MAX_PENDING_LINE_CHARS + 5)) + fake_secret[:half_len]
        c2 = fake_secret[half_len:] + "\n"
        out_split = redactor_split.feed(c1) + redactor_split.feed(c2) + redactor_split.finalize()
        self.assertNotIn(fake_secret, out_split)
        self.assertIn("[REDACTED]", out_split)

    def test_long_pem_block_never_leaks_through_truncated_host_or_docker_tails(self):
        pem_begin = "-----BEGIN " + "RSA PRIVATE KEY-----"
        pem_end = "-----END " + "RSA PRIVATE KEY-----"
        pem_body_lines = [f"SYNTHETIC_PEM_BODY_LINE_{i:02d}_" + ("Q" * 120) for i in range(45)]
        pem_payload = "\n".join([pem_begin, *pem_body_lines, pem_end]) + "\n"

        # 1) _run_host_cmd with 45-line PEM block (> 30-line deque) redacts BEFORE tail truncation.
        script = (
            "import sys\n"
            f"sys.stdout.write({pem_payload!r})\n"
            "sys.exit(3)\n"
        )
        buf = io.StringIO()
        orig_stdout = sys.stdout
        sys.stdout = buf
        try:
            with self.assertRaises(NP.NightlyError) as ctx_host:
                NP._run_host_cmd([sys.executable, "-c", script])
        finally:
            sys.stdout = orig_stdout
        for body_line in pem_body_lines:
            self.assertNotIn(body_line, str(ctx_host.exception))
            self.assertNotIn(body_line, ctx_host.exception.public_message or "")
        self.assertIn("[REDACTED_PEM_BLOCK]", ctx_host.exception.public_message or "")

        # 2) docker_run_checked with >4000-byte PEM block in build.log and error.log redacts BEFORE tail truncation.
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            err_log = root / "out/error.log"
            err_log.parent.mkdir(parents=True)
            log_path = root / "build.log"

            def fake_subproc_pem(cmd, stdout=None, stderr=None, **kw):
                if cmd[:2] == ["docker", "rm"]:
                    return subprocess.CompletedProcess(cmd, 0)
                err_log.write_text(pem_payload, encoding="utf-8")
                if stdout is not None:
                    stdout.write(pem_payload.encode("utf-8"))
                    stdout.flush()
                return subprocess.CompletedProcess(cmd, 1)

            stderr_buf = io.StringIO()
            with mock.patch.object(NP.subprocess, "run", side_effect=fake_subproc_pem), \
                 mock.patch.object(sys, "stderr", stderr_buf):
                with self.assertRaises(NP.NightlyError) as ctx_dkr:
                    NP.docker_run_checked(
                        container_name="taku-test-long-pem",
                        image="img:1",
                        mounts=[],
                        env={},
                        cmd=["true"],
                        log_path=log_path,
                        aosp_error_log=err_log,
                    )
            for body_line in pem_body_lines:
                self.assertNotIn(body_line, str(ctx_dkr.exception))
                self.assertNotIn(body_line, ctx_dkr.exception.public_message or "")
                self.assertNotIn(body_line, stderr_buf.getvalue())
            self.assertIn("[REDACTED_PEM_BLOCK]", ctx_dkr.exception.public_message or "")

    def test_docker_run_checked_aosp_error_log_and_sensitive_stage(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            err_log = root / "out/error.log"
            err_log.parent.mkdir(parents=True)
            log_path = root / "build.log"

            # 1) Stale error.log unchanged across container run is NOT attributed to new failure.
            err_log.write_text("FAILED: stale/old/target\nRuntimeError: old stale failure\n", encoding="utf-8")

            def fake_subproc_stale(cmd, stdout=None, stderr=None, **kw):
                if cmd[:2] == ["docker", "rm"]:
                    return subprocess.CompletedProcess(cmd, 0)
                if stdout is not None:
                    stdout.write(b"step 1\nFAILED: new/target.o\nerror: fresh compile failure\ntail line\n")
                    stdout.flush()
                return subprocess.CompletedProcess(cmd, 1)

            stderr_buf = io.StringIO()
            with mock.patch.object(NP.subprocess, "run", side_effect=fake_subproc_stale), \
                 mock.patch.object(sys, "stderr", stderr_buf):
                with self.assertRaises(NP.NightlyError) as ctx:
                    NP.docker_run_checked(
                        container_name="taku-test-stale",
                        image="img:1",
                        mounts=[],
                        env={},
                        cmd=["true"],
                        log_path=log_path,
                        aosp_error_log=err_log,
                    )
            self.assertNotIn("old stale failure", str(ctx.exception))
            self.assertIn("FAILED: new/target.o", ctx.exception.public_message or "")

            # 2) Updated error.log with partition overflow surfaces 1-line headline first in public_message.
            def fake_subproc_overflow(cmd, stdout=None, stderr=None, **kw):
                if cmd[:2] == ["docker", "rm"]:
                    return subprocess.CompletedProcess(cmd, 0)
                err_log.write_text(
                    "FAILED: build out/target/product/tokay/check_all_partition_sizes.log\n"
                    "RuntimeError: sum of sizes of ['product', 'system', 'system_other'] is greater than BOARD_SUPER_PARTITION_SIZE:\n"
                    "2945056768+1107931136+248987648 == 8659443712 > 8531214336 == 8531214336\n",
                    encoding="utf-8",
                )
                if stdout is not None:
                    stdout.write(b"100% done\nbuild failed\n")
                    stdout.flush()
                return subprocess.CompletedProcess(cmd, 1)

            stderr_buf2 = io.StringIO()
            with mock.patch.object(NP.subprocess, "run", side_effect=fake_subproc_overflow), \
                 mock.patch.object(sys, "stderr", stderr_buf2):
                with self.assertRaises(NP.NightlyError) as ctx2:
                    NP.docker_run_checked(
                        container_name="taku-test-overflow",
                        image="img:1",
                        mounts=[],
                        env={},
                        cmd=["true"],
                        log_path=log_path,
                        aosp_error_log=err_log,
                    )
            pub2 = ctx2.exception.public_message or ""
            self.assertIn("BOARD_SUPER_PARTITION_SIZE", pub2)
            self.assertIn("8659443712 > 8531214336", pub2)
            self.assertIn("AOSP error.log", stderr_buf2.getvalue())

            # 3) Symlink error.log is strictly ignored (never read).
            secret_target = root / "secret.txt"
            secret_target.write_text("TOP_SECRET_SYMLINK_CONTENT\n", encoding="utf-8")
            sym_err = root / "out/symlink-error.log"
            sym_err.symlink_to(secret_target)

            def fake_subproc_sym(cmd, stdout=None, stderr=None, **kw):
                if cmd[:2] == ["docker", "rm"]:
                    return subprocess.CompletedProcess(cmd, 0)
                if stdout is not None:
                    stdout.write(b"plain fail\n")
                    stdout.flush()
                return subprocess.CompletedProcess(cmd, 1)

            stderr_buf3 = io.StringIO()
            with mock.patch.object(NP.subprocess, "run", side_effect=fake_subproc_sym), \
                 mock.patch.object(sys, "stderr", stderr_buf3):
                with self.assertRaises(NP.NightlyError) as ctx3:
                    NP.docker_run_checked(
                        container_name="taku-test-sym",
                        image="img:1",
                        mounts=[],
                        env={},
                        cmd=["true"],
                        log_path=root / "sym-build.log",
                        aosp_error_log=sym_err,
                    )
            self.assertNotIn("TOP_SECRET_SYMLINK_CONTENT", str(ctx3.exception))
            self.assertNotIn("TOP_SECRET_SYMLINK_CONTENT", stderr_buf3.getvalue())

            # 4) Sensitive stage suppresses raw container stdout/stderr completely.
            def fake_subproc_sensitive(cmd, stdout=None, stderr=None, **kw):
                if cmd[:2] == ["docker", "rm"]:
                    return subprocess.CompletedProcess(cmd, 0)
                if stdout is not None:
                    stdout.write(b"KEY_MATERIAL_SHOULD_NEVER_PRINT\n")
                    stdout.flush()
                return subprocess.CompletedProcess(cmd, 1)

            stderr_buf4 = io.StringIO()
            with mock.patch.object(NP.subprocess, "run", side_effect=fake_subproc_sensitive), \
                 mock.patch.object(sys, "stderr", stderr_buf4):
                with self.assertRaises(NP.NightlyError) as ctx4:
                    NP.docker_run_checked(
                        container_name="taku-test-sign",
                        image="img:1",
                        mounts=[],
                        env={},
                        cmd=["true"],
                        log_path=root / "sign.log",
                        sensitive_stage="sign-release",
                    )
            self.assertNotIn("KEY_MATERIAL_SHOULD_NEVER_PRINT", str(ctx4.exception))
            self.assertNotIn("KEY_MATERIAL_SHOULD_NEVER_PRINT", ctx4.exception.public_message or "")
            self.assertNotIn("KEY_MATERIAL_SHOULD_NEVER_PRINT", stderr_buf4.getvalue())
            self.assertIn("Sensitive stage sign-release", ctx4.exception.public_message or "")

    def test_inspect_tokay_super_capacity(self):
        import zipfile
        with tempfile.TemporaryDirectory() as tmp:
            tf_zip = Path(tmp) / "tokay-target_files.zip"
            with zipfile.ZipFile(tf_zip, "w") as zf:
                zf.writestr(
                    "META/misc_info.txt",
                    "virtual_ab=true\nsuper_partition_alignment=1048576\nproduct_disable_sparse=true\n",
                )
                zf.writestr(
                    "META/dynamic_partitions_info.txt",
                    "use_dynamic_partitions=true\n"
                    "virtual_ab=true\n"
                    "super_partition_alignment=1048576\n"
                    "dynamic_partition_list=product system system_dlkm system_ext vendor vendor_dlkm\n"
                    "super_partition_groups=google_dynamic_partitions\n"
                    "super_google_dynamic_partitions_group_size=8527020032\n"
                    "super_google_dynamic_partitions_partition_list=product system system_dlkm system_ext vendor vendor_dlkm\n"
                    "super_partition_size=8531214336\n"
                    "super_partition_error_limit=8006926336\n",
                )
                for part in ("product", "system", "system_dlkm", "system_ext", "vendor", "vendor_dlkm", "system_other"):
                    zf.writestr(f"IMAGES/{part}.img", b"x" * 4096)

            cap = NP._inspect_tokay_super_capacity(tf_zip, ROOT)
            self.assertTrue(cap["includesSystemOther"])
            self.assertEqual(cap["factorySuperUsedBytes"], 7 * 1048576)
            self.assertEqual(cap["dynamicAlignedBytes"], 6 * 1048576)
            self.assertEqual(cap["disableSparse"], {"product": "true"})
            line = NP._format_super_capacity_line("unsigned", cap)
            self.assertIn("7 parts=7.0/8136.0 MiB", line)

    def test_run_build_job_failure_isolates_log_upload_and_redacts_public_outputs(self):
        srv = MockR2Server()
        try:
            with tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                base_dir = root / "base"
                job_file = root / "job.json"
                job_file.write_text(json.dumps({
                    "schema": "taku.nightly-job/1",
                    "runId": "run-fail-1",
                    "commit": COMMIT_A,
                    "targets": ["tokay"],
                }), encoding="utf-8")

                secret_val = "syn-r2-" + hashlib.sha256(b"synthetic-r2-job").hexdigest()[:16]
                bearer_val = "syn-br-" + hashlib.sha256(b"synthetic-bearer-job").hexdigest()[:16]
                r2 = NP.R2Client(
                    endpoint=srv.endpoint,
                    bucket="taku-os-nightly",
                    access_key="SYN_TEST_KEY",
                    secret_key=secret_val,
                    timeout=5,
                )

                # Simulate log upload failure while status_cb still succeeds -> status.json MUST record failed!
                orig_put_file = r2.put_file

                def failing_log_put(key, path, **kw):
                    if key.startswith("logs/"):
                        raise NP.NightlyError("R2 PUT logs failed: raw body", public_message="R2 PUT logs failed")
                    return orig_put_file(key, path, **kw)

                lark_calls: list[tuple[str, list[str]]] = []

                def fake_prep(*_a, **_k):
                    print(f"[nightly] leak test val={secret_val} Bearer {bearer_val}", flush=True)
                    raise RuntimeError(f"boom internal val={secret_val}")

                env_patch = {
                    "TAKU_NIGHTLY_R2_ENDPOINT": srv.endpoint,
                    "TAKU_NIGHTLY_R2_BUCKET": "taku-os-nightly",
                    "TAKU_NIGHTLY_R2_ACCESS_KEY_ID": "SYN_TEST_KEY",
                    "TAKU_NIGHTLY_R2_SECRET_ACCESS_KEY": secret_val,
                    "TAKU_NIGHTLY_BASE_DIR": str(base_dir),
                    "TAKU_NIGHTLY_PUBLIC_URL": "https://nightly.taku.ai",
                    "TAKU_NIGHTLY_MIN_FREE_GIB": "0",
                    "LARK_WEBHOOK_URL": "https://open.larksuite.com/open-apis/bot/v2/hook/" + hashlib.sha256(b"hook").hexdigest()[:16],
                }
                with mock.patch.dict(os.environ, env_patch, clear=False), \
                     mock.patch.object(NP, "WORKER_LOCK_PATH", root / "worker.lock"), \
                     mock.patch.object(NP.R2Client, "from_env", return_value=r2), \
                     mock.patch.object(r2, "put_file", side_effect=failing_log_put), \
                     mock.patch.object(NP.subprocess, "check_output", return_value=""), \
                     mock.patch.object(NP, "prepare_repo_workspace", side_effect=fake_prep), \
                     mock.patch.object(NP, "send_lark_notification",
                                       side_effect=lambda _u, *, title, lines: lark_calls.append((title, lines))):
                    rc = NP.run_build_job(job_file=job_file)

                self.assertEqual(rc, 1)
                status = json.loads(r2.get_bytes("control/status.json").decode("utf-8"))
                self.assertEqual(status["phase"], "failed")
                self.assertTrue(status.get("logUploadError"))
                self.assertIn("Internal pipeline error (RuntimeError)", status["error"])
                self.assertNotIn(secret_val, status["error"])
                self.assertEqual(len(lark_calls), 1)
                self.assertNotIn(secret_val, "\n".join(lark_calls[0][1]))
                # Verify local mirrored log_file was redacted as well.
                logs = list((base_dir / "logs").glob("*.log"))
                self.assertEqual(len(logs), 1)
                log_text = logs[0].read_text(encoding="utf-8")
                self.assertNotIn(secret_val, log_text)
                self.assertNotIn(bearer_val, log_text)
        finally:
            srv.close()

    def test_run_build_job_success_log_upload_failure_does_not_fail_build(self):
        srv = MockR2Server()
        try:
            with tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                base_dir = root / "base"
                job_file = root / "job.json"
                job_file.write_text(json.dumps({
                    "schema": "taku.nightly-job/1",
                    "runId": "run-ok-1",
                    "commit": COMMIT_A,
                    "targets": ["emu64a"],
                }), encoding="utf-8")
                artifact_tar = root / "images.tar.gz"
                artifact_tar.write_bytes(b"tar-bytes")
                artifact_json = root / "images.json"
                artifact_json.write_text("{}", encoding="utf-8")

                r2 = srv.client()
                orig_put_file = r2.put_file

                def failing_log_put(key, path, **kw):
                    if key.startswith("logs/"):
                        raise NP.NightlyError("R2 PUT logs transient 503")
                    return orig_put_file(key, path, **kw)

                fake_emu = {
                    "target": "emu64a",
                    "arch": "arm64",
                    "files": {
                        "imagesTarGz": {
                            "filename": "TakuOS-nightly-emu64a-test.tar.gz",
                            "localPath": str(artifact_tar),
                            "r2RelKey": "emu64a/images.tar.gz",
                            "bytes": artifact_tar.stat().st_size,
                            "sha256": NP.sha256_file(artifact_tar),
                            "contentType": "application/gzip",
                        },
                        "imagesJson": {
                            "filename": "images.json",
                            "localPath": str(artifact_json),
                            "r2RelKey": "emu64a/images.json",
                            "bytes": artifact_json.stat().st_size,
                            "sha256": NP.sha256_file(artifact_json),
                            "contentType": "application/json",
                        },
                    },
                }

                env_patch = {
                    "TAKU_NIGHTLY_R2_ENDPOINT": srv.endpoint,
                    "TAKU_NIGHTLY_R2_BUCKET": "taku-os-nightly",
                    "TAKU_NIGHTLY_BASE_DIR": str(base_dir),
                    "TAKU_NIGHTLY_PUBLIC_URL": "https://nightly.taku.ai",
                    "TAKU_NIGHTLY_MIN_FREE_GIB": "0",
                    "LARK_WEBHOOK_URL": "",
                }
                with mock.patch.dict(os.environ, env_patch, clear=False), \
                     mock.patch.object(NP, "WORKER_LOCK_PATH", root / "worker.lock"), \
                     mock.patch.object(NP.R2Client, "from_env", return_value=r2), \
                     mock.patch.object(r2, "put_file", side_effect=failing_log_put), \
                     mock.patch.object(NP.subprocess, "check_output", return_value=""), \
                     mock.patch.object(NP, "prepare_repo_workspace", return_value={
                         "aligned": False, "audioAligned": False, "alignedCommit": COMMIT_A,
                         "assetCache": str(root / "cache"), "appKitArchive": "",
                     }), \
                     mock.patch.object(NP, "resolve_builder_image", return_value="img:1"), \
                     mock.patch.object(NP, "build_emulator_target", return_value=fake_emu), \
                     mock.patch.object(NP, "public_head_ok", return_value=True), \
                     mock.patch.object(NP, "send_lark_notification"):
                    rc = NP.run_build_job(job_file=job_file)

                self.assertEqual(rc, 0)
                status = json.loads(r2.get_bytes("control/status.json").decode("utf-8"))
                self.assertEqual(status["phase"], "succeeded")
                self.assertTrue(status.get("logUploadError"))
                self.assertIsNotNone(r2.get_bytes("latest.json"))

                # Also verify a transient R2 failure writing succeeded status.json AFTER publish
                # never falls into the failure handler or marks latest build failed.
                orig_put_bytes = r2.put_bytes
                seen_phases: list[str] = []

                def failing_succeeded_status_put(key, data, **kw):
                    if key == "control/status.json":
                        doc = json.loads(data.decode("utf-8"))
                        seen_phases.append(str(doc.get("phase")))
                        if doc.get("phase") == "succeeded":
                            raise NP.NightlyError("R2 PUT control/status.json returned HTTP 503")
                    return orig_put_bytes(key, data, **kw)

                lark_titles: list[str] = []
                with mock.patch.dict(os.environ, env_patch, clear=False), \
                     mock.patch.object(NP, "WORKER_LOCK_PATH", root / "worker.lock"), \
                     mock.patch.object(NP.R2Client, "from_env", return_value=r2), \
                     mock.patch.object(r2, "put_bytes", side_effect=failing_succeeded_status_put), \
                     mock.patch.object(NP.subprocess, "check_output", return_value=""), \
                     mock.patch.object(NP, "prepare_repo_workspace", return_value={
                         "aligned": False, "audioAligned": False, "alignedCommit": COMMIT_A,
                         "assetCache": str(root / "cache"), "appKitArchive": "",
                     }), \
                     mock.patch.object(NP, "resolve_builder_image", return_value="img:1"), \
                     mock.patch.object(NP, "build_emulator_target", return_value=fake_emu), \
                     mock.patch.object(NP, "public_head_ok", return_value=True), \
                     mock.patch.object(NP, "send_lark_notification",
                                       side_effect=lambda _u, *, title, lines: lark_titles.append(title)):
                    rc2 = NP.run_build_job(job_file=job_file)

                self.assertEqual(rc2, 0)
                self.assertNotIn("failed", seen_phases)
                self.assertTrue(any("Succeeded" in t for t in lark_titles))
                self.assertFalse(any("FAILED" in t for t in lark_titles))
        finally:
            srv.close()

    def _build_tokay_until_sign_check(self, root: Path, *, installed_tools, docker_run_checked):
        """Run build_tokay_target against a fake overlay until its sign-release --check fails."""
        import zipfile
        repo = root / "repo"
        (repo / "image").mkdir(parents=True)
        (repo / "image/source-lock.json").write_text(json.dumps({"platform": "android17"}), encoding="utf-8")
        (repo / "image/mixed_build.py").write_bytes((ROOT / "image/mixed_build.py").read_bytes())
        (repo / "image/devices/tokay").mkdir(parents=True)
        (repo / "image/devices/tokay/mixed-build").symlink_to(ROOT / "image/devices/tokay/mixed-build")
        snap_src = root / "snap_src"
        snap_src.mkdir()
        (snap_src / "input-manifest.json").write_text(json.dumps({"digest": "a" * 64, "files": []}), encoding="utf-8")

        keys_dir = root / "keys"
        keys_dir.mkdir()
        (keys_dir / "ime.x509.pem").write_text("dummy", encoding="utf-8")
        work_dir = root / "work"
        base_dir = root / "base"

        @contextmanager
        def fake_overlay(bdir: Path, name: str):
            merged = bdir / name / "merged"
            tf_dir = merged / "out/target/product/tokay/obj/PACKAGING/target_files_intermediates"
            tf_dir.mkdir(parents=True, exist_ok=True)
            tf_zip = tf_dir / "tokay-target_files.zip"
            with zipfile.ZipFile(tf_zip, "w") as zf:
                zf.writestr("META/misc_info.txt", "virtual_ab=true\nsuper_partition_alignment=1048576\n")
                zf.writestr(
                    "META/dynamic_partitions_info.txt",
                    "use_dynamic_partitions=true\nvirtual_ab=true\nsuper_partition_alignment=1048576\n"
                    "dynamic_partition_list=product system system_dlkm system_ext vendor vendor_dlkm\n"
                    "super_partition_groups=google_dynamic_partitions\n"
                    "super_google_dynamic_partitions_group_size=8527020032\n"
                    "super_google_dynamic_partitions_partition_list=product system system_dlkm system_ext vendor vendor_dlkm\n"
                    "super_partition_size=8531214336\nsuper_partition_error_limit=8006926336\n",
                )
                for part in ("product", "system", "system_dlkm", "system_ext", "vendor", "vendor_dlkm", "system_other"):
                    zf.writestr(f"IMAGES/{part}.img", b"x" * 4096)
            host_bin = merged / "out/host/linux-x86/bin"
            host_bin.mkdir(parents=True, exist_ok=True)
            for tool in installed_tools:
                p = host_bin / tool
                p.write_text("#!/bin/sh\n", encoding="utf-8")
                p.chmod(0o755)
            yield merged

        def fake_check_output(cmd, **kw):
            if cmd[0] == sys.executable:
                return json.dumps({"path": str(snap_src), "digest": "a" * 64})
            return COMMIT_A

        def fake_subproc_run(cmd, **kw):
            return subprocess.CompletedProcess(
                cmd, 2, stdout="", stderr="SENSITIVE_KEY_DIAG_NEVER_PUBLIC"
            )

        with mock.patch.object(NP.subprocess, "check_output", side_effect=fake_check_output), \
             mock.patch.object(NP, "seal_tokay_extra_inputs", return_value="a" * 64), \
             mock.patch.object(NP, "resolve_google_services_mount", return_value=(root / "gms", {})), \
             mock.patch.object(NP, "cert_der_sha256", return_value="b" * 64), \
             mock.patch.object(NP, "overlay_mount", side_effect=fake_overlay), \
             mock.patch.object(NP, "_reset_patched_aosp_repos"), \
             mock.patch.object(NP, "docker_run_checked", side_effect=docker_run_checked), \
             mock.patch.object(NP.subprocess, "run", side_effect=fake_subproc_run):
            with self.assertRaises(NP.NightlyError) as ctx:
                NP.build_tokay_target(
                    repo=repo,
                    base_dir=base_dir,
                    work_dir=work_dir,
                    keys_dir=keys_dir,
                    build_number="20261221080000",
                    builder_image="img:1",
                    asset_cache=root / "cache",
                    appkit_archive="",
                    sub_env={},
                    status_cb=lambda *_a, **_k: None,
                )
        return ctx.exception, work_dir

    def test_build_tokay_sign_check_failure_is_redacted_and_saved_locally(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            error, work_dir = self._build_tokay_until_sign_check(
                root, installed_tools=NP.REQUIRED_OTA_HOST_TOOLS, docker_run_checked=None)

            self.assertNotIn("SENSITIVE_KEY_DIAG_NEVER_PUBLIC", error.public_message or "")
            self.assertNotIn("SENSITIVE_KEY_DIAG_NEVER_PUBLIC", str(error))
            self.assertIn("Sensitive stage sign-release-check", error.public_message or "")
            self.assertIn("20261221080000-sign-check.log", error.public_message or "")
            # Must persist under base_dir/private-logs even after work_dir is removed by run_build_job finally.
            shutil.rmtree(work_dir, ignore_errors=True)
            private_dir = root / "base/private-logs"
            self.assertEqual(private_dir.stat().st_mode & 0o777, 0o700)
            local_log = private_dir / "20261221080000-sign-check.log"
            self.assertTrue(local_log.is_file())
            self.assertEqual(local_log.stat().st_mode & 0o777, 0o600)
            self.assertIn("SENSITIVE_KEY_DIAG_NEVER_PUBLIC", local_log.read_text(encoding="utf-8"))

    def test_sensitive_stage_docker_log_mode_0600_and_prune(self):
        with tempfile.TemporaryDirectory() as tmp:
            base_dir = Path(tmp) / "base"
            log_path = NP._private_stage_log_path(base_dir, "20261223120000", "sign-release")

            def fake_run(cmd, **kw):
                if cmd[0] == "docker" and cmd[1] == "run":
                    kw["stdout"].write(b"PRIVATE_SIGNING_OUTPUT\n")
                    kw["stdout"].flush()
                    return subprocess.CompletedProcess(cmd, 1)
                return subprocess.CompletedProcess(cmd, 0)

            stderr_buf = io.StringIO()
            with mock.patch.object(NP.subprocess, "run", side_effect=fake_run), \
                 redirect_stderr(stderr_buf):
                with self.assertRaises(NP.NightlyError) as ctx:
                    NP.docker_run_checked(
                        container_name="taku-test-sign-priv",
                        image="img:1",
                        mounts=[],
                        env={},
                        cmd=["true"],
                        log_path=log_path,
                        sensitive_stage="sign-release",
                    )

            self.assertEqual(log_path.stat().st_mode & 0o777, 0o600)
            self.assertIn("PRIVATE_SIGNING_OUTPUT", log_path.read_text(encoding="utf-8"))
            self.assertIn("20261223120000-sign-release.log", ctx.exception.public_message or "")
            self.assertNotIn(str(base_dir), ctx.exception.public_message or "")
            self.assertNotIn("PRIVATE_SIGNING_OUTPUT", ctx.exception.public_message or "")
            self.assertNotIn("PRIVATE_SIGNING_OUTPUT", stderr_buf.getvalue())

            for idx in range(5):
                p = NP._private_stage_log_path(base_dir, f"2026122312000{idx}", "sign-release")
                p.write_text(f"log-{idx}\n", encoding="utf-8")
            NP._prune_private_logs(base_dir, keep_count=2)
            remaining = sorted(p.name for p in (base_dir / "private-logs").glob("*.log"))
            self.assertEqual(remaining, ["20261223120003-sign-release.log", "20261223120004-sign-release.log"])

    def test_tmpfs_mount_root_lifecycle_and_fallbacks(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            mnt = root / "signed-tmpfs"
            fb = root / "fallback"
            calls: list[list[str]] = []
            mounted = False

            def fake_run(cmd, **kw):
                nonlocal mounted
                calls.append(cmd)
                if cmd[0] == "mountpoint":
                    return subprocess.CompletedProcess(cmd, 0 if mounted else 1)
                if cmd[0] == "mount":
                    mounted = True
                    return subprocess.CompletedProcess(cmd, 0, stdout="", stderr="")
                if cmd[0] == "umount":
                    mounted = False
                    return subprocess.CompletedProcess(cmd, 0, stdout="", stderr="")
                return subprocess.CompletedProcess(cmd, 0)

            with mock.patch.object(NP.os, "geteuid", return_value=0), \
                 mock.patch.object(NP, "_read_mem_available_gib", return_value=180.0), \
                 mock.patch.object(NP.subprocess, "run", side_effect=fake_run):
                with NP.tmpfs_mount(mnt, fallback_dir=fb, size_gib=48) as (out_dir, on_tmpfs):
                    self.assertTrue(on_tmpfs)
                    self.assertEqual(out_dir, mnt)
                    self.assertTrue(mounted)
            self.assertFalse(mounted)
            self.assertFalse(mnt.exists())
            self.assertTrue(any(c[:4] == ["mount", "-t", "tmpfs", "-o"] and "size=48G,mode=0700" in c for c in calls))
            self.assertTrue(any(c[0] == "umount" for c in calls))

            # Low RAM falls back cleanly without calling mount.
            calls.clear()
            with mock.patch.object(NP.os, "geteuid", return_value=0), \
                 mock.patch.object(NP, "_read_mem_available_gib", return_value=16.0), \
                 mock.patch.object(NP.subprocess, "run", side_effect=fake_run):
                with NP.tmpfs_mount(mnt, fallback_dir=fb, size_gib=48) as (out_dir, on_tmpfs):
                    self.assertFalse(on_tmpfs)
                    self.assertEqual(out_dir, fb)
                    self.assertTrue(fb.is_dir())
            self.assertEqual(calls, [])

            # Mount failure falls back cleanly.
            def failing_mount(cmd, **kw):
                if cmd[0] == "mountpoint":
                    return subprocess.CompletedProcess(cmd, 1)
                if cmd[0] == "mount":
                    return subprocess.CompletedProcess(cmd, 32, stdout="", stderr="permission denied")
                return subprocess.CompletedProcess(cmd, 0)

            with mock.patch.object(NP.os, "geteuid", return_value=0), \
                 mock.patch.object(NP, "_read_mem_available_gib", return_value=180.0), \
                 mock.patch.object(NP.subprocess, "run", side_effect=failing_mount):
                with NP.tmpfs_mount(mnt, fallback_dir=fb, size_gib=48) as (out_dir, on_tmpfs):
                    self.assertFalse(on_tmpfs)
                    self.assertEqual(out_dir, fb)
                    self.assertEqual(fb.stat().st_mode & 0o777, 0o700)

            # Busy stale mount refuses to stack a second mount and falls back cleanly.
            def busy_stale_mount(cmd, **kw):
                if cmd[0] == "mountpoint":
                    return subprocess.CompletedProcess(cmd, 0)
                if cmd[0] == "umount":
                    return subprocess.CompletedProcess(cmd, 32, stdout="", stderr="target is busy")
                if cmd[0] == "mount":
                    raise AssertionError("Must not stack mount when stale umount fails")
                return subprocess.CompletedProcess(cmd, 0)

            with mock.patch.object(NP.os, "geteuid", return_value=0), \
                 mock.patch.object(NP, "_read_mem_available_gib", return_value=180.0), \
                 mock.patch.object(NP.subprocess, "run", side_effect=busy_stale_mount):
                with NP.tmpfs_mount(mnt, fallback_dir=fb, size_gib=48) as (out_dir, on_tmpfs):
                    self.assertFalse(on_tmpfs)
                    self.assertEqual(out_dir, fb)

            # Symlink fallback dir must be rejected and never traversed/deleted.
            victim = root / "victim"
            victim.mkdir()
            sentinel = victim / "keep.txt"
            sentinel.write_text("do-not-delete", encoding="utf-8")
            sym_fb = root / "sym-fallback"
            sym_fb.symlink_to(victim)
            with mock.patch.object(NP.os, "geteuid", return_value=1000):
                with self.assertRaises(NP.NightlyError):
                    with NP.tmpfs_mount(mnt, fallback_dir=sym_fb, size_gib=48):
                        pass
            self.assertTrue(sentinel.is_file())

    def test_move_file_atomic_handles_exdev(self):
        import errno as _errno
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            src = root / "src.bin"
            dst = root / "sub/dst.bin"
            payload = b"signed-ota-payload" * 1024
            src.write_bytes(payload)

            def raise_exdev(self_path, target):
                raise OSError(_errno.EXDEV, "Invalid cross-device link")

            with mock.patch.object(Path, "replace", raise_exdev):
                NP._move_file_atomic(src, dst)

            self.assertFalse(src.exists())
            self.assertTrue(dst.is_file())
            self.assertEqual(dst.read_bytes(), payload)

    def test_check_disk_headroom_fails_fast_when_low(self):
        gib = 1024 ** 3
        with tempfile.TemporaryDirectory() as tmp:
            p = Path(tmp)
            low_usage = types.SimpleNamespace(total=1000 * gib, used=982 * gib, free=18 * gib)
            with mock.patch.object(NP.shutil, "disk_usage", return_value=low_usage):
                with self.assertRaises(NP.NightlyError) as ctx:
                    NP._check_disk_headroom(p, min_free_gib=30.0, stage="preparing")
            self.assertIn("Insufficient disk space", ctx.exception.public_message or "")
            self.assertIn("18.0 GiB free < 30.0 GiB required", ctx.exception.public_message or "")
            self.assertNotIn(str(p), ctx.exception.public_message or "")

            ok_usage = types.SimpleNamespace(total=1000 * gib, used=600 * gib, free=400 * gib)
            with mock.patch.object(NP.shutil, "disk_usage", return_value=ok_usage):
                free = NP._check_disk_headroom(p, min_free_gib=30.0, stage="preparing")
            self.assertAlmostEqual(free, 400.0, places=1)

    def test_required_ota_host_tools_cover_release_signing(self):
        spec = importlib.util.spec_from_file_location("sign_release_tools", ROOT / "image/sign-release.py")
        sign = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(sign)
        self.assertEqual(set(NP.REQUIRED_OTA_HOST_TOOLS),
                         {*sign.SIGNING_TOOLS, *sign.VERIFICATION_TOOLS, "avbtool", "aapt2"})
        self.assertEqual(len(NP.REQUIRED_OTA_HOST_TOOLS), len(set(NP.REQUIRED_OTA_HOST_TOOLS)))
        self.assertTrue({"unpack_bootimg", "lz4"} <= set(NP.REQUIRED_OTA_HOST_TOOLS))

    def test_build_tokay_builds_missing_ramdisk_tools_and_rechecks_them(self):
        old_tools = [t for t in NP.REQUIRED_OTA_HOST_TOOLS if t not in ("unpack_bootimg", "lz4")]
        for builds_tools in (False, True):
            with self.subTest(builds_tools=builds_tools), tempfile.TemporaryDirectory() as tmp:
                calls = []

                def fake_docker(**kw):
                    calls.append(kw["container_name"])
                    if builds_tools and "-ota-" in kw["container_name"]:
                        host_bin = kw["mounts"][0][0] / "out/host/linux-x86/bin"
                        for tool in ("unpack_bootimg", "lz4"):
                            (host_bin / tool).write_text("#!/bin/sh\n", encoding="utf-8")
                            (host_bin / tool).chmod(0o755)

                error, _work = self._build_tokay_until_sign_check(
                    Path(tmp), installed_tools=old_tools, docker_run_checked=fake_docker)
                self.assertTrue(any("-ota-" in name for name in calls), calls)
                if builds_tools:
                    self.assertIn("Sensitive stage sign-release-check", error.public_message or "")
                else:
                    self.assertIn("m otatools did not provide host tools: unpack_bootimg, lz4", str(error))

    def test_delivered_vendor_boot_must_be_the_verified_signed_image(self):
        verified = "a" * 64
        with tempfile.TemporaryDirectory() as tmp:
            evidence = Path(tmp) / "release-signing.json"
            delivered = [{"file": "boot.img", "bytes": 1, "sha256": "b" * 64},
                         {"file": "vendor_boot.img", "bytes": 1, "sha256": verified}]
            with self.assertRaisesRegex(NP.NightlyError, "Missing release signing evidence"):
                NP.verify_delivered_recovery_images(delivered, evidence)
            evidence.write_text(json.dumps({"recoveryRamdisks": {"images": [
                {"file": "vendor_boot.img", "bytes": 1, "sha256": verified}]}}), encoding="utf-8")
            NP.verify_delivered_recovery_images(delivered, evidence)

            tampered = [dict(r, sha256="c" * 64) if r["file"] == "vendor_boot.img" else r for r in delivered]
            with self.assertRaisesRegex(NP.NightlyError, "Delivered vendor_boot.img differs"):
                NP.verify_delivered_recovery_images(tampered, evidence)
            with self.assertRaisesRegex(NP.NightlyError, "lack vendor_boot.img"):
                NP.verify_delivered_recovery_images(delivered[:1], evidence)
            evidence.write_text(json.dumps({"targetFiles": {}}), encoding="utf-8")
            with self.assertRaisesRegex(NP.NightlyError, "lacks the verified vendor_boot.img"):
                NP.verify_delivered_recovery_images(delivered, evidence)

    def test_build_tokay_binds_packaged_recovery_images_before_release(self):
        source = (ROOT / "scripts/nightly_pipeline.py").read_text(encoding="utf-8")
        body = source[source.index("def build_tokay_target("):source.index("def _seal_emulator_input(")]
        binding = body.index("verify_delivered_recovery_images(packaged[\"manifest\"][\"recoveryImages\"]")
        self.assertLess(body.index("packaged = pub.package_release("), binding)
        self.assertLess(binding, body.index("src_recovery.replace(recovery_out)"))
        self.assertIn('signed_dir / "release-signing.json"', body[binding:binding + 200])

    @staticmethod
    def _write_synthetic_platform_lock(repo: Path, manifest_commit: str, projects: dict[str, str]) -> None:
        manifest_dir = repo / "image/manifests"
        manifest_dir.mkdir(parents=True, exist_ok=True)
        entries = "\n".join(
            f'  <project name="LineageOS/{p.replace("/", "_")}" path="{p}" revision="{rev}" />'
            for p, rev in sorted(projects.items())
        )
        manifest_xml = f'<?xml version="1.0" encoding="UTF-8"?>\n<manifest>\n{entries}\n</manifest>\n'
        manifest_path = manifest_dir / "platform.xml"
        manifest_path.write_text(manifest_xml, encoding="utf-8")
        lock = {
            "manifestCommit": manifest_commit,
            "platformManifestSha256": hashlib.sha256(manifest_path.read_bytes()).hexdigest(),
        }
        (repo / "image/source-lock.json").write_text(json.dumps(lock, indent=2) + "\n", encoding="utf-8")

    @staticmethod
    def _write_repo_project_head(source_root: Path, rel_path: str, head_value: str, *, style: str = "symlink") -> None:
        repo_dir = source_root / rel_path
        repo_dir.mkdir(parents=True, exist_ok=True)
        if style == "symlink":
            gitdir = source_root / ".repo/projects" / f"{rel_path}.git"
            gitdir.mkdir(parents=True, exist_ok=True)
            (gitdir / "HEAD").write_text(head_value + "\n", encoding="utf-8")
            rel_target = os.path.relpath(gitdir, repo_dir)
            (repo_dir / ".git").symlink_to(rel_target)
        elif style == "gitfile":
            gitdir = source_root / ".repo/projects" / f"{rel_path}.git"
            gitdir.mkdir(parents=True, exist_ok=True)
            (gitdir / "HEAD").write_text(head_value + "\n", encoding="utf-8")
            rel_target = os.path.relpath(gitdir, repo_dir)
            (repo_dir / ".git").write_text(f"gitdir: {rel_target}\n", encoding="utf-8")
        else:
            gitdir = repo_dir / ".git"
            gitdir.mkdir(parents=True, exist_ok=True)
            (gitdir / "HEAD").write_text(head_value + "\n", encoding="utf-8")

    def test_load_platform_manifest_pins_and_drift_detection(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            repo = root / "repo"
            merged = root / "merged"
            merged.mkdir()
            rev_fw = "1" * 40
            rev_vl = "2" * 40
            rev_soong = "3" * 40
            self._write_synthetic_platform_lock(
                repo,
                COMMIT_A,
                {
                    "frameworks/base": rev_fw,
                    "vendor/lineage": rev_vl,
                    "build/soong": rev_soong,
                },
            )
            commit, pins = NP._load_platform_manifest_pins(repo)
            self.assertEqual(commit, COMMIT_A)
            self.assertEqual(pins, {"frameworks/base": rev_fw, "vendor/lineage": rev_vl, "build/soong": rev_soong})

            self._write_repo_project_head(merged, "frameworks/base", rev_fw, style="symlink")
            self._write_repo_project_head(merged, "vendor/lineage", rev_vl, style="gitfile")
            self._write_repo_project_head(merged, "build/soong", rev_soong, style="dir")
            self.assertEqual(NP._find_platform_manifest_drift(merged, pins), [])

            # Symbolic ref HEAD is treated as drifted.
            (merged / ".repo/projects/frameworks/base.git/HEAD").write_text("ref: refs/heads/lineage-24.0\n", encoding="utf-8")
            drift = NP._find_platform_manifest_drift(merged, pins)
            self.assertEqual(drift, [("frameworks/base", None, rev_fw)])

            # Symlink escaping source_root must be rejected (treated as missing/drifted).
            outside = root / "outside.git"
            outside.mkdir()
            (outside / "HEAD").write_text(rev_fw + "\n", encoding="utf-8")
            (merged / "frameworks/base/.git").unlink()
            (merged / "frameworks/base/.git").symlink_to(outside)
            self.assertIsNone(NP._read_repo_project_head(merged, "frameworks/base"))

            # Tampered platform.xml fails closed against source-lock.json.
            (repo / "image/manifests/platform.xml").write_text("<manifest/>\n", encoding="utf-8")
            with self.assertRaisesRegex(NP.NightlyError, "does not match image/source-lock.json"):
                NP._load_platform_manifest_pins(repo)

    def test_sync_platform_source_skips_when_matched_and_syncs_when_drifted(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            repo = root / "repo"
            merged = root / "merged"
            base_dir = root / "base"
            results_dir = root / "results"
            input_dir = root / "input"
            for d in (merged, base_dir, results_dir, input_dir):
                d.mkdir(parents=True)

            old_rev = "7" * 40
            new_rev = "a" * 40
            self._write_synthetic_platform_lock(repo, COMMIT_B, {"frameworks/base": new_rev, "vendor/lineage": new_rev})
            self._write_repo_project_head(merged, "frameworks/base", new_rev)
            self._write_repo_project_head(merged, "vendor/lineage", new_rev)

            phases: list[str] = []
            with mock.patch.object(NP, "docker_run_checked") as mock_docker:
                synced = NP._sync_platform_source_if_needed(
                    target="emu64a",
                    repo=repo,
                    merged=merged,
                    input_dir=input_dir,
                    base_dir=base_dir,
                    results_dir=results_dir,
                    build_number="20261224010000",
                    builder_image="img:1",
                    status_cb=lambda p, **_k: phases.append(p),
                )
            self.assertFalse(synced)
            mock_docker.assert_not_called()
            self.assertEqual(phases, [])

            # Introduce drift and simulate repo sync updating HEADs inside merged.
            (merged / ".repo/projects/frameworks/base.git/HEAD").write_text(old_rev + "\n", encoding="utf-8")
            calls: list[dict[str, object]] = []

            def fake_sync_docker(**kw):
                calls.append(kw)
                (merged / ".repo/projects/frameworks/base.git/HEAD").write_text(new_rev + "\n", encoding="utf-8")

            with mock.patch.object(NP, "docker_run_checked", side_effect=fake_sync_docker):
                synced = NP._sync_platform_source_if_needed(
                    target="emu64a",
                    repo=repo,
                    merged=merged,
                    input_dir=input_dir,
                    base_dir=base_dir,
                    results_dir=results_dir,
                    build_number="20261224010000",
                    builder_image="img:1",
                    status_cb=lambda p, **_k: phases.append(p),
                )
            self.assertTrue(synced)
            self.assertEqual(phases, ["syncing:emu64a"])
            self.assertEqual(len(calls), 1)
            self.assertEqual(calls[0]["network"], "bridge")
            self.assertEqual(calls[0]["container_name"], "taku-nightly-emu64a-sync-20261224010000")
            sync_cmd = calls[0]["cmd"]
            self.assertIn("repo sync --detach --force-sync", sync_cmd[2])
            self.assertIn("rm -f .repo/local_manifests/taku-devices.xml", sync_cmd[2])
            self.assertEqual(tuple(sync_cmd[4:]), NP.PRE_SYNC_RESET_REPOS)
            self.assertIn("build/soong", NP.PRE_SYNC_RESET_REPOS)
            self.assertIn("build/blueprint", NP.PRE_SYNC_RESET_REPOS)
            self.assertIn("device/google/caimito", NP.PRE_SYNC_RESET_REPOS)

            # Post-sync remaining drift must fail closed.
            (merged / ".repo/projects/frameworks/base.git/HEAD").write_text(old_rev + "\n", encoding="utf-8")
            with mock.patch.object(NP, "docker_run_checked"):
                with self.assertRaisesRegex(NP.NightlyError, "still drifted after repo sync"):
                    NP._sync_platform_source_if_needed(
                        target="emu64a",
                        repo=repo,
                        merged=merged,
                        input_dir=input_dir,
                        base_dir=base_dir,
                        results_dir=results_dir,
                        build_number="20261224010000",
                        builder_image="img:1",
                        status_cb=lambda *_a, **_k: None,
                    )

    def test_build_emulator_target_syncs_before_build_and_gsi_cleans_upper_on_sync_failure(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            repo = root / "repo"
            repo.mkdir()
            base_dir = root / "base"
            work_dir = root / "work"
            build_number = "20261224020000"
            order: list[str] = []

            @contextmanager
            def fake_overlay(bdir: Path, name: str):
                upper = bdir / name / "upper"
                work = bdir / name / "work"
                merged = bdir / name / "merged"
                for d in (upper, work, merged):
                    d.mkdir(parents=True, exist_ok=True)
                yield merged

            def fake_sync(**kw):
                order.append(f"sync:{kw['target']}")
                return True

            def fake_reset(**kw):
                order.append("reset")

            def fake_docker(**kw):
                order.append(f"docker:{kw['network']}")
                results_dir = work_dir / "emu64a/results"
                (results_dir / "images.tar.gz").write_bytes(b"tar")
                (results_dir / "images.json").write_text(json.dumps({"product": "lineage_taku_emu_arm64"}), encoding="utf-8")

            with mock.patch.object(NP, "_seal_emulator_input", return_value=root / "emu-input"), \
                 mock.patch.object(NP, "overlay_mount", side_effect=fake_overlay), \
                 mock.patch.object(NP, "_sync_platform_source_if_needed", side_effect=fake_sync), \
                 mock.patch.object(NP, "_reset_patched_aosp_repos", side_effect=fake_reset), \
                 mock.patch.object(NP, "docker_run_checked", side_effect=fake_docker):
                out = NP.build_emulator_target(
                    target="emu64a",
                    arch="arm64",
                    repo=repo,
                    base_dir=base_dir,
                    work_dir=work_dir,
                    build_number=build_number,
                    builder_image="img:1",
                    asset_cache=root / "cache",
                    appkit_archive="",
                    sub_env={},
                    status_cb=lambda *_a, **_k: None,
                )
            self.assertEqual(order, ["sync:emu64a", "reset", "docker:none"])
            self.assertEqual(out["target"], "emu64a")

            # Verify gsi_arm64 still removes upper/work even when platform sync fails.
            with mock.patch.object(NP, "_seal_emulator_input", return_value=root / "emu-input"), \
                 mock.patch.object(NP, "overlay_mount", side_effect=fake_overlay), \
                 mock.patch.object(NP, "_sync_platform_source_if_needed", side_effect=NP.NightlyError("sync boom")):
                with self.assertRaisesRegex(NP.NightlyError, "sync boom"):
                    NP.build_gsi_target(
                        repo=repo,
                        base_dir=base_dir,
                        work_dir=work_dir,
                        build_number=build_number,
                        builder_image="img:1",
                        asset_cache=root / "cache",
                        appkit_archive="",
                        sub_env={},
                        status_cb=lambda *_a, **_k: None,
                    )
            self.assertFalse((base_dir / "gsi_arm64/upper").exists())
            self.assertFalse((base_dir / "gsi_arm64/work").exists())

    def test_emu64a_and_gsi_build_scripts_read_platform_xml_and_apply_build_workarounds(self):
        import re as _re
        for rel in ("image/devices/emu64a/build.sh", "image/gsi/build.sh"):
            text = (ROOT / rel).read_text(encoding="utf-8")
            self.assertEqual(_re.findall(r"\b[0-9a-f]{40}\b", text), [],
                             f"{rel} must derive platform pins from platform.xml rather than hardcoding SHAs")
            self.assertIn("/taku/image/source-lock.json /taku/image/manifests/platform.xml frameworks/base vendor/lineage", text)
            self.assertIn("python3 /taku/image/apply-build-workarounds.py --source-root /src --results-dir /results", text)
            # Extract and execute the inline pin-check snippet against synthetic git repos.
            marker = "python3 - /taku/image/source-lock.json /taku/image/manifests/platform.xml frameworks/base vendor/lineage <<'PY'\n"
            self.assertIn(marker, text)
            snippet = text.split(marker, 1)[1].split("\nPY\n", 1)[0]
            with tempfile.TemporaryDirectory() as tmp:
                base = Path(tmp)
                src = base / "src"
                taku = base / "taku"
                revs: dict[str, str] = {}
                for sub in ("frameworks/base", "vendor/lineage"):
                    d = src / sub
                    d.mkdir(parents=True)
                    subprocess.run(["git", "-C", str(d), "init", "-q"], check=True)
                    subprocess.run(["git", "-C", str(d), "config", "user.name", "Test"], check=True)
                    subprocess.run(["git", "-C", str(d), "config", "user.email", "test@example.invalid"], check=True)
                    (d / "README").write_text(sub, encoding="utf-8")
                    subprocess.run(["git", "-C", str(d), "add", "README"], check=True)
                    subprocess.run(["git", "-C", str(d), "commit", "-qm", "init"], check=True)
                    revs[sub] = subprocess.check_output(["git", "-C", str(d), "rev-parse", "HEAD"], text=True).strip()
                self._write_synthetic_platform_lock(taku, COMMIT_A, revs)
                ok = subprocess.run(
                    [sys.executable, "-c", snippet, str(taku / "image/source-lock.json"),
                     str(taku / "image/manifests/platform.xml"), "frameworks/base", "vendor/lineage"],
                    cwd=src, capture_output=True, text=True,
                )
                self.assertEqual(ok.returncode, 0, ok.stderr)

                # Mismatched HEAD must fail closed with clear diagnostic.
                self._write_synthetic_platform_lock(taku, COMMIT_A, {**revs, "frameworks/base": "f" * 40})
                bad = subprocess.run(
                    [sys.executable, "-c", snippet, str(taku / "image/source-lock.json"),
                     str(taku / "image/manifests/platform.xml"), "frameworks/base", "vendor/lineage"],
                    cwd=src, capture_output=True, text=True,
                )
                self.assertNotEqual(bad.returncode, 0)
                self.assertIn("frameworks/base: expected pinned " + "f" * 40, bad.stderr)

                # Tampered platform.xml must fail closed against source-lock.json.
                (taku / "image/manifests/platform.xml").write_text("<manifest/>\n", encoding="utf-8")
                tampered = subprocess.run(
                    [sys.executable, "-c", snippet, str(taku / "image/source-lock.json"),
                     str(taku / "image/manifests/platform.xml"), "frameworks/base", "vendor/lineage"],
                    cwd=src, capture_output=True, text=True,
                )
                self.assertNotEqual(tampered.returncode, 0)
                self.assertIn("does not match source-lock.json", tampered.stderr)

    def test_tokay_camera_calibration_is_canonical(self):
        import runpy as _runpy
        cal_path = ROOT / NP.PIXEL_CAMERA_CALIBRATION_REL
        self.assertTrue(cal_path.is_file(), f"Missing {NP.PIXEL_CAMERA_CALIBRATION_REL}")
        runtime_mod = _runpy.run_path(str(ROOT / "system/camera-pipeline/pixel/integration/runtime.py"))
        raw = cal_path.read_bytes()
        self.assertEqual(raw, runtime_mod["config_bytes"](raw))

    def test_ensure_tokay_tryon_inputs_seeds_and_persists_cache(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            repo = root / "repo"
            base_dir = root / "base"
            asset_cache = root / "cache"
            app_dir = repo / "system/tryon/app"
            app_dir.mkdir(parents=True)
            payload = b"tryon-aar-bytes"
            digest = hashlib.sha256(payload).hexdigest()
            (app_dir / "dependencies.lock.json").write_text(json.dumps({
                "artifacts": [{"file": "demo.aar", "bytes": len(payload), "sha256": digest}]
            }), encoding="utf-8")
            (app_dir / "prepare-native-deps.py").write_text(
                "def soong_inputs(root):\n    return ['system/tryon/app/downloads/demo.aar']\n",
                encoding="utf-8",
            )
            cached = asset_cache / "system/tryon/app/downloads/demo.aar"
            cached.parent.mkdir(parents=True)
            cached.write_bytes(payload)

            seen_cmds: list[list[str]] = []

            def fake_run(cmd, *, cwd=None, env=None):
                seen_cmds.append(cmd)
                stage_file = base_dir / "tryon-deps/downloads/demo.aar"
                self.assertEqual(stage_file.read_bytes(), payload)
                dst = repo / "system/tryon/app/downloads/demo.aar"
                dst.parent.mkdir(parents=True, exist_ok=True)
                dst.write_bytes(payload)

            with mock.patch.object(NP, "_run_host_cmd", side_effect=fake_run):
                self.assertTrue(NP._ensure_tokay_tryon_inputs(repo, base_dir, asset_cache, {}))
            self.assertEqual(len(seen_cmds), 1)
            self.assertIn("--download", seen_cmds[0])
            self.assertIn("--soong", seen_cmds[0])

    def test_ensure_tokay_camera_runtime_reuses_valid_cache_and_builds_when_stale(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            repo = root / "repo"
            base_dir = root / "base"
            integ = repo / "system/camera-pipeline/pixel/integration"
            integ.mkdir(parents=True)
            (integ / "tokay-calibration.properties").write_text(
                "mode=lut\nintensity=0\nmodel_rotation=270\ncamera_model_rotation.0=90\ncamera_model_rotation.1=270\n",
                encoding="utf-8",
            )
            (integ / "runtime.py").write_text(
                "from pathlib import Path\n"
                "def package_files(d):\n"
                "    if (Path(d) / 'ok.flag').is_file():\n"
                "        return ('runtime-manifest.json',)\n"
                "    raise SystemExit('stale')\n",
                encoding="utf-8",
            )
            cached = base_dir / "camera-cache/pixel-camera-runtime"
            cached.mkdir(parents=True)
            (cached / "runtime-manifest.json").write_text("{}", encoding="utf-8")
            (cached / "ok.flag").write_text("1", encoding="utf-8")

            with mock.patch.object(NP, "_run_host_cmd") as run_cmd:
                self.assertTrue(NP._ensure_tokay_camera_runtime(repo, base_dir, {}))
                run_cmd.assert_not_called()
            self.assertTrue((repo / "out/pixel-camera-runtime/ok.flag").is_file())

            # Stale cache must trigger fetch, offline build-service, and runtime.py stage.
            shutil.rmtree(repo / "out/pixel-camera-runtime")
            (cached / "ok.flag").unlink()
            agp_dir = base_dir / "gradle-home/caches/modules-2/files-2.1/com.android.tools.build/gradle/8.13.2"
            agp_dir.mkdir(parents=True)
            sdk_dir = base_dir / "sdk"
            (sdk_dir / "platforms/android-36").mkdir(parents=True)
            (sdk_dir / "platforms/android-36/source.properties").write_text("Pkg.Revision=1\n", encoding="utf-8")
            (sdk_dir / "build-tools/36.0.0").mkdir(parents=True)
            (sdk_dir / "build-tools/36.0.0/source.properties").write_text("Pkg.Revision=36.0.0\n", encoding="utf-8")
            ndk_bin = base_dir / "ndk/toolchains/llvm/prebuilt/linux-x86_64/bin"
            ndk_bin.mkdir(parents=True)
            (ndk_bin / "aarch64-linux-android30-clang").write_text("#!/bin/sh\n", encoding="utf-8")
            (ndk_bin / "llvm-strip").write_text("#!/bin/sh\n", encoding="utf-8")

            cmds: list[list[str]] = []

            def fake_build(cmd, *, cwd=None, env=None):
                cmds.append(cmd)
                if "runtime.py" in " ".join(cmd):
                    out = repo / "out/pixel-camera-runtime"
                    out.mkdir(parents=True, exist_ok=True)
                    (out / "runtime-manifest.json").write_text("{}", encoding="utf-8")
                    (out / "ok.flag").write_text("1", encoding="utf-8")

            with mock.patch.object(NP, "_run_host_cmd", side_effect=fake_build):
                self.assertTrue(
                    NP._ensure_tokay_camera_runtime(
                        repo,
                        base_dir,
                        {"ANDROID_SDK_ROOT": str(sdk_dir), "ANDROID_NDK_HOME": str(base_dir / "ndk")},
                    )
                )
            joined = [" ".join(c) for c in cmds]
            self.assertTrue(any("fetch-dependencies.py --engine mlkit" in c for c in joined), joined)
            self.assertTrue(any("build-service.py --engine mlkit" in c for c in joined), joined)
            self.assertTrue(any("runtime.py stage" in c and "tokay-calibration.properties" in c for c in joined), joined)
            self.assertTrue((cached / "ok.flag").is_file())

    def test_build_tokay_enables_tryon_preinstall_and_pixel_camera_runtime(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            captured_build_env: dict[str, str] = {}
            captured_snap_code: list[str] = []

            def fake_docker(**kw):
                if kw["container_name"].startswith("taku-nightly-tokay-2026"):
                    captured_build_env.update(kw["env"])

            orig_check_output = subprocess.check_output

            def wrap_build():
                repo = root / "repo"
                (repo / "image").mkdir(parents=True)
                (repo / "image/source-lock.json").write_text(json.dumps({"platform": "android17"}), encoding="utf-8")
                (repo / "image/mixed_build.py").write_bytes((ROOT / "image/mixed_build.py").read_bytes())
                (repo / "image/devices/tokay").mkdir(parents=True)
                (repo / "image/devices/tokay/mixed-build").symlink_to(ROOT / "image/devices/tokay/mixed-build")
                snap_src = root / "snap_src"
                (snap_src / "out/pixel-camera-runtime").mkdir(parents=True)
                (snap_src / "out/pixel-camera-runtime/runtime-manifest.json").write_text("{}", encoding="utf-8")
                (snap_src / "input-manifest.json").write_text(
                    json.dumps({"digest": "a" * 64, "tryonPreinstall": True, "files": []}),
                    encoding="utf-8",
                )
                keys_dir = root / "keys"
                keys_dir.mkdir()
                (keys_dir / "ime.x509.pem").write_text("dummy", encoding="utf-8")
                work_dir = root / "work"
                base_dir = root / "base"

                @contextmanager
                def fake_overlay(bdir: Path, name: str):
                    import zipfile
                    merged = bdir / name / "merged"
                    tf_dir = merged / "out/target/product/tokay/obj/PACKAGING/target_files_intermediates"
                    tf_dir.mkdir(parents=True, exist_ok=True)
                    with zipfile.ZipFile(tf_dir / "tokay-target_files.zip", "w") as zf:
                        zf.writestr("META/misc_info.txt", "virtual_ab=true\nsuper_partition_alignment=1048576\n")
                        zf.writestr(
                            "META/dynamic_partitions_info.txt",
                            "use_dynamic_partitions=true\nvirtual_ab=true\nsuper_partition_alignment=1048576\n"
                            "dynamic_partition_list=product system system_dlkm system_ext vendor vendor_dlkm\n"
                            "super_partition_groups=google_dynamic_partitions\n"
                            "super_google_dynamic_partitions_group_size=8527020032\n"
                            "super_google_dynamic_partitions_partition_list=product system system_dlkm system_ext vendor vendor_dlkm\n"
                            "super_partition_size=8531214336\nsuper_partition_error_limit=8006926336\n",
                        )
                        for part in ("product", "system", "system_dlkm", "system_ext", "vendor", "vendor_dlkm", "system_other"):
                            zf.writestr(f"IMAGES/{part}.img", b"x" * 4096)
                    host_bin = merged / "out/host/linux-x86/bin"
                    host_bin.mkdir(parents=True, exist_ok=True)
                    for tool in NP.REQUIRED_OTA_HOST_TOOLS:
                        p = host_bin / tool
                        p.write_text("#!/bin/sh\n", encoding="utf-8")
                        p.chmod(0o755)
                    yield merged

                def fake_co(cmd, **kw):
                    if cmd[0] == sys.executable:
                        captured_snap_code.append(cmd[-1])
                        return json.dumps({"path": str(snap_src), "digest": "a" * 64})
                    return COMMIT_A

                with mock.patch.object(NP, "_ensure_tokay_tryon_inputs", return_value=True), \
                     mock.patch.object(NP, "_ensure_tokay_camera_runtime", return_value=True), \
                     mock.patch.object(NP.subprocess, "check_output", side_effect=fake_co), \
                     mock.patch.object(NP, "seal_tokay_extra_inputs", return_value="a" * 64), \
                     mock.patch.object(NP, "resolve_google_services_mount", return_value=(root / "gms", {})), \
                     mock.patch.object(NP, "cert_der_sha256", return_value="b" * 64), \
                     mock.patch.object(NP, "overlay_mount", side_effect=fake_overlay), \
                     mock.patch.object(NP, "_reset_patched_aosp_repos"), \
                     mock.patch.object(NP, "docker_run_checked", side_effect=fake_docker), \
                     mock.patch.object(NP.subprocess, "run", return_value=subprocess.CompletedProcess([], 2, "", "fail")):
                    with self.assertRaises(NP.NightlyError):
                        NP.build_tokay_target(
                            repo=repo, base_dir=base_dir, work_dir=work_dir, keys_dir=keys_dir,
                            build_number="20261226180000", builder_image="img:1",
                            asset_cache=root / "cache", appkit_archive="", sub_env={},
                            status_cb=lambda *_a, **_k: None,
                        )
                return json.loads((work_dir / "tokay/results/run-input.json").read_text(encoding="utf-8"))

            run_input = wrap_build()
            self.assertTrue(any("preinstall_tryon=True" in code for code in captured_snap_code), captured_snap_code)
            self.assertTrue(run_input.get("tryonPreinstall"))
            self.assertTrue(run_input.get("pixelCameraRuntime"))
            self.assertEqual(captured_build_env.get("TAKU_PREINSTALL_TRYON"), "true")
            self.assertEqual(captured_build_env.get("TAKU_RELEASE_HARDENED"), "false")
            self.assertEqual(captured_build_env.get("TAKU_BUILD_VARIANT"), "userdebug")

if __name__ == "__main__":
    unittest.main()
