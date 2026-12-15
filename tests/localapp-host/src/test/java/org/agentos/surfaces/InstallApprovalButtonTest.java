package org.agentos.surfaces;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.app.Activity;
import android.os.Looper;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, manifest = Config.NONE)
public class InstallApprovalButtonTest {
    private void touch(InstallApprovalButton button, int action, long down, int flags) {
        var pointer = new MotionEvent.PointerProperties();
        pointer.toolType = MotionEvent.TOOL_TYPE_FINGER;
        var point = new MotionEvent.PointerCoords();
        point.x = point.y = 10;
        MotionEvent event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, 1,
                new MotionEvent.PointerProperties[]{pointer}, new MotionEvent.PointerCoords[]{point},
                0, 0, 1, 1, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, flags);
        try { button.dispatchTouchEvent(event); } finally { event.recycle(); }
    }

    @Test public void onlyAnUnobscuredGestureStartingAfterTheDelayConfirms() throws Exception {
        Activity host = Robolectric.buildActivity(Activity.class).setup().get();
        var button = new InstallApprovalButton(host);
        var calls = new AtomicInteger();
        button.setOnClickListener(v -> calls.incrementAndGet());
        host.setContentView(button);
        button.layout(0, 0, 100, 100);
        long early = SystemClock.uptimeMillis();
        touch(button, MotionEvent.ACTION_DOWN, early, 0);
        touch(button, MotionEvent.ACTION_UP, early, 0);
        assertEquals(0, calls.get());
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(501));
        touch(button, MotionEvent.ACTION_UP, early, 0);
        assertFalse(button.performClick());
        assertFalse(button.callOnClick());
        assertFalse(button.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null));
        for (int flag : new int[]{MotionEvent.FLAG_WINDOW_IS_OBSCURED, MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED,
                MotionEvent.class.getField("FLAG_IS_GENERATED_GESTURE").getInt(null)}) {
            long down = SystemClock.uptimeMillis();
            touch(button, MotionEvent.ACTION_DOWN, down, flag);
            touch(button, MotionEvent.ACTION_UP, down, 0);
            touch(button, MotionEvent.ACTION_DOWN, down, 0);
            touch(button, MotionEvent.ACTION_MOVE, down, flag);
            touch(button, MotionEvent.ACTION_UP, down, 0);
            touch(button, MotionEvent.ACTION_DOWN, down, 0);
            touch(button, MotionEvent.ACTION_UP, down, flag);
        }
        assertEquals(0, calls.get());
        long down = SystemClock.uptimeMillis();
        touch(button, MotionEvent.ACTION_DOWN, down, 0);
        touch(button, MotionEvent.ACTION_UP, down, 0);
        touch(button, MotionEvent.ACTION_UP, down, 0);
        assertEquals(1, calls.get());
    }
}
