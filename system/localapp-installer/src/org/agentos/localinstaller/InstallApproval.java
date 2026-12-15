package org.agentos.localinstaller;

import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.agentos.surfaces.SurfaceSpec;

final class InstallApproval {
    private InstallApproval() {}

    static SurfaceSpec card(PackageManager pm, String id, PackageInfo app, String digest,
            PackageInfo previous, String owner, String previousOwner) throws PackageManager.NameNotFoundException {
        boolean update = previous != null;
        boolean differentOwner = update && !owner.equals(previousOwner);
        String label = label(pm, app);
        String title = update ? "Update existing app " + label(pm, previous) : "Install " + label + "?";
        var fields = new ArrayList<SurfaceSpec.Block>();
        if (differentOwner) {
            fields.add(new SurfaceSpec.Block("notice", "Replace app created by another session",
                    "This build will have access to the existing app's data."));
        }
        fields.add(new SurfaceSpec.Block("field", "Application name", label));
        fields.add(new SurfaceSpec.Block("field", "Version",
                update ? version(previous) + " → " + version(app) : version(app)));
        if (update && previous.firstInstallTime > 0) {
            fields.add(new SurfaceSpec.Block("field", "Originally installed", Instant.ofEpochMilli(previous.firstInstallTime).toString()));
        }
        fields.add(new SurfaceSpec.Block("field", "APK SHA-256", digest));
        fields.add(new SurfaceSpec.Block("field", "Permissions", app.requestedPermissions == null || app.requestedPermissions.length == 0
                ? "None" : String.join(", ", app.requestedPermissions)));
        String confirm = differentOwner ? "Replace existing app" : update ? "Update" : "Install";
        return SurfaceSpec.installApproval(id, title, app.packageName, List.of(
                new SurfaceSpec.Action("install", confirm, true), new SurfaceSpec.Action("cancel", "Cancel", false))).withBlocks(fields);
    }

    private static String label(PackageManager pm, PackageInfo info) throws PackageManager.NameNotFoundException {
        ApplicationInfo app = info.applicationInfo;
        CharSequence value = app.nonLocalizedLabel;
        if (value == null && app.labelRes != 0) value = pm.getResourcesForApplication(app).getText(app.labelRes);
        return displayText(value, info.packageName);
    }

    private static String version(PackageInfo app) {
        String code = Long.toString(app.getLongVersionCode());
        String name = displayText(app.versionName, "");
        return name.isEmpty() ? code : name + " (" + code + ")";
    }

    private static String displayText(CharSequence value, String fallback) {
        String text = value == null ? "" : value.toString().replaceAll("[\\p{C}\\p{Z}]+", " ").strip();
        if (text.isEmpty()) text = fallback;
        return text.substring(0, Math.min(120, text.length()));
    }
}
