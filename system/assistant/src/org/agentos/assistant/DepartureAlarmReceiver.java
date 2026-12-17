package org.agentos.assistant;

import android.content.*;
import android.util.Log;

/** Exact alarm receiver stays short; JobScheduler owns the bounded network work. */
public final class DepartureAlarmReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        boolean boot = !"org.agentos.assistant.DEPARTURE".equals(intent.getAction());
        if (boot) CalendarChangeObserverJob.arm(context);
        String reason = boot ? "boot" : "alarm:" + intent.getData();
        Log.i(DepartureCoordinator.TAG, reason + " at=" + System.currentTimeMillis());
        CalendarChangeObserverJob.request(context, reason);
    }
}
