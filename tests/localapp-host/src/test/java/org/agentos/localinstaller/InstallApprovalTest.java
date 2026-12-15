package org.agentos.localinstaller;

import static org.junit.Assert.*;

import android.content.pm.*;
import org.agentos.surfaces.SurfaceSpec;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, manifest = Config.NONE)
public class InstallApprovalTest {
    private PackageInfo app(String label, int version) {
        PackageInfo info = new PackageInfo();
        info.packageName = "org.agentos.localapp.menu";
        info.applicationInfo = new ApplicationInfo();
        info.applicationInfo.nonLocalizedLabel = label;
        info.setLongVersionCode(version);
        return info;
    }

    @Test public void reviewShowsTheInstalledAppAndMarksAReplacementFromAnotherOwner() throws Exception {
        var pm = RuntimeEnvironment.getApplication().getPackageManager();
        PackageInfo old = app("Dinner", 4), next = app("New dinner", 5);
        old.firstInstallTime = 1704067200000L;
        next.requestedPermissions = new String[]{"android.permission.INTERNET"};
        var fresh = InstallApproval.card(pm, "review", next, "digest", null, "thread-a", null);
        assertEquals("Install New dinner?", fresh.title());
        assertEquals(next.packageName, fresh.summary());
        assertTrue(fresh.isInstallApproval());
        assertEquals("Install", fresh.actions().get(0).label());
        var update = InstallApproval.card(pm, "review", next, "digest", old, "thread-a", "thread-a");
        assertEquals("Update existing app Dinner", update.title());
        assertEquals("Update", update.actions().get(0).label());
        assertTrue(update.blocks().contains(new SurfaceSpec.Block("field", "Version", "4 → 5")));
        assertTrue(update.blocks().contains(new SurfaceSpec.Block("field", "Originally installed", "2024-01-01T00:00:00Z")));
        assertTrue(update.blocks().contains(new SurfaceSpec.Block("field", "APK SHA-256", "digest")));
        assertTrue(update.blocks().contains(new SurfaceSpec.Block("field", "Permissions", "android.permission.INTERNET")));
        for (String previous : new String[]{"thread-b", null}) {
            var replace = InstallApproval.card(pm, "review", next, "digest", old, "thread-a", previous);
            assertEquals("Replace app created by another session", replace.blocks().get(0).label());
            assertEquals("Replace existing app", replace.actions().get(0).label());
        }
    }

    @Test public void parserModelRejectsPermissionsOnEveryComponentAndUnsupportedDeclarations() {
        String denied = "android.permission.BIND_ACCESSIBILITY_SERVICE";
        PackageInfo info = app("App", 1);
        info.receivers = new ActivityInfo[]{new ActivityInfo()};
        info.activities = new ActivityInfo[]{new ActivityInfo()};
        for (ActivityInfo component : new ActivityInfo[]{info.activities[0], info.receivers[0]}) {
            component.enabled = false;
            component.permission = denied;
            assertThrows(SecurityException.class, () -> ApkPolicy.checkParsedComponents(info));
            component.permission = null;
        }
        info.services = new ServiceInfo[]{new ServiceInfo()};
        info.services[0].permission = denied;
        assertThrows(SecurityException.class, () -> ApkPolicy.checkParsedComponents(info));
        info.services[0].permission = null;
        ProviderInfo provider = new ProviderInfo();
        info.providers = new ProviderInfo[]{provider};
        provider.readPermission = denied;
        assertThrows(SecurityException.class, () -> ApkPolicy.checkParsedComponents(info));
        provider.readPermission = "android.permission.INTERNET";
        provider.writePermission = denied;
        assertThrows(SecurityException.class, () -> ApkPolicy.checkParsedComponents(info));
        provider.writePermission = null;
        ApkPolicy.checkParsedComponents(info);
        info.permissions = new PermissionInfo[]{new PermissionInfo()};
        assertThrows(SecurityException.class, () -> ApkPolicy.checkParsedComponents(info));
        info.permissions = null;
        info.instrumentation = new InstrumentationInfo[]{new InstrumentationInfo()};
        assertThrows(SecurityException.class, () -> ApkPolicy.checkParsedComponents(info));
        info.instrumentation = null;
        info.splitNames = new String[]{"feature"};
        assertThrows(SecurityException.class, () -> ApkPolicy.checkParsedComponents(info));
    }
}
