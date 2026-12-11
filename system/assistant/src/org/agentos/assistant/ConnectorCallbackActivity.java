package org.agentos.assistant;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;

/**
 * Receives taku-account://composio/callback: where the connector gateway sends the browser once
 * the user has finished (or abandoned) signing in to an outside app. It opens the Connector page,
 * which reads the connections again; a failed sign-in is passed on so the page can say so.
 *
 * The link carries no secret and proves nothing: whether the app is connected is only ever read
 * from the gateway.
 */
public final class ConnectorCallbackActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        handle(getIntent());
        finish();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handle(intent);
        finish();
    }

    private void handle(Intent intent) {
        Uri data = intent == null ? null : intent.getData();
        boolean failed = data != null && data.isHierarchical() && "failed".equals(data.getQueryParameter("status"));
        if (!AgentFrontendLauncher.openRoute(this, failed ? "/connectors?status=failed" : "/connectors")) {
            AgentFrontendLauncher.showUnavailable(this, R.string.taku_settings_unavailable);
        }
    }
}
