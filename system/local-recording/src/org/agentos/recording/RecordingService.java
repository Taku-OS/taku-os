// SPDX-License-Identifier: Apache-2.0
package org.agentos.recording;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.database.ContentObserver;
import android.media.*;
import android.hardware.display.DisplayManager;
import android.view.Display;
import android.os.*;
import android.provider.Settings;
import android.telecom.TelecomManager;
import android.telephony.TelephonyManager;
import android.telephony.TelephonyCallback;
import java.util.List;
import java.util.Arrays;

public final class RecordingService extends Service {
    static final Run RUN = new Run();
    static final String[] PERMISSIONS = {Manifest.permission.RECORD_AUDIO,
            Manifest.permission.READ_PHONE_STATE, Manifest.permission.POST_NOTIFICATIONS};
    private static final String CHANNEL = "local_mic";
    private static final int NOTICE = 1, INTERRUPTION = 2;
    // Per-session Messenger protocol shared with SystemUI's RecordingIndicator.
    private static final int VISIBLE = 1, STOP = 2, INTERRUPT = 3, PANEL_OFF = 4, MOUNTED = 5, UNCONFIRMED = 6;
    private final VoicePolicy policy = new VoicePolicy(this);
    private final Handler main = new Handler(Looper.getMainLooper());
    private NotificationManager notices;
    private AudioManager audio;
    private volatile int session;
    private volatile boolean watching;
    private boolean listeningForCalls;
    private volatile CaptureLoop loop;
    private volatile long indicatorUntil;
    private volatile String sessionKey;
    private Messenger indicator;
    private int route;
    private static final String BYPASS = "android.permission.BYPASS_CONCURRENT_RECORD_AUDIO_RESTRICTION";
    private boolean wakeRestoreFailed;
    private boolean noSamples;
    private volatile long policyUntil;
    private volatile Thread policyWorker;
    private volatile AudioRecord mic;
    private static Clips store;
    private static volatile RecordingService owner;

    static void agentStop() {
        // Revoke synchronously. A delayed Binder request must not stop a new recording.
        RecordingService current = owner;
        RUN.end(Run.End.STOP);
        if (current != null) current.main.post(() -> {
            if (owner == current && RUN.state() == Run.State.STOPPING) stopCapture(Run.End.STOP);
        });
    }

    static void stopCapture(Run.End reason) {
        RUN.end(reason);
        RecordingService current = owner;
        if (current == null) return;
        AudioRecord recorder = current.mic;
        if (recorder != null) {
            // Unblock a pending native read. Release stays on the capture thread.
            try { recorder.stop(); } catch (RuntimeException ignored) { }
        }
    }

    static synchronized Clips clips(Context context) {
        if (store == null) store = new Clips(context.getNoBackupFilesDir().toPath().resolve("clips"), Clips.LIMIT);
        return store;
    }

    static boolean unlocked(Context c) {
        return c.getSystemService(PowerManager.class).isInteractive()
                && !c.getSystemService(KeyguardManager.class).isKeyguardLocked()
                && !c.getSystemService(KeyguardManager.class).isDeviceLocked();
    }

    static boolean granted(Context c) {
        for (String permission : PERMISSIONS) {
            if (c.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) return false;
        }
        return true;
    }

    /** Notification actions can only reduce access. Never expose a start or resume token. */
    public static final class Control extends BroadcastReceiver {
        @Override public void onReceive(Context context, Intent intent) {
            RecordingService current = owner;
            if (current == null || !current.sessionKey.equals(intent.getIdentifier())) return;
            if ("pause".equals(intent.getAction())) stopCapture(Run.End.PAUSE);
            if ("stop".equals(intent.getAction())) stopCapture(Run.End.STOP);
        }
    }

    private PendingIntent control(String action) {
        return PendingIntent.getBroadcast(this, 0, new Intent(this, Control.class).setAction(action).setIdentifier(sessionKey),
                PendingIntent.FLAG_IMMUTABLE);
    }

    private Notification notification(int title) {
        Notification notice = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.microphone)
                .setContentTitle(getString(title))
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOngoing(true).setOnlyAlertOnce(true)
                .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                .setContentIntent(PendingIntent.getActivity(this, 0, new Intent(this, RecordingActivity.class),
                        PendingIntent.FLAG_IMMUTABLE))
                .setDeleteIntent(control("stop"))
                .addAction(new Notification.Action.Builder(null, getString(R.string.pause), control("pause")).build())
                .addAction(new Notification.Action.Builder(null, getString(R.string.stop), control("stop")).build())
                .build();
        notice.extras.putParcelable("taku.mic.control", indicator);
        notice.extras.putString("taku.mic.label", getString(title == R.string.starting ? R.string.chip_start
                : title == R.string.recording ? R.string.chip_record : R.string.chip_gap));
        notice.extras.putString("taku.mic.stopping", getString(R.string.stopping));
        notice.extras.putBoolean("taku.mic.starting", title == R.string.starting);
        return notice;
    }

    private boolean panelOff() {
        Display panel = getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
        return panel != null && panel.getState() == Display.STATE_OFF;
    }

    // Per-session channel. A notification listener cannot renew the SystemUI lease or
    // use a stale button to stop a later recording. No action starts or resumes capture.
    private Messenger indicatorChannel(String id) {
        return new Messenger(new Handler(Looper.getMainLooper(), message -> {
            if (owner != this || !id.equals(sessionKey) || !RUN.active()) return true;
            int uid = message.sendingUid;
            PackageManager pm = getPackageManager();
            String[] packages = pm.getPackagesForUid(uid);
            if (packages == null || !Arrays.asList(packages).contains("com.android.systemui")
                    || pm.checkSignatures(android.os.Process.SYSTEM_UID, uid) != PackageManager.SIGNATURE_MATCH) return true;
            Run.State state = RUN.state();
            boolean ongoing = state == Run.State.RECORDING || state == Run.State.MISSING;
            // Only a visible button may authorize startup. Once capturing, a mounted
            // control can outlive an overlapping system dialog. SystemUI must stay alive.
            boolean renew = switch (message.what) {
                case VISIBLE -> state == Run.State.STARTING;
                case PANEL_OFF -> ongoing && panelOff();
                case MOUNTED -> ongoing;
                default -> false;
            };
            if (renew) indicatorUntil = SystemClock.elapsedRealtime() + 4000;
            if (message.what == UNCONFIRMED && state == Run.State.STARTING) indicatorUntil = 0;
            if (message.what == STOP) stopCapture(Run.End.STOP);
            if (message.what == INTERRUPT) stopCapture(Run.End.GAP);
            return true;
        }));
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        int ticket = 0;
        try {
            if (intent != null) ticket = Integer.parseInt(intent.getIdentifier());
        } catch (NumberFormatException ignored) { }
        if (watching) return START_NOT_STICKY;
        boolean approved = RUN.claim(ticket);
        try {
            wakeRestoreFailed = noSamples = false;
            sessionKey = java.util.UUID.randomUUID().toString();
            indicatorUntil = policyUntil = 0;
            indicator = indicatorChannel(sessionKey);
            notices = getSystemService(NotificationManager.class);
            notices.cancel(INTERRUPTION);
            audio = getSystemService(AudioManager.class);
            NotificationChannel channel = new NotificationChannel(CHANNEL,
                    getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW);
            channel.setSound(null, null);
            notices.createNotificationChannel(channel);
            if (approved) owner = this;
            startForeground(NOTICE, notification(R.string.starting), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            // Even an already cancelled startForegroundService request owes Android promotion.
            if (!approved) {
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelf(startId);
                return START_NOT_STICKY;
            }
            watch();
            new Thread(this::capture, "local-recording").start();
        } catch (RuntimeException unavailable) {
            if (approved) { RUN.end(Run.End.GAP); done(); }
            else stopSelf(startId);
        }
        return START_NOT_STICKY;
    }

    private void interrupt() {
        if (watching) stopCapture(Run.End.GAP);
    }

    private final class Calls extends TelephonyCallback implements TelephonyCallback.CallStateListener {
        @Override public void onCallStateChanged(int state) {
            recheck();
        }
    }

    private final Calls calls = new Calls();
    private final BroadcastReceiver interruption = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (Intent.ACTION_USER_BACKGROUND.equals(intent.getAction())) interrupt();
            else recheck();
        }
    };
    private final ContentObserver policyChange = new ContentObserver(main) {
        @Override public void onChange(boolean self) {
            // Re-read on the policy thread. A change event alone does not mean disabled.
            Thread worker = policyWorker;
            if (worker != null) worker.interrupt();
        }
    };
    private final AudioManager.OnModeChangedListener modeChange = mode -> recheck();
    private final AudioManager.AudioRecordingCallback inputs = new AudioManager.AudioRecordingCallback() {
        @Override public void onRecordingConfigChanged(List<AudioRecordingConfiguration> configs) {
            recheck(); // the callback can describe a client that has already gone away
        }
    };

    private void recheck() {
        CaptureLoop current = loop;
        if (current == null || !RUN.active()) return;
        try {
            if (!controlReady()) { interrupt(); return; }
            switch (checkInput()) {
                case STOP -> interrupt();
                case MISSING -> current.invalidate();
                case READY -> current.watchdog();
            }
        } catch (RuntimeException unavailable) { interrupt(); }
    }

    private final Runnable heartbeat = new Runnable() {
        @Override public void run() {
            if (!watching || !RUN.active()) return;
            recheck();
            main.postDelayed(this, 250);
        }
    };

    private void watch() {
        watching = true;
        IntentFilter events = new IntentFilter(Intent.ACTION_SCREEN_OFF);
        events.addAction(Intent.ACTION_USER_BACKGROUND);
        events.addAction(TelephonyManager.ACTION_PHONE_STATE_CHANGED);
        registerReceiver(interruption, events, RECEIVER_NOT_EXPORTED);
        for (String key : List.of("taku_ai_enabled", "taku_ai_audio_enabled")) {
            getContentResolver().registerContentObserver(Settings.Global.getUriFor(key), false, policyChange);
        }
        if (getPackageManager().hasSystemFeature(PackageManager.FEATURE_TELEPHONY_CALLING)) {
            getSystemService(TelephonyManager.class).registerTelephonyCallback(getMainExecutor(), calls);
            listeningForCalls = true;
        }
        audio.addOnModeChangedListener(getMainExecutor(), modeChange);
        audio.registerAudioRecordingCallback(inputs, main);
        main.postDelayed(heartbeat, 250);
    }

    private void renewPolicy() {
        boolean initial = true;
        while (watching && RUN.active() && Thread.currentThread() == policyWorker) {
            long before = SystemClock.elapsedRealtime();
            VoicePolicy.Access access = policy.access();
            if (Thread.currentThread() != policyWorker || !RUN.active()) return;
            long now = SystemClock.elapsedRealtime();
            if (access == VoicePolicy.Access.DISABLED || (initial && access != VoicePolicy.Access.ENABLED)
                    || (!initial && now >= policyUntil) || now >= before + 6000) {
                Thread current = Thread.currentThread();
                main.post(() -> { if (policyWorker == current) interrupt(); });
                return;
            }
            if (access == VoicePolicy.Access.ENABLED) policyUntil = before + 6000;
            initial = false;
            // Retry a lost read within the existing lease. Unknown never creates a new grant.
            try { Thread.sleep(access == VoicePolicy.Access.UNKNOWN ? 500 : 3000); }
            catch (InterruptedException changed) { /* recheck immediately if still active */ }
        }
    }

    private boolean controlReady() {
        if (SystemClock.elapsedRealtime() >= indicatorUntil || !notices.areNotificationsEnabled() ||
                notices.getNotificationChannel(CHANNEL).getImportance() < NotificationManager.IMPORTANCE_LOW) return false;
        for (var row : notices.getActiveNotifications()) {
            if (row.getId() == NOTICE) return true;
        }
        return false;
    }

    private boolean exclusive(List<AudioRecordingConfiguration> clients) {
        if (clients.size() > 1) return false;
        for (var client : clients) {
            if (session <= 0 || client.getClientAudioSessionId() != session || client.isClientSilenced()) return false;
        }
        return true;
    }

    @SuppressWarnings("deprecation") // Aggregate state, not just the default subscription.
    private boolean idle() {
        return !getSystemService(TelecomManager.class).isInCall()
                && getSystemService(TelephonyManager.class).getCallState() == TelephonyManager.CALL_STATE_IDLE;
    }

    private boolean permitted() {
        return granted(this) && checkSelfPermission(BYPASS) == PackageManager.PERMISSION_GRANTED;
    }

    private Gate gate(boolean alone) {
        return new Gate(SystemClock.elapsedRealtime() < policyUntil, controlReady(), unlocked(this),
                permitted() && !audio.isMicrophoneMute(), idle(), audio.getMode() == AudioManager.MODE_NORMAL, alone);
    }

    private boolean safe(boolean awaitingSession) {
        if (!RUN.active() || !watching) return false;
        var clients = audio.getActiveRecordingConfigurations();
        return gate(exclusive(clients) && (mic == null || awaitingSession || !clients.isEmpty())).safe()
                && RUN.active();
    }

    private synchronized CaptureLoop.Input checkInput() {
        AudioRecord recorder = mic;
        long now = SystemClock.elapsedRealtime();
        if (!RUN.active() || !watching || recorder == null ||
                !Gate.continuing(now < policyUntil, now < indicatorUntil, permitted())) {
            return CaptureLoop.Input.STOP;
        }
        boolean own = false, silenced = false, competing = false;
        for (var client : audio.getActiveRecordingConfigurations()) {
            if (client.getClientAudioSessionId() == session) {
                if (own) return CaptureLoop.Input.STOP;
                own = true;
                silenced = client.isClientSilenced();
            } else {
                // Android may silence a different client during call waiting.
                // Only our own session tells us whether our microphone has input.
                competing = true;
            }
        }
        // Telecom mute and out-of-order VoIP callbacks are reversible. System sensor
        // privacy is an independent hard stop from the trusted SystemUI monitor.
        if (audio.isMicrophoneMute() || (competing && !inCall())) return CaptureLoop.Input.MISSING;
        var device = recorder.getRoutedDevice();
        int actual = device == null ? 0 : device.getId();
        boolean changed = route != actual;
        route = actual;
        return !own || silenced || actual == 0 || changed ? CaptureLoop.Input.MISSING : CaptureLoop.Input.READY;
    }

    private boolean inCall() {
        int mode = audio.getMode();
        return mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_RINGTONE
                || mode == AudioManager.MODE_IN_COMMUNICATION || mode == AudioManager.MODE_CALL_SCREENING || !idle();
    }

    private boolean safe() { return safe(false); }

    private boolean prepare() throws Exception {
        // Wait for Android to post the starting notification before asking wake to yield.
        for (int i = 0; i < 40 && RUN.active() && !controlReady(); i++) SystemClock.sleep(50);
        if (!RUN.active() || !controlReady() || !unlocked(this)) return false;
        RUN.startingFailure(Run.State.WAKE_BUSY);
        if (policy.yieldWake()) {
            long deadline = SystemClock.elapsedRealtime() + 1000;
            while (!audio.getActiveRecordingConfigurations().isEmpty()) {
                if (!RUN.active() || SystemClock.elapsedRealtime() >= deadline) return false;
                SystemClock.sleep(20);
            }
        }
        RUN.startingFailure(Run.State.START_FAILED);
        return safe();
    }

    /** Android publishes the active session asynchronously. Discard all input until the
     * exact session is the only unsilenced client, then require a fresh nonzero frame. */
    private boolean inputReady(AudioRecord recorder) throws Exception {
        byte[] probe = new byte[3200];
        try {
            RUN.startingFailure(Run.State.NO_INPUT);
            long deadline = SystemClock.elapsedRealtime() + 1000;
            while (true) {
                if (!safe(true) || SystemClock.elapsedRealtime() >= deadline) return false;
                int n = recorder.read(probe, 0, probe.length, AudioRecord.READ_NON_BLOCKING);
                if (n < 0) return false;
                if (n == 0 && !audio.getActiveRecordingConfigurations().isEmpty() && safe()) break;
                if (n == 0) SystemClock.sleep(20);
            }
            if (!safe()) return false;
            RUN.startingFailure(Run.State.WAKE_BUSY);
            policy.restore();
            RUN.startingFailure(Run.State.NO_INPUT);
            deadline = SystemClock.elapsedRealtime() + 2000;
            while (SystemClock.elapsedRealtime() < deadline && safe()) {
                int n = recorder.read(probe, 0, probe.length, AudioRecord.READ_NON_BLOCKING);
                if (n < 0 || !safe()) return false;
                for (int i = 0; i < n; i++) if (probe[i] != 0) return true;
                if (n == 0) SystemClock.sleep(20);
            }
            return false;
        } finally {
            Arrays.fill(probe, (byte) 0);
        }
    }

    private void capture() {
        try {
            policyWorker = new Thread(this::renewPolicy, "local-recording-policy");
            policyWorker.start();
            for (int i = 0; i < 100 && RUN.active() && policyUntil == 0; i++) SystemClock.sleep(50);
            if (!RUN.active() || policyUntil <= SystemClock.elapsedRealtime() || !prepare()) return;
            AudioRecord recorder = new AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.MIC)
                    .setAudioFormat(new AudioFormat.Builder().setSampleRate(Clips.RATE)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO).build())
                    .setBufferSizeInBytes(Clips.RATE * 2).build();
            try {
                if (!safe()) return;
                session = recorder.getAudioSessionId();
                mic = recorder;
                if (!RUN.active()) return;
                recorder.startRecording();
                if (recorder.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING ||
                        !inputReady(recorder) || !safe()) return;
                var device = recorder.getRoutedDevice();
                if (device == null) return;
                route = device.getId();
                CaptureLoop.Source source = new CaptureLoop.Source() {
                    public CaptureLoop.Input check() { return checkInput(); }
                    public long elapsed() { return SystemClock.elapsedRealtime(); }
                    public void waitForData() { SystemClock.sleep(50); }
                    public int read(byte[] pcm) {
                        return recorder.read(pcm, 0, pcm.length, AudioRecord.READ_NON_BLOCKING);
                    }
                    public void publish(boolean missing) {
                        synchronized (RUN) {
                            if (!RUN.active()) return;
                            if (missing) RUN.missing(); else RUN.listening();
                            notices.notify(NOTICE, notification(missing ? R.string.missing : R.string.recording));
                        }
                    }
                };
                source.publish(false);
                loop = new CaptureLoop(RUN, clips(this), source);
                loop.collect();
                noSamples = loop.emptyGap();
            } finally {
                loop = null;
                mic = null;
                recorder.release();
            }
        } catch (Exception unavailable) {
            RUN.end(Run.End.GAP);
        } finally {
            if (RUN.active()) RUN.end(Run.End.GAP);
            if (policyWorker != null) policyWorker.interrupt();
            try { policy.restore(); } catch (Exception unavailable) { wakeRestoreFailed = true; }
            main.post(this::done);
        }
    }

    private void done() {
        watching = false;
        main.removeCallbacks(heartbeat);
        if (owner == this) owner = null;
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
        RUN.finish();
        int message = wakeRestoreFailed ? R.string.wake_restore : switch (RUN.state()) {
            case INTERRUPTED -> R.string.interrupted;
            case START_FAILED -> R.string.start_failed;
            case WAKE_BUSY -> R.string.wake_busy;
            case NO_INPUT -> R.string.no_input;
            default -> noSamples ? R.string.no_samples : 0;
        };
        if (message != 0 && notices != null) {
            // A generic lock-screen indication only. Never include a time, clip ID or text.
            try {
                notices.notify(INTERRUPTION, new Notification.Builder(this, CHANNEL)
                        .setSmallIcon(R.drawable.microphone)
                        .setVisibility(Notification.VISIBILITY_PUBLIC)
                        .setContentTitle(getString(message))
                        .setAutoCancel(true).setTimeoutAfter(60_000)
                        .setContentIntent(PendingIntent.getActivity(this, 0,
                                new Intent(this, RecordingActivity.class), PendingIntent.FLAG_IMMUTABLE))
                        .build());
            } catch (RuntimeException ignored) { }
        }
    }

    @Override public void onDestroy() {
        interrupt();
        if (owner == this) owner = null;
        watching = false;
        main.removeCallbacks(heartbeat);
        if (listeningForCalls) {
            try { getSystemService(TelephonyManager.class).unregisterTelephonyCallback(calls); }
            catch (RuntimeException ignored) { }
        }
        if (policyWorker != null) policyWorker.interrupt();
        try { unregisterReceiver(interruption); } catch (IllegalArgumentException ignored) { }
        getContentResolver().unregisterContentObserver(policyChange);
        if (audio != null) {
            audio.removeOnModeChangedListener(modeChange);
            audio.unregisterAudioRecordingCallback(inputs);
        }
        super.onDestroy();
    }
}
