package org.taku.musicwidgets;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.os.Bundle;
import android.widget.Toast;

/** Explicit recovery for players that withhold an MV ID in their media session. */
public final class LinkVideo extends Activity {
    @Override
    public void onCreate(Bundle saved) {
        super.onCreate(saved);
        String text = getIntent().getStringExtra(Intent.EXTRA_TEXT);
        final String video = VideoSource.extractSharedYoutubeId(text);
        final String selected = Sessions.Y;
        final VideoSource.Track track = VideoSource.current(Sessions.pick(this, selected));
        if (video == null || track == null || !Intent.ACTION_SEND.equals(getIntent().getAction())) {
            Toast.makeText(this, "Share the official video while its song is active in YouTube Music.", Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        String canonical = "https://music.youtube.com/watch?v=";
        new AlertDialog.Builder(this)
            .setTitle("Link this music video?")
            .setMessage("Confirm this link belongs to " + track.label + ".\n\n" + canonical + video)
            .setNegativeButton("Cancel", (d, w) -> finish())
            .setPositiveButton("Link video", (d, w) -> {
                VideoSource.Track now = VideoSource.current(Sessions.pick(this, selected));
                if (VideoSource.sameTrack(track, now)) {
                    VideoSource.link(this, now, video);
                    Widget.all(this);
                    Toast.makeText(this, "Linked MV for " + now.label + ".", Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(this, "The track changed. Share its video again.", Toast.LENGTH_SHORT).show();
                }
                finish();
            })
            .setOnCancelListener(d -> finish())
            .show();
    }
}
