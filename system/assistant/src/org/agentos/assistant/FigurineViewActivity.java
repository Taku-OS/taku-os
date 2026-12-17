package org.agentos.assistant;

import android.app.Activity;
import android.os.Bundle;

/** SystemUI starts this private activity from the island's View, so no receiver has to launch a screen. */
public final class FigurineViewActivity extends Activity {
    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        FigurineReadyIsland.view(this, getIntent());
        finish();
    }
}
