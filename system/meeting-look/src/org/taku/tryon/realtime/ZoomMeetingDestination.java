// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;

/** Official Zoom navigation only. Zoom itself owns its preview and Join behavior/settings. */
public final class ZoomMeetingDestination {
    public static final String EXTRA_URL = "org.taku.tryon.extra.MEETING_URL";
    public static final String EXTRA_TITLE = "org.taku.tryon.extra.MEETING_TITLE";
    private static final String ZOOM = "us.zoom.videomeetings";
    private final ZoomMeetingLink link;
    private ZoomMeetingDestination(ZoomMeetingLink link) { this.link = link; }

    public static ZoomMeetingDestination from(Intent intent) {
        return new ZoomMeetingDestination(new ZoomMeetingLink(
                intent.getStringExtra(EXTRA_URL), intent.getStringExtra(EXTRA_TITLE)));
    }
    public static ZoomMeetingDestination meeting(String url, String title) {
        ZoomMeetingLink link = new ZoomMeetingLink(url, title);
        if (!link.hasMeeting()) throw new IllegalArgumentException("invalid_meeting_link");
        return new ZoomMeetingDestination(link);
    }
    public boolean hasMeeting() { return link.hasMeeting(); }
    public String title() { return link.title.isEmpty() ? "Meeting look" : link.title; }
    String titleHint() { return link.title; }

    public Intent launchIntent(Context context) {
        Intent launch;
        if (link.hasMeeting()) {
            launch = new Intent(Intent.ACTION_VIEW, Uri.parse(link.url)).setPackage(ZOOM)
                    .addCategory(Intent.CATEGORY_BROWSABLE);
        } else {
            launch = context.getPackageManager().getLaunchIntentForPackage(ZOOM);
            if (launch == null) throw new ActivityNotFoundException("Official Zoom is not installed or cannot be opened.");
            launch = new Intent(launch).setPackage(ZOOM);
        }
        android.content.pm.ResolveInfo resolved = context.getPackageManager().resolveActivity(launch, 0);
        if (resolved == null || resolved.activityInfo == null || !ZOOM.equals(resolved.activityInfo.packageName))
            throw new ActivityNotFoundException("Official Zoom cannot be opened.");
        launch.setClassName(ZOOM, resolved.activityInfo.name);
        return launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
    }
}
