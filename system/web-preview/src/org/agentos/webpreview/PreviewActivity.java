package org.agentos.webpreview;

import android.app.Activity;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

public final class PreviewActivity extends Activity {
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private PreviewAccess access;
    private LinearLayout content;
    private ProgressBar progress;
    private Button share;
    private WebPage page;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        String project = getIntent().getStringExtra("project");
        String revision = getIntent().getStringExtra("revision");
        if (!ProjectStore.validProject(project) || !ProjectStore.validRevision(revision)) {
            finish();
            return;
        }
        FrameLayout root = new FrameLayout(this);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            var edges = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout()
                    | WindowInsets.Type.ime());
            v.setPadding(edges.left, edges.top, edges.right, edges.bottom);
            return WindowInsets.CONSUMED;
        });
        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setVisibility(View.INVISIBLE);
        root.addView(content, MATCH_PARENT, MATCH_PARENT);
        progress = new ProgressBar(this);
        root.addView(progress, new FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER));
        setContentView(root);
        access = new PreviewAccess(project, revision, PreviewProvider.store(this), new PreviewAccess.Host() {
            @Override public String receipt(String id, String rev) throws IOException {
                Bundle args = new Bundle();
                args.putString("revision", rev);
                Bundle result = getContentResolver().call(Uri.parse("content://org.agentos.webpreview"),
                        "receipt", id, args);
                if (result == null) throw new IOException("NO_RECEIPT");
                if (!result.getBoolean("ok")) throw new IOException(result.getString("error"));
                return result.getString("json");
            }

            @Override public String shareWeb(String key) {
                Bundle result = getContentResolver().call(Uri.parse("content://org.agentos.assistant.claw"),
                        "shareWeb", key, null);
                return result == null ? null : result.getString("preview");
            }

            @Override public void show(ProjectStore.Snapshot files) {
                if (isFinishing()) return;
                if (page == null) {
                    if (!files.blobs().isEmpty()) {
                        setRecentsScreenshotEnabled(false);
                        addShareBar(project, revision);
                    }
                    page = new WebPage(PreviewActivity.this, project, files, reason -> finish());
                    content.addView(page.view, new LinearLayout.LayoutParams(MATCH_PARENT, 0, 1));
                    page.load();
                } else {
                    page.view.onResume();
                }
                if (share != null) setOpening(false);
                progress.setVisibility(View.GONE);
                content.setVisibility(View.VISIBLE);
            }

            @Override public void deny(String reason) {
                content.setVisibility(View.INVISIBLE);
                notifyUser("ACCOUNT_CHANGED".equals(reason)
                        ? "Open this preview with its original account."
                        : "This version could not be verified. Reopen it from Chat.");
                finish();
            }

            @Override public void reviewed(String result) {
                if ("OK".equals(result)) return;
                setOpening(false);
                notifyUser(switch (result) {
                    case "PERMISSION_REQUIRED" -> "Allow Claw Club to use Taku in App Permissions to share.";
                    case "UNTRUSTED" -> "A trusted, updated Claw Club is required for sharing.";
                    case "BUSY" -> "Another share is in progress. Try again when it finishes.";
                    default -> "Could not open sharing. Please try again.";
                });
            }
        }, worker, this::runOnUiThread);
    }

    private void notifyUser(String text) {
        Toast.makeText(this, text, Toast.LENGTH_LONG).show();
    }

    private void setOpening(boolean opening) {
        share.setEnabled(!opening);
        share.setText(opening ? "Opening…" : "Share");
    }

    // A sibling above the WebView, never an overlay or a page-controlled link.
    private void addShareBar(String project, String revision) {
        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(Color.rgb(23, 32, 48));
        int unit = Math.round(8 * getResources().getDisplayMetrics().density);
        bar.setPaddingRelative(2 * unit, 0, unit, 0);
        TextView label = new TextView(this);
        label.setText(project + "  ·  " + revision.substring(0, 8));
        label.setSingleLine(true);
        label.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        label.setTextColor(Color.WHITE);
        bar.addView(label, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
        share = new Button(this, null, android.R.attr.borderlessButtonStyle) {
            @Override public boolean onFilterTouchEventForSecurity(MotionEvent event) {
                return super.onFilterTouchEventForSecurity(event)
                        && (event.getFlags() & MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED) == 0;
            }
        };
        share.setMinHeight(6 * unit);
        share.setTextColor(Color.rgb(153, 225, 255));
        share.setAllCaps(false);
        share.setFilterTouchesWhenObscured(true);
        share.setOnClickListener(view -> {
            if (hasWindowFocus() && !isFinishing() && access.share()) setOpening(true);
        });
        bar.addView(share, WRAP_CONTENT, WRAP_CONTENT);
        content.addView(bar, MATCH_PARENT, WRAP_CONTENT);
    }

    @Override protected void onPause() {
        if (access != null) {
            access.pause();
            content.setVisibility(View.INVISIBLE);
            progress.setVisibility(View.VISIBLE);
        }
        if (page != null) page.view.onPause();
        super.onPause();
    }

    @Override protected void onResume() {
        super.onResume();
        if (access != null) access.resume();
    }

    @Override protected void onDestroy() {
        if (access != null) access.pause();
        worker.shutdownNow();
        if (page != null) page.destroy();
        super.onDestroy();
    }
}
