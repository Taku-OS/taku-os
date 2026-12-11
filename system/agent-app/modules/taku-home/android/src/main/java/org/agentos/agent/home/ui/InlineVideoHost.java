package org.agentos.agent.home.ui;

import android.appwidget.AppWidgetHostView;
import android.content.Context;
import android.content.pm.PackageManager;
import android.content.res.Resources;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewTreeObserver;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.TextView;
import java.lang.ref.WeakReference;

/** Mounts an official embed over the video pane while keeping the hosted widget's grid and transport. */
public final class InlineVideoHost implements View.OnAttachStateChangeListener, ViewTreeObserver.OnPreDrawListener {
    public static final String TRANSPORT = "org.agentos.agent.home.INLINE_VIDEO_TRANSPORT";
    private static final String MUSIC = "org.taku.musicwidgets";
    private static final float MIN_MEDIA_DP = 200f;
    private static final double MIN_VISIBLE_RATIO = 0.95d;

    private static WeakReference<InlineVideoHost> current = new WeakReference<>(null);

    private static final class TransportButton extends ImageButton {
        final InlineVideoHost host;

        TransportButton(Context context, InlineVideoHost host) {
            super(context);
            this.host = host;
            setTag(TRANSPORT);
        }
    }

    /** Absorbs WebView's disallow-intercept calls so horizontal pager swipes stay responsive. */
    private static final class PlayerContainer extends FrameLayout {
        PlayerContainer(Context context) {
            super(context);
        }

        @Override
        public void requestDisallowInterceptTouchEvent(boolean disallowIntercept) {
        }
    }

    private final FrameLayout frame;
    private final AppWidgetHostView widget;
    private final TransportButton control;
    private final TextView notice;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable poll = this::poll;
    private final Rect media = new Rect();
    private final Rect toggle = new Rect();
    private final Rect visible = new Rect();
    private final Rect lastMedia = new Rect();
    private final Rect lastToggle = new Rect();

    private ViewTreeObserver observer;
    private View inflatedRoot;
    private int specId;
    private int mediaId;
    private int toggleId;
    private int pauseId;
    private String descriptor = "";
    private String failure = "";
    private boolean onscreen;
    private boolean requestedPause;
    private boolean playing;
    private PlayerContainer playerContainer;
    private InlineVideoPlayer player;

    public static void attach(FrameLayout frame, AppWidgetHostView widget) {
        if (frame == null || widget == null || widget.getAppWidgetInfo() == null
                || !MUSIC.equals(widget.getAppWidgetInfo().provider.getPackageName())) {
            return;
        }
        if (findHost(frame) != null) return;
        new InlineVideoHost(frame, widget);
    }

    public static void stop(FrameLayout frame) {
        if (frame == null) return;
        InlineVideoHost host = findHost(frame);
        if (host != null) host.stopPlayback();
    }

    public static View transport(AppWidgetHostView widget) {
        if (widget == null || !(widget.getParent() instanceof FrameLayout)) return null;
        InlineVideoHost host = findHost((FrameLayout) widget.getParent());
        if (host == null) return null;
        host.sync();
        return host.onscreen && host.control.isShown() ? host.control : null;
    }

    static boolean meetsMinimumSize(int widthPx, int heightPx, float density) {
        return density > 0f && widthPx >= MIN_MEDIA_DP * density && heightPx >= MIN_MEDIA_DP * density;
    }

    static boolean meetsVisibleArea(int visibleWidthPx, int visibleHeightPx, int mediaWidthPx, int mediaHeightPx) {
        if (mediaWidthPx <= 0 || mediaHeightPx <= 0 || visibleWidthPx <= 0 || visibleHeightPx <= 0) {
            return false;
        }
        return (long) visibleWidthPx * visibleHeightPx >= MIN_VISIBLE_RATIO * mediaWidthPx * mediaHeightPx;
    }

    private static InlineVideoHost findHost(FrameLayout frame) {
        for (int i = 0; i < frame.getChildCount(); i++) {
            View child = frame.getChildAt(i);
            if (child instanceof TransportButton) return ((TransportButton) child).host;
        }
        return null;
    }

    private InlineVideoHost(FrameLayout parent, AppWidgetHostView hosted) {
        frame = parent;
        widget = hosted;
        control = new TransportButton(frame.getContext(), this);
        control.setBackgroundColor(0xff1b1b1b);
        control.setColorFilter(0xffffffff);
        icon(false);
        control.setVisibility(View.GONE);
        frame.addView(control, new FrameLayout.LayoutParams(1, 1));
        control.setOnClickListener(v -> togglePlayback());

        notice = new TextView(frame.getContext());
        notice.setTextSize(12);
        notice.setTextColor(0xffffffff);
        notice.setBackgroundColor(0xdb171719);
        int inset = Math.round(6 * frame.getResources().getDisplayMetrics().density);
        notice.setPadding(inset, inset / 2, inset, inset / 2);
        notice.setVisibility(View.GONE);
        frame.addView(notice, new FrameLayout.LayoutParams(-2, -2));

        resolveIds();
        frame.addOnAttachStateChangeListener(this);
        if (frame.isAttachedToWindow()) onViewAttachedToWindow(frame);
    }

    @Override
    public void onViewAttachedToWindow(View v) {
        attachObserver();
    }

    @Override
    public void onViewDetachedFromWindow(View v) {
        detachObserver();
        stopPlayback();
    }

    private void attachObserver() {
        ViewTreeObserver vto = frame.getViewTreeObserver();
        if (vto == observer) return;
        detachObserver();
        if (vto != null && vto.isAlive()) {
            vto.addOnPreDrawListener(this);
            observer = vto;
        }
    }

    private void detachObserver() {
        if (observer != null && observer.isAlive()) {
            observer.removeOnPreDrawListener(this);
        }
        observer = null;
        ViewTreeObserver currentObserver = frame.getViewTreeObserver();
        if (currentObserver != null && currentObserver.isAlive()) {
            currentObserver.removeOnPreDrawListener(this);
        }
    }

    private void resolveIds() {
        if (widget.getChildCount() == 0) {
            inflatedRoot = null;
            specId = mediaId = toggleId = pauseId = 0;
            return;
        }
        View root = widget.getChildAt(0);
        if (root == inflatedRoot && specId != 0) return;
        inflatedRoot = root;
        Resources primary = null;
        try {
            primary = frame.getContext().getPackageManager().getResourcesForApplication(MUSIC);
        } catch (PackageManager.NameNotFoundException ignored) {
        }
        Resources fallback = root.getResources();
        specId = resolveId(primary, fallback, "inline_spec");
        mediaId = resolveId(primary, fallback, "media");
        toggleId = resolveId(primary, fallback, "toggle");
        pauseId = resolveId(primary, fallback, "inline_pause");
    }

    private static int resolveId(Resources primary, Resources fallback, String name) {
        int id = primary == null ? 0 : primary.getIdentifier(name, "id", MUSIC);
        if (id == 0 && fallback != null && fallback != primary) {
            id = fallback.getIdentifier(name, "id", MUSIC);
        }
        return id;
    }

    private void icon(boolean active) {
        control.setImageResource(active ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play);
        control.setContentDescription(active ? "Pause inline video" : "Play inline video");
    }

    private void position(View view, Rect where, Rect previous) {
        if (previous.equals(where)) return;
        previous.set(where);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(where.width(), where.height(), Gravity.TOP | Gravity.LEFT);
        lp.leftMargin = where.left;
        lp.topMargin = where.top;
        view.setLayoutParams(lp);
    }

    private void bounds(View child, Rect out) {
        child.getDrawingRect(out);
        frame.offsetDescendantRectToMyCoords(child, out);
    }

    @Override
    public boolean onPreDraw() {
        sync();
        return true;
    }

    private void sync() {
        resolveIds();
        View rawSpec = specId != 0 ? widget.findViewById(specId) : null;
        TextView spec = rawSpec instanceof TextView ? (TextView) rawSpec : null;
        String value = spec == null || spec.getText() == null ? "" : spec.getText().toString();
        if (!value.equals(descriptor)) {
            stopPlayback();
            descriptor = value;
            failure = "";
        }
        View panel = mediaId != 0 ? widget.findViewById(mediaId) : null;
        View button = toggleId != 0 ? widget.findViewById(toggleId) : null;
        boolean validDescriptor = InlineVideoPlayer.valid(value);
        boolean usable = panel != null && button != null && validDescriptor;
        if (usable) {
            bounds(panel, media);
            bounds(button, toggle);
            float density = frame.getResources().getDisplayMetrics().density;
            usable = meetsMinimumSize(media.width(), media.height(), density);
        }
        String message = failure;
        if (spec != null && panel != null && message.isEmpty() && !usable) {
            message = validDescriptor
                ? "Enlarge widget to play video"
                : "No MV available yet. Ask Taku to link a video.";
        }
        boolean showNotice = spec != null && panel != null && !message.isEmpty() && player == null;
        int noticeVisibility = showNotice ? View.VISIBLE : View.GONE;
        if (notice.getVisibility() != noticeVisibility) notice.setVisibility(noticeVisibility);
        if (showNotice) {
            bounds(panel, media);
            if (media.width() > 0 && notice.getMaxWidth() != media.width()) notice.setMaxWidth(media.width());
            if (!message.contentEquals(notice.getText())) notice.setText(message);
            if (notice.getTranslationX() != media.left) notice.setTranslationX(media.left);
            if (notice.getTranslationY() != media.top) notice.setTranslationY(media.top);
        }
        onscreen = usable
            && frame.isAttachedToWindow()
            && frame.isShown()
            && frame.getWindowVisibility() == View.VISIBLE
            && frame.hasWindowFocus()
            && panel.getGlobalVisibleRect(visible)
            && meetsVisibleArea(visible.width(), visible.height(), media.width(), media.height());
        if (!onscreen && player != null) stopPlayback();
        int visibility = usable && onscreen ? View.VISIBLE : View.GONE;
        if (control.getVisibility() != visibility) control.setVisibility(visibility);
        if (usable && onscreen) {
            position(control, toggle, lastToggle);
            if (playerContainer != null) position(playerContainer, media, lastMedia);
        }
    }

    private void togglePlayback() {
        sync();
        if (!onscreen) return;
        if (player == null) {
            InlineVideoHost previous = current.get();
            if (previous != null && previous != this) previous.stopPlayback();
            current = new WeakReference<>(this);
            failure = "";
            requestedPause = false;
            playerContainer = new PlayerContainer(frame.getContext());
            player = new InlineVideoPlayer(frame.getContext(), descriptor, this::onRendererGone);
            playerContainer.addView(player, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
            frame.addView(playerContainer, frame.indexOfChild(control), new FrameLayout.LayoutParams(1, 1));
            lastMedia.setEmpty();
            position(playerContainer, media, lastMedia);
            player.start();
            handler.postDelayed(poll, 400);
        } else {
            player.command(playing ? "pause" : "play");
        }
    }

    private void poll() {
        InlineVideoPlayer active = player;
        if (active == null) return;
        if (!frame.isAttachedToWindow() || !frame.hasWindowFocus() || !frame.isShown()) {
            stopPlayback();
            return;
        }
        active.evaluateJavascript("window.takuState", state -> {
            if (player != active) return;
            boolean next = "\"playing\"".equals(state);
            if (next && !requestedPause) {
                requestedPause = true;
                View pause = pauseId != 0 ? widget.findViewById(pauseId) : null;
                if (pause != null) pause.performClick();
            }
            if (playing != next) {
                playing = next;
                icon(next);
            }
            if ("\"error\"".equals(state)) {
                failure = "Cannot play inline · Tap artwork to open app";
                stopPlayback();
            } else {
                handler.postDelayed(poll, 500);
            }
        });
    }

    private void onRendererGone(InlineVideoPlayer failedPlayer) {
        if (player != failedPlayer) return;
        failure = "Video player stopped · Tap play to retry";
        stopPlayback();
    }

    private void stopPlayback() {
        handler.removeCallbacks(poll);
        if (player != null) {
            InlineVideoPlayer oldPlayer = player;
            PlayerContainer oldContainer = playerContainer;
            player = null;
            playerContainer = null;
            oldContainer.removeView(oldPlayer);
            frame.removeView(oldContainer);
            oldPlayer.destroy();
            lastMedia.setEmpty();
        }
        if (current.get() == this) current.clear();
        if (playing) {
            playing = false;
            icon(false);
        }
    }
}
