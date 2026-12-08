#!/usr/bin/env python3
"""Check builder isolation and immutable inputs without Docker or a ROM build."""
import datetime
import hashlib
import importlib.util
import json
import os
import pathlib
import runpy
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest import mock


ROOT = pathlib.Path(__file__).resolve().parents[1]
if str(ROOT / 'scripts') not in sys.path:
    sys.path.insert(0, str(ROOT / 'scripts'))


def load_module(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


config = load_module('image_build_config', ROOT / 'scripts/image_build_config.py')
with mock.patch.dict(sys.modules, {'image_build_config': config}):
    builder = load_module('image_builder', ROOT / 'scripts/pixel9-image.py')


class BuilderIsolation(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = pathlib.Path(self.temp.name)
        self.out = self.root / config.OUT.relative_to(ROOT)
        self.old_status = self.root / 'out/pixel9/status.json'
        self.old_status.parent.mkdir(parents=True)
        self.old_status.write_text('preserved Android 16 evidence')

    def test_android_17_identity_is_separate_from_android_16(self):
        old_out = ROOT / 'out/pixel9'
        self.assertNotEqual(config.OUT, old_out)
        self.assertNotIn(old_out, config.OUT.parents)
        self.assertNotEqual(config.NAME, 'taku-pixel9-build')
        self.assertNotEqual(config.VOLUME, 'taku-pixel9-lineage23-source')
        self.assertNotEqual(config.VOLUME, config.REFERENCE)
        self.assertEqual(config.REFERENCE, 'agentos-lineage23-source')
        self.assertEqual(config.PREVIOUS, 'taku-pixel9-lineage23-source')
        self.assertEqual(len({config.VOLUME, config.REFERENCE, config.PREVIOUS}), 3)
        self.assertNotEqual(config.REPORT, ROOT / 'docs/research/pixel9-image-build-state.json')
        self.assertNotEqual(config.CONFIG['reportPort'], 4343)
        self.assertEqual(config.SOURCE_LOCK['androidVersion'], 17)
        self.assertEqual(config.SOURCE_LOCK['apiLevel'], 37)

    def test_builder_override_requires_a_pinned_digest(self):
        expected = 'sha256:' + 'a' * 64
        with mock.patch.dict(os.environ, {'TAKU_BUILDER_IMAGE': expected}):
            self.assertEqual(load_module('config_override', ROOT / 'scripts/image_build_config.py').IMAGE, expected)
        with mock.patch.dict(os.environ, {'TAKU_BUILDER_IMAGE': 'builder:latest'}):
            with self.assertRaisesRegex(ValueError, 'pinned by digest'):
                load_module('config_bad_override', ROOT / 'scripts/image_build_config.py')

    def test_existing_builder_refuses_start_before_writing_status(self):
        with mock.patch.multiple(builder, ROOT=self.root, OUT=self.out), \
                mock.patch.object(builder.subprocess, 'run', return_value=mock.Mock(returncode=0)), \
                mock.patch.object(builder, 'snapshot') as snapshot:
            with self.assertRaisesRegex(SystemExit, 'Builder already exists'):
                builder.start()
            snapshot.assert_not_called()
        self.assertFalse(self.out.exists())
        self.assertEqual(self.old_status.read_text(), 'preserved Android 16 evidence')

    def test_go_runtime_limits_reject_invalid_or_unbounded_configuration(self):
        config.validate_go_runtime(config.CONFIG)
        for key, value in [('soongGoMemoryLimitGiB', 0), ('soongGoMemoryLimitGiB', True),
                           ('soongGoMemoryLimitGiB', '24'),
                           ('soongGoMemoryLimitGiB', config.CONFIG['memoryGiB']),
                           ('soongGoMaxProcs', 0), ('soongGoMaxProcs', False),
                           ('soongGoMaxProcs', config.CONFIG['cpuQuota'] + 1)]:
            with self.subTest(key=key, value=value):
                with self.assertRaises(ValueError):
                    config.validate_go_runtime({**config.CONFIG, key: value})

    def test_container_limits_and_recorded_settings_cannot_disagree(self):
        cloud = json.loads((ROOT / 'tooling/build-machines/cloud-c3d-standard-60.json').read_text())
        cloud_config = {**config.CONFIG, **{k: cloud[k] for k in config.MACHINE_KEYS},
                        'machineProfile': 'cloud-c3d-standard-60'}
        old_container = {'NanoCpus': 8_000_000_000, 'Memory': 36 * 1024**3, 'MemorySwap': 40 * 1024**3}
        env = {k: v for k, v in os.environ.items() if k != 'TAKU_BUILD_MACHINE'}
        with mock.patch.dict(os.environ, env, clear=True), mock.patch.object(builder, 'CONFIG', cloud_config):
            with self.assertRaisesRegex(SystemExit, 'does not fit the inherited container limits'):
                builder.container_resources(old_container)
        with mock.patch.dict(os.environ, {**env, 'TAKU_BUILD_MACHINE': 'cloud-c3d-standard-60'}, clear=True), \
                mock.patch.object(builder, 'CONFIG', cloud_config):
            cpus, memory, swap, settings = builder.container_resources(old_container)
        self.assertEqual((cpus, memory), (56, 200 * 1024**3))
        self.assertEqual(settings['ninjaJobs'], 56)
        with mock.patch.dict(os.environ, env, clear=True):
            cpus, memory, swap, settings = builder.container_resources(
                {'NanoCpus': 10_000_000_000, 'Memory': 36 * 1024**3, 'MemorySwap': 40 * 1024**3})
        self.assertEqual(cpus, 10)
        self.assertEqual(set(settings), {'machineProfile', 'ninjaJobs', 'r8SerialGc',
                                         'soongGoMemoryLimitGiB', 'soongGoMaxProcs'})
        with mock.patch.dict(os.environ, env, clear=True):
            with self.assertRaisesRegex(SystemExit, 'soongGoMemoryLimitGiB 24 >= 20 GiB'):
                builder.container_resources({'NanoCpus': 8_000_000_000, 'Memory': 20 * 1024**3,
                                             'MemorySwap': 20 * 1024**3})

    def test_previews_record_complete_machine_settings(self):
        source = (ROOT / 'scripts/pixel9-image.py').read_text()
        for function in ('def updater_preview', 'def google_apps_preview'):
            body = source[source.index(function):]
            body = body[:body.index('\ndef ', 1)]
            with self.subTest(function=function):
                self.assertIn("container_resources(info['HostConfig'])", body)
                self.assertLess(body.index('inputs.update(machine'), body.index("(results/'run-input.json').write_text"))
                self.assertNotIn("CONFIG['cpuQuota']", body)

    def test_start_mounts_opt_in_cache_with_inspected_toolchain_identity(self):
        snapshot = self.out / 'snapshot'
        (snapshot / 'image').mkdir(parents=True)
        (snapshot / 'image/kernel_cache.py').touch()
        (snapshot / 'input-manifest.json').write_text(json.dumps({'files': []}))
        cache = self.root / 'kernel prebuilts'
        image_id = 'sha256:' + 'c' * 64
        with mock.patch.multiple(builder, ROOT=self.root, OUT=self.out), \
                mock.patch.object(builder.subprocess, 'run', return_value=mock.Mock(returncode=1)), \
                mock.patch.object(builder.subprocess, 'check_output', side_effect=['b' * 40, b'', image_id]), \
                mock.patch.object(builder.subprocess, 'Popen'), \
                mock.patch.object(builder, 'run') as commands, \
                mock.patch.object(builder, 'ensure_report_server'), \
                mock.patch.object(builder, 'state'):
            builder.start(snapshot_input=(snapshot, 'a' * 64), kernel_cache_dir=cache)
        launch, = [call.args for call in commands.call_args_list if call.args[:2] == ('docker', 'run')]
        self.assertIn(f'type=bind,source={cache.resolve()},target=/kernel-cache', launch)
        self.assertIn('TAKU_KERNEL_CACHE_DIR=/kernel-cache', launch)
        self.assertIn(f'TAKU_KERNEL_BUILDER_IMAGE_ID={image_id}', launch)
        self.assertEqual(launch[-4], image_id)

    def test_start_mounts_reference_read_only_and_preserves_old_evidence(self):
        snapshot = self.out / 'snapshots' / ('a' * 64)
        snapshot.mkdir(parents=True)
        (snapshot / 'input-manifest.json').write_text(json.dumps({'files': []}))
        with mock.patch.multiple(builder, ROOT=self.root, OUT=self.out), \
                mock.patch.object(builder.subprocess, 'run', return_value=mock.Mock(returncode=1)), \
                mock.patch.object(builder.subprocess, 'check_output', side_effect=['b' * 40, b'']), \
                mock.patch.object(builder.subprocess, 'Popen'), \
                mock.patch.object(builder, 'run') as commands, \
                mock.patch.object(builder, 'ensure_report_server'), \
                mock.patch.object(builder, 'state'):
            builder.start(snapshot_input=(snapshot, 'a' * 64))
        launches = [call.args for call in commands.call_args_list if call.args[:2] == ('docker', 'run')]
        self.assertEqual(len(launches), 1)
        args = launches[0]
        mounts = [args[i + 1] for i, arg in enumerate(args) if arg == '--mount']
        self.assertIn(f'type=volume,source={config.REFERENCE},target=/reference,readonly', mounts)
        self.assertIn(f'type=volume,source={config.PREVIOUS},target=/previous,readonly', mounts)
        self.assertIn(f'type=volume,source={config.VOLUME},target=/src', mounts)
        self.assertIn(f'type=bind,source={snapshot},target=/taku,readonly', mounts)
        self.assertIn(f'type=bind,source={self.out},target=/results', mounts)
        self.assertEqual(self.old_status.read_text(), 'preserved Android 16 evidence')
        inputs = json.loads((self.out / 'run-input.json').read_text())
        for key in ('ninjaJobs', 'r8SerialGc', 'soongGoMemoryLimitGiB', 'soongGoMaxProcs'):
            self.assertEqual(inputs[key], config.CONFIG[key])
        self.assertEqual(inputs['machineProfile'], config.MACHINE)

    def test_google_mount_is_frozen_read_only_and_has_no_host_path_in_receipt(self):
        self.out.mkdir(parents=True)
        snapshot=self.root/'snapshot';(snapshot/'image').mkdir(parents=True)
        (snapshot/'image/google-services.lock.json').write_text('{}')
        (snapshot/'input-manifest.json').write_text(json.dumps({'files':[]}))
        mounted={'path':'/private/native-cache','commit':'c'*40,'lockSha256':'d'*64,
                 'mountPath':'/src/vendor/gapps','readOnly':True}
        with mock.patch.multiple(builder,ROOT=self.root,OUT=self.out), \
                mock.patch.object(builder.subprocess,'run',return_value=mock.Mock(returncode=1)), \
                mock.patch.object(builder.subprocess,'check_output',return_value='b'*40), \
                mock.patch.object(builder.subprocess,'Popen'), \
                mock.patch.object(builder,'run') as commands, \
                mock.patch.object(builder,'ensure_report_server'), mock.patch.object(builder,'state'), \
                mock.patch('runpy.run_path',return_value={'build_mount':lambda s,r:mounted}):
            builder.start(snapshot_input=(snapshot,'a'*64))
        launches=[call.args for call in commands.call_args_list if call.args[:2]==('docker','run')]
        self.assertIn('type=bind,source=/private/native-cache,target=/src/vendor/gapps,readonly',launches[0])
        inputs=json.loads((self.out/'run-input.json').read_text())
        self.assertEqual(inputs['googleServices'],{k:v for k,v in mounted.items() if k!='path'})

    def test_snapshot_carries_build_config_and_patch_without_host_scripts(self):
        files = {
            'Android.bp': 'fixture product',
            'image/app-kit-files.txt': (ROOT / 'image/app-kit-files.txt').read_text(),
            'tooling/app-kit/menu-app/build.sh': 'fixture menu builder',
            'tooling/app-kit/build-native.sh': 'fixture native helper',
            'image/build-config.json': (ROOT / 'image/build-config.json').read_text(),
            'image/apply-build-workarounds.py': (ROOT / 'image/apply-build-workarounds.py').read_text(),
            'image/runtime-assets.lock.json': '{"assets": []}',
            'system/assistant/markdown-dependencies.json': '{"assets": []}',
            'system/inputmethod/rom-input-lock.json': json.dumps({'sourceInputs': {}, 'path': 'out/fixture-ime.apk', 'sha256': hashlib.sha256(b'fixture IME').hexdigest(), 'jni': []}),
            'out/fixture-ime.apk': 'fixture IME',
            'system/audio-engine/rom-input-lock.json': json.dumps({'sourceInputs': {'scripts/audio-build-fixture.sh': hashlib.sha256(b'audio compiler input').hexdigest()}, 'assets': [{'path': 'system/audio-engine/prebuilt/models/fixture.onnx', 'sha256': hashlib.sha256(b'audio model').hexdigest()}]}),
            'system/audio-engine/prebuilt/models/fixture.onnx': 'audio model',
            'tooling/app-kit/apk-shell/src/org/agentos/runtime/AppApiClient.java': 'package org.agentos.runtime;',
            'scripts/audio-build-fixture.sh': 'audio compiler input',
            'scripts/image_build_config.py': 'host only',
            'tooling/build-machines/fixture-host.json': 'host resources only',
            'docs/user-notes.md': 'unrelated work',
            'system/agent-app/scripts/export-reply-contract.ts': (
                'const fs=require("node:fs"),p=require("node:path");'
                'const target=p.resolve(__dirname,"../../assistant/out/reply-assets/native/reply-contract.json");'
                'fs.mkdirSync(p.dirname(target),{recursive:true});'
                'fs.writeFileSync(target,JSON.stringify({schema:"taku.reply-contract/1",fixture:true}));'),
        }
        for name, content in files.items():
            path = self.root / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(content)
        listing = ('\0'.join(files) + '\0').encode()
        with mock.patch.multiple(builder, ROOT=self.root, OUT=self.out), \
                mock.patch.object(builder.subprocess, 'check_output', return_value=listing), \
                mock.patch.object(builder.runpy, 'run_path', return_value={'validate_inputs': mock.Mock()}) as validator:
            snapshot, _ = builder.snapshot()
        self.assertEqual(validator.call_args_list, [
            mock.call(str(self.root / 'image/agent_ui.py')),
            mock.call(str(self.root / 'system/audio-engine/prepare-rom.py')),
        ])
        records = json.loads((snapshot / 'input-manifest.json').read_text())['files']
        paths = {record['path'] for record in records}
        self.assertIn('tooling/app-kit/menu-app/build.sh', paths)
        self.assertIn('tooling/app-kit/build-native.sh', paths)
        self.assertIn('image/build-config.json', paths)
        self.assertIn('image/apply-build-workarounds.py', paths)
        self.assertIn('scripts/audio-build-fixture.sh', paths)
        self.assertIn('system/audio-engine/prebuilt/models/fixture.onnx', paths)
        self.assertIn('tooling/app-kit/apk-shell/src/org/agentos/runtime/AppApiClient.java', paths)
        self.assertNotIn('scripts/image_build_config.py', paths)
        self.assertNotIn('tooling/build-machines/fixture-host.json', paths)
        self.assertNotIn('docs/user-notes.md', paths)
        for record in records:
            self.assertEqual(builder.digest(snapshot / record['path']), record['sha256'])

    def test_verification_preserves_the_existing_candidate_build_number(self):
        snapshot = self.out / 'snapshots' / ('a' * 64)
        snapshot.mkdir(parents=True)
        (snapshot / 'input-manifest.json').write_text(json.dumps({'files': []}))
        (self.out / 'run-input.json').write_text(json.dumps({'buildNumber': '20261020024900'}))
        with mock.patch.multiple(builder, ROOT=self.root, OUT=self.out), \
                mock.patch.object(builder.subprocess, 'run', return_value=mock.Mock(returncode=1)), \
                mock.patch.object(builder.subprocess, 'check_output', side_effect=['b' * 40, b'']), \
                mock.patch.object(builder.subprocess, 'Popen'), \
                mock.patch.object(builder, 'run'), \
                mock.patch.object(builder, 'ensure_report_server'), \
                mock.patch.object(builder, 'state'):
            builder.start(verify=True, snapshot_input=(snapshot, 'a' * 64))
        self.assertEqual(json.loads((self.out / 'run-input.json').read_text())['buildNumber'],
                         '20261020024900')

    def start_with_variant(self, recorded, env, **kwargs):
        snapshot = self.out / 'snapshots' / ('a' * 64)
        snapshot.mkdir(parents=True, exist_ok=True)
        (snapshot / 'input-manifest.json').write_text(json.dumps({'files': []}))
        (self.out / 'run-input.json').write_text(json.dumps({'buildNumber': '20261020024900', **recorded}))
        environment = {k: v for k, v in builder.os.environ.items()
                       if k not in ('TAKU_RELEASE_HARDENED', 'TAKU_BUILD_VARIANT')}
        environment.update(env)
        with mock.patch.multiple(builder, ROOT=self.root, OUT=self.out), \
                mock.patch.dict(builder.os.environ, environment, clear=True), \
                mock.patch.object(builder.subprocess, 'run', return_value=mock.Mock(returncode=1)), \
                mock.patch.object(builder.subprocess, 'check_output', side_effect=['b' * 40, b'']), \
                mock.patch.object(builder.subprocess, 'Popen'), \
                mock.patch.object(builder, 'run') as launch, \
                mock.patch.object(builder, 'ensure_report_server'), \
                mock.patch.object(builder, 'state'):
            builder.start(snapshot_input=(snapshot, 'a' * 64), **kwargs)
        docker = next(call.args for call in launch.call_args_list if call.args[:2] == ('docker', 'run'))
        return json.loads((self.out / 'run-input.json').read_text()), docker

    def test_release_variant_is_recorded_and_passed_to_the_builder(self):
        cases = (
            ({}, 'user', True),
            ({'TAKU_BUILD_VARIANT': 'userdebug'}, 'userdebug', True),
            ({'TAKU_BUILD_VARIANT': 'userdebug', 'TAKU_RELEASE_HARDENED': 'true'}, 'userdebug', True),
            ({'TAKU_BUILD_VARIANT': 'userdebug', 'TAKU_RELEASE_HARDENED': 'false'}, 'userdebug', False),
        )
        for env, expected_variant, expected in cases:
            with self.subTest(env=env):
                inputs, docker = self.start_with_variant({}, env)
                self.assertEqual(inputs['buildVariant'], expected_variant)
                self.assertIs(inputs['releaseHardened'], expected)
                self.assertIn('TAKU_BUILD_VARIANT=' + expected_variant, docker)
                self.assertIn('TAKU_RELEASE_HARDENED=' + ('true' if expected else 'false'), docker)
                for name in builder.PER_RUN_OUTPUTS:
                    (self.out / name).unlink(missing_ok=True)

    def test_verify_keeps_the_recorded_release_variant(self):
        inputs, docker = self.start_with_variant({'releaseHardened': True}, {}, verify=True)
        self.assertIs(inputs['releaseHardened'], True)
        self.assertIn('TAKU_RELEASE_HARDENED=true', docker)
        inputs, docker = self.start_with_variant({}, {}, verify=True)
        self.assertNotIn('releaseHardened', inputs)
        self.assertFalse(any(str(arg).startswith('TAKU_RELEASE_HARDENED=') for arg in docker))

    def test_conflicting_or_invalid_release_variant_is_rejected_before_launch(self):
        for recorded, env, kwargs in (({'releaseHardened': True}, {'TAKU_RELEASE_HARDENED': 'false'}, {'verify': True}),
                                      ({}, {'TAKU_RELEASE_HARDENED': 'false'}, {}),
                                      ({}, {'TAKU_BUILD_VARIANT': 'user', 'TAKU_RELEASE_HARDENED': 'false'}, {}),
                                      ({}, {'TAKU_RELEASE_HARDENED': 'yes'}, {})):
            with self.subTest(env=env), self.assertRaises(SystemExit):
                self.start_with_variant(recorded, env, **kwargs)

    def lifecycle_fixture(self):
        snapshot = self.out / 'snapshots' / ('a' * 64)
        snapshot.mkdir(parents=True)
        (snapshot / 'input-manifest.json').write_text(json.dumps({'files': []}))
        (self.out / 'run-input.json').write_text(json.dumps({'buildNumber': '20261019233845'}))
        (self.out / 'status.json').write_text(json.dumps({'romBuilt': False, 'phase': 'failed-exit-1'}))
        for name in ['build.log', 'resolved-manifest.xml', 'resolved-kernel-manifest.xml',
                     'kernel-artifacts.json', 'build-workarounds.json']:
            (self.out / name).write_text('preserved failed attempt: ' + name)
        return snapshot

    def test_resume_retains_build_number_and_archives_failed_attempt(self):
        snapshot = self.lifecycle_fixture()
        for name in builder.PER_RUN_OUTPUTS:
            (self.out / name).write_text('same candidate evidence: ' + name)
        previous = {p.name: p.read_bytes() for p in self.out.iterdir() if p.is_file()}
        info = {'Id': '3e6719b3d817' + '0' * 52,
                'State': {'Running': False, 'ExitCode': 1},
                'HostConfig': {'NanoCpus': 8_000_000_000, 'Memory': 36 * 1024**3,
                               'MemorySwap': 40 * 1024**3}}
        with mock.patch.multiple(builder, ROOT=self.root, OUT=self.out), \
                mock.patch.object(builder.subprocess, 'run', return_value=mock.Mock(returncode=1)), \
                mock.patch.object(builder.subprocess, 'check_output',
                                  side_effect=[json.dumps([info]).encode(), 'b' * 40, b'']), \
                mock.patch.object(builder.subprocess, 'Popen'), \
                mock.patch.object(builder, 'snapshot', return_value=(snapshot, 'a' * 64)), \
                mock.patch.object(builder, 'run') as commands, \
                mock.patch.object(builder, 'ensure_report_server'), \
                mock.patch.object(builder, 'state'):
            builder.retry(resume=True)
        recorded = json.loads((self.out / 'run-input.json').read_text())
        self.assertEqual(recorded['buildNumber'], '20261019233845')
        self.assertTrue(recorded['resumeCompile'])
        self.assertFalse(recorded['incrementalIntegration'])
        history = self.out / 'attempts' / info['Id'][:12]
        for name, content in previous.items():
            self.assertEqual((history / name).read_bytes(), content)
        for name in builder.PER_RUN_OUTPUTS:
            self.assertEqual((self.out / name).read_bytes(), previous[name])
        commands.assert_any_call('docker', 'rename', config.NAME,
                                 config.NAME + '-failed-' + info['Id'][:12])
        launch = next(c.args for c in commands.call_args_list if c.args[:2] == ('docker', 'run'))
        self.assertEqual(launch[-1], 'bash /taku/image/build.sh --resume > /results/build.log 2>&1')
        self.assertIn(f'type=volume,source={config.VOLUME},target=/src', launch)
        self.assertEqual((snapshot / 'input-manifest.json').read_text(), json.dumps({'files': []}))

    def test_invalid_release_variant_mutates_nothing_in_retry_resume_verify_or_rebuild(self):
        cases = [
            ('retry', {}, {'releaseHardened': True}, 'false'),
            ('retry', {'resume': True}, {'releaseHardened': True}, 'false'),
            ('retry', {'verify': True}, {'releaseHardened': False}, 'true'),
            ('retry', {}, {}, 'true'),  # legacy candidate cannot be relabelled
            ('rebuild', {}, {'releaseHardened': False}, 'yes'),
        ]
        info = {'Id': 'd' * 64, 'State': {'Running': False, 'ExitCode': 1}, 'HostConfig': {}}
        for action, kwargs, recorded, env in cases:
            with self.subTest(action=action, kwargs=kwargs, recorded=recorded, env=env):
                self.lifecycle_fixture()
                (self.out / 'run-input.json').write_text(json.dumps({'buildNumber': '20261019233845', **recorded}))
                for name in builder.PER_RUN_OUTPUTS:
                    (self.out / name).write_text('live evidence: ' + name)
                before = {p.name: p.read_bytes() for p in self.out.iterdir() if p.is_file()}
                with mock.patch.multiple(builder, ROOT=self.root, OUT=self.out), \
                        mock.patch.dict(builder.os.environ, {'TAKU_RELEASE_HARDENED': env}), \
                        mock.patch.object(builder.subprocess, 'run', return_value=mock.Mock(returncode=1)), \
                        mock.patch.object(builder.subprocess, 'check_output',
                                          side_effect=[json.dumps([info]).encode(), 'b' * 40, b'']), \
                        mock.patch.object(builder.subprocess, 'Popen'), \
                        mock.patch.object(builder, 'export') as export, \
                        mock.patch.object(builder, 'run') as commands, \
                        mock.patch.object(builder, 'ensure_report_server'), \
                        mock.patch.object(builder, 'state'):
                    with self.assertRaises(SystemExit):
                        getattr(builder, action)(**kwargs)
                commands.assert_not_called()
                export.assert_not_called()
                self.assertFalse((self.out / 'attempts').exists())
                self.assertEqual({p.name: p.read_bytes() for p in self.out.iterdir() if p.is_file()}, before)
                shutil.rmtree(self.out / 'snapshots', ignore_errors=True)

    def camera_lifecycle_fixture(self, dispatcher=False, hardened_builder=False):
        snapshot = self.lifecycle_fixture()
        receipt = snapshot / builder.CAMERA_RUNTIME / 'runtime-manifest.json'
        receipt.parent.mkdir(parents=True)
        receipt.write_text('recorded camera receipt')
        tracked = [receipt]
        build_sh = snapshot / 'image/build.sh'
        build_sh.parent.mkdir(parents=True, exist_ok=True)
        if dispatcher:
            build_sh.write_text((ROOT / 'image/build.sh').read_text())
            build_cfg = snapshot / 'image/build-config.json'
            build_cfg.write_text(json.dumps({'devicePack': 'tokay'}))
            tokay_sh = snapshot / 'image/devices/tokay/build.sh'
            tokay_sh.parent.mkdir(parents=True, exist_ok=True)
            tokay_sh.write_text(
                'TAKU_RELEASE_HARDENED=$(python3 /taku/image/release_variant.py resolve)\n'
                if hardened_builder else '#!/bin/bash\n# legacy pack fixture\n'
            )
            tracked.extend([build_sh, build_cfg, tokay_sh])
        else:
            build_sh.write_text('#!/bin/bash\n# legacy pre-hardening build.sh fixture\n')
            tracked.append(build_sh)
        records = sorted(
            [{'path': p.relative_to(snapshot).as_posix(), 'sha256': builder.digest(p)} for p in tracked],
            key=lambda item: item['path'],
        )
        key = hashlib.sha256(json.dumps(records, sort_keys=True).encode()).hexdigest()
        (snapshot / 'input-manifest.json').write_text(json.dumps({'digest': key, 'files': records}))
        run_input = self.out / 'run-input.json'
        previous = json.loads(run_input.read_text())
        previous.update(snapshotPath=str(snapshot), snapshotDigest=key, buildVariant='userdebug',
                        sourceCommit='b' * 40, sourceTreeDirty=False, pixelCameraRuntime=True)
        run_input.write_text(json.dumps(previous))
        return snapshot, receipt, previous

    def test_camera_resume_and_legacy_verify_keep_archived_inputs(self):
        snapshot, _, previous = self.camera_lifecycle_fixture()
        run_input = self.out / 'run-input.json'
        for mode in ('resume', 'verify'):
            with self.subTest(mode=mode):
                saved = previous.copy()
                if mode == 'verify':
                    del saved['buildVariant'], saved['pixelCameraRuntime']
                run_input.write_text(json.dumps(saved))
                info = {'Id': hashlib.sha256(mode.encode()).hexdigest(),
                        'State': {'Running': False, 'ExitCode': 1}, 'HostConfig': {}}
                with mock.patch.multiple(builder, ROOT=self.root, OUT=self.out), \
                        mock.patch.dict(builder.os.environ, {}, clear=True), \
                        mock.patch.object(builder.subprocess, 'run', return_value=mock.Mock(returncode=1)), \
                        mock.patch.object(builder.subprocess, 'check_output', return_value=json.dumps([info]).encode()) as inspect, \
                        mock.patch.object(builder.subprocess, 'Popen'), \
                        mock.patch.object(builder, 'snapshot') as reseal, \
                        mock.patch.object(builder, 'run') as commands, \
                        mock.patch.object(builder, 'ensure_report_server'), \
                        mock.patch.object(builder, 'state'):
                    builder.retry(**{mode: True})
                    reseal.assert_not_called()
                    inspect.assert_called_once_with(['docker', 'inspect', config.NAME])
                result = json.loads(run_input.read_text())
                for field in ('buildNumber', 'snapshotPath', 'snapshotDigest', 'buildVariant',
                              'sourceCommit', 'sourceTreeDirty', 'pixelCameraRuntime'):
                    self.assertEqual(result[field], previous[field], field)
                launch = next(call.args for call in commands.call_args_list if call.args[:2] == ('docker', 'run'))
                self.assertIn(f'type=bind,source={snapshot},target=/taku,readonly', launch)
                self.assertIn('TAKU_BUILD_VARIANT=userdebug', launch)

    def test_camera_resume_rejects_variant_override_or_changed_runtime_before_archiving(self):
        _, receipt, _ = self.camera_lifecycle_fixture()
        info = {'Id': 'c' * 64, 'State': {'Running': False, 'ExitCode': 1}, 'HostConfig': {}}
        with mock.patch.multiple(builder, ROOT=self.root, OUT=self.out), \
                mock.patch.object(builder.subprocess, 'check_output', return_value=json.dumps([info]).encode()), \
                mock.patch.object(builder, 'archive_run_evidence') as archive, \
                mock.patch.object(builder, 'run') as commands:
            with mock.patch.dict(builder.os.environ, {'TAKU_BUILD_VARIANT': 'user'}):
                with self.assertRaisesRegex(SystemExit, 'recorded Pixel camera build variant userdebug'):
                    builder.retry(resume=True)
            receipt.write_text('unrecorded camera receipt')
            with self.assertRaisesRegex(SystemExit, 'staged runtime file differs'):
                builder.retry(resume=True)
            archive.assert_not_called()
            commands.assert_not_called()

    def test_camera_runtime_requires_dev_variant_across_launch_entries(self):
        snapshot, _, previous = self.camera_lifecycle_fixture()
        run_input = self.out / 'run-input.json'
        info = {'Id': 'e' * 64, 'State': {'Running': False, 'ExitCode': 1}, 'HostConfig': {}}
        # Fresh start: userdebug with default releaseHardened=true (release-preview) must be rejected.
        with mock.patch.multiple(builder, ROOT=self.root, OUT=self.out), \
                mock.patch.dict(builder.os.environ, {'TAKU_BUILD_VARIANT': 'userdebug'}, clear=True), \
                mock.patch.object(builder, 'run') as commands:
            with self.assertRaisesRegex(SystemExit, 'TAKU_RELEASE_HARDENED=false'):
                builder.start(snapshot_input=(snapshot, previous['snapshotDigest']))
            commands.assert_not_called()
        # Fresh start: explicit dev variant (userdebug + TAKU_RELEASE_HARDENED=false) succeeds.
        with mock.patch.multiple(builder, ROOT=self.root, OUT=self.out), \
                mock.patch.dict(builder.os.environ, {'TAKU_BUILD_VARIANT': 'userdebug', 'TAKU_RELEASE_HARDENED': 'false'}, clear=True), \
                mock.patch.object(builder.subprocess, 'run', return_value=mock.Mock(returncode=1)), \
                mock.patch.object(builder.subprocess, 'check_output', side_effect=['b' * 40, b'']), \
                mock.patch.object(builder.subprocess, 'Popen'), \
                mock.patch.object(builder, 'run') as commands, \
                mock.patch.object(builder, 'ensure_report_server'), \
                mock.patch.object(builder, 'state'):
            builder.start(snapshot_input=(snapshot, previous['snapshotDigest']))
            launch = next(call.args for call in commands.call_args_list if call.args[:2] == ('docker', 'run'))
            self.assertIn('TAKU_BUILD_VARIANT=userdebug', launch)
            self.assertIn('TAKU_RELEASE_HARDENED=false', launch)
            self.assertIs(json.loads(run_input.read_text())['pixelCameraRuntime'], True)
        # Empty TAKU_BUILD_VARIANT falls back cleanly instead of failing with an empty value error.
        with mock.patch.dict(builder.os.environ, {'TAKU_BUILD_VARIANT': ''}, clear=True):
            self.assertEqual(builder.pixel_build_variant(self.root), 'user')
        # Retry/resume/verify with hardened recorded candidate reject before archiving/renaming.
        hardened_rec = {**previous, 'releaseHardened': True}
        run_input.write_text(json.dumps(hardened_rec))
        staged_root_camera = self.root / builder.CAMERA_RUNTIME / 'runtime-manifest.json'
        staged_root_camera.parent.mkdir(parents=True, exist_ok=True)
        staged_root_camera.write_text('staged checkout camera receipt')
        try:
            for kwargs in ({}, {'resume': True}, {'verify': True}):
                with self.subTest(retry_kwargs=kwargs):
                    with mock.patch.multiple(builder, ROOT=self.root, OUT=self.out), \
                            mock.patch.dict(builder.os.environ, {}, clear=True), \
                            mock.patch.object(builder.subprocess, 'check_output', return_value=json.dumps([info]).encode()), \
                            mock.patch.object(builder, 'archive_run_evidence') as archive, \
                            mock.patch.object(builder, 'run') as commands:
                        with self.assertRaisesRegex(SystemExit, 'TAKU_RELEASE_HARDENED=false'):
                            builder.retry(**kwargs)
                        archive.assert_not_called()
                        commands.assert_not_called()
        finally:
            shutil.rmtree(self.root / builder.CAMERA_RUNTIME, ignore_errors=True)
        # Legacy userdebug receipt (no releaseHardened) on plain retry (fresh current builder)
        # or resume/verify against a current hardened-default snapshot rejects before archival/rename.
        legacy_rec = {k: v for k, v in previous.items() if k != 'releaseHardened'}
        run_input.write_text(json.dumps(legacy_rec))
        staged_root_camera.parent.mkdir(parents=True, exist_ok=True)
        staged_root_camera.write_text('staged checkout camera receipt')
        try:
            for name in builder.PER_RUN_OUTPUTS:
                (self.out / name).write_text('live evidence: ' + name)
            before = {p.name: p.read_bytes() for p in self.out.iterdir() if p.is_file()}
            with mock.patch.multiple(builder, ROOT=self.root, OUT=self.out), \
                    mock.patch.dict(builder.os.environ, {}, clear=True), \
                    mock.patch.object(builder.subprocess, 'check_output', return_value=json.dumps([info]).encode()), \
                    mock.patch.object(builder, 'run') as commands:
                with self.assertRaisesRegex(SystemExit, 'TAKU_RELEASE_HARDENED=false'):
                    builder.retry()
            commands.assert_not_called()
            self.assertFalse((self.out / 'attempts').exists())
            self.assertEqual({p.name: p.read_bytes() for p in self.out.iterdir() if p.is_file()}, before)
            # Missing or tampered frozen entry script on legacy camera snapshot must reject before archival/rename.
            build_sh = snapshot / 'image/build.sh'
            orig_build = build_sh.read_bytes()
            for mutation, pattern in (('missing', 'snapshot builder file missing'), ('changed', 'snapshot builder file differs')):
                with self.subTest(legacy_entry_script=mutation):
                    if mutation == 'missing':
                        build_sh.unlink()
                    else:
                        build_sh.write_bytes(orig_build + b'# tampered\n')
                    try:
                        for kwargs in ({'resume': True}, {'verify': True}):
                            with mock.patch.multiple(builder, ROOT=self.root, OUT=self.out), \
                                    mock.patch.dict(builder.os.environ, {}, clear=True), \
                                    mock.patch.object(builder.subprocess, 'check_output', return_value=json.dumps([info]).encode()), \
                                    mock.patch.object(builder, 'run') as commands:
                                with self.assertRaisesRegex(SystemExit, pattern):
                                    builder.retry(**kwargs)
                            commands.assert_not_called()
                            self.assertFalse((self.out / 'attempts').exists())
                            self.assertEqual({p.name: p.read_bytes() for p in self.out.iterdir() if p.is_file()}, before)
                    finally:
                        build_sh.write_bytes(orig_build)
            # Dispatcher snapshot: intact hardened pack rejects legacy receipt; missing/tampered pack script rejects too.
            shutil.rmtree(snapshot)
            disp_snap, _, disp_prev = self.camera_lifecycle_fixture(dispatcher=True, hardened_builder=True)
            run_input.write_text(json.dumps({k: v for k, v in disp_prev.items() if k != 'releaseHardened'}))
            tokay_sh = disp_snap / 'image/devices/tokay/build.sh'
            orig_tokay = tokay_sh.read_bytes()
            for state, pattern in (
                ('intact-hardened', 'TAKU_RELEASE_HARDENED=false'),
                ('missing-pack', 'snapshot builder file missing'),
                ('changed-pack', 'snapshot builder file differs'),
            ):
                with self.subTest(dispatcher_state=state):
                    if state == 'missing-pack':
                        tokay_sh.unlink()
                    elif state == 'changed-pack':
                        tokay_sh.write_bytes(orig_tokay + b'# tampered\n')
                    try:
                        for kwargs in ({'resume': True}, {'verify': True}):
                            with mock.patch.multiple(builder, ROOT=self.root, OUT=self.out), \
                                    mock.patch.dict(builder.os.environ, {}, clear=True), \
                                    mock.patch.object(builder.subprocess, 'check_output', return_value=json.dumps([info]).encode()), \
                                    mock.patch.object(builder, 'archive_run_evidence') as archive, \
                                    mock.patch.object(builder, 'run') as commands:
                                with self.assertRaisesRegex(SystemExit, pattern):
                                    builder.retry(**kwargs)
                                archive.assert_not_called()
                                commands.assert_not_called()
                    finally:
                        tokay_sh.write_bytes(orig_tokay)
            snapshot = disp_snap
            previous = disp_prev
        finally:
            shutil.rmtree(self.root / builder.CAMERA_RUNTIME, ignore_errors=True)
        # Rebuild with staged camera and default hardened userdebug rejects before export/archive/rename.
        with mock.patch.multiple(builder, ROOT=self.root, OUT=self.out), \
                mock.patch.dict(builder.os.environ, {'TAKU_BUILD_VARIANT': 'userdebug'}, clear=True), \
                mock.patch.object(builder.subprocess, 'check_output', return_value=json.dumps([info]).encode()), \
                mock.patch.object(builder, 'export') as export, \
                mock.patch.object(builder, 'archive_run_evidence') as archive, \
                mock.patch.object(builder, 'run') as commands:
            with self.assertRaisesRegex(SystemExit, 'TAKU_RELEASE_HARDENED=false'):
                builder.rebuild(snapshot_input=(snapshot, previous['snapshotDigest']))
            export.assert_not_called()
            archive.assert_not_called()
            commands.assert_not_called()

    def test_invalid_inherited_resources_reject_before_retiring_builder(self):
        snapshot, _, previous = self.camera_lifecycle_fixture()
        tight_host = {'NanoCpus': 1_000_000_000, 'Memory': 4 * 1024**3, 'MemorySwap': 4 * 1024**3}
        info = {'Id': 'f' * 64, 'State': {'Running': False, 'ExitCode': 1}, 'HostConfig': tight_host}
        cases = [
            ('retry', {}, {}),
            ('retry', {'resume': True}, {}),
            ('retry', {'verify': True}, {}),
            ('rebuild', {'snapshot_input': (snapshot, previous['snapshotDigest'])},
             {'TAKU_BUILD_VARIANT': 'userdebug', 'TAKU_RELEASE_HARDENED': 'false'}),
        ]
        for action, kwargs, env in cases:
            with self.subTest(action=action, kwargs=kwargs):
                for name in builder.PER_RUN_OUTPUTS:
                    (self.out / name).write_text('live evidence: ' + name)
                before = {p.name: p.read_bytes() for p in self.out.iterdir() if p.is_file()}
                with mock.patch.multiple(builder, ROOT=self.root, OUT=self.out), \
                        mock.patch.dict(builder.os.environ, env, clear=True), \
                        mock.patch.object(builder.subprocess, 'check_output', return_value=json.dumps([info]).encode()), \
                        mock.patch.object(builder, 'export') as export, \
                        mock.patch.object(builder, 'run') as commands:
                    with self.assertRaisesRegex(SystemExit, 'does not fit'):
                        getattr(builder, action)(**kwargs)
                export.assert_not_called()
                commands.assert_not_called()
                self.assertFalse((self.out / 'attempts').exists())
                self.assertEqual({p.name: p.read_bytes() for p in self.out.iterdir() if p.is_file()}, before)

    def test_tryon_opt_in_requires_userdebug_and_seals_verified_downloads(self):
        snapshot = self.lifecycle_fixture()
        (self.root / 'system/tryon/app').mkdir(parents=True)
        shutil.copy2(ROOT / 'system/tryon/app/prepare-native-deps.py', self.root / 'system/tryon/app/prepare-native-deps.py')
        dl_dir = self.root / 'system/tryon/app/downloads'
        dl_dir.mkdir(parents=True)
        payload = b'pinned-tryon-aar-bytes'
        (dl_dir / 'fixture.aar').write_bytes(payload)
        lock = {'schemaVersion': 1, 'artifacts': [
            {'file': 'fixture.aar', 'bytes': len(payload), 'sha256': hashlib.sha256(payload).hexdigest()}
        ]}
        (self.root / 'system/tryon/app/dependencies.lock.json').write_text(json.dumps(lock))
        # Opt-in on user build is rejected before launching Docker.
        with mock.patch.multiple(builder, ROOT=self.root, OUT=self.out), \
                mock.patch.dict(builder.os.environ, {'TAKU_PREINSTALL_TRYON': 'true'}, clear=True), \
                mock.patch.object(builder, 'run') as commands:
            with self.assertRaisesRegex(SystemExit, 'TAKU_PREINSTALL_TRYON=true requires TAKU_BUILD_VARIANT=userdebug'):
                builder.start(snapshot_input=(snapshot, 'a' * 64))
            commands.assert_not_called()
        # Missing sealed TryOn inputs inside snapshot_input fails closed.
        with mock.patch.multiple(builder, ROOT=self.root, OUT=self.out), \
                mock.patch.dict(builder.os.environ, {'TAKU_BUILD_VARIANT': 'userdebug', 'TAKU_PREINSTALL_TRYON': 'true'}, clear=True), \
                mock.patch.object(builder.subprocess, 'run', return_value=mock.Mock(returncode=1)), \
                mock.patch.object(builder, 'run'):
            with self.assertRaisesRegex(SystemExit, 'TryOn preinstall snapshot is missing'):
                builder.start(snapshot_input=(snapshot, 'a' * 64))
        # Snapshot with verified TryOn inputs passes, forwards preinstall_tryon to carrier validation,
        # and records tryonPreinstall=True + env var.
        shutil.copytree(self.root / 'system', snapshot / 'system')
        with mock.patch.multiple(builder, ROOT=self.root, OUT=self.out), \
                mock.patch.dict(builder.os.environ, {'TAKU_BUILD_VARIANT': 'userdebug', 'TAKU_PREINSTALL_TRYON': 'true'}, clear=True), \
                mock.patch.object(builder.subprocess, 'run', return_value=mock.Mock(returncode=1)), \
                mock.patch.object(builder.subprocess, 'check_output', side_effect=['b' * 40, b'']), \
                mock.patch.object(builder.subprocess, 'Popen'), \
                mock.patch.object(builder, 'validate_carrier_candidate', return_value=None) as carrier_check, \
                mock.patch.object(builder, 'run') as commands, \
                mock.patch.object(builder, 'ensure_report_server'), \
                mock.patch.object(builder, 'state'):
            builder.start(snapshot_input=(snapshot, 'a' * 64))
            carrier_check.assert_called_once_with(snapshot, preinstall_tryon=True)
            launch = next(call.args for call in commands.call_args_list if call.args[:2] == ('docker', 'run'))
            self.assertIn('TAKU_PREINSTALL_TRYON=true', launch)
            self.assertIs(json.loads((self.out / 'run-input.json').read_text())['tryonPreinstall'], True)
        # Real validate_carrier_candidate must reseal with preinstall_tryon=True so fresh TryOn + carrier builds match.
        carrier_snap = self.out / 'snapshots' / 'carrier-tryon'
        carrier_snap.mkdir(parents=True)
        (carrier_snap / 'image/carrier-defaults').mkdir(parents=True)
        (carrier_snap / 'image/carrier-defaults/manifest.json').write_text('{}')
        (carrier_snap / 'image/carrier_defaults.py').write_text("def declaration(): return {'profile': 'fixture'}\n")
        carrier_files = []
        for rel in ('image/carrier-defaults/manifest.json', 'image/carrier_defaults.py'):
            carrier_files.append({'path': rel, 'sha256': builder.digest(carrier_snap / rel)})
        carrier_digest = hashlib.sha256(json.dumps(carrier_files, sort_keys=True).encode()).hexdigest()
        (carrier_snap / 'input-manifest.json').write_text(json.dumps({'digest': carrier_digest, 'files': carrier_files}))
        def fake_reseal(preinstall_tryon=False):
            if preinstall_tryon:
                return carrier_snap, carrier_digest
            return self.out / 'snapshots' / 'without-tryon', '0' * 64
        with mock.patch.multiple(builder, ROOT=self.root, OUT=self.out), \
                mock.patch.object(builder, 'snapshot', side_effect=fake_reseal) as reseal, \
                mock.patch.object(builder.subprocess, 'check_output', side_effect=[b'c' * 40, b'', b'', b'c' * 40]):
            self.assertEqual(builder.validate_carrier_candidate(carrier_snap, preinstall_tryon=True), {'profile': 'fixture'})
            reseal.assert_called_once_with(preinstall_tryon=True)
        with mock.patch.multiple(builder, ROOT=self.root, OUT=self.out), \
                mock.patch.object(builder, 'snapshot', side_effect=fake_reseal), \
                mock.patch.object(builder.subprocess, 'check_output', side_effect=[b'c' * 40, b'', b'', b'c' * 40]):
            with self.assertRaisesRegex(SystemExit, 'Fresh carrier snapshot differs'):
                builder.validate_carrier_candidate(carrier_snap, preinstall_tryon=False)
        # soong_inputs fails on corrupted download and succeeds on verified download.
        helper = __import__('runpy').run_path(str(self.root / 'system/tryon/app/prepare-native-deps.py'))
        self.assertEqual(helper['soong_inputs'](self.root), ['system/tryon/app/downloads/fixture.aar'])
        (dl_dir / 'fixture.aar').write_bytes(b'corrupt')
        with self.assertRaisesRegex(ValueError, 'missing or mismatched TryOn Soong dependency'):
            helper['soong_inputs'](self.root)

    def test_updater_preview_uses_actual_snapshot_camera_identity_and_validates_limits_first(self):
        snapshot = self.lifecycle_fixture()
        # Legacy parent without buildVariant and with stale pixelCameraRuntime=True; derived snapshot has no camera runtime.
        parent_inputs = {'buildNumber': '20261019233845', 'snapshotDigest': 'a' * 64,
                         'snapshotPath': str(snapshot), 'pixelCameraRuntime': True}
        (self.out / 'run-input.json').write_text(json.dumps(parent_inputs))
        (self.out / 'status.json').write_text(json.dumps({
            'romBuilt': True, 'artifactSignaturesVerified': True, 'artifactsExported': True,
            'exportDirectory': str(self.out / 'export'),
        }))
        tight_info = {'State': {'Running': False, 'ExitCode': 0},
                      'HostConfig': {'NanoCpus': 1_000_000_000, 'Memory': 4 * 1024**3, 'MemorySwap': 4 * 1024**3}}
        with mock.patch.multiple(builder, ROOT=self.root, OUT=self.out), \
                mock.patch.dict(builder.os.environ, {}, clear=True), \
                mock.patch.object(builder.subprocess, 'check_output', return_value=json.dumps([tight_info]).encode()):
            with self.assertRaisesRegex(SystemExit, 'does not fit'):
                builder.updater_preview('a' * 64, 'updater-canary')
        self.assertFalse((self.out / 'updater-previews').exists())
        # With valid limits, preview records resolved buildVariant='userdebug', passes env, and drops stale pixelCameraRuntime.
        ok_info = {'State': {'Running': False, 'ExitCode': 0},
                   'HostConfig': {'NanoCpus': 8_000_000_000, 'Memory': 36 * 1024**3, 'MemorySwap': 40 * 1024**3}}
        derived = self.out / 'snapshots' / ('d' * 64)
        derived.mkdir(parents=True)
        (derived / 'input-manifest.json').write_text(json.dumps({
            'digest': 'd' * 64, 'files': [], 'parentSnapshotDigest': 'a' * 64, 'overlayPaths': [],
        }))
        raw_apk = b'preview-apk'
        docker_cmds = []
        def fake_docker(cmd, **kwargs):
            cmd = list(cmd)
            docker_cmds.append(cmd)
            if cmd[:2] == ['docker', 'run']:
                mount = next(v for v in cmd if v.endswith(',target=/results'))
                res_dir = pathlib.Path(mount.removeprefix('type=bind,source=').removesuffix(',target=/results'))
                (res_dir / 'updater-apk-verification.json').write_text(json.dumps({
                    'apkSha256': hashlib.sha256(raw_apk).hexdigest(), 'apkSignatureVerified': True,
                    'versionCode': 2, 'platformCertificateSha256': 'a' * 64,
                }))
            elif cmd[:2] == ['docker', 'cp']:
                pathlib.Path(cmd[-1]).write_bytes(raw_apk)
            return subprocess.CompletedProcess(cmd, 0)
        parent_sha = hashlib.sha256((self.out / 'run-input.json').read_bytes()).hexdigest()
        with mock.patch.multiple(builder, ROOT=self.root, OUT=self.out), \
                mock.patch.dict(builder.os.environ, {}, clear=True), \
                mock.patch.object(builder.subprocess, 'check_output', return_value=json.dumps([ok_info]).encode()), \
                mock.patch.object(builder.subprocess, 'run', side_effect=fake_docker), \
                mock.patch.object(builder, 'integration_snapshot', return_value=(derived, 'd' * 64)), \
                mock.patch.object(builder, 'validate_carrier_candidate', return_value=None), \
                mock.patch('ota_release.load_baseline', return_value={'runInputSha256': parent_sha}), \
                mock.patch('builtins.print'):
            builder.updater_preview('a' * 64, 'updater-canary')
        preview_dir = next((self.out / 'updater-previews').iterdir())
        observed = json.loads((preview_dir / 'run-input.json').read_text())
        self.assertEqual(observed['buildVariant'], 'userdebug')
        self.assertNotIn('pixelCameraRuntime', observed)
        docker_run = next(c for c in docker_cmds if c[:2] == ['docker', 'run'])
        self.assertIn('TAKU_BUILD_VARIANT=userdebug', docker_run)
        # google_apps_preview validates inherited container limits before creating google-apps-previews.
        with mock.patch.multiple(builder, ROOT=self.root, OUT=self.out), \
                mock.patch.dict(builder.os.environ, {}, clear=True), \
                mock.patch.object(builder.subprocess, 'check_output', return_value=json.dumps([tight_info]).encode()):
            with self.assertRaisesRegex(SystemExit, 'does not fit'):
                builder.google_apps_preview('d' * 64)
        self.assertFalse((self.out / 'google-apps-previews').exists())

    def test_new_retry_and_rebuild_allocate_new_build_number(self):
        snapshot = self.lifecycle_fixture()
        expected = '20261020053000'
        now = datetime.datetime(2026, 10, 20, 5, 30, tzinfo=datetime.timezone.utc)
        info = {'Id': 'c' * 64, 'State': {'Running': False, 'ExitCode': 1}, 'HostConfig': {}}
        for action in ['start', 'retry', 'rebuild']:
            with self.subTest(action=action):
                info['Id'] = hashlib.sha256(action.encode()).hexdigest()
                (self.out / 'run-input.json').write_text(json.dumps({'buildNumber': '20261019233845'}))
                outputs = ['b' * 40, b'']
                if action != 'start': outputs.insert(0, json.dumps([info]).encode())
                with mock.patch.multiple(builder, ROOT=self.root, OUT=self.out), \
                        mock.patch.object(builder.subprocess, 'run', return_value=mock.Mock(returncode=1)), \
                        mock.patch.object(builder.subprocess, 'check_output', side_effect=outputs), \
                        mock.patch.object(builder.subprocess, 'Popen'), \
                        mock.patch.object(builder, 'snapshot', return_value=(snapshot, 'a' * 64)), \
                        mock.patch.object(builder.datetime, 'datetime') as clock, \
                        mock.patch.object(builder, 'run'), \
                        mock.patch.object(builder, 'ensure_report_server'), \
                        mock.patch.object(builder, 'state'):
                    clock.now.return_value = now
                    getattr(builder, action)()
                recorded = json.loads((self.out / 'run-input.json').read_text())
                self.assertEqual(recorded['buildNumber'], expected)
                self.assertFalse(recorded['resumeCompile'])
                self.assertEqual(recorded['incrementalIntegration'], action == 'rebuild')

    def test_new_candidate_seals_and_retires_only_run_outputs(self):
        self.lifecycle_fixture()
        for name in builder.PER_RUN_OUTPUTS:
            (self.out / name).write_text('old candidate proof: ' + name)
        previous={name:(self.out/name).read_bytes() for name in builder.RUN_EVIDENCE if (self.out/name).exists()}
        history=self.out/'attempts'/'failed-fixture'
        with mock.patch.object(builder,'OUT',self.out):
            builder.archive_run_evidence({'Id':'a'*64},history,new_candidate=True)
        seal=json.loads((history/'evidence-manifest.json').read_text())
        self.assertEqual(seal['containerId'],'a'*64)
        for record in seal['files']:
            self.assertEqual((history/record['path']).read_bytes(),previous[record['path']])
            self.assertEqual(record['sha256'],builder.digest(history/record['path']))
        for name in builder.PER_RUN_OUTPUTS:self.assertFalse((self.out/name).exists())
        for name in set(previous)-set(builder.PER_RUN_OUTPUTS):
            self.assertEqual((self.out/name).read_bytes(),previous[name])

    def test_corrupt_or_mismatched_sealed_archive_never_retires_live_outputs(self):
        self.lifecycle_fixture()
        proof=self.out/'updater-integration.json';proof.write_text('old v2 proof')
        history=self.out/'attempts'/'failed-fixture'
        with mock.patch.object(builder,'OUT',self.out):
            builder.archive_run_evidence({'Id':'a'*64},history)
            saved=history/proof.name;saved.write_text('corrupted archive')
            with self.assertRaisesRegex(SystemExit,'changed during archival'):
                builder.archive_run_evidence({'Id':'a'*64},history,new_candidate=True)
            self.assertEqual(proof.read_text(),'old v2 proof')
            saved.write_text('old v2 proof');proof.write_text('different current proof')
            with self.assertRaisesRegex(SystemExit,'archive differs'):
                builder.archive_run_evidence({'Id':'a'*64},history,new_candidate=True)
        self.assertEqual(proof.read_text(),'different current proof')

    def test_archive_copy_or_sync_failure_keeps_all_live_evidence(self):
        self.lifecycle_fixture()
        proof=self.out/'updater-integration.json';proof.write_text('preserved v2 proof')
        previous={p.name:p.read_bytes() for p in self.out.iterdir() if p.is_file()}
        for operation in ('copy','fsync'):
            history=self.out/'attempts'/operation
            target=mock.patch.object(builder.shutil,'copyfileobj',side_effect=OSError('disk full')) if operation=='copy' else mock.patch.object(builder,'fsync_directory',side_effect=OSError('sync failed'))
            with self.subTest(operation=operation),mock.patch.object(builder,'OUT',self.out),target:
                with self.assertRaises(OSError):
                    builder.archive_run_evidence({'Id':'a'*64},history,new_candidate=True)
            for name,raw in previous.items():self.assertEqual((self.out/name).read_bytes(),raw)

    def test_existing_complete_archive_must_resync_after_first_failed_seal(self):
        self.lifecycle_fixture()
        proof=self.out/'updater-integration.json';original='durability is required';proof.write_text(original)
        real_fsync=builder.os.fsync
        for stage in ('seal','directory'):
            history=self.out/'attempts'/stage
            def fail_seal(fd):
                seal=history/'evidence-manifest.json'
                if seal.exists() and builder.os.fstat(fd).st_ino==seal.stat().st_ino:
                    raise OSError('seal fsync failed')
                return real_fsync(fd)
            def failure():
                return mock.patch.object(builder.os,'fsync',side_effect=fail_seal) if stage=='seal' else mock.patch.object(builder,'fsync_directory',side_effect=OSError('directory fsync failed'))
            with self.subTest(stage=stage),mock.patch.object(builder,'OUT',self.out):
                for attempt in range(2):
                    with failure(),self.assertRaises(OSError):
                        builder.archive_run_evidence({'Id':'a'*64},history,new_candidate=True)
                    self.assertTrue((history/'evidence-manifest.json').is_file())
                    self.assertEqual(proof.read_text(),original)
                builder.archive_run_evidence({'Id':'a'*64},history,new_candidate=True)
                self.assertFalse(proof.exists())
                self.assertEqual((history/proof.name).read_text(),original)
                # Next stage gets its own complete source state and archive.
                proof.write_text(original)

    def test_direct_new_start_rejects_unretired_proof_before_any_mutation(self):
        self.lifecycle_fixture()
        proof=self.out/'updater-integration.json';proof.write_text('previous candidate proof')
        inputs=(self.out/'run-input.json').read_bytes()
        with mock.patch.object(builder,'OUT',self.out),mock.patch.object(builder.subprocess,'run',return_value=mock.Mock(returncode=1)),mock.patch.object(builder,'run') as commands:
            with self.assertRaisesRegex(SystemExit,'sealed and retired'):
                builder.start()
            commands.assert_not_called()
        self.assertEqual(proof.read_text(),'previous candidate proof')
        self.assertEqual((self.out/'run-input.json').read_bytes(),inputs)

    def test_resume_refuses_missing_or_invalid_recorded_number_before_launch(self):
        self.out.mkdir(parents=True)
        status = self.out / 'status.json'
        status.write_text('preserve previous failure')
        for record in [{}, {'buildNumber': None}, {'buildNumber': 20261019233845},
                       {'buildNumber': ''}, {'buildNumber': 'not-a-build-number'}]:
            with self.subTest(record=record):
                inputs = self.out / 'run-input.json'
                inputs.write_text(json.dumps(record))
                with mock.patch.object(builder, 'OUT', self.out), \
                        mock.patch.object(builder.subprocess, 'run', return_value=mock.Mock(returncode=1)), \
                        mock.patch.object(builder, 'run') as commands, \
                        mock.patch.object(builder, 'snapshot') as snapshot:
                    with self.assertRaisesRegex(SystemExit, 'recorded build number'):
                        builder.start(resume=True)
                commands.assert_not_called()
                snapshot.assert_not_called()
                self.assertEqual(json.loads(inputs.read_text()), record)
                self.assertEqual(status.read_text(), 'preserve previous failure')

    def test_same_source_rebuilds_export_separate_baselines_with_evidence(self):
        snapshot = self.out / 'snapshots' / ('a' * 64)
        (snapshot / 'image').mkdir(parents=True)
        for name in ['input-manifest.json', 'image/source-lock.json', 'image/kernel-source-lock.json']:
            (snapshot / name).write_text('{}\n')
        validator = snapshot / 'verify-signatures.py'
        validator.write_text('# immutable verifier fixture\n')
        for name in ['resolved-manifest.xml', 'resolved-kernel-manifest.xml',
                     'kernel-artifacts.json', 'build-workarounds.json']:
            (self.out / name).write_text('baseline evidence\n')
        artifact = self.out / 'fixture-target-files.zip'
        artifact.write_bytes(b'build candidate fixture')
        state = {'romBuilt': True, 'artifacts': [{'path': 'out/target-files.zip',
                                                 'sha256': builder.digest(artifact)}]}
        for number in ['20261020024900', '20261020035000']:
            (self.out / 'run-input.json').write_text(json.dumps({
                'buildNumber': number, 'snapshotDigest': 'a' * 64, 'snapshotPath': str(snapshot)}))
            receipt = self.out / 'baseline-receipt.json'
            receipt_data={'buildNumber': number,'runInputSha256': builder.digest(self.out / 'run-input.json')}
            if number=='20261020035000':
                receipt_data['systemAiIntegration']={'syntheticCopyBoundaryOnly':True}
                for path in (self.out/'system-ai-rom.json',snapshot/'image/system-ai-handoff.json',
                             snapshot/'system/inputmethod/rom-input-lock.json',snapshot/'image/verify-system-ai.py'):
                    path.parent.mkdir(parents=True,exist_ok=True);path.write_text('fixture '+path.name)
            receipt.write_text(json.dumps(receipt_data))
            state['baselineReceipt'] = {'sha256': builder.digest(receipt)}
            (self.out / 'status.json').write_text(json.dumps(state))
            crypto = self.out / 'crypto' / number
            crypto.mkdir(parents=True)
            (crypto / 'signature-verification.json').write_text(json.dumps({'buildNumber': number}))
            def copy_artifact(*args):
                self.assertEqual(args[:2], ('docker', 'cp'))
                shutil.copy2(artifact, args[-1])
            with mock.patch.object(builder, 'OUT', self.out), \
                    mock.patch.object(builder.subprocess, 'check_output', return_value=json.dumps([
                        {'State': {'Running': False, 'ExitCode': 0}}]).encode()), \
                    mock.patch.object(builder, 'run', side_effect=copy_artifact), \
                    mock.patch.object(builder, 'verify_signatures', return_value=(crypto, validator)), \
                    mock.patch('builtins.print'):
                builder.export()
        deliveries = sorted((self.out / 'artifacts').iterdir())
        self.assertEqual(len(deliveries), 2)
        for directory, number in zip(deliveries, ['20261020024900', '20261020035000']):
            self.assertTrue(directory.name.startswith(number + '-'))
            self.assertEqual(json.loads((directory / 'baseline-receipt.json').read_text())['buildNumber'], number)
            self.assertEqual((directory / 'target-files.zip').read_bytes(), artifact.read_bytes())
            self.assertTrue((directory / 'source-lock.json').is_file())
            self.assertTrue((directory / 'resolved-manifest.xml').is_file())
            self.assertTrue((directory / 'signature-verification/verify-signatures.py').is_file())
            for name in ('system-ai-rom.json','system-ai-handoff.json','rom-input-lock.json','verify-system-ai.py'):
                self.assertEqual((directory/name).exists(),number=='20261020035000')

    def export_fixture(self):
        snapshot = self.out / 'snapshots' / ('a' * 64)
        (snapshot / 'image').mkdir(parents=True)
        for name in ['input-manifest.json', 'image/source-lock.json', 'image/kernel-source-lock.json']:
            (snapshot / name).write_text('{}\n')
        validator = snapshot / 'verify-signatures.py'
        validator.write_text('# immutable verifier fixture\n')
        for name in ['resolved-manifest.xml', 'resolved-kernel-manifest.xml',
                     'kernel-artifacts.json', 'build-workarounds.json']:
            (self.out / name).write_text('baseline evidence\n')
        artifact = self.out / 'fixture-target-files.zip'
        artifact.write_bytes(b'complete candidate fixture')
        number = '20261020024900'
        (self.out / 'run-input.json').write_text(json.dumps({
            'buildNumber': number, 'snapshotDigest': 'a' * 64, 'snapshotPath': str(snapshot)}))
        receipt = self.out / 'baseline-receipt.json'
        receipt.write_text(json.dumps({'runInputSha256': builder.digest(self.out / 'run-input.json')}))
        (self.out / 'status.json').write_text(json.dumps({
            'romBuilt': True, 'baselineReceipt': {'sha256': builder.digest(receipt)},
            'artifacts': [{'path': 'out/target-files.zip', 'sha256': builder.digest(artifact)}]}))
        crypto = self.out / 'crypto' / number
        crypto.mkdir(parents=True)
        (crypto / 'signature-verification.json').write_text(json.dumps({'buildNumber': number}))
        for patcher in [mock.patch.object(builder, 'OUT', self.out),
                        mock.patch.object(builder.subprocess, 'check_output', return_value=json.dumps([
                            {'State': {'Running': False, 'ExitCode': 0}}]).encode()),
                        mock.patch.object(builder, 'verify_signatures', return_value=(crypto, validator)),
                        mock.patch('builtins.print')]:
            patcher.start()
            self.addCleanup(patcher.stop)
        return artifact, self.out / 'artifacts' / (number + '-aaaaaaaaaaaaaaaa')

    def test_export_retries_interrupted_copy_then_reuses_complete_delivery(self):
        artifact, directory = self.export_fixture()
        target = directory / 'target-files.zip'
        copies = []
        def copy(*args):
            copies.append(args)
            self.assertEqual(args[:2], ('docker', 'cp'))
            self.assertEqual(pathlib.Path(args[-1]).parent, directory)
            self.assertNotEqual(pathlib.Path(args[-1]), target)
            if len(copies) == 1:
                pathlib.Path(args[-1]).write_bytes(b'partial copy')
                raise builder.subprocess.CalledProcessError(1, args)
            shutil.copy2(artifact, args[-1])
        with mock.patch.object(builder, 'run', side_effect=copy):
            with self.assertRaises(builder.subprocess.CalledProcessError):
                builder.export()
            self.assertFalse(target.exists())
            self.assertEqual(pathlib.Path(copies[0][-1]).read_bytes(), b'partial copy')
            builder.export()
            self.assertEqual(target.read_bytes(), artifact.read_bytes())
            self.assertFalse(pathlib.Path(copies[0][-1]).exists())
            before = {p.relative_to(directory): (builder.digest(p), p.stat().st_mtime_ns, p.stat().st_ino)
                      for p in directory.rglob('*') if p.is_file()}
            builder.export()
            after = {p.relative_to(directory): (builder.digest(p), p.stat().st_mtime_ns, p.stat().st_ino)
                     for p in directory.rglob('*') if p.is_file()}
        self.assertEqual(len(copies), 2)
        self.assertEqual(before, after)

    def test_export_preserves_and_rejects_existing_mismatched_delivery(self):
        _, directory = self.export_fixture()
        directory.mkdir(parents=True)
        target = directory / 'target-files.zip'
        target.write_bytes(b'previous complete delivery must be preserved')
        before = (target.read_bytes(), target.stat().st_mtime_ns, target.stat().st_ino)
        with mock.patch.object(builder, 'run') as copier:
            with self.assertRaisesRegex(SystemExit, 'Existing export differs'):
                builder.export()
        copier.assert_not_called()
        self.assertEqual((target.read_bytes(), target.stat().st_mtime_ns, target.stat().st_ino), before)

    def test_export_does_not_publish_copy_with_wrong_hash(self):
        _, directory = self.export_fixture()
        def copy(*args):
            pathlib.Path(args[-1]).write_bytes(b'truncated copy despite exit code zero')
        with mock.patch.object(builder, 'run', side_effect=copy):
            with self.assertRaisesRegex(SystemExit, 'hash mismatch'):
                builder.export()
        self.assertFalse((directory / 'target-files.zip').exists())

    def test_export_retries_interrupted_evidence_copy_without_recopying_artifact(self):
        artifact, directory = self.export_fixture()
        real_copy = shutil.copy2
        interrupted = False
        def copy_evidence(source, target):
            nonlocal interrupted
            if pathlib.Path(source).name == 'baseline-receipt.json' and not interrupted:
                interrupted = True
                pathlib.Path(target).write_bytes(b'partial receipt')
                raise OSError('injected evidence copy interruption')
            return real_copy(source, target)
        with mock.patch.object(builder, 'run', side_effect=lambda *args: real_copy(artifact, args[-1])) as copier, \
                mock.patch.object(builder.shutil, 'copy2', side_effect=copy_evidence):
            with self.assertRaisesRegex(OSError, 'injected evidence copy interruption'):
                builder.export()
            self.assertFalse((directory / 'baseline-receipt.json').exists())
            self.assertEqual((directory / 'target-files.zip').read_bytes(), artifact.read_bytes())
            builder.export()
        self.assertEqual(copier.call_count, 1)
        self.assertEqual((directory / 'baseline-receipt.json').read_bytes(),
                         (self.out / 'baseline-receipt.json').read_bytes())
        self.assertFalse(list(directory.rglob('*.partial')))

    def test_signature_validation_uses_read_only_volumes_and_bound_proof(self):
        (self.root / 'image').mkdir()
        (self.root / 'image/verify-signatures.py').write_text('# verifier fixture\n')
        self.out.mkdir(parents=True)
        (self.out / 'baseline-receipt.json').write_text('{}\n')
        inputs = {'buildNumber': '20261020024900', 'snapshotDigest': 'a' * 64,
                  'volume': config.VOLUME, 'referenceVolume': config.REFERENCE,
                  'previousSourceVolume': config.PREVIOUS, 'builderImage': config.IMAGE}
        (self.out / 'run-input.json').write_text(json.dumps(inputs))
        expected = self.out / 'crypto/20261020024900-aaaaaaaaaaaaaaaa'
        def emit_report(*args, **kwargs):
            mounts = [args[i + 1] for i, arg in enumerate(args) if arg == '--mount']
            for target in ['/src', '/reference', '/previous']:
                self.assertTrue(any(mount.endswith('target=' + target + ',readonly') for mount in mounts))
            self.assertIn('--network=none', args)
            (expected / 'signature-verification.json').write_text(json.dumps({
                'schema': 'taku.image-signatures/1',
                'baselineReceiptSha256': builder.digest(self.out / 'baseline-receipt.json'),
                'runInputSha256': builder.digest(self.out / 'run-input.json'),
                'checks': {name: True for name in ['otaPackageSignatureVerified',
                          'payloadSignatureVerified', 'avbSignatureVerified']}}))
        with mock.patch.multiple(builder, ROOT=self.root, OUT=self.out), \
                mock.patch.object(builder, 'run', side_effect=emit_report):
            evidence, frozen = builder.verify_signatures(inputs)
        self.assertEqual(evidence, expected)
        self.assertEqual(frozen.read_bytes(), (self.root / 'image/verify-signatures.py').read_bytes())


class ConfigFailureGates(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = pathlib.Path(self.temp.name)
        (self.root / 'scripts').mkdir()
        (self.root / 'image').mkdir()
        self.script = self.root / 'scripts/image_build_config.py'
        shutil.copy2(ROOT / 'scripts/image_build_config.py', self.script)
        shutil.copy2(ROOT / 'image/source-lock.json', self.root / 'image/source-lock.json')
        shutil.copytree(ROOT / 'tooling/build-machines', self.root / 'tooling/build-machines')

    def write_product(self, changes):
        data = dict(config.PRODUCT_CONFIG)
        data.update(changes)
        (self.root / 'image/build-config.json').write_text(json.dumps(data))

    def write_machine(self, name, changes):
        data = dict(config.MACHINE_CONFIG)
        data.update(changes)
        (self.root / 'tooling/build-machines' / (name + '.json')).write_text(json.dumps(data))

    def load(self, machine=None):
        env = {k: v for k, v in os.environ.items() if k != 'TAKU_BUILD_MACHINE'}
        if machine is not None:
            env['TAKU_BUILD_MACHINE'] = machine
        with mock.patch.dict(os.environ, env, clear=True):
            return runpy.run_path(str(self.script))

    def reject(self, changes, message, machine=None):
        self.write_product(changes)
        with self.assertRaisesRegex(ValueError, message):
            self.load(machine)

    def test_machine_resources_are_rejected_in_product_config(self):
        for key in ('cpuQuota', 'ninjaJobs', 'r8SerialGc', 'memoryGiB'):
            with self.subTest(key=key):
                self.reject({key: config.CONFIG[key]}, 'belong in tooling/build-machines')

    def test_machine_profile_selects_resources_without_changing_product_identity(self):
        self.write_product({})
        default = self.load()
        cloud = self.load('cloud-c3d-standard-60')
        self.assertEqual(default['MACHINE'], 'macmini-m4-pro-64g')
        self.assertEqual(default['CONFIG']['ninjaJobs'], 8)
        self.assertIs(default['CONFIG']['r8SerialGc'], True)
        self.assertEqual(cloud['MACHINE'], 'cloud-c3d-standard-60')
        self.assertGreater(cloud['CONFIG']['ninjaJobs'], default['CONFIG']['ninjaJobs'])
        self.assertIs(cloud['CONFIG']['r8SerialGc'], False)
        self.assertEqual(cloud['CONFIG']['schema'], 'taku.image-builder/2')
        for key in ('container', 'sourceVolume', 'builderImage', 'outputDirectory'):
            self.assertEqual(default['CONFIG'][key], cloud['CONFIG'][key])

    def test_missing_or_non_string_default_profile_is_a_value_error(self):
        for value in (None, 7):
            with self.subTest(value=value):
                data = dict(config.PRODUCT_CONFIG)
                if value is None:
                    del data['defaultMachineProfile']
                else:
                    data['defaultMachineProfile'] = value
                (self.root / 'image/build-config.json').write_text(json.dumps(data))
                with self.assertRaisesRegex(ValueError, 'Invalid build machine profile name'):
                    self.load()

    def test_unknown_or_unsafe_machine_profile_is_rejected(self):
        self.reject({}, 'Unknown build machine profile', machine='does-not-exist')
        self.reject({}, 'Invalid build machine profile name', machine='../image/build-config')
        for changes, message in [
                ({'ninjaJobs': config.CONFIG['cpuQuota'] + 1}, 'Ninja jobs'),
                ({'memoryAndSwapGiB': config.CONFIG['memoryGiB'] - 1}, 'Memory plus swap'),
                ({'r8SerialGc': 1}, 'boolean for r8SerialGc'),
                ({'cpuQuota': 0}, 'positive integer for cpuQuota'),
                ({'extraKnob': 1}, 'Unknown build machine keys'),
                ({'soongGoMemoryLimitGiB': config.CONFIG['memoryGiB']}, 'Soong Go memory')]:
            with self.subTest(changes=changes):
                self.write_machine('fixture-machine', changes)
                self.reject({}, message, machine='fixture-machine')

    def test_source_and_both_cache_volumes_must_be_distinct(self):
        for changes in [{'sourceVolume': config.REFERENCE}, {'sourceVolume': config.PREVIOUS},
                        {'previousSourceVolume': config.REFERENCE}]:
            with self.subTest(changes=changes):
                self.reject(changes, 'must differ')

    def test_unpinned_builder_image_is_rejected(self):
        self.reject({'builderImage': 'taku-builder:latest'}, 'pinned by digest')

    def test_output_cannot_escape_project_or_enter_source_directories(self):
        for path in ['/tmp/build-output', '../out/build', 'out/../../old', 'system/output']:
            with self.subTest(path=path):
                self.reject({'outputDirectory': path}, 'Invalid builder path')


if __name__ == '__main__':
    unittest.main()
