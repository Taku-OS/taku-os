// SPDX-License-Identifier: Apache-2.0
package org.agentos.recording;

import android.app.*;
import android.content.Intent;
import android.graphics.Rect;
import android.media.*;
import android.os.InputConfig;
import android.os.Binder;
import android.os.Handler;
import android.os.Message;
import android.os.Messenger;
import android.os.SystemClock;
import android.view.WindowManager;
import android.service.notification.StatusBarNotification;
import com.android.systemui.taku.island.RecordingIndicator;
import com.android.systemui.settings.UserTracker;
import com.android.systemui.statusbar.policy.KeyguardStateController;
import com.android.systemui.statusbar.notification.collection.NotifPipeline;
import android.widget.FrameLayout;
import java.util.Set;
import android.telecom.TelecomManager;
import android.telephony.TelephonyManager;
import android.widget.Button;
import android.widget.Toast;
import java.nio.file.Files;
import java.util.List;
import java.util.function.BooleanSupplier;
import static org.agentos.recording.RecordingService.RUN;

/** Run each scenario in its own JVM. Drive the real service, listeners, notification and UI
 * against deterministic stand-ins. Only the host uses these synthetic samples. */
public final class AndroidTest {
    final RecordingService service = new RecordingService();
    final AudioManager audio = service.getSystemService(AudioManager.class);
    final NotificationManager notices = service.getSystemService(NotificationManager.class);
    final TelephonyManager phone = service.getSystemService(TelephonyManager.class);
    final KeyguardManager lock = service.getSystemService(KeyguardManager.class);
    final android.content.ContentResolver settings = service.getContentResolver();

    final WindowManager windows = service.getSystemService(WindowManager.class);
    final KeyguardStateController keyguard = new KeyguardStateController();
    final UserTracker users = new UserTracker();
    final NotifPipeline pipeline = new NotifPipeline();
    final RecordingIndicator indicator = new RecordingIndicator(service,
            new Handler(android.os.Looper.getMainLooper()), keyguard);

    AndroidTest() {
        indicator.bind(pipeline, users);
        notices.setObserver(n -> pipeline.publish(new StatusBarNotification(n)));
    }

    static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    static void await(BooleanSupplier condition) throws Exception {
        long until = System.nanoTime() + 3_500_000_000L;
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > until) throw new AssertionError("timed out at " + RUN.state());
            Thread.sleep(5);
        }
    }

    int begin(boolean cancel) {
        int ticket = RUN.confirm(true, true);
        if (cancel) RUN.end(Run.End.STOP);
        return service.onStartCommand(new Intent().setIdentifier(Integer.toString(ticket)), 0, 1);
    }

    void action(int button) {
        var notification = notices.getPosted().get(1);
        var action = button < 0 ? notification.getDelete() : notification.getButtons().get(button);
        Intent intent = action.getIntent();
        check(intent.getTarget() == RecordingService.Control.class);
        new RecordingService.Control().onReceive(service, intent);
    }

    void recording() throws Exception {
        check(begin(false) == Service.START_NOT_STICKY);
        await(() -> AudioRecord.reads >= 2 || !RUN.busy());
        check(RUN.state() == Run.State.RECORDING);
    }

    void ended(String state) throws Exception {
        await(() -> !RUN.busy());
        check(RUN.state().name().equals(state));
        check(!AudioRecord.started && AudioRecord.releases == AudioRecord.opens);
    }

    void ui(String scenario) throws Exception {
        RecordingActivity activity = new RecordingActivity();
        Clips store = RecordingService.clips(activity);
        boolean deletion = scenario.startsWith("delete");
        if (deletion) store.append(new byte[2], 2, 500);
        try {
            activity.onCreate(null);
            activity.onResume();
            if (deletion) {
                await(() -> Button.all.size() == 2);
                var dir = activity.getNoBackupFilesDir().toPath().resolve("clips").resolve(store.history().get(0).id());
                // Force a real DirectoryNotEmptyException from the flat clip store.
                Files.write(Files.createDirectory(dir.resolve("blocked")).resolve("child"), new byte[]{1});
                if (scenario.equals("delete-io")) {
                    try {
                        store.delete(dir.getFileName().toString());
                        throw new AssertionError("successful delete reported despite remaining file");
                    } catch (java.io.IOException expected) { return; }
                }
                Button.all.get(1).click();
                AlertDialog.current.getYes().click();
                await(() -> Toast.shown);
            } else {
                Button.all.get(0).click();
                check(!RUN.busy() && activity.getRequest() == null && AlertDialog.current != null);
                AlertDialog.current.dismiss();
                check(!RUN.busy());
                Button.all.get(0).click();
                AlertDialog.current.getYes().click();
                check(RUN.busy() && activity.getRequest() != null);
            }
        } finally {
            activity.onPause();
            activity.onDestroy();
        }
    }

    void activityControl(boolean stop) throws Exception {
        if (stop) recording();
        RecordingActivity activity = new RecordingActivity();
        try {
            activity.onCreate(null);
            activity.onResume();
            if (stop) {
                Button.all.stream().filter(b -> activity.getString(R.string.stop).equals(b.getText()))
                        .findFirst().orElseThrow().click();
                ended("OFF");
                return;
            }
            // Lock or lose focus after showing the prompt but before clicking its positive button.
            var keyguard = activity.getSystemService(KeyguardManager.class);
            for (boolean locked : new boolean[]{true, false}) {
                Button.all.get(0).click();
                var yes = AlertDialog.current.getYes();
                keyguard.setKeyguardLocked(locked);
                yes.setFocused(locked);
                yes.click();
                check(!RUN.busy() && activity.getRequest() == null);
                keyguard.setKeyguardLocked(false);
            }
        } finally {
            activity.onPause();
            activity.onDestroy();
        }
    }

    void agent() throws Exception {
        RecordingProvider provider = new RecordingProvider();
        check(provider.onCreate());
        for (int uid : new int[]{0, 1000, 2000, 10234}) {
            Binder.uid = uid;
            var answer = provider.call("status", null, null);
            check(answer.keySet().equals(Set.of("state")) && "off".equals(answer.getString("state")));
        }
        recording();
        lock.setKeyguardLocked(true);
        for (int uid : new int[]{11345, 110234}) {
            Binder.uid = uid;
            for (String op : List.of("status", "stop")) {
                try {
                    provider.call(op, null, null);
                    throw new AssertionError("untrusted or cross-user access");
                } catch (SecurityException expected) { check(RUN.active()); }
            }
        }
        Binder.uid = 2000;
        for (String op : List.of("start", "resume", "list", "get", "open", "delete", "path")) {
            try {
                provider.call(op, null, null);
                throw new AssertionError("unexpected control API");
            } catch (UnsupportedOperationException expected) { check(RUN.active()); }
        }
        try {
            provider.call("stop", "extra", null);
            throw new AssertionError("arguments accepted");
        } catch (IllegalArgumentException expected) { check(RUN.active()); }
        var state = provider.call("status", null, null);
        check(state.keySet().equals(Set.of("state")) && "recording".equals(state.getString("state")));
        check(provider.call("stop", null, null).keySet().equals(Set.of("state")));
        ended("OFF");
        check("off".equals(provider.call("status", null, null).getString("state")));
    }

    void agentConfirmation() {
        RecordingActivity activity = new RecordingActivity();
        activity.setIntent(new Intent().setAction("org.agentos.recording.REQUEST_CONFIRMATION"));
        try {
            activity.onCreate(null);
            activity.onResume();
            check(AlertDialog.current != null && activity.getRequest() == null && !RUN.active());
            AlertDialog.current.dismiss();
            activity.onPause();
            activity.onResume();
            check(AlertDialog.current == null && !RUN.busy());
            activity.onPause();
            activity.onNewIntent(activity.getIntent());
            activity.onResume();
            check(activity.getRequest() == null);
            AlertDialog.current.getYes().click();
            check(activity.getRequest() != null && RUN.state() == Run.State.STARTING);
        } finally {
            activity.onPause();
            activity.onDestroy();
        }
    }

    void mode(int value) {
        audio.setMode(value);
        audio.getListener().changed(value);
    }

    void ring(int value) {
        phone.setCallState(value);
        phone.getListener().onCallStateChanged(value);
        service.emit(TelephonyManager.ACTION_PHONE_STATE_CHANGED);
    }

    void clients() { audio.getCallback().onRecordingConfigChanged(audio.getActiveRecordingConfigurations()); }

    void indicator(String name) throws Exception {
        recording();
        var notice = notices.getPosted().get(1);
        StatusBarNotification row = new StatusBarNotification(notice);
        Messenger old = notice.extras.getParcelable("taku.mic.control", Messenger.class);
        Button button = windows.getView();
        switch (name) {
            case "wrong-user", "wrong-uid", "unsigned", "delegated", "lost-chip" -> {
                if (name.equals("wrong-uid")) row.setUid(11111);
                if (name.equals("unsigned")) service.getPackageManager().setSigned(false);
                if (name.equals("delegated")) row.setOpPkg("other");
                indicator.refresh(name.equals("lost-chip") ? List.of() : List.of(row), name.equals("wrong-user") ? 10 : 0);
                check(windows.getView() == null);
                SystemClock.advance += 4100;
                Handler.tick();
            }
            case "sensor" -> {
                service.getSystemService(android.hardware.SensorPrivacyManager.class).setBlocked(true);
                Handler.tick();
            }
            case "live" -> {
                mode(AudioManager.MODE_IN_COMMUNICATION);
                StatusBarNotification live = new StatusBarNotification(new Notification());
                live.setPackageName("org.agentos.audio");
                live.setOpPkg("org.agentos.audio");
                live.setId(100);
                live.getNotification().setChannelId("audio-reading");
                indicator.refresh(List.of(row, live), 0);
            }
            case "engine" -> {
                mode(AudioManager.MODE_IN_COMMUNICATION);
                audio.setLive(true);
                Handler.tick();
            }
            case "forged-ack" -> {
                Message msg = Message.obtain(null, 2);
                msg.sendingUid = 11111;
                old.send(msg);
                check(RUN.state() == Run.State.RECORDING);
                indicator.refresh(List.of(), 0);
                SystemClock.advance += 4100;
                Message renew = Message.obtain(null, 1);
                renew.sendingUid = 11111;
                old.send(renew);
                Handler.tick();
            }
            case "blocked-read" -> {
                SystemClock.advance += 2100;
                Handler.tick();
                check(RUN.state() == Run.State.MISSING);
                check(windows.getView().getText().equals(service.getString(R.string.chip_gap)));
                windows.getView().click();
                ended("OFF");
                check(RecordingService.clips(service).history().isEmpty());
                await(() -> notices.getPosted().containsKey(2));
                check(service.getString(R.string.no_samples).equals(notices.getPosted().get(2).extras.getString(Notification.EXTRA_TITLE)));
                return;
            }
            case "stale-stop" -> {
                var stop = notice.getButtons().get(1).getIntent();
                action(1);
                ended("OFF");
                AudioRecord.reset();
                recording();
                new RecordingService.Control().onReceive(service, stop);
                button.click();
                old.send(Message.obtain(null, 2));
                check(RUN.state() == Run.State.RECORDING);
                windows.getView().click();
                ended("OFF");
                return;
            }
            default -> throw new AssertionError(name);
        }
        ended("INTERRUPTED");
    }

    void timeline(String name) throws Exception {
        AudioRecord.stream = true;
        recording();
        await(() -> AudioRecord.reads > 6);
        ring(1);
        mode(AudioManager.MODE_RINGTONE);
        ring(2);
        mode(AudioManager.MODE_IN_CALL);
        audio.setExternal(true);
        clients();
        check(RUN.state() == Run.State.RECORDING);
        int before = AudioRecord.reads;
        await(() -> AudioRecord.reads > before + 4);
        if (name.equals("call-priority")) {
            mode(AudioManager.MODE_IN_COMMUNICATION);
            audio.setPhoneSilenced(true);
            clients();
            check(RUN.state() == Run.State.RECORDING);
            mode(AudioManager.MODE_IN_CALL);
            audio.setPhoneSilenced(false);
            clients();
            check(AudioRecord.starts == 1 && RUN.state() == Run.State.RECORDING);
        }
        if (name.equals("weak") || name.equals("call-priority")) {
            check(RUN.state() == Run.State.RECORDING);
            action(1);
            ended("OFF");
            check(RecordingService.clips(service).history().size() == 1);
            return;
        }
        switch (name) {
            case "muted" -> { audio.setMicrophoneMute(true); clients(); }
            case "other-app", "late-release" -> {
                ring(0);
                mode(AudioManager.MODE_IN_COMMUNICATION);
                if (name.equals("other-app")) { audio.setExternal(false); clients(); }

                mode(0);
                if (name.equals("other-app")) { audio.setExternal(true); clients(); }
                for (int interval = 0; interval < 2; interval++) {
                    SystemClock.advance += 700;
                    clients();
                    check(RUN.state() == Run.State.MISSING && AudioRecord.starts == 1);
                }
                clients();
                check(RUN.state() == Run.State.MISSING);
            }
            case "silence-gap" -> AudioRecord.signal = 0;
            case "no-frames" -> { AudioRecord.signal = -1; SystemClock.advance += 2100; Handler.tick(); }
            case "route" -> { AudioRecord.route = 0; clients(); }
            case "order" -> { ring(0); mode(0); }
            default -> { audio.setSilenced(true); clients(); }
        }
        await(() -> RUN.state() == Run.State.MISSING &&
                service.getString(R.string.missing).equals(notices.getPosted().get(1).extras.getString(Notification.EXTRA_TITLE)));
        check(RUN.active() && !RUN.claim(1));
        Binder.uid = 2000;
        check("missing".equals(new RecordingProvider().call("status", null, null).getString("state")));
        if (name.equals("stop-recovery")) {
            SystemClock.advance += 1450;
            windows.getView().click();
            audio.setSilenced(false);
            clients();
            ended("OFF");
            check(AudioRecord.starts == 1);
            var saved = RecordingService.clips(service).history();
            check(saved.size() == 1 && saved.get(0).durationMs() > 0 && saved.get(0).gapAfterMs() >= 1450);
            return;
        }
        int mark = AudioRecord.reads;
        await(() -> AudioRecord.reads > mark + 4);
        AudioRecord.signal = 2;
        if (name.equals("muted")) {
            SystemClock.advance += 1800;
            audio.setMicrophoneMute(false);
        } else if (name.equals("other-app")) mode(AudioManager.MODE_IN_COMMUNICATION);
        else if (name.equals("late-release")) audio.setExternal(false);
        else AudioRecord.route = 11;
        audio.setSilenced(false);
        if (name.equals("order")) mode(AudioManager.MODE_IN_COMMUNICATION);
        clients();
        await(() -> RUN.state() == Run.State.RECORDING);
        audio.setExternal(false);
        ring(0);
        mode(0);
        check(RUN.state() == Run.State.RECORDING && AudioRecord.starts == 1);
        action(1);
        ended("OFF");
        var clips = RecordingService.clips(service).history();
        check(clips.size() == 2 && clips.get(1).gapAfterMs() > 0 && clips.get(0).durationMs() >= 200);
        if (name.equals("muted")) check(clips.get(1).gapAfterMs() >= 1800);
        for (int index = 0; index < 2; index++) {
            byte[] bytes = Files.readAllBytes(service.getNoBackupFilesDir().toPath()
                    .resolve("clips").resolve(clips.get(index).id()).resolve("audio.wav"));
            for (int i = 44; i < bytes.length; i++) check(bytes[i] == 2 - index);
        }
    }

    void decoration(String name) throws Exception {
        boolean accessible = name.equals("decor-accessible") || name.equals("decor-touch");
        int flags = name.equals("decor-flags") ? 0 : InputConfig.SLIPPERY;
        if (!accessible) flags |= InputConfig.NOT_TOUCHABLE;
        int uid = android.os.Process.myUid();
        // Stop occupies [90,40..258,88]. The strip overlaps its upper edge.
        windows.decorate(name.equals("decor-top") ? 52 : 800,
                name.equals("decor-type") ? WindowManager.LayoutParams.TYPE_APPLICATION
                        : WindowManager.LayoutParams.TYPE_NAVIGATION_BAR_PANEL,
                name.equals("decor-foreign") ? uid + 1 : uid, flags,
                List.of(new Rect(0, 0, 20, 20), name.equals("decor-touch")
                        ? new Rect(120, 40, 150, 48) : new Rect(380, 0, 400, 20)));
        switch (name) {
            case "decor-full", "decor-top", "decor-accessible" -> {
                recording();
                check(windows.touchStop());
                ended("OFF");
                check(AudioRecord.starts == 1);
            }
            default -> {
                begin(false);
                ended("START_FAILED");
                check(AudioRecord.opens == 0);
            }
        }
    }

    void overlay(String name) throws Exception {
        AudioRecord.stream = true;
        recording();
        Button original = windows.getView();
        int reads = AudioRecord.reads;
        windows.setCoveringLayer(switch (name) {
            case "screenshot" -> 26;
            case "biometric" -> 19;
            case "power-menu" -> 18;
            default -> 20;
        });
        check(!windows.touchStop());
        if (name.equals("lost-covered")) {
            // A dead SystemUI cannot reattach when the next notification is posted.
            notices.setObserver(null);
            indicator.refresh(List.of(), 0);
            SystemClock.advance += 3000;
            Handler.tick();
            check(RUN.active());
            SystemClock.advance += 1100;
            Handler.tick();
            // Assert at this tick. Waiting for cleanup alone could pass on the
            // unrelated six-second policy timeout even with a broken lease.
            check(!RUN.active());
            ended("INTERRUPTED");
            return;
        }
        // Keep real samples and the independent voice-policy timer running. Cross
        // the old four-second cutoff, including a six-second screenshot preview.
        for (int i = 0; i < (name.equals("screenshot") ? 12 : 9); i++) {
            Thread.sleep(500);
            Handler.tick();
            check(RUN.state() == Run.State.RECORDING);
        }
        check(AudioRecord.reads > reads && AudioRecord.starts == 1 && AudioRecord.releases == 0);
        check(Messenger.lastCode == 5); // mounted, never a visibility assertion
        windows.setCoveringLayer(0);
        check(windows.getView() == original && windows.touchStop());
        ended("OFF");
        check(AudioRecord.starts == 1 && AudioRecord.releases == 1);
    }

    void scenario(String name) throws Exception {
        switch (name) {
            case "late-release", "muted", "other-app", "call-priority", "timeline", "silence-gap", "no-frames", "route", "stop-recovery", "weak", "order" -> {
                timeline(name);
                return;
            }
            case "wrong-user", "wrong-uid", "unsigned", "delegated", "forged-ack", "stale-stop",
                    "lost-chip", "sensor", "live", "engine", "blocked-read" -> {
                indicator(name);
                return;
            }
            case "decor-full", "decor-top", "decor-accessible", "decor-touch", "decor-foreign",
                    "decor-type", "decor-flags" -> {
                decoration(name);
                return;
            }
            case "covered-start" -> windows.setCoveringLayer(19);
            case "covered-wake" -> {
                settings.setWake("listening");
                AudioRecord.wake = true;
                settings.setOnPause(() -> {
                    windows.setCoveringLayer(19);
                    Handler.tick();
                });
                begin(false);
                ended("START_FAILED");
                check(settings.getModes().equals(List.of("pause", "resume")));
                check(AudioRecord.opens == 0);
                return;
            }
            case "mounted-start" -> notices.setObserver(n ->
                    n.extras.getParcelable("taku.mic.control", Messenger.class).send(Message.obtain(null, 5)));
            case "covered", "screenshot", "biometric", "power-menu", "lost-covered" -> {
                overlay(name);
                return;
            }
            case "mount", "bouncer", "occluded", "shade", "clipped", "transparent", "hidden-lock" -> {
                recording();
                FrameLayout host = new FrameLayout(service);
                Button old = windows.getView();
                keyguard.setShowing(true);
                windows.setCoveringLayer(17);
                indicator.keyguardHost(host, true);
                check(windows.getView() == null && host.getChild() != null);
                check(host.getChild().getText().equals(service.getString(R.string.chip_record)));
                old.click();
                check(RUN.active());
                if (name.equals("clipped") || name.equals("transparent")) {
                    if (name.equals("clipped")) host.getChild().setClipped(true);
                    if (name.equals("transparent")) host.setAlpha(0f);
                    SystemClock.advance += 3100;
                    Handler.tick();
                    SystemClock.advance += 1000;
                    Handler.tick();
                    ended("INTERRUPTED");
                    return;
                }
                if (name.equals("hidden-lock")) windows.setCoveringLayer(20);
                // Keep the session past the previous window's lease before testing the tap.
                SystemClock.advance += 3000;
                Handler.tick();
                SystemClock.advance += 1200;
                Handler.tick();
                check(RUN.active());
                Button stop = host.getChild();
                if (name.equals("hidden-lock")) {
                    check(Messenger.lastCode == 5);
                    windows.setCoveringLayer(17);
                } else if (!name.equals("mount")) {
                    if (name.equals("bouncer")) {
                        keyguard.setPrimaryBouncerShowing(true);
                        keyguard.getListener().onPrimaryBouncerShowingChanged();
                    } else if (name.equals("occluded")) {
                        keyguard.setOccluded(true);
                        keyguard.getListener().onKeyguardShowingChanged();
                    } else indicator.keyguardHost(host, false);
                    check(host.getChild() == null && windows.exposed());
                    stop.click();
                    check(RUN.active());
                    stop = windows.getView();
                }
                stop.click();
                ended("OFF");
                check(keyguard.isShowing());
                return;
            }
            case "pipeline-remove", "pipeline-user", "pipeline-replay" -> {
                recording();
                if (name.equals("pipeline-remove")) pipeline.remove();
                if (name.equals("pipeline-user")) {
                    users.setUserId(10);
                    users.getListener().onUserChanged(10, service);
                }
                if (name.equals("pipeline-replay")) {
                    var saved = pipeline.getCurrent();
                    pipeline.remove();
                    check(windows.getView() == null);
                    pipeline.setCurrent(saved);
                    new RecordingIndicator(service, new Handler(android.os.Looper.getMainLooper()), keyguard)
                            .bind(pipeline, users);
                    windows.getView().click();
                    ended("OFF");
                    return;
                }
                check(windows.getView() == null);
                SystemClock.advance += 4200;
                Handler.tick();
                ended("INTERRUPTED");
                return;
            }
            case "wake-opening" -> {
                settings.setWake("listening");
                AudioRecord.wake = true;
                audio.setLive(true);
                // During the starting notice the audio engine still owns the keyword microphone.
                settings.setOnPause(() -> audio.setLive(false));
                recording();
                check(settings.getModes().equals(List.of("pause", "resume")));
                action(1);
                ended("OFF");
                return;
            }
            case "no-indicator" -> notices.setObserver(null);
            case "no-bypass" -> service.setConcurrent(false);
            case "app-stop", "confirm-locked" -> { activityControl(name.equals("app-stop")); return; }
            case "notification-title" -> {
                recording();
                check(service.getString(R.string.recording).equals(
                        notices.getPosted().get(1).extras.getString(Notification.EXTRA_TITLE)));
                action(1);
                ended("OFF");
                return;
            }
            case "revoke" -> {
                recording();
                // Deliver a nonzero block from the in-flight read after the permission is lost.
                service.setPermission(-1);
                AudioRecord.nextBlock = true;
                AudioRecord.stop.countDown();
                await(() -> !RUN.busy());
                ended("INTERRUPTED");
                check(AudioRecord.reads == 2 && RecordingService.clips(service).history().isEmpty());
                return;
            }
            case "agent" -> { agent(); return; }
            case "agent-confirm" -> { agentConfirmation(); return; }
            case "consent", "delete-io", "delete-ui" -> { ui(name); return; }
            case "restart" -> {
                check(begin(false) == Service.START_NOT_STICKY);
                return;
            }
            case "cancel-early" -> {
                check(begin(true) == Service.START_NOT_STICKY);
                check(service.getPromoted() && AudioRecord.opens == 0);
                return;
            }
            case "wake", "wake-stuck", "wake-interrupt", "wake-paused", "wake-stop", "wake-no-input" -> {
                boolean priorPause = name.equals("wake-paused");
                settings.setWake(priorPause ? "paused" : "listening");
                AudioRecord.wake = !priorPause;
                settings.setYield(!name.equals("wake-stuck"));
                if (name.equals("wake-no-input")) AudioRecord.empty = true;
                if (name.equals("wake-stuck") || name.equals("wake-no-input")) {
                    begin(false);
                    await(() -> !RUN.busy());
                    check(RUN.state().name().equals(name.equals("wake-stuck") ? "WAKE_BUSY" : "NO_INPUT"));
                    if (name.equals("wake-stuck")) check(AudioRecord.opens == 0);
                } else {
                    recording();
                    if (!priorPause) check(settings.wakeState().equals("blocked"));
                    if (name.equals("wake-stop")) settings.setWake("stopped");
                    if (name.equals("wake-interrupt")) service.emit(Intent.ACTION_USER_BACKGROUND);
                    else action(1);
                    ended(name.equals("wake-interrupt") ? "INTERRUPTED" : "OFF");
                }
                if (priorPause) check(settings.getModes().isEmpty() && settings.getWake().equals("paused"));
                else if (name.equals("wake-stop")) check(settings.getWake().equals("stopped"));
                else if (!name.equals("wake-stuck")) {
                    check(settings.getModes().equals(List.of("pause", "resume")));
                    check(settings.wakeState().equals("listening"));
                }
                return;
            }
            case "wake-held", "wake-cancel" -> {
                settings.setWake("listening");
                AudioRecord.wake = true;
                if (name.equals("wake-held")) audio.setExternal(true);
                else AudioRecord.atStart = () -> action(1);
                begin(false);
                await(() -> !RUN.busy());
                check(RUN.state().name().equals(name.equals("wake-held") ? "WAKE_BUSY" : "OFF"));
                check(settings.getModes().equals(List.of("pause", "resume")));
                check(settings.wakeState().equals("listening") && !AudioRecord.started);
                return;
            }
            case "delayed" -> {
                audio.setLag(4);
                recording();
                check(AudioRecord.drains > 0);
                action(1);
                ended("OFF");
                return;
            }
            case "stale-callback" -> {
                AudioRecord.beforeRead = () -> {
                    if (AudioRecord.reads == 0) audio.getCallback().onRecordingConfigChanged(
                            List.of(new AudioRecordingConfiguration(98, false)));
                };
                recording();
                action(1);
                ended("OFF");
                return;
            }
            case "silent" -> {
                AudioRecord.zero = true;
                begin(false);
                await(() -> !RUN.busy() || RUN.state() == Run.State.RECORDING);
                check(RUN.state().name().equals("NO_INPUT") && AudioRecord.releases == 1);
                return;
            }
            case "timeout" -> {
                audio.setLag(10000);
                begin(false);
                await(() -> !RUN.busy());
                check(RUN.state().name().equals("NO_INPUT") && AudioRecord.releases == 1);
                check(RecordingService.clips(service).history().isEmpty());
                return;
            }
            case "first-block" -> {
                boolean[] premature = {false};
                AudioRecord.beforeRead = () -> {
                    if (AudioRecord.reads == 0) {
                        var text = notices.getPosted().get(1).extras.getString(Notification.EXTRA_TITLE);
                        premature[0] |= RUN.state() == Run.State.RECORDING || text.equals("" + R.string.recording);
                    }
                };
                recording();
                check(!premature[0]);
                action(1);
                ended("OFF");
                return;
            }
            case "policy" -> settings.setFail(true);
            case "gate" -> audio.setMicrophoneMute(true);
            case "call" -> service.getSystemService(TelecomManager.class).setInCall(true);
            case "lock" -> lock.setKeyguardLocked(true);
            case "hidden" -> notices.setHidden(true);
            case "before-open" -> audio.setExternal(true);
            case "before-start" -> AudioRecord.duringBuild = () -> phone.setCallState(1);
            case "silenced" -> audio.setSilenced(true);
            default -> {
                if (name.startsWith("policy-")) AudioRecord.stream = true;
                recording();
                switch (name) {
                    case "screen", "ring", "voip" -> {
                        lock.setKeyguardLocked(true);
                        if (name.equals("screen")) {
                            service.getSystemService(android.os.PowerManager.class).setInteractive(false);
                            service.emit(Intent.ACTION_SCREEN_OFF);
                        } else if (name.equals("ring")) {
                            ring(1);
                        } else {
                            mode(AudioManager.MODE_IN_COMMUNICATION);
                            audio.setExternal(true);
                            clients();
                        }
                        check(RUN.state() == Run.State.RECORDING);
                        windows.setCoveringLayer(WindowManager.LayoutParams.TYPE_NOTIFICATION_SHADE);
                        check(windows.exposed());
                        check(windows.getView().getText().equals(service.getString(R.string.chip_record)));
                        if (name.equals("screen")) {
                            Handler.tick();
                            check(windows.getParams().getAlpha() < 1);
                            service.getSystemService(android.os.PowerManager.class).setInteractive(true);
                            Handler.tick();
                            check(windows.exposed());
                        }
                        check(windows.touchStop());
                        check(windows.getView().getText().equals(service.getString(R.string.stopping)));
                        ended("OFF");
                        check(lock.isKeyguardLocked());
                        mode(0);
                        ring(0);
                        lock.setKeyguardLocked(false);
                        check(!RUN.busy() && AudioRecord.starts == 1);
                        return;
                    }
                    case "settings" -> {
                        settings.setEnabled(false);
                        settings.getObservers().get("taku_ai_enabled").onChange(false);
                    }
                    case "compete" -> { audio.setDuplicate(true); clients(); }
                    case "invisible" -> {
                        windows.getView().setShown(false);
                        check(!windows.exposed());
                        SystemClock.advance += 3000;
                        Handler.tick();
                        SystemClock.advance += 1300;
                        Handler.tick();
                        check(!RUN.active());
                    }
                    case "false-tap" -> {
                        lock.setKeyguardLocked(true);
                        // The system can classify an intentional tap as false. No secondary veto.
                        windows.getView().click();
                        check(!RUN.active());
                        ended("OFF");
                        return;
                    }
                    case "voip-ring" -> {
                        check(phone.getCallState() == 0 && !service.getSystemService(TelecomManager.class).isInCall());
                        mode(AudioManager.MODE_RINGTONE);
                        audio.setExternal(true);
                        clients();
                        SystemClock.advance += 1400;
                        clients();
                        check(RUN.state() == Run.State.RECORDING && AudioRecord.starts == 1);
                        action(1);
                        ended("OFF");
                        return;
                    }
                    case "interrupt-notice" -> {
                        service.emit(Intent.ACTION_USER_BACKGROUND);
                        ended("INTERRUPTED");
                        await(() -> notices.getPosted().containsKey(2));
                        check(service.getString(R.string.interrupted).equals(
                                notices.getPosted().get(2).extras.getString(Notification.EXTRA_TITLE)));
                        return;
                    }
                    case "second-tick" -> {
                        Handler.tick();
                        check(RUN.active());
                        service.setPermission(-1);
                        Handler.tick();
                        check(!RUN.active());
                    }
                    case "privacy-pulse" -> {
                        var privacy = service.getSystemService(android.hardware.SensorPrivacyManager.class);
                        privacy.toggle(true);
                        privacy.toggle(false);
                        check(!RUN.active());
                    }
                    case "settings-unavailable" -> {
                        settings.setFail(true);
                        settings.getObservers().get("taku_ai_enabled").onChange(false);
                        await(() -> !settings.getFail());
                        check(RUN.active());
                        action(1);
                        ended("OFF");
                        return;
                    }
                    case "proximity" -> {
                        mode(AudioManager.MODE_IN_CALL);
                        service.getDisplay().setState(android.view.Display.STATE_OFF);
                        windows.setCoveringLayer(20);
                        SystemClock.advance += 3000;
                        Handler.tick();
                        SystemClock.advance += 1100;
                        Handler.tick();
                        check(RUN.active() && AudioRecord.starts == 1);
                        windows.setCoveringLayer(0);
                        service.getDisplay().setState(2);
                        Handler.tick();
                        check(windows.touchStop());
                        ended("OFF");
                        return;
                    }
                    case "periodic-off" -> {
                        settings.setEnabled(false);
                        await(() -> !RUN.active());
                    }
                    case "icons" -> {
                        check(windows.getParams().getY() >= 32);
                        action(1);
                        ended("OFF");
                        return;
                    }
                    case "policy-retry", "policy-expired" -> {
                        settings.setFail(true);
                        await(() -> !settings.getFail());
                        Thread.sleep(60);
                        check(RUN.state() == Run.State.RECORDING);
                        if (name.equals("policy-expired")) {
                            Handler.tick();
                            SystemClock.advance += 3100;
                            Handler.tick();
                            check(!RUN.active());
                        } else {
                            Handler.tick();
                            await(() -> settings.getReadsAfterFailure() > 0);
                            check(RUN.state() == Run.State.RECORDING && AudioRecord.starts == 1);
                            action(1);
                            ended("OFF");
                            return;
                        }
                    }
                    case "removed" -> { notices.setHidden(true); Handler.tick(); }
                    case "user" -> service.emit(Intent.ACTION_USER_BACKGROUND);
                    case "stale-active" -> {
                        audio.getCallback().onRecordingConfigChanged(List.of(new AudioRecordingConfiguration(42, true)));
                        check(RUN.state() == Run.State.RECORDING);
                        action(1);
                        ended("OFF");
                        return;
                    }
                    case "pause" -> action(0);
                    case "stop" -> action(1);
                    case "dismiss" -> action(-1);
                    case "release" -> RecordingService.stopCapture(Run.End.STOP);
                    default -> throw new AssertionError(name);
                }
                ended(switch (name) {
                    case "pause" -> "PAUSED";
                    case "stop", "dismiss", "release" -> "OFF";
                    default -> "INTERRUPTED";
                });
                return;
            }
        }
        begin(false);
        await(() -> !RUN.busy() || AudioRecord.reads >= 2);
        check(!RUN.busy() && AudioRecord.reads == 0);
        if (!name.equals("silenced")) check(AudioRecord.starts == 0);
        if (!name.equals("silenced") && !name.equals("before-start")) check(AudioRecord.opens == 0);
        check(AudioRecord.releases == AudioRecord.opens);
    }

    public static void main(String[] args) throws Exception {
        AndroidTest test = new AndroidTest();
        try {
            test.scenario(args[0]);
            System.out.println("PASS android-host " + args[0]);
        } finally {
            RecordingService.stopCapture(Run.End.STOP);
        }
    }
}
