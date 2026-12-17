package org.agentos.surfaces;

import android.content.Context;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Button;

/** Only a complete, unobscured touchscreen gesture may dispatch the approval listener. */
final class InstallApprovalButton extends Button {
    private static final long DELAY_MS = 500;
    private final int unsafeFlags;
    private final Runnable enable = () -> setEnabled(true);
    private long readyAt = Long.MAX_VALUE;
    private long downTime = -1;

    InstallApprovalButton(Context context) {
        super(context);
        // The platform identifies gestures synthesized by accessibility separately from ACTION_CLICK.
        try {
            unsafeFlags = MotionEvent.FLAG_WINDOW_IS_OBSCURED | MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED
                    | MotionEvent.FLAG_CANCELED | MotionEvent.class.getField("FLAG_IS_GENERATED_GESTURE").getInt(null)
                    | MotionEvent.class.getField("FLAG_IS_ACCESSIBILITY_EVENT").getInt(null);
        } catch (ReflectiveOperationException unavailable) {
            throw new IllegalStateException("Approval input protection unavailable", unavailable);
        }
        setEnabled(false);
        setFilterTouchesWhenObscured(true);
        setAccessibilityDataSensitive(ACCESSIBILITY_DATA_SENSITIVE_YES);
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        readyAt = SystemClock.uptimeMillis() + DELAY_MS;
        setEnabled(false);
        postDelayed(enable, DELAY_MS);
    }

    @Override protected void onDetachedFromWindow() {
        removeCallbacks(enable);
        readyAt = Long.MAX_VALUE;
        resetGesture();
        super.onDetachedFromWindow();
    }

    private void resetGesture() {
        downTime = -1;
        setPressed(false);
    }

    @Override public boolean onFilterTouchEventForSecurity(MotionEvent event) {
        if ((event.getFlags() & unsafeFlags) != 0 || !super.onFilterTouchEventForSecurity(event)) {
            resetGesture();
            return false;
        }
        return true;
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        if (!isEnabled() || !isShown() || !event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN)
                || event.getDownTime() < readyAt || event.getPointerCount() != 1
                || event.getX() < 0 || event.getX() >= getWidth() || event.getY() < 0 || event.getY() >= getHeight()
                || !onFilterTouchEventForSecurity(event)) {
            resetGesture();
            return false;
        }
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downTime = event.getDownTime();
                setPressed(true);
                break;
            case MotionEvent.ACTION_UP:
                boolean accepted = downTime == event.getDownTime();
                resetGesture();
                if (accepted) super.performClick();
                break;
            case MotionEvent.ACTION_MOVE:
                break;
            default:
                resetGesture();
        }
        return true;
    }

    @Override public boolean performClick() { return false; }
    @Override public boolean callOnClick() { return false; }
    @Override public boolean performAccessibilityAction(int action, Bundle arguments) {
        return action != AccessibilityNodeInfo.ACTION_CLICK && super.performAccessibilityAction(action, arguments);
    }
}
