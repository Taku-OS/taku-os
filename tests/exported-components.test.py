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

# Both providers check the actual caller before passing work to the assistant.
TRUSTED_CLAW_CALLER = (
    'int uid = Binder.getCallingUid();'
    'if (uid != 0 && uid != android.os.Process.SYSTEM_UID && uid != android.os.Process.SHELL_UID'
    ' && (!UserHandle.getUserHandleForUid(uid).equals(android.os.Process.myUserHandle())'
    ' || getContext().getPackageManager().checkSignatures(android.os.Process.SYSTEM_UID, uid)'
    ' != PackageManager.SIGNATURE_MATCH)) throw new SecurityException('
)

# Exact reviewed inventory of android:exported="true" components without android:permission.
# Adding any new permissionless exported component requires an explicit security audit entry here.
AUDITED_PERMISSIONLESS_EXPORTS = {
    # Preview is a separate application. Only its own receipt lookup bypasses the trusted UID gate.
    ('system/web-preview/AndroidManifest.xml', 'provider', '.PreviewProvider'): {
        'kind': 'provider',
        'source': 'system/web-preview/src/org/agentos/webpreview/PreviewProvider.java',
        'authorities': 'org.agentos.webpreview',
        'guards': (
            'Bundle call(String method, String project, Bundle extras) { int uid = Binder.getCallingUid();'
            'boolean ownReceipt = uid == android.os.Process.myUid() && "receipt".equals(method);'
            'if (!ownReceipt && uid != 0 && uid != 1000 && uid != 2000 && getContext().getPackageManager()'
            '.checkSignatures(1000, uid) != PackageManager.SIGNATURE_MATCH) {'
            'throw new SecurityException("TRUSTED_WEB_CALLER_REQUIRED"); } long token = Binder.clearCallingIdentity();',
            'if (upload == null || upload.uid != uid || !project.equals(upload.project)) throw new IOException(',
            'if (!receipts.getBoolean("checked:" + key, false)) throw new IOException("TOUCH_PREVIEW_REQUIRED");',
            'if (!files.blobs().isEmpty()) { Bundle access = getContext().getContentResolver().call('
            'Uri.parse("content://org.agentos.assistant.claw"), "webAccess", key, null);'
            'if (access == null || !"BOUND".equals(access.getString("preview"))) throw new IOException("ACCOUNT_CHANGED");',
        ),
    },
    # Caller-owned sticker handles and pinned helper, with read-only snapshots.
    ('system/assistant/AndroidManifest.xml', 'provider', '.StickerMediaProvider'): {
        'kind': 'provider',
        'source': 'system/assistant/src/org/agentos/assistant/StickerMediaProvider.java',
        'authorities': 'org.agentos.assistant.stickers',
        'guards': (
            'private int caller(Uri uri) {' + TRUSTED_CLAW_CALLER,
            'String order) { int uid = caller(uri);',
            'String mode) throws FileNotFoundException { int uid = caller(uri); if (!"r".equals(mode)',
            'String original = handles.original(uid, SystemClock.elapsedRealtime(), handle);',
            'connect() throws FileNotFoundException { checkTarget();',
            'signers.length != 1 || !StickerMediaScope.pinned(',
        ),
    },
    # Trusted export and UID-scoped status. Only the owner digest has a separate taku.control path.
    ('system/assistant/AndroidManifest.xml', 'provider', '.ClawExportProvider'): {
        'kind': 'provider',
        'source': 'system/assistant/src/org/agentos/assistant/ClawExportProvider.java',
        'authorities': 'org.agentos.assistant.claw;org.agentos.assistant.claw.owner',
        'guards': (
            'private int caller() {' + TRUSTED_CLAW_CALLER,
            'Bundle call(String method, String id, Bundle extras) { if ("siteProgress".equals(method)) return siteProgress(id, extras);'
            'if ("shareWeb".equals(method)) return shareWeb(id, extras);'
            'if ("webAccess".equals(method)) return webAccess(id, null); int uid = caller(); if ("bindWeb".equals(method)) {',
            'if (requestedOwner == null) requirePreview(uid);',
            'private Bundle shareWeb(String key, Bundle extras) { int uid = Binder.getCallingUid();'
            'long token = Binder.clearCallingIdentity(); try { requirePreview(uid);',
            'if (provider == null || provider.applicationInfo.uid != uid',
            'if ("ACCOUNT_CHANGED".equals(result.getString("error"))) throw new IOException("ACCOUNT_CHANGED");',
            'if (!owner.equals(previewOwner())) return previewResult("ACCOUNT_CHANGED");',
            'return project.equals(json.getString("project")) && rev.equals(json.getString("revision")) && json.getBoolean("claw");',
            'if (review && (!web || info.getLongVersionCode() < 6)) return previewResult("UNTRUSTED");',
            'getApplicationInfo("org.agentos.webpreview", PackageManager.MATCH_SYSTEM_ONLY);'
            'if (uid != app.uid || !UserHandle.getUserHandleForUid(uid).equals(android.os.Process.myUserHandle()))'
            'throw new SecurityException("TRUSTED_WEB_HOST_REQUIRED");',
            'if (!owner.equals(requestedOwner) || bound != null && !owner.equals(bound)) return previewResult("ACCOUNT_CHANGED");',
            'if ("preview".equals(method)) return preview(id, extras, false);'
            'if ("previewWeb".equals(method)) return preview(id, extras, true);',
            'uid != info.applicationInfo.uid || signers == null || signers.length != 1 || !PREVIEW_CERT.equals(',
            'throw new SecurityException("UNTRUSTED_CLAW_APP");',
            'if (!AppPermissionProvider.isAllowedLocal(getContext(),uid,AppPermissionCatalog.SCOPE_TAKU_CONTROL))'
            'return previewResult("PERMISSION_REQUIRED");',
            '!target.exported || !target.enabled || !"android.permission.DUMP".equals(target.permission)'
            '|| target.applicationInfo.uid != info.applicationInfo.uid || info.getLongVersionCode() < (web ? 5 : 2))'
            'return previewResult("UNTRUSTED");',
            'new Intent(app + (web ? ".IMPORT_WEB" : ".IMPORT")).setComponent(component)',
            'if (signers == null || signers.length != 1 || !PREVIEW_CERT.equals(HexFormat.of().formatHex('
            'ClawDocument.sha256().digest(signers[0].toByteArray())))',
            'if (!AppPermissionProvider.isAllowedLocal(getContext(), target.applicationInfo.uid,'
            'AppPermissionCatalog.SCOPE_TAKU_CONTROL)) return previewResult("PERMISSION_REQUIRED");',
            'new ComponentName(app, app + ".ImportActivity")',
            'int caller = Binder.getCallingUid();'
            'if (!AppPermissionProvider.isAllowedLocal(getContext(), caller, AppPermissionCatalog.SCOPE_TAKU_CONTROL))'
            ' throw new SecurityException("CLAW_OWNER_PERMISSION_REQUIRED");',
            'return result; } int uid = caller();',
            'if (job != null && job.uid == uid &&',
            'bytes = ClawDocument.copy(source, template, out, job.sha, job::check);',
        ),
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
    # Fixed image reads and bounded media operations: trusted caller enforcement
    # before parsing/identity clearing, with unchanged read-only image snapshots.
    ('system/assistant/AndroidManifest.xml', 'provider', '.PhotoLibraryProvider'): {
        'kind': 'provider',
        'source': 'system/assistant/src/org/agentos/assistant/PhotoLibraryProvider.java',
        'authorities': 'org.agentos.assistant.photos',
        'guards': (
            'public Bundle call(String method, String arg, Bundle extras) { enforceCaller(); JSONObject answer;',
            'JSONObject input = NativeAppAccess.parseRequest(arg, 32_000); long identity = Binder.clearCallingIdentity();',
            'finally { Binder.restoreCallingIdentity(identity); }',
            'public Cursor query(Uri uri, String[] projection, String selection, String[] args, String order) { enforceCaller();',
            'public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException { enforceCaller();',
        ),
    },
    # Device-account data and operations require trusted system/shell or platform-signed callers.
    ('system/assistant/AndroidManifest.xml', 'provider', '.CalendarProvider'): {
        'kind': 'provider',
        'source': 'system/assistant/src/org/agentos/assistant/CalendarProvider.java',
    },
    # History is scoped to a trusted caller and the active, unlocked profile, including when polling.
    ('system/assistant/AndroidManifest.xml', 'provider', '.ActivityHistoryProvider'): {
        'kind': 'provider',
        'source': 'system/assistant/src/org/agentos/assistant/ActivityHistoryProvider.java',
        'authorities': 'org.agentos.assistant.activity-history',
        'guards': (
            'public Bundle call(String method, String arg, Bundle extras) { enforceCaller(); int uid = Binder.getCallingUid();',
            'private void enforceCaller() { NativeAppAccess.enforceTrustedCaller(getContext(), Binder.getCallingUid(), "ACTIVITY_PERMISSION_DENIED"); }',
            'getType(Uri u) { enforceCaller();',
            'query(Uri u, String[] p, String s, String[] a, String sort) { enforceCaller();',
            'insert(Uri u, ContentValues v) { enforceCaller();',
            'update(Uri u, ContentValues v, String s, String[] a) { enforceCaller();',
            'delete(Uri u, String s, String[] a) { enforceCaller();',
            'JSONObject input = NativeAppAccess.parseRequest(arg, 8192); long identity = Binder.clearCallingIdentity();',
            'try { answer = NativeAppAccess.ok(dispatch(getContext(), uid, method, input)); } finally { Binder.restoreCallingIdentity(identity); }',
            'checkProfile(context); long revision = AppBudgetAccess.read(context).revision(); if (revision < 0) throw new SecurityException("APP_NOT_ALLOWED");',
            'checkProfile(context); JSONObject response = JOBS.call(uid, method, input, null, true, () -> execute(context, method, input));',
            'if (!users.isUserForeground()) throw new SecurityException("USAGE_CURRENT_USER_ONLY");',
            'if (!users.isUserUnlocked()) throw new SecurityException("USAGE_USER_LOCKED");',
            'if (AppBudgetAccess.read(context).revision() != response.getLong("policyRevision")) throw new SecurityException("APP_NOT_ALLOWED"); if (response.has("visitRevision")) HistoryRecords.checkVisits(context,response.getString("visitRevision")); checkProfile(context); return response.getJSONObject("data");',
        ),
    },
    # Shared call-log data stays trusted-only, before parsing or Binder identity changes.
    ('system/assistant/AndroidManifest.xml', 'provider', '.CallsProvider'): {
        'kind': 'provider',
        'source': 'system/assistant/src/org/agentos/assistant/CallsProvider.java',
        'authorities': 'org.agentos.assistant.calls',
        'guards': (
            'enforceCaller(); JSONObject answer;',
            'private void enforceCaller() { NativeAppAccess.enforceTrustedCaller(getContext(), Binder.getCallingUid(), "CALLS_PERMISSION_DENIED"); }',
            'getType(Uri u) { enforceCaller();',
            'query(Uri u, String[] p, String s, String[] a, String sort) { enforceCaller();',
            'insert(Uri u, ContentValues v) { enforceCaller();',
            'update(Uri u, ContentValues v, String s, String[] a) { enforceCaller();',
            'delete(Uri u, String s, String[] a) { enforceCaller();',
            'JSONObject input = NativeAppAccess.parseRequest(arg, 32_000); long identity = Binder.clearCallingIdentity();',
            'finally { Binder.restoreCallingIdentity(identity); }',
        ),
    },
    # Shared contacts data stays trusted-only, before parsing or Binder identity changes.
    ('system/assistant/AndroidManifest.xml', 'provider', '.ContactsProvider'): {
        'kind': 'provider',
        'source': 'system/assistant/src/org/agentos/assistant/ContactsProvider.java',
        'authorities': 'org.agentos.assistant.contacts',
        'guards': (
            'enforceCaller(); JSONObject answer;',
            'private void enforceCaller() { NativeAppAccess.enforceTrustedCaller(getContext(), Binder.getCallingUid(), "CONTACTS_PERMISSION_DENIED"); }',
            'getType(Uri u) { enforceCaller();',
            'query(Uri u, String[] p, String s, String[] a, String sort) { enforceCaller();',
            'insert(Uri u, ContentValues v) { enforceCaller();',
            'update(Uri u, ContentValues v, String s, String[] a) { enforceCaller();',
            'delete(Uri u, String s, String[] a) { enforceCaller();',
            'JSONObject input = NativeAppAccess.parseRequest(arg, 32_000); long identity = Binder.clearCallingIdentity();',
            'finally { Binder.restoreCallingIdentity(identity); }',
        ),
    },
    # DeskClock alarms and timers stay trusted-only, before parsing or Binder identity changes.
    ('system/assistant/AndroidManifest.xml', 'provider', '.ClockProvider'): {
        'kind': 'provider',
        'source': 'system/assistant/src/org/agentos/assistant/ClockProvider.java',
        'authorities': 'org.agentos.assistant.clock',
        'guards': (
            'enforceCaller(); JSONObject answer;',
            'private void enforceCaller() { NativeAppAccess.enforceTrustedCaller(getContext(), Binder.getCallingUid(), "CLOCK_PERMISSION_DENIED"); }',
            'getType(Uri u) { enforceCaller();',
            'query(Uri u, String[] p, String s, String[] a, String sort) { enforceCaller();',
            'insert(Uri u, ContentValues v) { enforceCaller();',
            'update(Uri u, ContentValues v, String s, String[] a) { enforceCaller();',
            'delete(Uri u, String s, String[] a) { enforceCaller();',
            'JSONObject input = NativeAppAccess.parseRequest(arg, 32_000); long identity = Binder.clearCallingIdentity();',
            'finally { Binder.restoreCallingIdentity(identity); }',
        ),
    },
    # Native device settings authorize every entry before parsing or clearing identity.
    ('system/assistant/AndroidManifest.xml', 'provider', '.DeviceSettingsProvider'): {
        'kind': 'provider',
        'source': 'system/assistant/src/org/agentos/assistant/DeviceSettingsProvider.java',
        'authorities': 'org.agentos.assistant.device-settings',
        'guards': (
            'NativeAppAccess.enforceTrustedCaller(getContext(), Binder.getCallingUid(), "SETTINGS_PERMISSION_DENIED");',
            'public Bundle call(String method, String arg, Bundle extras) { enforceCaller(); JSONObject answer;',
            'JSONObject input = NativeAppAccess.parseRequest(arg, 32_000); long identity = Binder.clearCallingIdentity();',
            'finally { Binder.restoreCallingIdentity(identity); }',
            'enforceCaller(); throw new UnsupportedOperationException("Use call");',
        ),
    },
    # Shared live notifications have no per-app owner; every entry is trusted-only before parsing.
    ('system/assistant/AndroidManifest.xml', 'provider', '.NotificationsProvider'): {
        'kind': 'provider',
        'source': 'system/assistant/src/org/agentos/assistant/NotificationsProvider.java',
        'authorities': 'org.agentos.assistant.notifications',
        'guards': (
            'NativeAppAccess.enforceTrustedCaller(getContext(), Binder.getCallingUid(), "NOTIFICATIONS_PERMISSION_DENIED");',
            'public Bundle call(String method, String arg, Bundle extras) { enforceCaller(); JSONObject answer;',
            'JSONObject input = NativeAppAccess.parseRequest(arg, 32_000); long identity = Binder.clearCallingIdentity();',
            'finally { Binder.restoreCallingIdentity(identity); }',
            'public Cursor query(Uri u, String[] p, String s, String[] a, String sort) { enforceCaller();',
            'public String getType(Uri u) { enforceCaller();',
            'public Uri insert(Uri u, ContentValues v) { enforceCaller();',
            'public int update(Uri u, ContentValues v, String s, String[] a) { enforceCaller();',
            'public int delete(Uri u, String s, String[] a) { enforceCaller();',
        ),
    },
    # Local audio and session access is trusted-only on every provider entry.
    ('system/assistant/AndroidManifest.xml', 'provider', '.MediaPlaybackProvider'): {
        'kind': 'provider',
        'source': 'system/assistant/src/org/agentos/assistant/MediaPlaybackProvider.java',
        'authorities': 'org.agentos.assistant.media',
        'guards': (
            'NativeAppAccess.enforceTrustedCaller(getContext(), Binder.getCallingUid(), "MEDIA_PERMISSION_DENIED");',
            'public Bundle call(String method, String arg, Bundle extras) { enforceCaller(); JSONObject answer;',
            'JSONObject input = NativeAppAccess.parseRequest(arg, 32_000); long identity = Binder.clearCallingIdentity();',
            'finally { Binder.restoreCallingIdentity(identity); }',
            'public Cursor query(Uri u, String[] p, String s, String[] a, String sort) { enforceCaller();',
            'public String getType(Uri u) { enforceCaller();',
            'public Uri insert(Uri u, ContentValues v) { enforceCaller();',
            'public int update(Uri u, ContentValues v, String s, String[] a) { enforceCaller();',
            'public int delete(Uri u, String s, String[] a) { enforceCaller();',
        ),
    },
    # Voice recordings and microphone operations are trusted-only on every provider entry.
    ('system/assistant/AndroidManifest.xml', 'provider', '.RecorderProvider'): {
        'kind': 'provider',
        'source': 'system/assistant/src/org/agentos/assistant/RecorderProvider.java',
        'authorities': 'org.agentos.assistant.recorder',
        'guards': (
            'NativeAppAccess.enforceTrustedCaller(getContext(), Binder.getCallingUid(), "RECORDER_PERMISSION_DENIED");',
            'public Bundle call(String method, String arg, Bundle extras) { enforceCaller(); JSONObject answer;',
            'JSONObject input = NativeAppAccess.parseRequest(arg, 32_000); long identity = Binder.clearCallingIdentity();',
            'finally { Binder.restoreCallingIdentity(identity); }',
            'public Cursor query(Uri u, String[] p, String s, String[] a, String sort) { enforceCaller();',
            'public String getType(Uri u) { enforceCaller();',
            'public Uri insert(Uri u, ContentValues v) { enforceCaller();',
            'public int update(Uri u, ContentValues v, String s, String[] a) { enforceCaller();',
            'public int delete(Uri u, String s, String[] a) { enforceCaller();',
        ),
    },
    ('system/assistant/AndroidManifest.xml', 'provider', '.AppsProvider'): {
        'kind': 'provider',
        'source': 'system/assistant/src/org/agentos/assistant/AppsProvider.java',
        'authorities': 'org.agentos.assistant.apps',
        'guards': (
            'NativeAppAccess.enforceTrustedCaller(getContext(), Binder.getCallingUid(), "APPS_PERMISSION_DENIED");',
            'public Bundle call(String method, String arg, Bundle extras) { enforceCaller(); JSONObject answer;',
            'JSONObject input = NativeAppAccess.parseRequest(arg, 32_000); long identity = Binder.clearCallingIdentity();',
            'finally { Binder.restoreCallingIdentity(identity); }',
            'public Cursor query(Uri u, String[] p, String s, String[] a, String sort) { enforceCaller();',
            'public String getType(Uri u) { enforceCaller();',
            'public Uri insert(Uri u, ContentValues v) { enforceCaller();',
            'public int update(Uri u, ContentValues v, String s, String[] a) { enforceCaller();',
            'public int delete(Uri u, String s, String[] a) { enforceCaller();',
        ),
    },
    ('system/assistant/AndroidManifest.xml', 'provider', '.QuickActionsProvider'): {
        'kind': 'provider',
        'source': 'system/assistant/src/org/agentos/assistant/QuickActionsProvider.java',
        'authorities': 'org.agentos.assistant.quick-actions',
        'guards': (
            'NativeAppAccess.enforceTrustedCaller(getContext(), Binder.getCallingUid(), "QUICK_ACTIONS_PERMISSION_DENIED");',
            'int uid = Binder.getCallingUid(); JSONObject input = NativeAppAccess.parseRequest(arg, 128_000);',
            'QuickActionsStore.dispatch(getContext(), uid, method, input)',
            'public Bundle call(String method, String arg, Bundle extras) { enforceCaller(); JSONObject answer;',
            'JSONObject input = NativeAppAccess.parseRequest(arg, 128_000); long identity = Binder.clearCallingIdentity();',
            'finally { Binder.restoreCallingIdentity(identity); }',
            'public Cursor query(Uri u, String[] p, String s, String[] a, String sort) { enforceCaller();',
            'public String getType(Uri u) { enforceCaller();',
            'public Uri insert(Uri u, ContentValues v) { enforceCaller();',
            'public int update(Uri u, ContentValues v, String s, String[] a) { enforceCaller();',
            'public int delete(Uri u, String s, String[] a) { enforceCaller();',
        ),
    },
    ('system/assistant/AndroidManifest.xml', 'provider', '.CalculatorProvider'): {
        'kind': 'provider',
        'source': 'system/assistant/src/org/agentos/assistant/CalculatorProvider.java',
        'authorities': 'org.agentos.assistant.calculator',
        'guards': (
            'NativeAppAccess.enforceTrustedCaller(getContext(), Binder.getCallingUid(), "CALCULATOR_PERMISSION_DENIED");',
            'public Bundle call(String method, String arg, Bundle extras) { enforceCaller(); JSONObject answer;',
            'JSONObject input = NativeAppAccess.parseRequest(arg, 32_000); long identity = Binder.clearCallingIdentity();',
            'finally { Binder.restoreCallingIdentity(identity); }',
            'public Cursor query(Uri u, String[] p, String s, String[] a, String sort) { enforceCaller();',
            'public String getType(Uri u) { enforceCaller();',
            'public Uri insert(Uri u, ContentValues v) { enforceCaller();',
            'public int update(Uri u, ContentValues v, String s, String[] a) { enforceCaller();',
            'public int delete(Uri u, String s, String[] a) { enforceCaller();',
        ),
    },
    ('system/assistant/AndroidManifest.xml', 'provider', '.UpdaterProvider'): {
        'kind': 'provider',
        'source': 'system/assistant/src/org/agentos/assistant/UpdaterProvider.java',
        'authorities': 'org.agentos.assistant.updater',
        'guards': (
            'NativeAppAccess.enforceTrustedCaller(getContext(), Binder.getCallingUid(), "UPDATER_PERMISSION_DENIED");',
            'public Bundle call(String method, String arg, Bundle extras) { enforceCaller(); JSONObject answer;',
            'JSONObject input = NativeAppAccess.parseRequest(arg, 32_000); long identity = Binder.clearCallingIdentity();',
            'finally { Binder.restoreCallingIdentity(identity); }',
            'public Cursor query(Uri u, String[] p, String s, String[] a, String sort) { enforceCaller();',
            'public String getType(Uri u) { enforceCaller();',
            'public Uri insert(Uri u, ContentValues v) { enforceCaller();',
            'public int update(Uri u, ContentValues v, String s, String[] a) { enforceCaller();',
            'public int delete(Uri u, String s, String[] a) { enforceCaller();',
        ),
    },
    ('system/assistant/AndroidManifest.xml', 'provider', '.BackupProvider'): {
        'kind': 'provider',
        'source': 'system/assistant/src/org/agentos/assistant/BackupProvider.java',
        'authorities': 'org.agentos.assistant.backup',
        'guards': (
            'NativeAppAccess.enforceTrustedCaller(getContext(), Binder.getCallingUid(), "BACKUP_PERMISSION_DENIED");',
            'public Bundle call(String method, String arg, Bundle extras) { enforceCaller(); JSONObject answer;',
            'JSONObject input = NativeAppAccess.parseRequest(arg, 32_000); long identity = Binder.clearCallingIdentity();',
            'finally { Binder.restoreCallingIdentity(identity); }',
            'public Cursor query(Uri u, String[] p, String s, String[] a, String sort) { enforceCaller();',
            'public String getType(Uri u) { enforceCaller();',
            'public Uri insert(Uri u, ContentValues v) { enforceCaller();',
            'public int update(Uri u, ContentValues v, String s, String[] a) { enforceCaller();',
            'public int delete(Uri u, String s, String[] a) { enforceCaller();',
        ),
    },
    ('system/assistant/AndroidManifest.xml', 'provider', '.CameraProvider'): {
        'kind': 'provider',
        'source': 'system/assistant/src/org/agentos/assistant/CameraProvider.java',
        'authorities': 'org.agentos.assistant.camera',
        'guards': (
            'NativeAppAccess.enforceTrustedCaller(getContext(), Binder.getCallingUid(), "CAMERA_PERMISSION_DENIED");',
            'public Bundle call(String method, String arg, Bundle extras) { enforceCaller(); JSONObject answer;',
            'JSONObject input = NativeAppAccess.parseRequest(arg, 32_000); long identity = Binder.clearCallingIdentity();',
            'finally { Binder.restoreCallingIdentity(identity); }',
            'public Cursor query(Uri u, String[] p, String s, String[] a, String sort) { enforceCaller();',
            'public String getType(Uri u) { enforceCaller();',
            'public Uri insert(Uri u, ContentValues v) { enforceCaller();',
            'public int update(Uri u, ContentValues v, String s, String[] a) { enforceCaller();',
            'public int delete(Uri u, String s, String[] a) { enforceCaller();',
        ),
    },
    # Shared files authorize before parsing/identity changes and export only private snapshots.
    ('system/assistant/AndroidManifest.xml', 'provider', '.FilesProvider'): {
        'kind': 'provider',
        'source': 'system/assistant/src/org/agentos/assistant/FilesProvider.java',
        'authorities': 'org.agentos.assistant.files',
        'guards': (
            'NativeAppAccess.enforceTrustedCaller(getContext(), Binder.getCallingUid(), "FILES_PERMISSION_DENIED");',
            'public Bundle call(String method, String arg, Bundle extras) { enforceCaller(); JSONObject answer;',
            'JSONObject input = NativeAppAccess.parseRequest(arg, 32_000); long identity = Binder.clearCallingIdentity();',
            'finally { Binder.restoreCallingIdentity(identity); }',
            'public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException { enforceCaller();',
            'if (!"r".equals(mode)) throw new FileNotFoundException("FILES_READ_ONLY");',
            'if (!candidate.delete()) throw new FileNotFoundException("FILE_STAGE_UNAVAILABLE");',
        ),
    },
    # SMS bodies are OTP-redacted, trusted callers are checked before parsing/identity changes;
    # send additionally consumes an in-process, single-use UI voucher bound to recipient and body.
    ('system/assistant/AndroidManifest.xml', 'provider', '.SmsProvider'): {
        'kind': 'provider',
        'source': 'system/assistant/src/org/agentos/assistant/SmsProvider.java',
        'authorities': 'org.agentos.assistant.sms',
        'guards': (
            'enforceCaller(); JSONObject answer;',
            'private void enforceCaller() { NativeAppAccess.enforceTrustedCaller(getContext(), Binder.getCallingUid(), "SMS_PERMISSION_DENIED"); }',
            'getType(Uri u) { enforceCaller();',
            'query(Uri u, String[] p, String s, String[] a, String sort) { enforceCaller();',
            'insert(Uri u, ContentValues v) { enforceCaller();',
            'update(Uri u, ContentValues v, String s, String[] a) { enforceCaller();',
            'delete(Uri u, String s, String[] a) { enforceCaller();',
            'JSONObject input = NativeAppAccess.parseRequest(arg, 32_000); long identity = Binder.clearCallingIdentity();',
            'finally { Binder.restoreCallingIdentity(identity); }',
        ),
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
    ('system/memory/AndroidManifest.xml', 'provider', 'org.agentos.notebook.NotebookProvider'): {
        'kind': 'provider',
        'source': 'system/notebook/src/org/agentos/notebook/NotebookProvider.java',
    },
    ('system/notebook/AndroidManifest.xml', 'provider', '.NotebookProvider'): {
        'kind': 'provider',
        'source': 'system/notebook/src/org/agentos/notebook/NotebookProvider.java',
    },
    ('system/environment-signals/arrival/AndroidManifest.xml', 'activity-alias', '.VisitLauncher'): {
        'kind': 'launcher_activity_alias',
        'target': '.VisitActivity',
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
    # Non-privileged NSH GenUI compiler worker and render host; every exported endpoint
    # enforces CallerAuth.isTrusted (UID 0/1000/2000 or platform-signed Assistant/Agent).
    ('system/nsh-genui/AndroidManifest.xml', 'provider', '.CompilerProvider'): {
        'kind': 'provider',
        'source': 'system/nsh-genui/src/org/agentos/nshgenui/CompilerProvider.kt',
    },
    ('system/nsh-genui/AndroidManifest.xml', 'provider', '.RenderHostProvider'): {
        'kind': 'provider',
        'source': 'system/nsh-genui/src/org/agentos/nshgenui/RenderHostProvider.kt',
    },
    ('system/nsh-genui/AndroidManifest.xml', 'service', '.InlineRenderService'): {
        'kind': 'messenger_service',
        'source': 'system/nsh-genui/src/org/agentos/nshgenui/InlineRenderService.kt',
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
                    'authorities': element.get(f'{ANDROID_NS}authorities'),
                    'grants': (element.get(f'{ANDROID_NS}grantUriPermissions', 'false') != 'false'
                               or element.find('grant-uri-permission') is not None),
                    'categories': categories,
                    'target': element.attrib.get(f'{ANDROID_NS}targetActivity'),
                }
    return found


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
            if 'guards' in spec:
                if info['authorities'] != spec['authorities'] or info['grants']:
                    raise AssertionError(f'Unexpected provider URI scope for {key}')
                # A UID read elsewhere in the class is insufficient. Pin each sensitive
                # entry's caller check, before it clears identity or queues privileged work.
                code = re.sub(r'(?m)^\s*//.*$', '', text)
                compact = re.sub(r'\s+', '', code)
                for guard in spec['guards']:
                    if re.sub(r'\s+', '', guard) not in compact:
                        raise AssertionError(f'{key[2]} missing audited guard: {guard}')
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
        self.assertEqual(len(AUDITED_PERMISSIONLESS_EXPORTS), 59)
        validate_exported_components(ROOT)

    def test_rejects_weakened_provider_permissions(self):
        for provider, before, after in (
            ('NotificationsProvider', 'NativeAppAccess.enforceTrustedCaller(getContext(), Binder.getCallingUid(), "NOTIFICATIONS_PERMISSION_DENIED");', 'Binder.getCallingUid();'),
            ('NotificationsProvider', 'finally { Binder.restoreCallingIdentity(identity); }', 'finally {}'),
            ('NotificationsProvider', 'Bundle extras) {\n        enforceCaller();', 'Bundle extras) {'),
            ('NotificationsProvider', 'String sort) { enforceCaller();', 'String sort) {'),
            ('NotificationsProvider', 'getType(Uri u) { enforceCaller();', 'getType(Uri u) {'),
            ('NotificationsProvider', 'insert(Uri u, ContentValues v) { enforceCaller();', 'insert(Uri u, ContentValues v) {'),
            ('NotificationsProvider', 'update(Uri u, ContentValues v, String s, String[] a) { enforceCaller();', 'update(Uri u, ContentValues v, String s, String[] a) {'),
            ('NotificationsProvider', 'delete(Uri u, String s, String[] a) { enforceCaller();', 'delete(Uri u, String s, String[] a) {'),
            ('MediaPlaybackProvider', 'NativeAppAccess.enforceTrustedCaller(getContext(), Binder.getCallingUid(), "MEDIA_PERMISSION_DENIED");', 'Binder.getCallingUid();'),
            ('MediaPlaybackProvider', 'finally { Binder.restoreCallingIdentity(identity); }', 'finally {}'),
            ('MediaPlaybackProvider', 'Bundle extras) {\n        enforceCaller();', 'Bundle extras) {'),
            ('MediaPlaybackProvider', 'String sort) { enforceCaller();', 'String sort) {'),
            ('MediaPlaybackProvider', 'getType(Uri u) { enforceCaller();', 'getType(Uri u) {'),
            ('MediaPlaybackProvider', 'insert(Uri u, ContentValues v) { enforceCaller();', 'insert(Uri u, ContentValues v) {'),
            ('MediaPlaybackProvider', 'update(Uri u, ContentValues v, String s, String[] a) { enforceCaller();', 'update(Uri u, ContentValues v, String s, String[] a) {'),
            ('MediaPlaybackProvider', 'delete(Uri u, String s, String[] a) { enforceCaller();', 'delete(Uri u, String s, String[] a) {'),
            ('RecorderProvider', 'NativeAppAccess.enforceTrustedCaller(getContext(), Binder.getCallingUid(), "RECORDER_PERMISSION_DENIED");', 'Binder.getCallingUid();'),
            ('RecorderProvider', 'finally { Binder.restoreCallingIdentity(identity); }', 'finally {}'),
            ('RecorderProvider', 'Bundle extras) {\n        enforceCaller();', 'Bundle extras) {'),
            ('RecorderProvider', 'String sort) { enforceCaller();', 'String sort) {'),
            ('RecorderProvider', 'getType(Uri u) { enforceCaller();', 'getType(Uri u) {'),
            ('RecorderProvider', 'insert(Uri u, ContentValues v) { enforceCaller();', 'insert(Uri u, ContentValues v) {'),
            ('RecorderProvider', 'update(Uri u, ContentValues v, String s, String[] a) { enforceCaller();', 'update(Uri u, ContentValues v, String s, String[] a) {'),
            ('RecorderProvider', 'delete(Uri u, String s, String[] a) { enforceCaller();', 'delete(Uri u, String s, String[] a) {'),
            ('AppsProvider', 'NativeAppAccess.enforceTrustedCaller(getContext(), Binder.getCallingUid(), "APPS_PERMISSION_DENIED");', 'Binder.getCallingUid();'),
            ('AppsProvider', 'finally { Binder.restoreCallingIdentity(identity); }', 'finally {}'),
            ('AppsProvider', 'Bundle extras) {\n        enforceCaller();', 'Bundle extras) {'),
            ('AppsProvider', 'String sort) { enforceCaller();', 'String sort) {'),
            ('AppsProvider', 'getType(Uri u) { enforceCaller();', 'getType(Uri u) {'),
            ('AppsProvider', 'insert(Uri u, ContentValues v) { enforceCaller();', 'insert(Uri u, ContentValues v) {'),
            ('AppsProvider', 'update(Uri u, ContentValues v, String s, String[] a) { enforceCaller();', 'update(Uri u, ContentValues v, String s, String[] a) {'),
            ('AppsProvider', 'delete(Uri u, String s, String[] a) { enforceCaller();', 'delete(Uri u, String s, String[] a) {'),
            ('QuickActionsProvider', 'NativeAppAccess.enforceTrustedCaller(getContext(), Binder.getCallingUid(), "QUICK_ACTIONS_PERMISSION_DENIED");', 'Binder.getCallingUid();'),
            ('QuickActionsProvider', 'int uid = Binder.getCallingUid();', 'int uid = 1000;'),
            ('QuickActionsProvider', 'finally { Binder.restoreCallingIdentity(identity); }', 'finally {}'),
            ('QuickActionsProvider', 'Bundle extras) {\n        enforceCaller();', 'Bundle extras) {'),
            ('QuickActionsProvider', 'String sort) { enforceCaller();', 'String sort) {'),
            ('QuickActionsProvider', 'getType(Uri u) { enforceCaller();', 'getType(Uri u) {'),
            ('QuickActionsProvider', 'insert(Uri u, ContentValues v) { enforceCaller();', 'insert(Uri u, ContentValues v) {'),
            ('QuickActionsProvider', 'update(Uri u, ContentValues v, String s, String[] a) { enforceCaller();', 'update(Uri u, ContentValues v, String s, String[] a) {'),
            ('QuickActionsProvider', 'delete(Uri u, String s, String[] a) { enforceCaller();', 'delete(Uri u, String s, String[] a) {'),
            ('CalculatorProvider', 'NativeAppAccess.enforceTrustedCaller(getContext(), Binder.getCallingUid(), "CALCULATOR_PERMISSION_DENIED");', 'Binder.getCallingUid();'),
            ('CalculatorProvider', 'finally { Binder.restoreCallingIdentity(identity); }', 'finally {}'),
            ('CalculatorProvider', 'Bundle extras) {\n        enforceCaller();', 'Bundle extras) {'),
            ('CalculatorProvider', 'String sort) { enforceCaller();', 'String sort) {'),
            ('CalculatorProvider', 'getType(Uri u) { enforceCaller();', 'getType(Uri u) {'),
            ('CalculatorProvider', 'insert(Uri u, ContentValues v) { enforceCaller();', 'insert(Uri u, ContentValues v) {'),
            ('CalculatorProvider', 'update(Uri u, ContentValues v, String s, String[] a) { enforceCaller();', 'update(Uri u, ContentValues v, String s, String[] a) {'),
            ('CalculatorProvider', 'delete(Uri u, String s, String[] a) { enforceCaller();', 'delete(Uri u, String s, String[] a) {'),
            ('UpdaterProvider', 'NativeAppAccess.enforceTrustedCaller(getContext(), Binder.getCallingUid(), "UPDATER_PERMISSION_DENIED");', 'Binder.getCallingUid();'),
            ('UpdaterProvider', 'finally { Binder.restoreCallingIdentity(identity); }', 'finally {}'),
            ('UpdaterProvider', 'Bundle extras) {\n        enforceCaller();', 'Bundle extras) {'),
            ('UpdaterProvider', 'String sort) { enforceCaller();', 'String sort) {'),
            ('UpdaterProvider', 'getType(Uri u) { enforceCaller();', 'getType(Uri u) {'),
            ('UpdaterProvider', 'insert(Uri u, ContentValues v) { enforceCaller();', 'insert(Uri u, ContentValues v) {'),
            ('UpdaterProvider', 'update(Uri u, ContentValues v, String s, String[] a) { enforceCaller();', 'update(Uri u, ContentValues v, String s, String[] a) {'),
            ('UpdaterProvider', 'delete(Uri u, String s, String[] a) { enforceCaller();', 'delete(Uri u, String s, String[] a) {'),
            ('BackupProvider', 'NativeAppAccess.enforceTrustedCaller(getContext(), Binder.getCallingUid(), "BACKUP_PERMISSION_DENIED");', 'Binder.getCallingUid();'),
            ('BackupProvider', 'finally { Binder.restoreCallingIdentity(identity); }', 'finally {}'),
            ('BackupProvider', 'Bundle extras) {\n        enforceCaller();', 'Bundle extras) {'),
            ('BackupProvider', 'String sort) { enforceCaller();', 'String sort) {'),
            ('BackupProvider', 'getType(Uri u) { enforceCaller();', 'getType(Uri u) {'),
            ('BackupProvider', 'insert(Uri u, ContentValues v) { enforceCaller();', 'insert(Uri u, ContentValues v) {'),
            ('BackupProvider', 'update(Uri u, ContentValues v, String s, String[] a) { enforceCaller();', 'update(Uri u, ContentValues v, String s, String[] a) {'),
            ('BackupProvider', 'delete(Uri u, String s, String[] a) { enforceCaller();', 'delete(Uri u, String s, String[] a) {'),
            ('CameraProvider', 'NativeAppAccess.enforceTrustedCaller(getContext(), Binder.getCallingUid(), "CAMERA_PERMISSION_DENIED");', 'Binder.getCallingUid();'),
            ('CameraProvider', 'finally { Binder.restoreCallingIdentity(identity); }', 'finally {}'),
            ('CameraProvider', 'Bundle extras) {\n        enforceCaller();', 'Bundle extras) {'),
            ('CameraProvider', 'String sort) { enforceCaller();', 'String sort) {'),
            ('CameraProvider', 'getType(Uri u) { enforceCaller();', 'getType(Uri u) {'),
            ('CameraProvider', 'insert(Uri u, ContentValues v) { enforceCaller();', 'insert(Uri u, ContentValues v) {'),
            ('CameraProvider', 'update(Uri u, ContentValues v, String s, String[] a) { enforceCaller();', 'update(Uri u, ContentValues v, String s, String[] a) {'),
            ('CameraProvider', 'delete(Uri u, String s, String[] a) { enforceCaller();', 'delete(Uri u, String s, String[] a) {'),
            ('DeviceSettingsProvider', 'NativeAppAccess.enforceTrustedCaller(getContext(), Binder.getCallingUid(), "SETTINGS_PERMISSION_DENIED");', 'Binder.getCallingUid();'),
            ('DeviceSettingsProvider', 'finally { Binder.restoreCallingIdentity(identity); }', 'finally {}'),
            ('ActivityHistoryProvider', 'NativeAppAccess.enforceTrustedCaller(getContext(), Binder.getCallingUid(), "ACTIVITY_PERMISSION_DENIED");', 'Binder.getCallingUid();'),
            ('ActivityHistoryProvider', 'finally { Binder.restoreCallingIdentity(identity); }', 'finally {}'),
            ('ActivityHistoryProvider', 'JOBS.call(uid, method, input,', 'JOBS.call(0, method, input,'),
            ('ActivityHistoryProvider', 'if (!users.isUserForeground())', 'if (false)'),
            ('ActivityHistoryProvider', 'if (!users.isUserUnlocked())', 'if (false)'),
            ('ActivityHistoryProvider', 'AppBudgetAccess.read(context).revision() != response.getLong("policyRevision")', 'false'),
            ('ActivityHistoryProvider', 'HistoryRecords.checkVisits(context,response.getString("visitRevision"));', 'return null;'),
            ('ActivityHistoryProvider', 'String sort) { enforceCaller();', 'String sort) {'),
            ('ClockProvider', 'NativeAppAccess.enforceTrustedCaller(getContext(), Binder.getCallingUid(), "CLOCK_PERMISSION_DENIED");', 'Binder.getCallingUid();'),
            ('ClockProvider', 'finally { Binder.restoreCallingIdentity(identity); }', 'finally {}'),
            ('PreviewProvider', '&& "receipt".equals(method)', ''),
            ('PreviewProvider', 'upload.uid != uid ||', ''),
            ('PreviewProvider', '!= PackageManager.SIGNATURE_MATCH', '== PackageManager.SIGNATURE_MATCH'),
            ('StickerMediaProvider', 'int uid = caller(uri);', 'int uid = Binder.getCallingUid();'),
            ('StickerMediaProvider', '!"r".equals(mode)', '"r".equals(mode)'),
            ('StickerMediaProvider', '!StickerMediaScope.pinned(', 'StickerMediaScope.pinned('),
            ('StickerMediaProvider', 'String original = handles.original(uid,', 'String original = handles.original(0,'),
            ('ClawExportProvider', '!= PackageManager.SIGNATURE_MATCH', '== PackageManager.SIGNATURE_MATCH'),
            ('ClawExportProvider', 'int uid = caller();', 'int uid = Binder.getCallingUid();'),
            ('ClawExportProvider', '!AppPermissionProvider.isAllowedLocal(', 'AppPermissionProvider.isAllowedLocal('),
            ('ClawExportProvider', 'job.uid == uid &&', ''),
            ('ClawExportProvider', 'uid != app.uid ||', ''),
            ('ClawExportProvider', 'requirePreview(uid);', ''),
            ('ClawExportProvider', 'provider.applicationInfo.uid != uid', 'false'),
            ('ClawExportProvider', 'if ("ACCOUNT_CHANGED".equals(result.getString("error")))', 'if (false)'),
            ('ClawExportProvider', '!owner.equals(previewOwner())', 'false'),
            ('ClawExportProvider', 'json.getBoolean("claw")', 'true'),
            ('ClawExportProvider', 'info.getLongVersionCode() < 6', 'false'),
            ('PreviewProvider', '!"BOUND".equals(', '"BOUND".equals('),
            ('ClawExportProvider', 'uid != info.applicationInfo.uid ||', ''),
            ('ClawExportProvider', '(web ? 5 : 2)', '2'),
            ('ClawExportProvider', 'preview(id, extras, true)', 'preview(id, extras, false)'),
        ):
            with self.subTest(provider=provider, guard=before), tempfile.TemporaryDirectory() as tmpdir:
                tmp = pathlib.Path(tmpdir)
                copy_audited_tree(tmp)
                spec = next(v for (_, _, name), v in AUDITED_PERMISSIONLESS_EXPORTS.items() if name == '.' + provider)
                source = tmp / spec['source']
                text = source.read_text(encoding='utf-8')
                self.assertIn(before, text)
                source.write_text(text.replace(before, after, 1), encoding='utf-8')
                with self.assertRaisesRegex(AssertionError, re.escape(provider) + ' missing audited guard'):
                    validate_exported_components(tmp)

    def test_notification_listener_binding_is_system_protected(self):
        tree = ET.parse(ROOT / 'system/assistant/AndroidManifest.xml')
        service = next(s for s in tree.findall('application/service')
                       if s.get(f'{ANDROID_NS}name') == '.NotificationAccessService')
        self.assertEqual(service.get(f'{ANDROID_NS}permission'), 'android.permission.BIND_NOTIFICATION_LISTENER_SERVICE')
        self.assertEqual(service.get(f'{ANDROID_NS}exported'), 'true')
        self.assertEqual([a.get(f'{ANDROID_NS}name') for a in service.findall('intent-filter/action')],
                         ['android.service.notification.NotificationListenerService'])
        with tempfile.TemporaryDirectory() as tmpdir:
            tmp = pathlib.Path(tmpdir)
            copy_audited_tree(tmp)
            manifest = tmp / 'system/assistant/AndroidManifest.xml'
            manifest.write_text(manifest.read_text().replace('android:permission="android.permission.BIND_NOTIFICATION_LISTENER_SERVICE"', ''))
            with self.assertRaisesRegex(AssertionError, 'Unreviewed permissionless'):
                validate_exported_components(tmp)

    def test_rejects_notifications_uri_grants_or_authority_changes(self):
        for before, after in (
            ('android:authorities="org.agentos.assistant.notifications"', 'android:authorities="org.agentos.assistant.any"'),
            ('android:grantUriPermissions="false"', 'android:grantUriPermissions="true"'),
        ):
            with self.subTest(change=after), tempfile.TemporaryDirectory() as tmpdir:
                tmp = pathlib.Path(tmpdir)
                copy_audited_tree(tmp)
                manifest = tmp / 'system/assistant/AndroidManifest.xml'
                lines = manifest.read_text().splitlines()
                manifest.write_text('\n'.join(line.replace(before, after) if '.NotificationsProvider' in line else line for line in lines))
                with self.assertRaisesRegex(AssertionError, 'Unexpected provider URI scope'):
                    validate_exported_components(tmp)

    def test_rejects_media_uri_grants_or_authority_changes(self):
        for before, after in (
            ('android:authorities="org.agentos.assistant.media"', 'android:authorities="org.agentos.assistant.any"'),
            ('android:grantUriPermissions="false"', 'android:grantUriPermissions="true"'),
        ):
            with self.subTest(change=after), tempfile.TemporaryDirectory() as tmpdir:
                tmp = pathlib.Path(tmpdir)
                copy_audited_tree(tmp)
                manifest = tmp / 'system/assistant/AndroidManifest.xml'
                lines = manifest.read_text().splitlines()
                manifest.write_text('\n'.join(line.replace(before, after) if '.MediaPlaybackProvider' in line else line for line in lines))
                with self.assertRaisesRegex(AssertionError, 'Unexpected provider URI scope'):
                    validate_exported_components(tmp)

    def test_rejects_recorder_uri_grants_or_authority_changes(self):
        for before, after in (
            ('android:authorities="org.agentos.assistant.recorder"', 'android:authorities="org.agentos.assistant.any"'),
            ('android:grantUriPermissions="false"', 'android:grantUriPermissions="true"'),
        ):
            with self.subTest(change=after), tempfile.TemporaryDirectory() as tmpdir:
                tmp = pathlib.Path(tmpdir)
                copy_audited_tree(tmp)
                manifest = tmp / 'system/assistant/AndroidManifest.xml'
                lines = manifest.read_text().splitlines()
                manifest.write_text('\n'.join(line.replace(before, after) if '.RecorderProvider' in line else line for line in lines))
                with self.assertRaisesRegex(AssertionError, 'Unexpected provider URI scope'):
                    validate_exported_components(tmp)

    def test_rejects_apps_uri_grants_or_authority_changes(self):
        for before, after in (
            ('android:authorities="org.agentos.assistant.apps"', 'android:authorities="org.agentos.assistant.any"'),
            ('android:grantUriPermissions="false"', 'android:grantUriPermissions="true"'),
        ):
            with self.subTest(change=after), tempfile.TemporaryDirectory() as tmpdir:
                tmp = pathlib.Path(tmpdir)
                copy_audited_tree(tmp)
                manifest = tmp / 'system/assistant/AndroidManifest.xml'
                lines = manifest.read_text().splitlines()
                manifest.write_text('\n'.join(line.replace(before, after) if '.AppsProvider' in line else line for line in lines))
                with self.assertRaisesRegex(AssertionError, 'Unexpected provider URI scope'):
                    validate_exported_components(tmp)

    def test_screen_record_indicator_is_private(self):
        manifest = ET.parse(ROOT / 'system/assistant/AndroidManifest.xml')
        service = manifest.find(f"./application/service[@{ANDROID_NS}name='.ScreenRecordIndicatorService']")
        self.assertIsNotNone(service)
        self.assertEqual(service.get(ANDROID_NS + 'exported'), 'false')
        self.assertEqual(service.get(ANDROID_NS + 'foregroundServiceType'), 'systemExempted')

    def test_rejects_quick_actions_uri_grants_or_authority_changes(self):
        for before, after in (
            ('android:authorities="org.agentos.assistant.quick-actions"', 'android:authorities="org.agentos.assistant.any"'),
            ('android:grantUriPermissions="false"', 'android:grantUriPermissions="true"'),
        ):
            with self.subTest(change=after), tempfile.TemporaryDirectory() as tmpdir:
                tmp = pathlib.Path(tmpdir)
                copy_audited_tree(tmp)
                manifest = tmp / 'system/assistant/AndroidManifest.xml'
                lines = manifest.read_text().splitlines()
                manifest.write_text('\n'.join(line.replace(before, after) if '.QuickActionsProvider' in line else line for line in lines))
                with self.assertRaisesRegex(AssertionError, 'Unexpected provider URI scope'):
                    validate_exported_components(tmp)

    def test_rejects_calculator_uri_grants_or_authority_changes(self):
        for before, after in (
            ('android:authorities="org.agentos.assistant.calculator"', 'android:authorities="org.agentos.assistant.any"'),
            ('android:grantUriPermissions="false"', 'android:grantUriPermissions="true"'),
        ):
            with self.subTest(change=after), tempfile.TemporaryDirectory() as tmpdir:
                tmp = pathlib.Path(tmpdir)
                copy_audited_tree(tmp)
                manifest = tmp / 'system/assistant/AndroidManifest.xml'
                lines = manifest.read_text().splitlines()
                manifest.write_text('\n'.join(line.replace(before, after) if '.CalculatorProvider' in line else line for line in lines))
                with self.assertRaisesRegex(AssertionError, 'Unexpected provider URI scope'):
                    validate_exported_components(tmp)

    def test_rejects_updater_uri_grants_or_authority_changes(self):
        for before, after in (
            ('android:authorities="org.agentos.assistant.updater"', 'android:authorities="org.agentos.assistant.any"'),
            ('android:grantUriPermissions="false"', 'android:grantUriPermissions="true"'),
        ):
            with self.subTest(change=after), tempfile.TemporaryDirectory() as tmpdir:
                tmp = pathlib.Path(tmpdir)
                copy_audited_tree(tmp)
                manifest = tmp / 'system/assistant/AndroidManifest.xml'
                lines = manifest.read_text().splitlines()
                manifest.write_text('\n'.join(line.replace(before, after) if '.UpdaterProvider' in line else line for line in lines))
                with self.assertRaisesRegex(AssertionError, 'Unexpected provider URI scope'):
                    validate_exported_components(tmp)

    def test_rejects_backup_uri_grants_or_authority_changes(self):
        for before, after in (
            ('android:authorities="org.agentos.assistant.backup"', 'android:authorities="org.agentos.assistant.any"'),
            ('android:grantUriPermissions="false"', 'android:grantUriPermissions="true"'),
        ):
            with self.subTest(change=after), tempfile.TemporaryDirectory() as tmpdir:
                tmp = pathlib.Path(tmpdir)
                copy_audited_tree(tmp)
                manifest = tmp / 'system/assistant/AndroidManifest.xml'
                lines = manifest.read_text().splitlines()
                manifest.write_text('\n'.join(line.replace(before, after) if '.BackupProvider' in line else line for line in lines))
                with self.assertRaisesRegex(AssertionError, 'Unexpected provider URI scope'):
                    validate_exported_components(tmp)

    def test_rejects_camera_uri_grants_or_authority_changes(self):
        for before, after in (
            ('android:authorities="org.agentos.assistant.camera"', 'android:authorities="org.agentos.assistant.any"'),
            ('android:grantUriPermissions="false"', 'android:grantUriPermissions="true"'),
        ):
            with self.subTest(change=after), tempfile.TemporaryDirectory() as tmpdir:
                tmp = pathlib.Path(tmpdir)
                copy_audited_tree(tmp)
                manifest = tmp / 'system/assistant/AndroidManifest.xml'
                lines = manifest.read_text().splitlines()
                manifest.write_text('\n'.join(line.replace(before, after) if '.CameraProvider' in line else line for line in lines))
                with self.assertRaisesRegex(AssertionError, 'Unexpected provider URI scope'):
                    validate_exported_components(tmp)

    def test_rejects_changed_provider_uri_scope(self):
        for change in ('authority', 'grant'):
            with self.subTest(change=change), tempfile.TemporaryDirectory() as tmpdir:
                tmp = pathlib.Path(tmpdir)
                copy_audited_tree(tmp)
                manifest = tmp / 'system/assistant/AndroidManifest.xml'
                tree = ET.parse(manifest)
                provider = next(p for p in tree.findall('application/provider')
                                if p.get(f'{ANDROID_NS}name') == '.ClawExportProvider')
                if change == 'authority':
                    provider.set(f'{ANDROID_NS}authorities', 'org.agentos.assistant.claw')
                else:
                    provider.set(f'{ANDROID_NS}grantUriPermissions', 'true')
                tree.write(manifest, encoding='utf-8')
                with self.assertRaisesRegex(AssertionError, 'Unexpected provider URI scope'):
                    validate_exported_components(tmp)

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
