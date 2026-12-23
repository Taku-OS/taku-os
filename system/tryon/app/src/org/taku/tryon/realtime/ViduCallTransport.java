// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import io.agora.base.JavaI420Buffer;
import io.agora.base.VideoFrame;
import io.agora.rtc2.ChannelMediaOptions;
import io.agora.rtc2.Constants;
import io.agora.rtc2.IRtcEngineEventHandler;
import io.agora.rtc2.RtcEngine;
import io.agora.rtc2.RtcEngineConfig;
import io.agora.rtc2.UserInfo;
import io.agora.rtc2.video.IVideoFrameObserver;
import io.agora.rtc2.video.VideoEncoderConfiguration;
import java.io.ByteArrayOutputStream;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Vidu-managed Agora channel. Publishes the service's external frames and consumes only render_uid. */
final class ViduCallTransport implements RealtimeCallTransport {
    private static final XmaxEngineLease ENGINE = XmaxEngineLease.PROCESS_GLOBAL;
    private static final CloudLease CLOUD = new CloudLease();
    private static final int JOINING = 0, WAITING_FOR_RENDER = 1, LIVE = 2, CLOSED = 3;
    private static final long JOIN_TIMEOUT_SECONDS = 12, RENDER_TIMEOUT_SECONDS = 25;
    private static final long MAX_QUEUE_NS = TimeUnit.MILLISECONDS.toNanos(750);
    private static final int[] JPEG_QUALITIES = {94, 88, 76, 60};
    private final Context context;
    private final String editingType;
    private final CallTryOnRtc.Listener listener;
    private final ViduSessionClient client;
    private final CallTryOnRtcDiagnostics diagnostics = new CallTryOnRtcDiagnostics();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> new Thread(r, "vidu-rtc-owner"));
    private final ExecutorService output = Executors.newSingleThreadExecutor(r -> new Thread(r, "vidu-rtc-return"));
    private final ScheduledExecutorService deadline = Executors.newSingleThreadScheduledExecutor(
            r -> new Thread(r, "vidu-rtc-deadline"));
    private final AtomicBoolean started = new AtomicBoolean(), stopped = new AtomicBoolean();
    private final AtomicBoolean inputBusy = new AtomicBoolean(), outputBusy = new AtomicBoolean();
    private final AtomicInteger phase = new AtomicInteger(JOINING);
    private final Object cloudOwner = new Object();
    private final Object cloudStartLock = new Object(), outputLock = new Object(), cleanupLock = new Object();

    // Engine calls and subscription changes belong to worker. Observer and input callers use the volatile gates.
    private RtcEngine engine;
    private volatile ViduSessionClient.Session session;
    private volatile Integer subscribedUid;
    private Integer rendererCandidate;
    private int localUid;
    private int sourceWidth, sourceHeight;
    private long lastSourceNs = -1;
    private volatile boolean sourcePushed;
    private volatile long startedNs, lastOutputNs, lastDiagnosticNs;
    private Boolean cloudClosed, mediaClosed;

    ViduCallTransport(Context context, String environment, String editingType, CallTryOnRtc.Listener listener) {
        this.context = context.getApplicationContext();
        this.editingType = editingType;
        this.listener = listener;
        client = new ViduSessionClient(environment, new ViduSessionClient.Listener() {
            @Override public void onReady(ViduSessionClient.Session value) {
                CLOUD.recordLimit(cloudOwner, value.maxDurationSeconds);
                enqueue(() -> openMedia(value), "peer_creation_failed");
            }
            @Override public void onFailure(String code) { finish(code); }
            @Override public void onCleanup(boolean confirmed) {
                CLOUD.finish(cloudOwner, confirmed);
                closeCompleted(true, confirmed);
            }
        });
    }

    @Override public void start(String credential, String prompt, String reference) {
        if (stopped.get() || !started.compareAndSet(false, true)) return;
        startedNs = System.nanoTime();
        diagnostics.begin();
        diagnostics.initialReferenceProvided(reference != null);
        publish();
        enqueue(() -> {
            synchronized (cloudStartLock) {
                if (stopped.get()) return;
                if (CLOUD.acquire(cloudOwner)) {
                    // The documented live API takes an editing type and reference image.
                    client.start(credential, reference, editingType);
                    return;
                }
            }
            finish("vidu_session_busy");
        }, "rtc_internal_error");
    }

    private void openMedia(ViduSessionClient.Session value) throws Exception {
        session = value;
        diagnostics.stage("signaling_connected");
        diagnostics.websocketOpened();
        if (value.maxDurationSeconds > 0) {
            afterSeconds(() -> finish("session_limit"), value.maxDurationSeconds);
        }
        afterSeconds(() -> expire(JOINING, "first_frame_timeout"), JOIN_TIMEOUT_SECONDS);
        if (!ENGINE.acquire(this, stopped::get, 5000)) {
            if (!stopped.get()) finish("peer_failed");
            return;
        }
        if (stopped.get()) return;

        RtcEngineConfig config = new RtcEngineConfig();
        config.mContext = context;
        config.mAppId = value.appId;
        config.mChannelProfile = Constants.CHANNEL_PROFILE_LIVE_BROADCASTING;
        config.mEventHandler = events;
        config.mLogConfig = new RtcEngineConfig.LogConfig();
        config.mLogConfig.level = Constants.LogLevel.getValue(Constants.LogLevel.LOG_LEVEL_NONE);
        engine = RtcEngine.create(config);
        if (stopped.get()) return;
        check(engine.enableVideo());
        check(engine.enableLocalVideo(false));
        check(engine.disableAudio());
        check(engine.enableLocalAudio(false));
        check(engine.setExternalVideoSource(true, false, Constants.ExternalVideoSourceType.VIDEO_FRAME));
        check(engine.registerVideoFrameObserver(observer));

        ChannelMediaOptions options = new ChannelMediaOptions();
        options.channelProfile = Constants.CHANNEL_PROFILE_LIVE_BROADCASTING;
        options.clientRoleType = Constants.CLIENT_ROLE_BROADCASTER;
        options.publishCameraTrack = false;
        options.publishMicrophoneTrack = false;
        options.publishCustomAudioTrack = false;
        options.enableAudioRecordingOrPlayout = false;
        options.publishCustomVideoTrack = true;
        options.customVideoTrackId = 0;
        options.autoSubscribeAudio = false;
        options.autoSubscribeVideo = false;
        diagnostics.stage("peer_creating");
        publish();
        state("connecting");
        if (stopped.get()) return;
        Integer uid = numericUid(value.userId);
        check(uid == null
                ? engine.joinChannelWithUserAccount(value.token, value.channelId, value.userId, options)
                : engine.joinChannel(value.token, value.channelId, uid, options));
    }

    // Agora's unsigned UID fits Java's signed int. Noncanonical decimal identifiers may be user accounts.
    private static Integer numericUid(String id) {
        try {
            int uid = Integer.parseUnsignedInt(id);
            return uid != 0 && Integer.toUnsignedString(uid).equals(id) ? uid : null;
        } catch (NumberFormatException invalid) {
            return null;
        }
    }

    private final IRtcEngineEventHandler events = new IRtcEngineEventHandler() {
        @Override public void onJoinChannelSuccess(String channel, int uid, int elapsed) {
            enqueue(() -> {
                if (!session.channelId.equals(channel) || !phase.compareAndSet(JOINING, WAITING_FOR_RENDER)) return;
                localUid = uid;
                diagnostics.connection("connected");
                diagnostics.mediaConnectedAt(elapsedMs());
                diagnostics.stage("media_connected");
                publish();
                state("media_connected");
                afterSeconds(() -> expire(WAITING_FOR_RENDER, "vidu_render_timeout"), RENDER_TIMEOUT_SECONDS);
                if (rendererCandidate != null) subscribeRenderer(rendererCandidate);
            }, "peer_failed");
        }
        @Override public void onUserJoined(int uid, int elapsed) {
            enqueue(() -> {
                Integer expected = numericUid(session.renderUid);
                if (expected != null) {
                    if (expected == uid) subscribeRenderer(uid);
                    return;
                }
                UserInfo info = new UserInfo();
                if (engine.getUserInfoByUid(uid, info) == 0 && session.renderUid.equals(info.userAccount)) {
                    subscribeRenderer(uid);
                }
            }, "peer_failed");
        }
        @Override public void onUserInfoUpdated(int uid, UserInfo info) {
            String account = info == null ? null : info.userAccount;
            enqueue(() -> {
                if (numericUid(session.renderUid) == null && session.renderUid.equals(account)) subscribeRenderer(uid);
            }, "peer_failed");
        }
        @Override public void onUserOffline(int uid, int reason) {
            if (isRenderer(uid)) {
                diagnostics.agoraPublication("unpublished", "user_offline");
                finish("peer_failed");
            }
        }
        @Override public void onVideoSubscribeStateChanged(String channel, int uid, int from, int to, int elapsed) {
            ViduSessionClient.Session current = session;
            if (current != null && current.channelId.equals(channel) && isRenderer(uid)) {
                diagnostics.agoraSubscription(from, to, elapsed);
                publish();
            }
        }
        @Override public void onError(int error) {
            if (error != 0) finish("peer_failed");
        }
        @Override public void onConnectionLost() { finish("peer_failed"); }
        @Override public void onConnectionStateChanged(int connection, int reason) {
            if (connection == Constants.CONNECTION_STATE_FAILED) finish("peer_failed");
        }
        @Override public void onRequestToken() { finish("cloud_auth_failed"); }
    };

    private void subscribeRenderer(int uid) {
        if (phase.get() == JOINING) {
            rendererCandidate = uid;
            return;
        }
        if (uid == localUid || stopped.get() || subscribedUid != null) return;
        subscribedUid = uid;
        check(engine.muteRemoteVideoStream(uid, false));
        diagnostics.agoraBotMapped();
        publish();
    }

    private boolean isRenderer(int uid) {
        Integer current = subscribedUid;
        return !stopped.get() && current != null && current == uid;
    }

    @Override public void sendFrame(byte[] jpeg, int width, int height, long copiedNs) {
        int current = phase.get();
        if (stopped.get() || (current != WAITING_FOR_RENDER && current != LIVE) || jpeg == null
                || jpeg.length < 4 || jpeg.length > FalSignalPolicy.MAX_JPEG || width < 1 || height < 1
                || width > FalSignalPolicy.MAX_SOURCE_EDGE || height > FalSignalPolicy.MAX_SOURCE_EDGE
                || (long) width * height > FalSignalPolicy.MAX_SOURCE_PIXELS || copiedNs < 0
                || !inputBusy.compareAndSet(false, true)) return;
        byte[] frame = jpeg.clone();
        long queuedAt = System.nanoTime();
        try {
            worker.execute(() -> {
                try {
                    if (!stopped.get() && copiedNs > lastSourceNs && System.nanoTime() - queuedAt <= MAX_QUEUE_NS) {
                        pushFrame(frame, width, height, copiedNs);
                    }
                } catch (Exception | LinkageError failure) {
                    finish("input_frame_failed");
                } finally {
                    inputBusy.set(false);
                }
            });
        } catch (RejectedExecutionException stoppedWorker) {
            inputBusy.set(false);
        }
    }

    private void pushFrame(byte[] jpeg, int width, int height, long copiedNs) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, bounds);
        if (bounds.outWidth != width || bounds.outHeight != height) throw new IllegalArgumentException();
        Bitmap decoded = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
        if (decoded == null) throw new IllegalArgumentException();
        Bitmap scaled = null;
        try {
            int[] size = FalSignalPolicy.containRemote(width, height, 0);
            int encoderWidth = Math.max(4, size[0] / 4 * 4), encoderHeight = Math.max(4, size[1] / 4 * 4);
            if (sourceWidth != encoderWidth || sourceHeight != encoderHeight) {
                configureVideo(encoderWidth, encoderHeight);
            }
            scaled = Bitmap.createScaledBitmap(decoded, encoderWidth, encoderHeight, true);
            int[] pixels = new int[encoderWidth * encoderHeight];
            scaled.getPixels(pixels, 0, encoderWidth, 0, 0, encoderWidth, encoderHeight);
            JavaI420Buffer buffer = JavaI420Buffer.allocate(encoderWidth, encoderHeight);
            VideoFrame frame = new VideoFrame(buffer, 0, copiedNs);
            try {
                RtcPixelConversion.argbToI420(pixels, encoderWidth, encoderHeight,
                        buffer.getDataY(), buffer.getStrideY(), buffer.getDataU(), buffer.getStrideU(),
                        buffer.getDataV(), buffer.getStrideV());
                if (stopped.get()) return;
                if (!engine.pushExternalVideoFrame(frame)) throw new IllegalStateException();
            } finally {
                frame.release();
            }
            lastSourceNs = copiedNs;
            if (!sourcePushed) {
                diagnostics.stage("generation_started");
                sourcePushed = true;
                publish();
            }
            diagnostics.inputFrame(encoderWidth, encoderHeight, copiedNs);
        } finally {
            if (scaled != null && scaled != decoded) scaled.recycle();
            decoded.recycle();
        }
    }

    private void configureVideo(int width, int height) {
        VideoEncoderConfiguration configuration = new VideoEncoderConfiguration();
        configuration.dimensions = new VideoEncoderConfiguration.VideoDimensions(width, height);
        configuration.frameRate = 24;
        configuration.bitrate = 3500;
        configuration.minBitrate = 1200;
        configuration.orientationMode = width > height
                ? VideoEncoderConfiguration.ORIENTATION_MODE.ORIENTATION_MODE_FIXED_LANDSCAPE
                : VideoEncoderConfiguration.ORIENTATION_MODE.ORIENTATION_MODE_FIXED_PORTRAIT;
        configuration.mirrorMode = VideoEncoderConfiguration.MIRROR_MODE_TYPE.MIRROR_MODE_DISABLED;
        check(engine.setVideoEncoderConfiguration(configuration));
        sourceWidth = width;
        sourceHeight = height;
    }

    private final IVideoFrameObserver observer = new IVideoFrameObserver() {
        @Override public boolean onCaptureVideoFrame(int source, VideoFrame frame) { return true; }
        @Override public boolean onPreEncodeVideoFrame(int source, VideoFrame frame) { return true; }
        @Override public boolean onMediaPlayerVideoFrame(VideoFrame frame, int player) { return true; }
        @Override public int getVideoFrameProcessMode() { return PROCESS_MODE_READ_ONLY; }
        @Override public int getVideoFormatPreference() { return VIDEO_PIXEL_I420; }
        @Override public boolean getRotationApplied() { return false; }
        @Override public boolean getMirrorApplied() { return false; }
        @Override public int getObservedFramePosition() { return POSITION_PRE_RENDERER; }
        @Override public boolean onRenderVideoFrame(String channel, int uid, VideoFrame frame) {
            synchronized (outputLock) {
                ViduSessionClient.Session current = session;
                if (frame == null || !isRenderer(uid) || !sourcePushed || current == null
                        || !current.channelId.equals(channel) || !outputBusy.compareAndSet(false, true)) return true;
                frame.retain();
                output.execute(() -> {
                    try {
                        if (!stopped.get()) render(frame);
                    } catch (Exception | LinkageError unavailable) {
                        finish("return_frame_failed");
                    } finally {
                        frame.release();
                        outputBusy.set(false);
                    }
                });
            }
            return true;
        }
    };

    private void render(VideoFrame frame) {
        int width = frame.getBuffer().getWidth(), height = frame.getBuffer().getHeight();
        if (width < 1 || height < 1 || width > 2048 || height > 2048 || (long) width * height > 2_100_000) {
            throw new IllegalArgumentException();
        }
        int rotation = frame.getRotation();
        VideoFrame.I420Buffer i420 = frame.getBuffer().toI420();
        Bitmap bitmap = null, rotated = null, scaled = null;
        try {
            int[] pixels = RtcPixelConversion.i420ToArgb(width, height, i420.getDataY(), i420.getStrideY(),
                    i420.getDataU(), i420.getStrideU(), i420.getDataV(), i420.getStrideV());
            bitmap = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888);
            rotated = bitmap;
            if (rotation != 0) {
                Matrix matrix = new Matrix();
                matrix.postRotate(rotation);
                rotated = Bitmap.createBitmap(bitmap, 0, 0, width, height, matrix, true);
            }
            int[] size = FalSignalPolicy.containRemote(rotated.getWidth(), rotated.getHeight(), 0);
            scaled = Bitmap.createScaledBitmap(rotated, size[0], size[1], true);
            ByteArrayOutputStream encoded = new ByteArrayOutputStream();
            for (int quality : JPEG_QUALITIES) {
                encoded.reset();
                if (scaled.compress(Bitmap.CompressFormat.JPEG, quality, encoded)
                        && encoded.size() <= FalSignalPolicy.MAX_JPEG) {
                    deliver(encoded.toByteArray(), size, width, height, rotation, quality);
                    return;
                }
            }
            throw new IllegalStateException();
        } finally {
            i420.release();
            if (scaled != null && scaled != rotated && scaled != bitmap) scaled.recycle();
            if (rotated != null && rotated != bitmap) rotated.recycle();
            if (bitmap != null) bitmap.recycle();
        }
    }

    private void deliver(byte[] jpeg, int[] size, int width, int height, int rotation, int quality) {
        if (stopped.get()) return;
        boolean first = phase.compareAndSet(WAITING_FOR_RENDER, LIVE);
        if (!first && phase.get() != LIVE) return;
        lastOutputNs = System.nanoTime();
        diagnostics.remoteFrame(width, height, rotation);
        diagnostics.jpegFrame(size[0], size[1], jpeg.length, quality);
        if (first) {
            diagnostics.agoraFirstRendered(elapsedMs());
            diagnostics.stage("video_live");
            state("live");
            afterSeconds(this::checkOutputIdle, 1);
        }
        if (first || lastOutputNs - lastDiagnosticNs >= TimeUnit.MILLISECONDS.toNanos(CallTryOnRtcDiagnostics.CHECKPOINT_MS)) {
            lastDiagnosticNs = lastOutputNs;
            publish();
        }
        if (!stopped.get()) listener.onRemoteFrame(jpeg, size[0], size[1]);
    }

    private void checkOutputIdle() {
        if (stopped.get()) return;
        if (System.nanoTime() - lastOutputNs >= TimeUnit.SECONDS.toNanos(8)) {
            finish("vidu_render_timeout");
        } else {
            afterSeconds(this::checkOutputIdle, 1);
        }
    }

    @Override public boolean update(String prompt, String reference, CallTryOnRtc.UpdateListener completion) {
        return false;
    }
    @Override public String updateAvailability() { return "unsupported"; }
    @Override public Map<String, Object> diagnosticSnapshot() { return diagnostics.snapshot(); }
    @Override public void stop() { finish(null); }

    private void expire(int expected, String code) {
        if (phase.compareAndSet(expected, CLOSED)) finish(code);
    }

    private void finish(String code) {
        synchronized (cloudStartLock) {
            if (!stopped.compareAndSet(false, true)) return;
        }
        phase.set(CLOSED);
        ENGINE.retire(this);
        deadline.shutdownNow();
        synchronized (outputLock) {
            // All retained Agora frames are released before destroying its process-global engine.
            output.execute(() -> worker.execute(this::destroyEngine));
            output.shutdown();
        }
        diagnostics.finish(code);
        publish();
        if (code != null) {
            try { listener.onFailure(code); } catch (RuntimeException ignored) { }
        }
        try {
            client.close();
        } catch (RuntimeException unavailable) {
            CLOUD.finish(cloudOwner, false);
            closeCompleted(true, false);
        }
    }

    private void destroyEngine() {
        boolean retired = true;
        if (ENGINE.owns(this)) {
            try {
                if (engine != null) {
                    try {
                        engine.registerVideoFrameObserver(null);
                        engine.leaveChannel();
                    } finally {
                        RtcEngine.destroy();
                    }
                }
            } catch (Exception | LinkageError unavailable) {
                retired = false;
            } finally {
                engine = null;
                ENGINE.release(this);
            }
        }
        session = null;
        worker.shutdown();
        closeCompleted(false, retired);
    }

    private void closeCompleted(boolean cloud, boolean confirmed) {
        boolean confirmedMedia, confirmedCloud;
        synchronized (cleanupLock) {
            if (cloud) {
                if (cloudClosed != null) return;
                cloudClosed = confirmed;
            } else {
                if (mediaClosed != null) return;
                mediaClosed = confirmed;
            }
            if (cloudClosed == null || mediaClosed == null) return;
            confirmedMedia = mediaClosed;
            confirmedCloud = cloudClosed;
        }
        try { listener.onViduCleanup(confirmedMedia, confirmedCloud); } catch (RuntimeException ignored) { }
    }

    /** A potentially billed Vidu stream can block Vidu retries without holding the Agora engine. */
    private static final class CloudLease {
        private Object owner;
        private boolean unconfirmed;
        private long limitStartedNs;
        private int limitSeconds;

        synchronized boolean acquire(Object candidate) {
            if (owner != null && unconfirmed && limitSeconds > 0
                    && System.nanoTime() - limitStartedNs >= TimeUnit.SECONDS.toNanos(limitSeconds)) {
                owner = null;
            }
            if (owner != null) return false;
            owner = candidate;
            unconfirmed = false;
            limitSeconds = 0;
            return true;
        }

        synchronized void recordLimit(Object candidate, int seconds) {
            if (owner != candidate || seconds <= 0) return;
            limitStartedNs = System.nanoTime();
            limitSeconds = seconds;
        }

        synchronized void finish(Object candidate, boolean confirmed) {
            if (owner != candidate) return;
            if (confirmed) owner = null;
            else unconfirmed = true;
        }
    }

    private void afterSeconds(Runnable action, long seconds) {
        if (stopped.get()) return;
        try { deadline.schedule(action, seconds, TimeUnit.SECONDS); }
        catch (RejectedExecutionException stopping) { }
    }

    private interface EngineOperation { void run() throws Exception; }

    private void enqueue(EngineOperation action, String failure) {
        if (stopped.get()) return;
        try {
            worker.execute(() -> {
                if (stopped.get()) return;
                try { action.run(); }
                catch (Exception | LinkageError unavailable) { finish(failure); }
            });
        } catch (RejectedExecutionException stopping) { }
    }

    private static void check(int result) { if (result < 0) throw new IllegalStateException(); }
    private long elapsedMs() { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs); }
    private void state(String value) {
        if (!stopped.get()) {
            try { listener.onState(value); } catch (RuntimeException broken) { finish("listener_failed"); }
        }
    }
    private void publish() {
        try { listener.onDiagnostic(diagnostics.snapshot()); } catch (RuntimeException ignored) { }
    }
}
