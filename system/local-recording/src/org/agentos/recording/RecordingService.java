// SPDX-License-Identifier: Apache-2.0
package org.agentos.recording;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.database.ContentObserver;
import android.media.*;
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
    private final VoicePolicy policy = new VoicePolicy(this);
    private final Handler main = new Handler(Looper.getMainLooper());
    private NotificationManager notices;
    private AudioManager audio;
    private volatile int session;
    private volatile boolean watching;
    private boolean listeningForCalls;
    private boolean wakeRestoreFailed;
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
            stopCapture("pause".equals(intent.getAction()) ? Run.End.PAUSE : Run.End.STOP);
        }
    }

    private PendingIntent control(String action) {
        return PendingIntent.getBroadcast(this, 0, new Intent(this, Control.class).setAction(action),
                PendingIntent.FLAG_IMMUTABLE);
    }

    private Notification notification(int title) {
        return new Notification.Builder(this, CHANNEL)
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
            notices = getSystemService(NotificationManager.class);
            notices.cancel(INTERRUPTION);
            audio = getSystemService(AudioManager.class);
            NotificationChannel channel = new NotificationChannel(CHANNEL,
                    getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW);
            channel.setSound(null, null);
            notices.createNotificationChannel(channel);
            startForeground(NOTICE, notification(R.string.starting), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            // Even an already cancelled startForegroundService request owes Android promotion.
            if (!approved) {
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelf(startId);
                return START_NOT_STICKY;
            }
            owner = this;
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
            if (state != TelephonyManager.CALL_STATE_IDLE) interrupt();
        }
    }

    private final Calls calls = new Calls();
    private final BroadcastReceiver interruption = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) { interrupt(); }
    };
    private final ContentObserver policyChange = new ContentObserver(main) {
        @Override public void onChange(boolean self) { interrupt(); }
    };
    private final AudioManager.OnModeChangedListener modeChange = mode -> {
        if (mode != AudioManager.MODE_NORMAL) interrupt();
    };
    private final AudioManager.AudioRecordingCallback inputs = new AudioManager.AudioRecordingCallback() {
        @Override public void onRecordingConfigChanged(List<AudioRecordingConfiguration> configs) {
            if (session <= 0 || exclusive(configs)) return;
            // A queued wake-client callback can arrive after pause has already succeeded.
            // During startup only, recheck it against the live list. Never accept data here.
            if (RUN.state() == Run.State.STARTING) {
                try {
                    if (exclusive(audio.getActiveRecordingConfigurations())) return;
                } catch (RuntimeException unavailable) { /* fail closed */ }
            }
            interrupt();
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
    }

    private void renewPolicy() {
        boolean initial = true;
        while (watching && RUN.active()) {
            long before = SystemClock.elapsedRealtime();
            if (!policy.enabled() || (!initial && SystemClock.elapsedRealtime() >= policyUntil)) {
                main.post(this::interrupt);
                return;
            }
            policyUntil = before + 6000;
            initial = false;
            try { Thread.sleep(3000); } catch (InterruptedException stopped) { return; }
        }
    }

    private boolean visible() {
        if (!notices.areNotificationsEnabled() ||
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
    private boolean safe(boolean awaitingSession) {
        if (!RUN.active() || !watching) return false;
        var clients = audio.getActiveRecordingConfigurations();
        boolean idle = !getSystemService(TelecomManager.class).isInCall()
                && getSystemService(TelephonyManager.class).getCallState() == TelephonyManager.CALL_STATE_IDLE;
        return new Gate(SystemClock.elapsedRealtime() < policyUntil, visible(), unlocked(this),
                granted(this) && !audio.isMicrophoneMute(), idle, audio.getMode() == AudioManager.MODE_NORMAL,
                exclusive(clients) && (mic == null || awaitingSession || !clients.isEmpty())).safe() && RUN.active();
    }

    private boolean safe() { return safe(false); }

    private boolean prepare() throws Exception {
        // Wait for Android to post the starting notification before asking wake to yield.
        for (int i = 0; i < 20 && RUN.active() && !visible(); i++) SystemClock.sleep(50);
        if (!RUN.active() || !visible() || !unlocked(this)) return false;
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
                notices.notify(NOTICE, notification(R.string.recording));
                RUN.listening();
                CaptureLoop.collect(RUN, clips(this), this::safe, (buffer, offset, length) ->
                        recorder.read(buffer, offset, length, AudioRecord.READ_BLOCKING));
            } finally {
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
        if (owner == this) owner = null;
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
        RUN.finish();
        int message = wakeRestoreFailed ? R.string.wake_restore : switch (RUN.state()) {
            case INTERRUPTED -> R.string.interrupted;
            case START_FAILED -> R.string.start_failed;
            case WAKE_BUSY -> R.string.wake_busy;
            case NO_INPUT -> R.string.no_input;
            default -> 0;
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
