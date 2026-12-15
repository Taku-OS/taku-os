package org.taku.widgets;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

/** Only pass shared text to the confirmation dialog. Slot and playback commands are internal. */
public final class MusicShelfShareActivity extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        Intent share = getIntent();
        if (state == null && Intent.ACTION_SEND.equals(share.getAction()) && "text/plain".equals(share.getType())) {
            CharSequence text = share.getCharSequenceExtra(Intent.EXTRA_TEXT);
            startActivity(new Intent(this, MusicShelfActionsActivity.class).setAction(Intent.ACTION_SEND)
                    .putExtra(Intent.EXTRA_TEXT, text == null ? "" : text.toString()));
        }
        finish();
    }
}
