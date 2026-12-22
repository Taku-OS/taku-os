// SPDX-License-Identifier: Apache-2.0
package org.agentos.shopping;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Insets;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.os.Looper;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import org.agentos.design.TakuButton;
import org.agentos.design.TakuButtonHierarchy;
import org.agentos.design.TakuButtonSize;
import org.agentos.design.TakuColors;
import org.agentos.design.TakuPalette;
import org.agentos.design.TakuRadius;
import org.agentos.design.TakuSpace;
import org.agentos.design.TakuText;
import org.agentos.design.TakuTextStyle;
import org.agentos.design.TakuTheme;

/**
 * A user-requested frozen-frame point picker. All mutating calls run on the main thread.
 * The caller retains the bitmap and must close this window before recycling it.
 * This class never captures, stores or submits an image, starts a camera, or executes try-on.
 */
final class LiveOutfitPicker implements AutoCloseable {
    interface Callback {
        void onPick(int x, int y);
        void onCancel();
    }

    // Match the dark island over both light and dark LIVE video.
    private static final TakuColors COLORS = TakuColors.DARK;
    private static final String DEFAULT_MESSAGE = "Tap the top you want to try on.";
    private final Context context;
    private final WindowManager manager;
    private final Callback callback;
    private final int windowType;
    private Bitmap preview;
    private LinearLayout root;
    private ProgressBar spinner;
    private TextView message;
    private String messageText = DEFAULT_MESSAGE;
    private PickImage image;
    private WindowManager.LayoutParams params;
    private boolean busy, cancelled;
    private volatile boolean closed, attached;
    private volatile int windowId = -1;

    LiveOutfitPicker(Context context, Bitmap preview, Callback callback) {
        requireMain();
        if (context == null || preview == null || preview.isRecycled() || preview.getWidth() <= 0
                || preview.getHeight() <= 0 || callback == null)
            throw new IllegalArgumentException("Missing outfit preview");
        this.context = context;
        this.preview = preview;
        this.callback = callback;
        manager = context.getSystemService(WindowManager.class);
        if (manager == null) throw new IllegalStateException("Window manager unavailable");
        // Only the already-authorized, connected service can own an accessibility overlay.
        // A normal Context uses its existing app-overlay permission (also useful for UI-only fixtures).
        windowType = context instanceof AccessibilityService ? WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
                : WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
    }

    void show() {
        requireMain();
        if (closed) throw new IllegalStateException("Outfit picker is closed");
        if (root != null) return;
        root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        TakuTheme.setAppearance(root, TakuTheme.Appearance.DARK);
        int inset = dp(TakuSpace.STANDARD);
        root.setPadding(inset, inset, inset, inset);
        root.setBackground(shape(COLORS.backgroundsPrimary, TakuRadius.SHEETS));
        root.setClipToOutline(true);
        root.setElevation(dp(6));
        root.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        root.setAccessibilityPaneTitle("Select outfit");
        TextView title = text("Select outfit", TakuText.TITLE_18, COLORS.labelsPrimary);
        title.setGravity(Gravity.CENTER);
        title.setAccessibilityHeading(true);
        root.addView(title, spaced(0));

        image = new PickImage(context,preview);
        image.setEnabled(!busy);
        LinearLayout.LayoutParams picture = new LinearLayout.LayoutParams(-1,0,1);
        picture.topMargin = dp(TakuSpace.REGULAR);
        root.addView(image,picture);

        LinearLayout status = new LinearLayout(context);
        status.setGravity(Gravity.CENTER);
        spinner = new ProgressBar(context,null,android.R.attr.progressBarStyleSmall);
        spinner.setIndeterminateTintList(ColorStateList.valueOf(COLORS.accentsBrand));
        LinearLayout.LayoutParams loading = new LinearLayout.LayoutParams(dp(18),dp(18));
        loading.setMarginEnd(dp(TakuSpace.SMALL));
        status.addView(spinner,loading);
        message = text(messageText, TakuText.BODY_16, COLORS.labelsSecondary);
        message.setGravity(Gravity.CENTER);
        message.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        status.addView(message,new LinearLayout.LayoutParams(-2,-2));
        root.addView(status,spaced(TakuSpace.REGULAR));
        updateStatus();

        TakuButton cancel = new TakuButton(context);
        cancel.setHierarchy(TakuButtonHierarchy.SECONDARY);
        cancel.setSize(TakuButtonSize.COMFORTABLE);
        cancel.setText("Cancel");
        cancel.setContentDescription("Cancel outfit selection");
        cancel.setOnClickListener(v -> requestCancel());
        root.addView(cancel,spaced(TakuSpace.REGULAR));

        params = new WindowManager.LayoutParams(1,1,windowType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.LEFT;
        params.setFitInsetsTypes(0);
        params.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        params.windowAnimations = 0;
        params.setTitle("Taku Outfit Selection");
        configureBounds();
        root.setOnApplyWindowInsetsListener((view,insets) -> { updateBounds(); return insets; });
        root.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob) -> refreshWindowId());
        root.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View view) { attached = true; view.post(() -> refreshWindowId()); }
            @Override public void onViewDetachedFromWindow(View view) {
                attached = false; windowId = -1;
                if (!closed) requestCancel();
            }
        });
        try { manager.addView(root,params); }
        catch (RuntimeException unavailable) { close(); throw unavailable; }
        root.post(() -> refreshWindowId());
    }

    void setBusy(boolean busy) {
        requireMain();
        if (closed) return;
        this.busy = busy;
        if (image != null) { image.setEnabled(!busy); image.resetGesture(); }
        updateStatus();
    }

    private void updateStatus() {
        if (message == null) return;
        spinner.setVisibility(busy ? View.VISIBLE : View.GONE);
        message.setText(busy ? "Checking your selected top…" : messageText);
    }

    /** Plain display text only. Call setBusy(false) as well when a new selection is allowed. */
    void setMessage(String value) {
        requireMain();
        if (closed) return;
        messageText = value == null || value.isBlank() ? DEFAULT_MESSAGE : value;
        updateStatus();
    }

    int accessibilityWindowId() { return windowId; }
    boolean isShowing() { return !closed && attached; }

    private void selected(OutfitPickGeometry.Point point) {
        if (closed || busy || cancelled || point == null) return;
        setBusy(true);
        callback.onPick(point.x(),point.y());
    }

    private void requestCancel() {
        if (closed || cancelled) return;
        cancelled = true;
        try { callback.onCancel(); }
        finally { close(); }
    }

    @Override public void close() {
        requireMain();
        if (closed) return;
        closed = true; windowId = -1;
        try {
            if (root != null) {
                root.animate().cancel(); root.setOnApplyWindowInsetsListener(null);
                if (attached || root.isAttachedToWindow()) {
                    try { manager.removeViewImmediate(root); }
                    catch (IllegalArgumentException alreadyRemoved) { /* A system detach can win the race. */ }
                }
            }
        } finally {
            attached = false;
            if (image != null) image.releasePreview();
            preview = null; image = null; message = null; spinner = null; root = null; params = null;
        }
    }

    private void refreshWindowId() {
        if (closed || root == null || !root.isAttachedToWindow()) return;
        AccessibilityNodeInfo node = root.createAccessibilityNodeInfo();
        if (node != null) try { windowId = node.getWindowId(); } finally { node.recycle(); }
    }

    private void configureBounds() {
        Rect bounds = manager.getCurrentWindowMetrics().getBounds();
        WindowInsets insets = manager.getCurrentWindowMetrics().getWindowInsets();
        Insets bars = insets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
        int bottomInset = Math.max(bars.bottom,insets.getInsets(WindowInsets.Type.ime()).bottom);
        int left = bounds.left + bars.left + dp(8), right = bounds.right - bars.right - dp(8);
        int top = bounds.top + bars.top + dp(8), bottom = bounds.bottom - bottomInset - dp(8);
        int availableWidth = Math.max(1,right-left), availableHeight = Math.max(1,bottom-top);
        params.width = Math.min(dp(396),availableWidth);
        params.height = Math.min(availableHeight,Math.max(dp(320),Math.round(availableHeight*.82f)));
        params.x = left + (availableWidth-params.width)/2; params.y = bottom-params.height;
    }

    private void updateBounds() {
        if (closed || root == null || params == null || !root.isAttachedToWindow()) return;
        int x = params.x, y = params.y, width = params.width, height = params.height;
        configureBounds();
        if (x != params.x || y != params.y || width != params.width || height != params.height)
            manager.updateViewLayout(root,params);
    }

    private int dp(float value) { return Math.round(value*context.getResources().getDisplayMetrics().density); }
    private GradientDrawable shape(int color,float radius) {
        GradientDrawable result = new GradientDrawable(); result.setColor(color); result.setCornerRadius(dp(radius)); return result;
    }
    private TextView text(String value, TakuTextStyle style, int color) {
        TextView result = new TextView(context);
        result.setText(value);
        TakuTheme.text(result, style, color);
        return result;
    }
    private LinearLayout.LayoutParams spaced(float top) {
        LinearLayout.LayoutParams result = new LinearLayout.LayoutParams(-1,-2); result.topMargin = dp(top); return result;
    }
    private static void requireMain() {
        if (Looper.myLooper() != Looper.getMainLooper()) throw new IllegalStateException("Outfit picker requires the main thread");
    }

    private final class PickImage extends View {
        private final Paint bitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final Paint markerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int touchSlop;
        private Bitmap bitmap;
        private OutfitPickGeometry.Point marker;
        private float downX, downY;
        private boolean gesture, moved;

        PickImage(Context context,Bitmap bitmap) {
            super(context); this.bitmap = bitmap;
            touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
            setBackground(shape(COLORS.backgroundsCanvas, TakuRadius.CARDS_AND_MENUS)); setClipToOutline(true);
            setContentDescription("Outfit photo. Tap the top you want to try on.");
            setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        }

        private OutfitPickGeometry.Fit fit() {
            return bitmap == null || bitmap.isRecycled() ? null : OutfitPickGeometry.fit(
                    bitmap.getWidth(),bitmap.getHeight(),getWidth(),getHeight(),dp(2));
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            OutfitPickGeometry.Fit fit = fit();
            if (fit == null) return;
            canvas.drawBitmap(bitmap,null,new RectF((float)fit.left(),(float)fit.top(),(float)fit.right(),(float)fit.bottom()),bitmapPaint);
            if (marker != null) {
                float x = (float)(fit.left()+fit.width()*marker.x()/1000), y = (float)(fit.top()+fit.height()*marker.y()/1000);
                markerPaint.setColor(TakuPalette.BLACK_A80);
                markerPaint.setStyle(Paint.Style.STROKE);
                markerPaint.setStrokeWidth(dp(6));
                canvas.drawCircle(x,y,dp(14),markerPaint);
                markerPaint.setColor(COLORS.accentsBrand);
                markerPaint.setStrokeWidth(dp(3));
                canvas.drawCircle(x,y,dp(14),markerPaint);
                markerPaint.setStyle(Paint.Style.FILL);
                markerPaint.setColor(TakuPalette.BLACK_A80);
                canvas.drawCircle(x,y,dp(5),markerPaint);
                markerPaint.setColor(COLORS.accentsBrand);
                canvas.drawCircle(x,y,dp(3),markerPaint);
            }
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            if (closed || busy || !isEnabled()) { resetGesture(); return false; }
            if (event.getPointerCount() != 1) { resetGesture(); return true; }
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                // Display feedback while pressed. A valid release immediately removes this window
                // for the strong LIVE recheck, so invalidating only on release is too late.
                marker = OutfitPickGeometry.pick(fit(),event.getX(),event.getY());
                gesture = marker != null;
                invalidate();
                moved = false; downX = event.getX(); downY = event.getY(); return gesture;
            }
            if (!gesture) return false;
            if (action == MotionEvent.ACTION_MOVE) {
                if (Math.abs(event.getX()-downX) > touchSlop || Math.abs(event.getY()-downY) > touchSlop) moved = true;
                marker = moved ? null : OutfitPickGeometry.pick(fit(),event.getX(),event.getY());
                invalidate();
                return true;
            }
            if (action == MotionEvent.ACTION_UP) {
                OutfitPickGeometry.Point point = moved ? null : OutfitPickGeometry.pick(fit(),event.getX(),event.getY());
                resetGesture();
                if (point != null) {
                    performHapticFeedback(android.view.HapticFeedbackConstants.CONFIRM);
                    performClick();
                    selected(point);
                }
                return true;
            }
            if (action == MotionEvent.ACTION_CANCEL) { resetGesture(); return true; }
            return true;
        }
        @Override public boolean performClick() { return super.performClick(); }
        void resetGesture() {
            gesture = moved = false;
            if (marker != null) { marker = null; invalidate(); }
        }
        void releasePreview() { resetGesture(); animate().cancel(); bitmap = null; marker = null; invalidate(); }
    }
}
