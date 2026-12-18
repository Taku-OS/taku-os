#!/usr/bin/env python3
"""Static CI gate for permissionless android:exported=\"true\" components under system/."""
import pathlib
import re
import shutil
import tempfile
import unittest
import xml.etree.ElementTree as ET

ROOT = pathlib.Path(__file__).resolve().parents[1]
ANDROID_NS = '{http://schemas.android.com/apk/res/android}'
SKIP_PATH_PARTS = frozenset({'build', 'test', 'tests', 'demo', 'node_modules', 'device-tests'})
SKIP_SRC_VARIANTS = ('/src/debug/', '/src/debugOptimized/')
APPWIDGET_UPDATE_ACTION = 'android.appwidget.action.APPWIDGET_UPDATE'
LAUNCHER_MAIN_ACTION = 'android.intent.action.MAIN'
LAUNCHER_CATEGORY = 'android.intent.category.LAUNCHER'
DEVICE_CONTEXT_PROTECTED_ACTIONS = frozenset({
    'android.intent.action.ACTION_POWER_CONNECTED',
    'android.intent.action.ACTION_POWER_DISCONNECTED',
    'android.app.action.ENTER_CAR_MODE',
    'android.app.action.EXIT_CAR_MODE',
    'android.bluetooth.device.action.ACL_CONNECTED',
    'android.bluetooth.device.action.ACL_DISCONNECTED',
})

FAIL_OPEN_PROVIDER_PATTERNS = (
    re.compile(
        r'\b(?:app|appCtx|ctx|context)\s*==\s*null\s*\|\|\s*(?:[A-Za-z0-9_.]+\.)?'
        r'(?:isAllowed|isTrusted|allowed|canDeliverSystemGesture)\s*\('
    ),
    re.compile(r'\bif\s*\(\s*(?:app|appCtx|ctx|context)\s*!=\s*null\s*&&\s*!'),
)

# Exact reviewed inventory of android:exported="true" components without android:permission.
# Adding any new permissionless exported component requires an explicit security audit entry here.
AUDITED_PERMISSIONLESS_EXPORTS = {
    # This alias opens the panel only. The panel keeps standby behind a separate
    # confirmation. Neither the panel nor the handoff service accepts external launches.
    ('system/agent-app/modules/taku-home/android/src/main/AndroidManifest.xml', 'activity-alias', 'org.agentos.live.TakuLiveIcon'): {
        'kind': 'live_panel_alias',
        'target': 'org.agentos.live.TakuLivePanelActivity',
    },
    ('system/localapp-installer/AndroidManifest.xml', 'provider', '.InstallProvider'): {
        'kind': 'provider',
        'source': 'system/localapp-installer/src/org/agentos/localinstaller/InstallProvider.java',
    },
    ('system/agent-app/modules/taku-home/android/src/main/AndroidManifest.xml', 'provider', 'org.agentos.agent.home.menuscan.MenuCaptureProvider'): {
        'kind': 'taku_home_provider',
        'source': 'system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/menuscan/MenuCaptureProvider.kt',
    },
    ('system/agent-app/modules/taku-home/android/src/main/AndroidManifest.xml', 'provider', 'org.agentos.agent.home.feed.HomeFeedProvider'): {
        'kind': 'taku_home_provider',
        'source': 'system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/feed/HomeFeedProvider.kt',
    },
    ('system/agent-app/modules/taku-home/android/src/main/AndroidManifest.xml', 'provider', 'org.agentos.agent.home.apps.HomeLayoutProvider'): {
        'kind': 'taku_home_provider',
        'source': 'system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/apps/HomeLayoutProvider.kt',
    },
    ('system/agent-app/modules/taku-home/android/src/main/AndroidManifest.xml', 'provider', 'org.agentos.agent.home.assistant.HomeAssistantProvider'): {
        'kind': 'taku_home_provider',
        'source': 'system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/assistant/HomeAssistantProvider.kt',
    },
    ('system/agent-app/modules/taku-home/android/src/main/AndroidManifest.xml', 'provider', 'org.agentos.agent.home.onboarding.OnboardingProvider'): {
        'kind': 'taku_home_provider',
        'source': 'system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/onboarding/OnboardingProvider.kt',
    },
    ('system/agent-app/modules/taku-home/android/src/main/AndroidManifest.xml', 'provider', 'org.agentos.agent.home.panels.PanelNavigationProvider'): {
        'kind': 'taku_home_provider',
        'source': 'system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/panels/PanelNavigationProvider.kt',
    },
    ('system/assistant/AndroidManifest.xml', 'provider', '.AgentOpenAccessProvider'): {
        'kind': 'provider',
        'source': 'system/assistant/src/org/agentos/assistant/AgentOpenAccessProvider.java',
    },
    ('system/assistant/AndroidManifest.xml', 'provider', '.AppPermissionProvider'): {
        'kind': 'provider',
        'source': 'system/assistant/src/org/agentos/assistant/AppPermissionProvider.java',
    },
    # No generic resolver or mutations: fixed image scope, trusted UID/signature
    # enforcement before identity clearing, bounded snapshots and read-only fds.
    ('system/assistant/AndroidManifest.xml', 'provider', '.PhotoLibraryProvider'): {
        'kind': 'provider',
        'source': 'system/assistant/src/org/agentos/assistant/PhotoLibraryProvider.java',
    },
    # Device-account data and operations require trusted system/shell or platform-signed callers.
    ('system/assistant/AndroidManifest.xml', 'provider', '.CalendarProvider'): {
        'kind': 'provider',
        'source': 'system/assistant/src/org/agentos/assistant/CalendarProvider.java',
    },
    # Media delivery enforces taku.control by Binder UID. The native submit/cancel
    # aliases additionally require root, system, or shell before accepting an internal thread/ID.
    ('system/assistant/AndroidManifest.xml', 'provider', '.MediaDeliveryProvider'): {
        'kind': 'provider',
        'source': 'system/assistant/src/org/agentos/assistant/MediaDeliveryProvider.java',
    },
    ('system/assistant/AndroidManifest.xml', 'provider', '.EventSourceProvider'): {
        'kind': 'provider',
        'source': 'system/assistant/src/org/agentos/assistant/EventSourceProvider.java',
    },
    ('system/assistant/AndroidManifest.xml', 'provider', '.SystemAiProvider'): {
        'kind': 'provider',
        'source': 'system/assistant/src/org/agentos/assistant/SystemAiProvider.java',
    },
    ('system/assistant/AndroidManifest.xml', 'provider', '.AgentActionProvider'): {
        'kind': 'provider',
        'source': 'system/assistant/src/org/agentos/assistant/AgentActionProvider.java',
    },
    ('system/assistant/AndroidManifest.xml', 'receiver', '.DeviceContextEventSource'): {
        'kind': 'protected_broadcast_receiver',
        'source': 'system/assistant/src/org/agentos/assistant/DeviceContextEventSource.java',
    },
    ('system/audio-engine/AndroidManifest.xml', 'provider', '.AudioOpenAccessProvider'): {
        'kind': 'provider',
        'source': 'system/audio-engine/src/org/agentos/audio/AudioOpenAccessProvider.kt',
    },
    ('system/desktop-widgets/clock/AndroidManifest.xml', 'provider', '.DataProvider'): {
        'kind': 'provider',
        'source': 'system/desktop-widgets/clock/src/org/taku/widgets/DataProvider.java',
    },
    ('system/desktop-widgets/clock/AndroidManifest.xml', 'receiver', '.ClockWidget'): {
        'kind': 'appwidget_receiver',
    },
    ('system/desktop-widgets/clock/AndroidManifest.xml', 'receiver', '.AlarmWidget'): {
        'kind': 'appwidget_receiver',
    },
    ('system/desktop-widgets/clock/AndroidManifest.xml', 'receiver', '.DateWidget'): {
        'kind': 'appwidget_receiver',
    },
    ('system/desktop-widgets/clock/AndroidManifest.xml', 'receiver', '.DayWidget'): {
        'kind': 'appwidget_receiver',
    },
    ('system/desktop-widgets/clock/AndroidManifest.xml', 'receiver', '.MusicWidget'): {
        'kind': 'appwidget_receiver',
    },
    ('system/desktop-widgets/clock/AndroidManifest.xml', 'receiver', '.MusicShelfWidget'): {
        'kind': 'appwidget_receiver',
    },
    ('system/desktop-widgets/weather/AndroidManifest.xml', 'provider', '.DataProvider'): {
        'kind': 'provider',
        'source': 'system/desktop-widgets/weather/src/org/taku/weather/DataProvider.java',
    },
    ('system/desktop-widgets/weather/AndroidManifest.xml', 'receiver', '.WeatherWidget'): {
        'kind': 'appwidget_receiver',
    },
    ('system/environment-signals/arrival/AndroidManifest.xml', 'provider', '.ArrivalProvider'): {
        'kind': 'provider',
        'source': 'system/environment-signals/arrival/src/org/agentos/environment/arrival/ArrivalProvider.java',
    },
    ('system/memory/AndroidManifest.xml', 'provider', '.MemoryOpenAccessProvider'): {
        'kind': 'provider',
        'source': 'system/memory/src/org/agentos/memory/MemoryOpenAccessProvider.java',
    },
    ('system/notebook/AndroidManifest.xml', 'provider', '.NotebookProvider'): {
        'kind': 'provider',
        'source': 'system/notebook/src/org/agentos/notebook/NotebookProvider.java',
    },
    ('system/notebook/AndroidManifest.xml', 'activity-alias', '.NotebookLauncher'): {
        'kind': 'launcher_activity_alias',
        'target': '.NotebookLibraryActivity',
    },
    ('system/proactivity/AndroidManifest.xml', 'service', '.ProactivityService'): {
        'kind': 'messenger_service',
        'source': 'system/proactivity/src/org/agentos/proactivity/HostRuntime.java',
    },
    # Global LIVE controls are trusted-only, even with taku.control/root grants.
    # Redeem separately verifies the installed
    # Try-On UID/signature and a one-use admission for the current LIVE room.
    ('system/shopping-observer/AndroidManifest.xml', 'provider', '.ObserverProvider'): {
        'kind': 'provider',
        'source': 'system/shopping-observer/src/org/agentos/shopping/ObserverProvider.java',
    },
    ('system/taku-surf/AndroidManifest.xml', 'provider', '.SurfProvider'): {
        'kind': 'provider',
        'source': 'system/taku-surf/src/org/taku/surf/SurfProvider.kt',
    },
    ('system/tryon/app/AndroidManifest.xml', 'provider', '.api.TryOnApiProvider'): {
        'kind': 'provider',
        'source': 'system/tryon/app/src/org/taku/tryon/api/TryOnApiProvider.java',
    },
    ('system/vault/AndroidManifest.xml', 'provider', '.VaultProvider'): {
        'kind': 'provider',
        'source': 'system/vault/src/org/taku/vault/VaultProvider.kt',
    },
}


def production_manifests(root: pathlib.Path):
    system_dir = root / 'system'
    for path in sorted(system_dir.rglob('AndroidManifest.xml')):
        rel = path.relative_to(root).as_posix()
        parts = set(path.relative_to(system_dir).parts[:-1])
        if parts & SKIP_PATH_PARTS:
            continue
        if any(variant in f'/{rel}' for variant in SKIP_SRC_VARIANTS):
            continue
        yield rel, path


def collect_permissionless_exports(root: pathlib.Path):
    found = {}
    for rel, path in production_manifests(root):
        tree = ET.parse(path)
        app = tree.getroot().find('application')
        if app is None:
            continue
        for tag in ('provider', 'service', 'receiver', 'activity-alias'):
            for element in app.findall(tag):
                if element.attrib.get(f'{ANDROID_NS}exported') != 'true':
                    continue
                if element.attrib.get(f'{ANDROID_NS}permission'):
                    continue
                name = element.attrib.get(f'{ANDROID_NS}name', '')
                actions = [
                    action.attrib.get(f'{ANDROID_NS}name', '')
                    for intent_filter in element.findall('intent-filter')
                    for action in intent_filter.findall('action')
                ]
                categories = [
                    category.attrib.get(f'{ANDROID_NS}name', '')
                    for intent_filter in element.findall('intent-filter')
                    for category in intent_filter.findall('category')
                ]
                key = (rel, tag, name)
                if key in found:
                    raise AssertionError(f'Duplicate exported component entry: {key}')
                found[key] = {
                    'actions': actions,
                    'categories': categories,
                    'target': element.attrib.get(f'{ANDROID_NS}targetActivity'),
                }
    return found


def validate_live_panel_alias(root: pathlib.Path, key, target):
    app = ET.parse(root / key[0]).getroot().find('application')
    name = f'{ANDROID_NS}name'
    aliases = [item for item in app.findall('activity-alias') if item.get(name) == key[2]]
    if len(aliases) != 1 or aliases[0].get(f'{ANDROID_NS}targetActivity') != target:
        raise AssertionError('Unexpected Taku Live panel target')
    if aliases[0].get(f'{ANDROID_NS}enabled') != '@bool/taku_live_supported':
        raise AssertionError('Taku Live entry must respect device support')
    # Check the two filters separately. An extra action or URI handler would
    # expand the entry point even if the original launcher action were present.
    filters = [sorted((item.tag, item.get(name, '')) for item in group)
               for group in aliases[0].findall('intent-filter')]
    expected = [[('action', LAUNCHER_MAIN_ACTION), ('category', LAUNCHER_CATEGORY)],
                [('action', 'com.android.settings.action.IA_SETTINGS')]]
    if sorted(filters) != sorted(expected):
        raise AssertionError('Unexpected Taku Live entry filters')
    for tag, component in [('activity', target), ('service', 'org.agentos.live.handoff.HandoffConnectionService')]:
        matches = [item for item in app.findall(tag) if item.get(name) == component]
        if len(matches) != 1 or matches[0].get(f'{ANDROID_NS}exported') != 'false':
            raise AssertionError(f'Taku Live component must stay private: {component}')


def validate_exported_components(root: pathlib.Path, registry=AUDITED_PERMISSIONLESS_EXPORTS):
    actual = collect_permissionless_exports(root)
    unexpected = sorted(set(actual) - set(registry))
    missing = sorted(set(registry) - set(actual))
    if unexpected:
        raise AssertionError(f'Unreviewed permissionless exported="true" components: {unexpected}')
    if missing:
        raise AssertionError(f'Stale registry entries no longer present in manifests: {missing}')

    for key, spec in registry.items():
        info = actual[key]
        actions = info['actions']
        kind = spec['kind']
        if kind in ('provider', 'taku_home_provider'):
            source_rel = spec['source']
            source_path = root / source_rel
            if not source_path.is_file():
                raise AssertionError(f'Missing provider source for {key}: {source_rel}')
            text = source_path.read_text(encoding='utf-8')
            if not re.search(r'(?:Binder\.)?getCallingUid\s*\(\s*\)', text):
                raise AssertionError(f'Permissionless exported provider {source_rel} lacks getCallingUid() check')
            if kind == 'taku_home_provider':
                if 'TakuCallerAccess.' not in text and 'HomeAssistantAccess.' not in text:
                    raise AssertionError(f'{source_rel} must delegate caller enforcement to TakuCallerAccess')
                for pattern in FAIL_OPEN_PROVIDER_PATTERNS:
                    if pattern.search(text):
                        raise AssertionError(f'Fail-open null-context guard detected in {source_rel}: {pattern.pattern}')
        elif kind == 'messenger_service':
            source_rel = spec['source']
            source_path = root / source_rel
            if not source_path.is_file():
                raise AssertionError(f'Missing service source for {key}: {source_rel}')
            text = source_path.read_text(encoding='utf-8')
            if 'sendingUid' not in text:
                raise AssertionError(f'Messenger service {source_rel} must validate Message.sendingUid')
        elif kind == 'appwidget_receiver':
            if not actions or set(actions) != {APPWIDGET_UPDATE_ACTION}:
                raise AssertionError(f'AppWidget receiver {key} unexpected actions: {actions}')
        elif kind == 'protected_broadcast_receiver':
            if not actions or not set(actions).issubset(DEVICE_CONTEXT_PROTECTED_ACTIONS):
                extra = sorted(set(actions) - DEVICE_CONTEXT_PROTECTED_ACTIONS)
                raise AssertionError(f'Protected broadcast receiver {key} declared non-allowlisted actions: {extra}')
            source_rel = spec['source']
            source_path = root / source_rel
            if not source_path.is_file():
                raise AssertionError(f'Missing receiver source for {key}: {source_rel}')
            text = source_path.read_text(encoding='utf-8')
            if not re.search(r'\bdefault\s*:\s*return\s+null\s*;', text):
                raise AssertionError(f'{source_rel} must ignore non-allowlisted actions by returning null in default branch')
        elif kind == 'live_panel_alias':
            validate_live_panel_alias(root, key, spec['target'])
        elif kind == 'launcher_activity_alias':
            if info['target'] != spec['target']:
                raise AssertionError(f'Launcher activity-alias {key} unexpected targetActivity: {info["target"]!r}')
            if set(actions) != {LAUNCHER_MAIN_ACTION} or LAUNCHER_CATEGORY not in info['categories']:
                raise AssertionError(f'Launcher activity-alias {key} unexpected intent-filter: {info}')
        else:
            raise AssertionError(f'Unknown component category {kind!r} for {key}')


def copy_audited_tree(target_root: pathlib.Path):
    rel_paths = {rel for rel, _, _ in AUDITED_PERMISSIONLESS_EXPORTS}
    rel_paths.update(spec['source'] for spec in AUDITED_PERMISSIONLESS_EXPORTS.values() if 'source' in spec)
    for rel in sorted(rel_paths):
        dst = target_root / rel
        dst.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(ROOT / rel, dst)


class ExportedComponentSecurityTests(unittest.TestCase):
    def test_repo_permissionless_exports_match_audited_registry_and_invariants(self):
        self.assertEqual(len(AUDITED_PERMISSIONLESS_EXPORTS), 36)
        validate_exported_components(ROOT)

    def test_rejects_widened_live_panel_entry(self):
        for change in ('target', 'filter', 'panel', 'service', 'device_gate'):
            with self.subTest(change=change), tempfile.TemporaryDirectory() as tmpdir:
                root = pathlib.Path(tmpdir)
                copy_audited_tree(root)
                manifest = root / 'system/agent-app/modules/taku-home/android/src/main/AndroidManifest.xml'
                tree = ET.parse(manifest)
                app = tree.getroot().find('application')
                alias = app.find(f'activity-alias[@{ANDROID_NS}name="org.agentos.live.TakuLiveIcon"]')
                if change == 'target':
                    alias.set(f'{ANDROID_NS}targetActivity', '.OtherActivity')
                elif change == 'filter':
                    ET.SubElement(alias.find('intent-filter'), 'data', {f'{ANDROID_NS}scheme': 'https'})
                elif change == 'device_gate':
                    alias.set(f'{ANDROID_NS}enabled', 'true')
                else:
                    component = (app.find(f'activity[@{ANDROID_NS}name="org.agentos.live.TakuLivePanelActivity"]')
                                 if change == 'panel' else
                                 app.find(f'service[@{ANDROID_NS}name="org.agentos.live.handoff.HandoffConnectionService"]'))
                    component.set(f'{ANDROID_NS}exported', 'true')
                tree.write(manifest)
                with self.assertRaisesRegex(AssertionError, 'Taku Live|Unreviewed permissionless'):
                    validate_exported_components(root)

    def test_rejects_new_unreviewed_permissionless_exported_component(self):
        with tempfile.TemporaryDirectory(prefix='taku-exported-test-') as tmpdir:
            tmp = pathlib.Path(tmpdir)
            copy_audited_tree(tmp)
            manifest = tmp / 'system/assistant/AndroidManifest.xml'
            manifest.write_text(
                manifest.read_text(encoding='utf-8').replace(
                    '</application>',
                    '  <provider android:name=".UnreviewedBackdoorProvider" android:authorities="org.agentos.backdoor" android:exported="true"/>\n </application>',
                ),
                encoding='utf-8',
            )
            with self.assertRaisesRegex(AssertionError, 'Unreviewed permissionless exported="true"'):
                validate_exported_components(tmp)

    def test_rejects_non_protected_action_on_device_context_receiver(self):
        with tempfile.TemporaryDirectory(prefix='taku-exported-test-') as tmpdir:
            tmp = pathlib.Path(tmpdir)
            copy_audited_tree(tmp)
            manifest = tmp / 'system/assistant/AndroidManifest.xml'
            manifest.write_text(
                manifest.read_text(encoding='utf-8').replace(
                    'android.app.action.ENTER_CAR_MODE',
                    'org.agentos.action.SPOOFED_CAR_MODE',
                ),
                encoding='utf-8',
            )
            with self.assertRaisesRegex(AssertionError, 'non-allowlisted actions'):
                validate_exported_components(tmp)

    def test_rejects_fail_open_null_context_regression_in_taku_home_provider(self):
        with tempfile.TemporaryDirectory(prefix='taku-exported-test-') as tmpdir:
            tmp = pathlib.Path(tmpdir)
            copy_audited_tree(tmp)
            provider = tmp / 'system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/apps/HomeLayoutProvider.kt'
            provider.write_text(
                provider.read_text(encoding='utf-8').replace(
                    'appCtx != null && org.agentos.agent.home.TakuCallerAccess.isAllowed(appCtx, callerUid)',
                    'appCtx == null || org.agentos.agent.home.TakuCallerAccess.isAllowed(appCtx, callerUid)',
                ),
                encoding='utf-8',
            )
            with self.assertRaisesRegex(AssertionError, 'Fail-open null-context guard'):
                validate_exported_components(tmp)

    def test_rejects_new_unreviewed_permissionless_activity_alias(self):
        with tempfile.TemporaryDirectory(prefix='taku-exported-test-') as tmpdir:
            tmp = pathlib.Path(tmpdir)
            copy_audited_tree(tmp)
            manifest = tmp / 'system/notebook/AndroidManifest.xml'
            manifest.write_text(
                manifest.read_text(encoding='utf-8').replace(
                    '</application>',
                    '  <activity-alias android:name=".ExposedAlias" android:targetActivity=".NotebookActionActivity" android:exported="true"/>\n </application>',
                ),
                encoding='utf-8',
            )
            with self.assertRaisesRegex(AssertionError, 'Unreviewed permissionless exported="true"'):
                validate_exported_components(tmp)


if __name__ == '__main__':
    unittest.main()
