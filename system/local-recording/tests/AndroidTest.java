// SPDX-License-Identifier: Apache-2.0
package org.agentos.recording;

import android.app.*;
import android.content.Intent;
import android.media.*;
import android.os.Binder;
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
        await(() -> !RUN.busy() || AudioRecord.reads >= 2 && RUN.active());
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

    void scenario(String name) throws Exception {
        switch (name) {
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
                    if (name.equals("wake-interrupt")) service.emit(Intent.ACTION_SCREEN_OFF);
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
                recording();
                switch (name) {
                    case "screen" -> service.emit(Intent.ACTION_SCREEN_OFF);
                    case "settings" -> settings.getObservers().get("taku_ai_enabled").onChange(false);
                    case "voip" -> audio.getListener().changed(3);
                    case "other-app" -> audio.getCallback().onRecordingConfigChanged(
                            List.of(new AudioRecordingConfiguration(99, false)));
                    case "ring" -> phone.getListener().onCallStateChanged(1);
                    case "compete" -> audio.getCallback().onRecordingConfigChanged(List.of(
                            new AudioRecordingConfiguration(42, false), new AudioRecordingConfiguration(42, false)));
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
