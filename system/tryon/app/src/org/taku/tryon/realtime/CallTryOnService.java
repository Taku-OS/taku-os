// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

import android.app.*;
import android.app.Service;
import android.content.*;
import android.content.pm.ServiceInfo;
import android.os.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.taku.tryon.data.FalKeyStore;
import org.taku.tryon.data.XmaxKeyStore;

/** One bounded private preview. Only a second meeting-mode tap can lease call output. */
public final class CallTryOnService extends Service {
    private static final StartAdmission ADMISSION = new StartAdmission();
    private static final long PRESENTATION_RESPONSE_MS=1_000;
    static final long LIVE_MATTING_WAIT_MS = 25_000;
    /** How long an unconfirmed XMax cleanup keeps the next try-on waiting before the admission is released. */
    static final long CLEANUP_HOLD_MS = 5 * 60_000;
    static final long MAX_SESSION_MS = 180_000L;
    private static volatile CallTryOnService current;
    private static volatile Snapshot last = new Snapshot("stopped","Choose an image, then start a 3-minute preview.","none",false,180,0,0,"closed");
    private final Handler main=new Handler(Looper.getMainLooper());
    private final ScheduledExecutorService frames=Executors.newSingleThreadScheduledExecutor();
    private final ExecutorService network=Executors.newSingleThreadExecutor();
    private final AtomicBoolean terminating=new AtomicBoolean();
    private volatile RealtimeCallTransport transport;
    private volatile TryOnFrameBridge bridge;
    private final CallHandoff handoff = new CallHandoff();
    private volatile CallTryOnBridge callOutput;
    private volatile boolean applying;
    private volatile boolean waitingForCall;
    private volatile boolean relayCleanup;
    private boolean closingPreview, checkingOutput;
    static String callState() {
        CallTryOnService instance = current;
        return instance == null ? "inactive" : instance.handoff.phase().name().toLowerCase(Locale.ROOT);
    }
    private volatile CallTryOnBridge.Frame identity;
    private FalRealtimeTokenClient token;
    private final Binder devkitToken = new Binder();
    private volatile TryOnDevkitClient.Lease devkitLease;
    private volatile long devkitConnectedElapsedMs;
    private volatile long sessionLimitMs = MAX_SESSION_MS;
    private final AtomicBoolean devkitCompleted = new AtomicBoolean();
    private ShoppingPreviewWindow window;
    private RealtimeImage reference;
    private TryOnController.Request request;
    private CallTryOnDiagnosticRecorder journal;
    private boolean foregroundStarted;
    private boolean cleanupNeedsRetry;
    private String notifiedDetail, notifiedIsland;
    private ScreenOutfitPreparation preparingIsland;
    private boolean liveIsland;
    private final String islandSession = UUID.randomUUID().toString();
    private long began,inputs,outputs,sequence;
    private volatile long lastSource;
    private final AttemptOwner<RealtimeCallTransport> owner=new AttemptOwner<>(RealtimeCallTransport::stop);
    private String state="starting",detail="Preparing reference image…",code="none";
    private long revision;
    private boolean resultShown;
    private boolean released,destroyed;
    private long admissionGeneration;
    public static final class Snapshot {
        public final String state,detail,code,presentation;
        public final boolean active;
        public final long remainingSeconds,sourceFrames,returnedFrames;
        Snapshot(String state,String detail,String code,boolean active,long remaining,long source,long returned,String presentation) {
            this.state=state;this.detail=detail;this.code=code;this.active=active;remainingSeconds=remaining;sourceFrames=source;returnedFrames=returned;this.presentation=presentation;
        }
    }
    static long reserve(){return ADMISSION.reserve();}
    static void releaseReservation(long generation){ADMISSION.release(generation);}
    public static boolean busy(){return ADMISSION.busy();}
    public static Snapshot snapshot(){return last;}
    static final int STARTUP_PENDING=0,STARTUP_ATTACHED=1,STARTUP_ENDED=2;
    /** Same main-thread window state used by the GUI; a different attempt never acknowledges this bridge. */
    static int startupState(long generation) {
        if(Looper.myLooper()!=Looper.getMainLooper())throw new IllegalStateException("wrong_thread");
        if(!ADMISSION.accepted(generation))return STARTUP_ENDED;
        CallTryOnService value=current;
        if(value==null||value.admissionGeneration!=generation)return STARTUP_PENDING;
        if(value.destroyed||value.terminating.get())return STARTUP_ENDED;
        return value.window!=null&&value.window.isAttached()?STARTUP_ATTACHED:STARTUP_PENDING;
    }
    /** Cancellation is generation-bound even while startForegroundService is still queued. */
    static void cancelStartup(long generation) {
        if(Looper.myLooper()!=Looper.getMainLooper())throw new IllegalStateException("wrong_thread");
        if(!ADMISSION.cancel(generation))return;
        CallTryOnService value=current;
        if(value!=null&&value.admissionGeneration==generation)
            value.finish("stopped","Try-on cancelled before the preview opened.","user_stop");
    }
    static boolean control(String action) {
        if("stop".equals(action))ADMISSION.cancel();
        CallTryOnService value=current;if(value==null)return "stop".equals(action)&&ADMISSION.busy();
        if("stop".equals(action)){
            value.main.post(()->{
                if(value.terminating.get())value.owner.retryCleanup(RealtimeCallTransport::retryCleanup);
                else value.finish("stopped","Try-on stopped.","user_stop");
            });
            return true;
        }
        return value.requestPresentation(action);
    }
    private boolean requestPresentation(String action) {
        if(Looper.myLooper()==main.getLooper())return applyPresentation(action);
        long postedAt=System.nanoTime();
        FutureTask<Boolean> command=new FutureTask<>(()->System.nanoTime()-postedAt
                <TimeUnit.MILLISECONDS.toNanos(PRESENTATION_RESPONSE_MS)&&applyPresentation(action));
        if(!main.post(command))return false;
        try{return command.get(PRESENTATION_RESPONSE_MS,TimeUnit.MILLISECONDS);}
        catch(InterruptedException interrupted){Thread.currentThread().interrupt();}
        catch(ExecutionException|TimeoutException unavailable){ }
        command.cancel(false);main.removeCallbacks(command);return false;
    }
    private boolean applyPresentation(String action) {
        // This guard and the window operation share the UI thread. A queued request
        // cannot acknowledge a host which closed, terminated or changed generation.
        if(current!=this||window==null||terminating.get()||destroyed)return false;
        try{
            switch(action){
                case "minimize":window.setCollapsed(true);break;
                case "expand":window.expand();break;
                case "fullscreen":window.setFullscreen(true);break;
                default:return false;
            }
            publish();return true;
        }catch(RuntimeException unavailable){return false;}
    }
    static boolean move(int x,int y) {
        CallTryOnService value=current;
        return value!=null&&value.requestMove(x,y);
    }
    private boolean requestMove(int x,int y) {
        if(Looper.myLooper()==main.getLooper())return applyMove(x,y);
        long postedAt=System.nanoTime();
        FutureTask<Boolean> command=new FutureTask<>(()->System.nanoTime()-postedAt
                <TimeUnit.MILLISECONDS.toNanos(PRESENTATION_RESPONSE_MS)&&applyMove(x,y));
        if(!main.post(command))return false;
        try{return command.get(PRESENTATION_RESPONSE_MS,TimeUnit.MILLISECONDS);}
        catch(InterruptedException interrupted){Thread.currentThread().interrupt();}
        catch(ExecutionException|TimeoutException unavailable){ }
        command.cancel(false);main.removeCallbacks(command);return false;
    }
    private boolean applyMove(int x,int y) {
        if(current!=this||window==null||terminating.get()||destroyed)return false;
        try {
            if(!window.moveTo(x,y))return false;
            publish();return true;
        } catch(RuntimeException unavailable){return false;}
    }
    /** Read the live GUI geometry on main; never infer it from a cached presentation label. */
    static Bundle position() {
        CallTryOnService value=current;
        return value==null?new Bundle():value.requestPosition();
    }
    private Bundle requestPosition() {
        if(Looper.myLooper()==main.getLooper())return applyPosition();
        long postedAt=System.nanoTime();
        FutureTask<Bundle> command=new FutureTask<>(()->System.nanoTime()-postedAt
                <TimeUnit.MILLISECONDS.toNanos(PRESENTATION_RESPONSE_MS)?applyPosition():new Bundle());
        if(!main.post(command))return new Bundle();
        try{return command.get(PRESENTATION_RESPONSE_MS,TimeUnit.MILLISECONDS);}
        catch(InterruptedException interrupted){Thread.currentThread().interrupt();}
        catch(ExecutionException|TimeoutException unavailable){ }
        command.cancel(false);main.removeCallbacks(command);return new Bundle();
    }
    private Bundle applyPosition() {
        if(current!=this||window==null||terminating.get()||destroyed)return new Bundle();
        try{return window.position();}
        catch(RuntimeException unavailable){return new Bundle();}
    }
    @Override public void onCreate() {
        super.onCreate();
        admissionGeneration=ADMISSION.current();
        // Fulfill startForegroundService before exposing this instance to Stop or
        // screen-off. Only an admitted onStartCommand can prepare a reference or open the camera.
        try {
            startCameraForeground();
        } catch (RuntimeException denied) {
            foregroundDenied();
            return;
        }
        current=this;
        NotificationManager manager=getSystemService(NotificationManager.class);
        if(manager!=null)manager.cancel("tryon",1);
        registerReceiver(screen,new IntentFilter(Intent.ACTION_SCREEN_OFF),Context.RECEIVER_NOT_EXPORTED);
    }
    @Override public int onStartCommand(Intent intent,int flags,int id) {
        if(terminating.get())return START_NOT_STICKY;
        if(intent==null){finish("stopped","Try-on stopped.","service_destroyed");return START_NOT_STICKY;}
        if(request!=null)return START_NOT_STICKY;
        if(!ADMISSION.accepted(admissionGeneration)||intent.getLongExtra("attemptGeneration",0)!=admissionGeneration){finish("stopped","Try-on cancelled before camera start.","user_stop");return START_NOT_STICKY;}
        try {
            request=TryOnController.Request.from(this,intent.getExtras());
            prepareIsland();
            journal=new CallTryOnDiagnosticRecorder(new CallTryOnDiagnosticStore(this),"shopping","preview",SystemClock::elapsedRealtime,System::currentTimeMillis);
            journal.provider(request.configuration.providerId(),request.configuration.effectiveEnvironment(this));journal.segment(1);
            if (request.matteLiveReference()) {
                detail = "Separating the host from the background…";
                journal.stage(1, "reference_matting", 0);
            }
            publish();
            prepareReference();
        } catch(RuntimeException denied){foregroundDenied();}
        return START_NOT_STICKY;
    }
    private void foregroundDenied() {
        finish("failed","Could not start the camera preview. Open Try-on and check camera permission.","foreground_service_denied");
    }
    private void prepareReference() {
        boolean matting = request.matteLiveReference();
        long deadline = SystemClock.elapsedRealtime() + (matting ? LIVE_MATTING_WAIT_MS : 30_000);
        if (request.referenceExpires > 0) deadline = Math.min(deadline, request.referenceExpires);
        final long expires = deadline;
        Runnable timeout = () -> finish("failed", "Reference image preparation timed out. Please try again.",
                matting ? "reference_matting_timeout" : "invalid_reference");
        AttemptOwner.Task preparation = owner.queue();
        ReferenceRead read = new ReferenceRead();
        FutureTask<Void> job = new FutureTask<>(() -> {
            if (!owner.begin(preparation)) return;
            try {
                RealtimeImage image = matting ? prepareLiveReference(read, expires) : read.read(this, request.reference);
                if (!main.post(() -> {
                    if (terminating.get()) { image.close(); return; }
                    if (SystemClock.elapsedRealtime() >= expires) { image.close(); timeout.run(); return; }
                    reference = image;
                    showCamera();
                })) image.close();
            } catch (Exception | OutOfMemoryError invalid) {
                main.post(() -> {
                    if (SystemClock.elapsedRealtime() >= expires) timeout.run();
                    else if (matting) finish("failed", "Could not prepare the outfit reference. Check the fal Key and connection, then try again.", "reference_matting_failed");
                    else finish("failed", "Could not read the reference image. Select the image again.", "invalid_reference");
                });
            }
        }, null);
        owner.cancellation(() -> {
            job.cancel(true);
            read.close();
        });
        main.postDelayed(timeout, Math.max(0, expires - SystemClock.elapsedRealtime()));
        network.execute(() -> {
            try { job.run(); }
            finally {
                read.close();
                owner.done(preparation);
                main.post(() -> { main.removeCallbacks(timeout); releaseIfClosed(); });
            }
        });
    }

    private RealtimeImage prepareLiveReference(ReferenceRead read, long deadline) throws Exception {
        byte[] cropped = null, matte = null;
        try {
            cropped = read.readBytes(this, request.reference, TikTokReferenceMatting.MAX_INPUT);
            read.close();
            String garment = TikTokOutfitPrompt.garmentDescription(request.prompt);
            boolean useDevkit = request.configuration.effectiveSource(this) == RealtimeCallConfiguration.Source.TAKU;
            matte = useDevkit
                    ? TikTokReferenceMatting.prepareLiveGarmentViaDevkit(this, cropped, garment, deadline)
                    : TikTokReferenceMatting.prepareLiveGarment(cropped, garment, FalKeyStore.forMatting(this).get(), deadline);
            return RealtimeImage.fromMattedPortrait(matte);
        } finally {
            if (cropped != null) Arrays.fill(cropped, (byte) 0);
            if (matte != null) Arrays.fill(matte, (byte) 0);
        }
    }
    private void prepareIsland() {
        if (request.admittedLiveOutfit) return;
        preparingIsland = new ScreenOutfitPreparation(this,
                () -> finish("stopped", "Try-on stopped.", "user_stop"),
                () -> {
                    preparingIsland = null;
                    if (window != null) window.setSystemCompact(false);
                });
        if (!preparingIsland.bind()) preparingIsland = null;
        // Replace the startup notification with attempt-scoped controls, without an island payload.
        notifiedDetail = null;
    }

    private void clearPreparingIsland() {
        if (preparingIsland == null) return;
        preparingIsland.close();
        preparingIsland = null;
    }

    private void showCamera() {
        TryOnResultWindow.dismissCurrent();
        state="waiting_camera";detail="Preparing camera…";began=SystemClock.elapsedRealtime();owner.cameraOpening();
        try {
            // Passive LIVE remains a separate experience. All explicit reviews use the same chrome.
            ShoppingIslandGeometry.Mode firstResultMode = request.admittedLiveOutfit
                    ? ShoppingIslandGeometry.Mode.FULLSCREEN : ShoppingIslandGeometry.Mode.PREVIEW;
            window=new ShoppingPreviewWindow(this,new ShoppingPreviewWindow.Actions(){
                public void cameraReady(){if(!terminating.get()&&!applying&&bridge==null)startVideo();}
                public void resultReady() {
                    if (terminating.get() || resultShown) return;
                    resultShown = true;
                    clearPreparingIsland();
                    if (!request.admittedLiveOutfit) {
                        liveIsland = ScreenOutfitIsland.available(CallTryOnService.this);
                        window.setSystemCompact(liveIsland);
                    }
                    state = "running";
                    detail = "Live try-on";
                    publish();
                }
                public void failed(String message){finish("failed","Camera preview is unavailable. Close other camera apps and try again.","camera_stopped");}
                public void presentationChanged(){if (!terminating.get()) publish();}
                public void presentationFailed(String code){CallTryOnService.this.presentationFailed(code);}
                public void close(){finish("stopped","Try-on stopped.","user_stop");}
            },true,firstResultMode);
            if (TryOnController.MEETING.equals(request.mode)) window.enableCallReview(this::applyToCall);
            if (preparingIsland != null) window.setSystemCompact(true);
            window.show();publish();
            main.postDelayed(()->{if(!terminating.get()&&!applying&&bridge==null)finish("failed","Camera did not become ready in time.","camera_wait_timeout");},25000);
        } catch(RuntimeException unavailable){finish("failed","Could not open the preview window. Check display-over-other-apps permission.","overlay_permission_required");}
    }
    private void presentationFailed(String failure) {
        finish("failed","The try-on window could not open. Camera is off. Please try again.",CallTryOnFailures.previewHostCode(failure));
    }
    /** Only the private window button reaches this method. Wait for CameraDevice.onClosed before leasing output. */
    private void applyToCall() {
        if (window == null || !window.canApplyToCall() || !TryOnController.MEETING.equals(request.mode)
                || !resultShown || checkingOutput || applying || terminating.get()
                || !ScreenOutfitFeedback.unlocked(this)) return;
        checkingOutput = true;
        CallTryOnBridge output = new CallTryOnBridge(this);
        network.execute(() -> {
            boolean ready = output.available();
            main.post(() -> {
                checkingOutput = false;
                if (terminating.get() || window == null || !window.canApplyToCall()
                        || !ScreenOutfitFeedback.unlocked(this)) return;
                if (ready) beginHandoff(output);
                else android.widget.Toast.makeText(this,
                        "Call camera unavailable. Your preview is still private.",
                        android.widget.Toast.LENGTH_LONG).show();
            });
        });
    }

    private void beginHandoff(CallTryOnBridge output) {
        if (!handoff.apply(TryOnController.MEETING.equals(request.mode), resultShown,
                ScreenOutfitFeedback.unlocked(this), !terminating.get())) return;
        applying = closingPreview = true;
        waitingForCall = true;
        lastSource = SystemClock.elapsedRealtime();
        TryOnFrameBridge local = bridge;
        bridge = null;
        if (local != null) local.stop();
        identity = null;
        state = "handoff";
        detail = "Releasing the private camera…";
        ShoppingPreviewWindow preview = window;
        window = null;
        publish();
        preview.close(() -> {
            closingPreview = false;
            owner.cameraClosed();
            if (terminating.get() || !handoff.cameraClosed()) {
                showFeedback();
                releaseIfClosed();
                return;
            }
            if (!ScreenOutfitFeedback.unlocked(this)) {
                finish("stopped", "Camera stopped.", "screen_off");
                return;
            }
            callOutput = output;
            network.execute(() -> {
                if (terminating.get()) return;
                if (!ScreenOutfitFeedback.unlocked(this)) {
                    main.post(() -> finish("stopped", "Camera stopped.", "screen_off"));
                    return;
                }
                try {
                    output.start(Math.max(1_000L, sessionLimitMs - (SystemClock.elapsedRealtime() - began)));
                    main.post(() -> {
                        if (terminating.get() || !handoff.connected()) return;
                        identity = null;
                        bridge = output;
                        state = "waiting_call";
                        detail = "Ready for your video call. Open Zoom and turn on video when you’re ready.";
                        publish();
                    });
                } catch (CallTryOnBridge.Failure failure) {
                    main.post(() -> finish("failed", "Call camera unavailable. Your look was not applied.", failure.code));
                }
            });
        });
    }

    private void stopOutput() {
        handoff.stop();
        TryOnFrameBridge previous = bridge;
        bridge = null;
        identity = null;
        if (previous != null && previous != callOutput) previous.stop();
        CallTryOnBridge output = callOutput;
        if (output == null) return;
        relayCleanup = true;
        network.execute(() -> {
            boolean restored = output.stop();
            main.post(() -> {
                handoff.restored(restored);
                relayCleanup = false;
                if (journal != null) journal.restored(restored);
                if (!restored) {
                    state = "failed";
                    detail = "Camera restoration unconfirmed. Turn off video and check camera settings.";
                    code = "recovery_required";
                    TryOnResultWindow.show(this, detail);
                }
                publish();
                releaseIfClosed();
            });
        });
    }

    private void startVideo() {
        sessionLimitMs = MAX_SESSION_MS;
        try {bridge=new LocalShoppingFrameBridge(window);bridge.start(MAX_SESSION_MS);}
        catch(CallTryOnBridge.Failure failure){finish("failed","Camera frame pipeline could not start.",failure.code);return;}
        began=SystemClock.elapsedRealtime();lastSource=began;
        state="authorizing";detail="Preparing cloud video…";publish();
        journal.stage(1,"source_ready",0);
        final long run=++revision;
        AttemptOwner.Task preparation=owner.queue();
        network.execute(()->{
            try {
                if(!owner.begin(preparation))return;
                boolean character=TryOnController.CHARACTER.equals(request.mode);
                FalRealtimeProfile profile=character?FalRealtimeProfile.CHARACTER_26:FalRealtimeProfile.LEGACY_VTON;
                String ref;
                try { ref=request.configuration.provider==RealtimeCallConfiguration.Provider.LUCY?reference.lucyCharacterDataUri():reference.dataUri; }
                catch(java.io.IOException invalid) {main.post(()->{finish("failed","Could not prepare the reference image for Lucy. Select a clearer image with a less extreme aspect ratio.","invalid_reference");});return;}
                String prompt = request.matteLiveReference() ? TikTokOutfitPrompt.LIVE_XMAX
                        : prompt(request.preparedTikTokOutfit() ? TryOnController.OUTFIT : request.mode, request.prompt);
                CallTryOnRtc.Listener listener=new CallTryOnRtc.Listener(){
                    public void onState(String value){
                        if ("live".equals(value) && devkitConnectedElapsedMs == 0) devkitConnectedElapsedMs = SystemClock.elapsedRealtime();
                        main.post(()->{if(!terminating.get()&&!resultShown&&run==revision){state=value;detail="Preparing try-on video…";publish();}});
                    }
                    public void onRemoteFrame(byte[] jpeg,int width,int height){
                        if (devkitConnectedElapsedMs == 0) devkitConnectedElapsedMs = SystemClock.elapsedRealtime();
                        TryOnFrameBridge b=bridge;CallTryOnBridge.Frame frame=identity;
                        if(terminating.get()||b==null||frame==null||b!=bridge)return;
                        try {if(b.submit(jpeg,width,height,++sequence,frame)){main.post(()->{if(!terminating.get() && b == bridge){
                            if (b == callOutput && handoff.delivered()) {
                                state = "applied"; detail = "Call outfit active. Stop to restore the original camera.";
                            }
                            outputs++;publish();}});}}
                        catch(CallTryOnBridge.Failure failure){main.post(()->finish("failed","Could not display cloud video.",failure.code));}
                    }
                    public void onDiagnostic(Map<String,Object> evidence){if(journal!=null)journal.rtc(1,evidence);}
                    public void onFailure(String failure){main.post(()->{String message=CallTryOnFailures.cloud(failure,transport==null?null:transport.diagnosticSnapshot());finish("session_limit".equals(failure)?"stopped":"failed",message,CallTryOnFailures.safeCode(failure));});}
                    public void onViduCleanup(boolean local, boolean cloud) {
                        main.post(() -> {
                            owner.cloudClosed(local);
                            if (journal != null) journal.cloudCleanup(cloud);
                            releaseIfClosed();
                        });
                    }
                    public void onCleanup(boolean confirmed){main.post(()->{
                        boolean wasPending=cleanupNeedsRetry;
                        owner.cloudClosed(confirmed);
                        cleanupNeedsRetry=!confirmed&&request.configuration.provider==RealtimeCallConfiguration.Provider.XMAX;
                        if(!cleanupNeedsRetry)main.removeCallbacks(abandonCleanup);
                        else if(!wasPending)main.postDelayed(abandonCleanup,CLEANUP_HOLD_MS);
                        if(journal!=null)journal.cloudCleanup(confirmed);
                        releaseIfClosed();
                        if(!released&&wasPending!=cleanupNeedsRetry)publish();
                    });}
                };
                String credential;
                RealtimeCallTransport prepared;
                RealtimeCallConfiguration.Source activeSource = request.configuration.effectiveSource(this);
                String activeEnvironment = request.configuration.effectiveEnvironment(activeSource);
                if (activeSource == RealtimeCallConfiguration.Source.TAKU
                        && request.configuration.provider == RealtimeCallConfiguration.Provider.LUCY) {
                    String capability = character ? "fal-lucy-2-6" : "fal-lucy2-vton";
                    journal.stage(1, "token_pending", 0);
                    TryOnDevkitClient.Lease lease = TryOnDevkitClient.startSession(this, capability, null, devkitToken);
                    if (!acceptDevkitLease(lease)) return;
                    sessionLimitMs = Math.max(1_000L, Math.min(MAX_SESSION_MS, lease.maxDurationSeconds * 1000L));
                    journal.stage(1, "token_ready", 200);
                    credential = lease.ephemeralToken;
                    prepared = new CallTryOnRtc(this, listener, profile);
                } else if (activeSource == RealtimeCallConfiguration.Source.TAKU
                        && request.configuration.provider == RealtimeCallConfiguration.Provider.XMAX) {
                    journal.stage(1, "token_pending", 0);
                    TryOnDevkitClient.Lease lease = TryOnDevkitClient.startSession(
                            this, "xmax-realtime", activeEnvironment, devkitToken);
                    if (!acceptDevkitLease(lease)) return;
                    sessionLimitMs = Math.max(1_000L, Math.min(MAX_SESSION_MS, lease.maxDurationSeconds * 1000L));
                    journal.stage(1, "token_ready", 200);
                    credential = lease.ephemeralToken;
                    XmaxCallTransport xmax = new XmaxCallTransport(
                            this, activeEnvironment, listener, true, sessionLimitMs);
                    xmax.recordReference(prompt.length(), reference.preview.getWidth(), reference.preview.getHeight());
                    prepared = xmax;
                } else if (request.configuration.provider == RealtimeCallConfiguration.Provider.LUCY) {
                    FalRealtimeTokenClient mint=new FalRealtimeTokenClient(this,profile);
                    if(!owner.cancellation(mint::cancel))return;
                    token=mint;journal.stage(1,"token_pending",0);credential=mint.mint();
                    journal.stage(1,"token_ready",token.diagnosticHttpStatus());prepared=new CallTryOnRtc(this,listener,profile);
                } else if (request.configuration.provider == RealtimeCallConfiguration.Provider.VIDU) {
                    credential = new org.taku.tryon.data.ViduKeyStore(this).get();
                    prepared = new ViduCallTransport(this, request.configuration.environment,
                            ViduSessionClient.TRY_ON, listener);
                } else {
                    credential = new XmaxKeyStore(this).get();
                    XmaxCallTransport xmax = new XmaxCallTransport(this, request.configuration.environment, listener);
                    xmax.recordReference(prompt.length(), reference.preview.getWidth(), reference.preview.getHeight());
                    prepared = xmax;
                }
                journal.stage(1,"rtc_connecting",0);
                owner.start(prepared,()->{transport=prepared;prepared.start(credential,prompt,ref);});
            } catch (TryOnDevkitClient.Failure failure) {
                main.post(() -> finish("failed", CallTryOnFailures.cloud(failure.code), CallTryOnFailures.safeCode(failure.code)));
            } catch(FalRealtimeTokenClient.Failure failure){main.post(()->{finish("failed",CallTryOnFailures.token(failure.code,failure.httpStatus),failure.code);});}
            catch(Exception failure){main.post(()->{finish("failed","Could not prepare cloud video. Check model settings and connection diagnostics.","rtc_start_failed");});}
            finally {owner.done(preparation);main.post(this::releaseIfClosed);}
        });
        frames.scheduleWithFixedDelay(()->{
            if(terminating.get())return;
            try {
                TryOnFrameBridge b=bridge;if(b==null)return;
                CallTryOnBridge.Frame previous = identity;
                CallTryOnBridge.Frame frame=b.source(previous==null?-1:previous.sequence);
                if(frame!=null && b==bridge && !terminating.get()){
                    if (b == callOutput) {
                        if (previous != null && !previous.sameIdentity(frame)) {
                            main.post(() -> finish("stopped", "The call camera changed.", "user_stop"));
                            return;
                        }
                        waitingForCall = false;
                    }
                    identity=frame;lastSource=SystemClock.elapsedRealtime();RealtimeCallTransport t=transport;if(t!=null){t.sendFrame(frame.jpeg,frame.width,frame.height,frame.copiedNs);inputs++;}}
            }catch(Exception failure){main.post(()->finish("failed","Camera video could not continue.","input_frame_failed"));}
        },0,66,TimeUnit.MILLISECONDS);
        main.post(tick);
    }
    private final Runnable tick=new Runnable(){public void run(){
        if(terminating.get())return;
        long now=SystemClock.elapsedRealtime();
        if(now-began>=sessionLimitMs){finish("stopped","The preview ended.","session_limit");return;}
        if(now-lastSource>(waitingForCall ? 30000 : 8000)){finish("failed","Camera stopped providing frames.","camera_stalled");return;}
        publish();main.postDelayed(this,1000);
    }};
    static String prompt(String mode,String custom) {
        String base=TryOnController.CHARACTER.equals(mode)
                ? "Transfer the character's costume and accessories only. Preserve the live person's identity, face, pose, expressions, hand movements, framing and background."
                : "Use the reference image as the clothing reference. Change only clothing and worn accessories. Preserve the live person's exact face, hair, body and hand movements, framing and background.";
        return custom.isEmpty()?base:custom+"\n"+base;
    }
    private void finish(String next,String message,String failure) {
        if(!terminating.compareAndSet(false,true))return;
        clearPreparingIsland();
        state=next;detail=message;code=failure;++revision;
        main.removeCallbacks(tick);frames.shutdownNow();
        owner.close();
        stopOutput();
        completeDevkitLeaseIfNeeded();
        transport=null;
        if(journal!=null)journal.finish("stopped",next,failure,inputs,outputs,0);
        if (window != null) window.close(() -> {
            owner.cameraClosed();
            if (journal != null) journal.restored(true);
            showFeedback();
            releaseIfClosed();
        }); else if (!closingPreview) {
            owner.cameraClosed();
            showFeedback();
        }
        publish();releaseIfClosed();
        main.removeCallbacks(verifyIsland);
        stopForeground(STOP_FOREGROUND_REMOVE);
    }
    private boolean acceptDevkitLease(TryOnDevkitClient.Lease lease) {
        // startSession can return after finish has already checked for a lease.
        // Publish first, then recheck stop. Both paths settle on the main thread.
        devkitLease = lease;
        if (!terminating.get()) return true;
        main.post(this::completeDevkitLeaseIfNeeded);
        return false;
    }

    private void completeDevkitLeaseIfNeeded() {
        TryOnDevkitClient.Lease lease = devkitLease;
        if (lease == null || !devkitCompleted.compareAndSet(false, true)) return;
        devkitLease = null;
        boolean connected = devkitConnectedElapsedMs > 0 || resultShown || outputs > 0;
        String finalStatus = connected ? "completed" : "connect_failed";
        long started = devkitConnectedElapsedMs > 0 ? devkitConnectedElapsedMs : began;
        int durationSec = connected && started > 0
                ? (int) Math.max(1L, Math.min(sessionLimitMs / 1000L, (SystemClock.elapsedRealtime() - started + 999L) / 1000L))
                : 0;
        Context appContext = getApplicationContext();
        Thread settler = new Thread(() -> TryOnDevkitClient.completeSession(appContext, lease.leaseId, finalStatus, durationSec),
                "tryon-devkit-complete");
        settler.setDaemon(true);
        settler.start();
    }

    private void showFeedback() {
        if (request != null && ScreenOutfitReference.isScreen(request.reference)) {
            if (applying) {
                ScreenOutfitReference.discard(request.reference);
                if ("failed".equals(state)) TryOnResultWindow.show(this, detail);
            } else ScreenOutfitFeedback.finished(this, request.reference, request.referenceExpires, state, code);
        } else if ("failed".equals(state)) TryOnResultWindow.show(this, detail);
    }
    private void releaseIfClosed() {
        if(released||!terminating.get()||relayCleanup||!owner.closed())return;
        released=true;
        if(reference!=null){reference.close();reference=null;}
        publish();
        if(destroyed)releaseAdmission();else stopSelf();
    }
    /**
     * The provider never confirmed cleanup within CLEANUP_HOLD_MS (a revoked key, a rejected request):
     * stop holding the admission. The transport keeps retrying, the provider ends the session at its
     * own limit, and diagnostics keep the unconfirmed result.
     */
    private final Runnable abandonCleanup=()->{
        if(released||!cleanupNeedsRetry)return;
        owner.cloudAbandoned();cleanupNeedsRetry=false;
        releaseIfClosed();
        if(!released)publish();
    };
    private void releaseAdmission() {
        if(current==this)current=null;
        ADMISSION.release(admissionGeneration);
    }
    // A delayed button or content tap must not stop or expand a later attempt.
    private PendingIntent islandAction(String action) {
        Intent intent = new Intent(this, TryOnActionReceiver.class).setAction(action)
                .setIdentifier(islandSession);
        return PendingIntent.getBroadcast(this, 404, intent, PendingIntent.FLAG_IMMUTABLE);
    }

    static void islandAction(String session, String action) {
        CallTryOnService value = current;
        if (value == null || !value.islandSession.equals(session) || value.terminating.get()) return;
        if ("stop".equals(action)) value.finish("stopped", "Try-on stopped.", "user_stop");
        else if ("expand".equals(action) && value.resultShown) value.applyPresentation("expand");
    }

    private PendingIntent expandAction() {
        return PendingIntent.getBroadcast(this,403,new Intent(this,TryOnActionReceiver.class).setAction("expand"),PendingIntent.FLAG_UPDATE_CURRENT|PendingIntent.FLAG_IMMUTABLE);
    }
    private void startCameraForeground() {
        NotificationManager manager=getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(ScreenOutfitIsland.CHANNEL,"Try-on camera",NotificationManager.IMPORTANCE_LOW));
        startForeground(ScreenOutfitIsland.ID,cameraNotification(null),ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA);
        foregroundStarted=true;notifiedDetail=detail;
    }
    /** Camera controls stay available during preparation. Only minimized Live uses this island. */
    private Notification cameraNotification(String label) {
        boolean screen = request != null && !request.admittedLiveOutfit;
        PendingIntent stop = screen ? islandAction("stop") : stopAction();
        PendingIntent expand = applying
                ? PendingIntent.getActivity(this, 405, new Intent(this, TryOnActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
                : screen ? islandAction("expand") : expandAction();
        Notification.Builder builder = new Notification.Builder(this, ScreenOutfitIsland.CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle("Taku Live Try-On").setContentText(detail)
                .setStyle(new Notification.BigTextStyle().bigText(detail)).setOngoing(true).setOnlyAlertOnce(true)
                .setVisibility(Notification.VISIBILITY_PRIVATE).setContentIntent(expand)
                .addAction(new Notification.Action.Builder(null, "Stop try-on", stop).build());
        if (screen) builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        if (label != null) builder.addExtras(ScreenOutfitIsland.extras(this, label, stop, expand, applying));
        return builder.build();
    }

    private void notifyCamera(String label) {
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager == null) throw new IllegalStateException("notifications_unavailable");
        manager.notify(ScreenOutfitIsland.ID, cameraNotification(label));
        if (label == null) main.removeCallbacks(verifyIsland);
        else if (notifiedIsland == null) main.postDelayed(verifyIsland, 1_200);
        notifiedDetail = detail;
        notifiedIsland = label;
    }
    // The notification pipeline runs asynchronously. Check once per entry into compact mode,
    // never on video frames or countdown ticks. A dismissed but valid island stays dismissed.
    private final Runnable verifyIsland = () -> {
        if (current != this || terminating.get() || notifiedIsland == null || !liveIsland) return;
        if (ScreenOutfitIsland.rejected(this)) {
            liveIsland = false;
            if (window != null) window.setSystemCompact(false);
            publish();
        }
    };

    private PendingIntent stopAction() {
        return PendingIntent.getBroadcast(this,402,new Intent(this,TryOnActionReceiver.class).setAction("stop"),PendingIntent.FLAG_UPDATE_CURRENT|PendingIntent.FLAG_IMMUTABLE);
    }
    private void publish() {
        boolean active=!terminating.get();long remaining=began==0?(sessionLimitMs/1000L):Math.max(0,(sessionLimitMs-(SystemClock.elapsedRealtime()-began)+999)/1000);
        String statusDetail=cleanupNeedsRetry&&!active
                ? detail+"\nCloud cleanup is pending. Retrying automatically. Tap Stop to retry now."
                : detail;
        String presentation = active && window != null ? window.presentation() : "closed";
        Snapshot previous = last;
        last = new Snapshot(state, statusDetail, code, active, remaining, inputs, outputs, presentation);
        // Window chrome only consumes the countdown and state. Frame counters remain live in status.
        if (window != null && active && (!previous.active || previous.remainingSeconds != remaining
                || !previous.state.equals(state) || !previous.presentation.equals(presentation))) window.render(last);
        if(journal!=null&&active)journal.progress(applying ? "call" : "preview",state,inputs,outputs,0);
        if (!active || !foregroundStarted) return;
        String label = liveIsland ? ScreenOutfitStatus.label(resultShown, presentation, remaining) : null;
        if (liveIsland && applying) label = "applied".equals(state) ? "Call look" : "Waiting…";
        else if (label != null && TryOnController.MEETING.equals(request.mode)) label = label.replace("Live", "Private");
        if (Objects.equals(label, notifiedIsland) && ((!applying && label != null) || detail.equals(notifiedDetail))) return;
        try {
            notifyCamera(label);
        } catch (RuntimeException rejected) {
            liveIsland = false;
            if (window != null && preparingIsland == null) window.setSystemCompact(false);
            try { notifyCamera(null); } catch (RuntimeException ignored) { /* foreground already started */ }
        }
    }
    private final BroadcastReceiver screen=new BroadcastReceiver(){public void onReceive(Context context,Intent intent){finish("stopped","Screen off. Camera stopped.","screen_off");}};
    @Override public IBinder onBind(Intent intent){return null;}
    @Override public void onDestroy(){
        destroyed=true;
        finish("stopped","Try-on stopped.","service_destroyed");
        try{unregisterReceiver(screen);}catch(RuntimeException ignored){}
        network.shutdown();frames.shutdownNow();
        if(owner.closed()&&!relayCleanup)releaseAdmission();
        // An unfinished XMax owner must remain reachable so Stop can expedite cleanup.
        else if(current==this&&(request==null||request.configuration.provider!=RealtimeCallConfiguration.Provider.XMAX))current=null;
        super.onDestroy();
    }
}
