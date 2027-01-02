// Character voice ticket entry; camera, transport and cleanup remain owned by the shared controller.
package org.taku.tryon.realtime;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import java.io.ByteArrayInputStream;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import org.agentos.design.TakuButtonHierarchy;
import org.agentos.design.TakuDialog;
import org.taku.cosplay.api.CosplayContract;
import org.taku.tryon.data.FalKeyStore;

/** Ticket only. An exported Intent alone can never authorize camera/cloud generation. */
public final class DirectCosplayActivity extends Activity {
    private static final long MATTING_WAIT_MS = 25_000L;
    private static final String EXPIRED = "Character request expired before startup. Ask again from the current image.";
    private static final String NOT_READY = "Character preview is not ready. Check model settings and ask again.";
    private static final String IMPORT_BUSY = "Another reference is being prepared. Please wait.";
    private static final String REFERENCE_CHANGED = "The reference image changed. Return to the image and ask again.";
    private static final AtomicReference<MattingJob> ACTIVE_PREPARATION = new AtomicReference<>();
    private final Handler main=new Handler(Looper.getMainLooper());
    private final ExecutorService work=Executors.newSingleThreadExecutor();
    private TakuDialog failureDialog, preparingDialog;
    private MattingJob preparing;
    private Future<?> preparingWorker;
    private Runnable queuedImport;
    private String pendingFailure;
    private boolean consumed,resumed,closed,started,handedOff,destroyed;
    private String ticket;
    private long deadline;
    private final Runnable mattingTimeout = () -> fail("Preparing the outfit reference timed out. Ask again from the current image.");
    @Override public void onCreate(Bundle saved){
        super.onCreate(saved);showPreparingWindow();
        Intent intent=getIntent();
        try{Bundle values=intent.getExtras();
            if(saved!=null||intent.getData()!=null||intent.getClipData()!=null||intent.getType()!=null||intent.getSelector()!=null
                    ||values==null||values.size()!=1||!(values.get(CosplayContract.EXTRA_TICKET) instanceof String))throw new IllegalArgumentException();
            ticket=values.getString(CosplayContract.EXTRA_TICKET);intent.removeExtra(CosplayContract.EXTRA_TICKET);
            if(!CosplayPolicy.validTicket(ticket))throw new IllegalArgumentException();
        }catch(RuntimeException invalid){fail("This request expired. Return to the image and ask again.");}
    }
    private void showPreparingWindow(){
        // Retain the foreground lifecycle lease until the same existing camera-window ACK.
        // Normal preparation has no page, text, or touch target over the original video.
        View bridge=new View(this);
        bridge.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        setContentView(bridge);
        getWindow().setBackgroundDrawableResource(android.R.color.transparent);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL|WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE);
        getWindow().setGravity(Gravity.TOP|Gravity.LEFT);
        getWindow().setLayout(1,1);
    }
    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        TryOnController.visible(true);
        if (closed) {
            if (pendingFailure == null) finish();
            else showFailureDialog();
            return;
        }
        if (consumed) return;
        consumed = true;
        CosplayRequestStore.Request request = CosplayRequestStore.take(ticket, SystemClock.elapsedRealtime());
        ticket = null;
        if (request == null) {
            fail(NOT_READY);
            return;
        }
        byte[] screenshot = request.jpeg();
        deadline = Math.min(request.invokedAtElapsedMs() + CosplayContract.MAX_INVOCATION_AGE_MS,
                request.capturedAtElapsedMs() + CosplayContract.MAX_CAPTURE_AGE_MS);
        RealtimeCallConfiguration selected = TryOnController.configuration(this, TryOnController.CHARACTER);
        if (!CosplayPolicy.TARGET_CHARACTER.equals(request.target()) || !unlocked() || !previewReady(selected)) {
            Arrays.fill(screenshot, (byte) 0);
            fail(NOT_READY);
            return;
        }
        if (SystemClock.elapsedRealtime() >= deadline) {
            Arrays.fill(screenshot, (byte) 0);
            fail(EXPIRED);
            return;
        }
        if (selected.provider == RealtimeCallConfiguration.Provider.XMAX) {
            if (!selected.canPrepareReference(this, true)) {
                Arrays.fill(screenshot, (byte) 0);
                fail("Check your selected account or fal matting key in AI try-on, then ask again from the current image.");
                return;
            }
            prepareXMax(screenshot, selected, request.sourcePackage());
            return;
        }
        if (!ReferenceImport.begin()) {
            Arrays.fill(screenshot, (byte) 0);
            fail(IMPORT_BUSY);
            return;
        }
        // ReferenceImport.begin() is held from here: the job releases it when it runs. A job that
        // never runs (dropped by onDestroy, or refused by the executor) is aborted instead.
        queuedImport = () -> {
            final Bundle imported;
            try {
                imported = ReferenceImport.write(this, new ByteArrayInputStream(screenshot), deadline);
            } finally {
                Arrays.fill(screenshot, (byte) 0);
            }
            main.post(() -> startImported(imported, selected, null));
        };
        try {
            work.execute(queuedImport);
        } catch (RejectedExecutionException refused) {
            queuedImport = null;
            Arrays.fill(screenshot, (byte) 0);
            ReferenceImport.abort();
            fail(NOT_READY);
        }
    }

    private void prepareXMax(byte[] screenshot, RealtimeCallConfiguration selected, String sourcePackage) {
        long expires = Math.min(deadline, SystemClock.elapsedRealtime() + MATTING_WAIT_MS);
        MattingJob job = new MattingJob(this, screenshot, selected, expires, sourcePackage);
        if (!ACTIVE_PREPARATION.compareAndSet(null, job)) {
            job.cancel();
            fail(IMPORT_BUSY);
            return;
        }
        preparing = job;
        preparingDialog = statusDialog("Preparing outfit reference",
                "Separating the character from the background…", "Cancel", this::cancelAndFinish);
        preparingDialog.confirmButton.setHierarchy(TakuButtonHierarchy.SECONDARY);
        preparingDialog.setCanceledOnTouchOutside(false);
        preparingDialog.show();
        main.postDelayed(mattingTimeout, Math.max(0, expires - SystemClock.elapsedRealtime()));
        preparingWorker = work.submit(() -> processXMax(job));
    }

    private void processXMax(MattingJob job) {
        byte[] screenshot = job.takeScreenshot();
        if (screenshot == null) return;
        byte[] matte = null;
        Bundle imported = null;
        String failure = null;
        try {
            if (canPrepare(job)) {
                long originalRevision = TryOnController.draft(this, null).getLong("revision");
                boolean useDevkit = job.configuration.effectiveSource(this) == RealtimeCallConfiguration.Source.TAKU;
                if (canPrepare(job)) {
                    matte = useDevkit
                            ? TikTokReferenceMatting.prepareViaDevkit(this, screenshot, job.expires, job.sourcePackage)
                            : TikTokReferenceMatting.prepare(screenshot, FalKeyStore.forMatting(this).get(), job.expires, job.sourcePackage);
                }
                if (matte == null || matte.length == 0 || matte.length > ReferenceImport.MAX_INPUT_BYTES) {
                    failure = "Could not prepare the outfit reference. Ask again from the current image.";
                } else imported = importPrepared(job, matte, originalRevision);
            }
        } catch (Exception | OutOfMemoryError unavailable) {
            failure = "Could not prepare the outfit reference. Check your fal matting key or connection, then ask again.";
        } finally {
            Arrays.fill(screenshot, (byte) 0);
            if (matte != null) Arrays.fill(matte, (byte) 0);
        }
        Bundle result = imported;
        String message = failure;
        if (!job.cancelled) main.post(() -> finishPreparation(job, result, message));
    }

    private Bundle importPrepared(MattingJob job, byte[] matte, long originalRevision) {
        synchronized (TryOnController.class) {
            if (!canPrepare(job)) return null;
            if (TryOnController.draft(this, null).getLong("revision") != originalRevision)
                return TryOnController.result(false, "reference_changed");
            if (!ReferenceImport.begin()) return TryOnController.result(false, "reference_import_busy");
            if (canPrepare(job)) return ReferenceImport.write(this, new ByteArrayInputStream(matte), deadline);
            ReferenceImport.abort();
            return null;
        }
    }

    private boolean canPrepare(MattingJob job) {
        return !job.cancelled && SystemClock.elapsedRealtime() < job.expires && unlocked()
                && previewReady(job.configuration);
    }

    private void finishPreparation(MattingJob job, Bundle imported, String failure) {
        if (preparing != job || !resumed || closed || destroyed) return;
        if (job.cancelled) {
            cancelAndFinish();
        } else if (SystemClock.elapsedRealtime() >= job.expires) {
            mattingTimeout.run();
        } else if (!unlocked() || !previewReady(job.configuration)
                || !job.configuration.canPrepareReference(this, true)) {
            fail(NOT_READY);
        } else if (imported == null) {
            fail(failure == null ? "Could not prepare the outfit reference. Ask again from the current image." : failure);
        } else {
            startImported(imported, job.configuration, job);
        }
    }

    private boolean previewReady(RealtimeCallConfiguration selected) {
        RealtimeCallConfiguration current = TryOnController.configuration(this, TryOnController.CHARACTER);
        return current.provider == selected.provider && current.source == selected.source && current.environment.equals(selected.environment)
                && LegacyCosplayGateway.ready(this) && !LegacyCosplayGateway.voiceOnly(this);
    }

    private void startImported(Bundle imported, RealtimeCallConfiguration selected, MattingJob job) {
        if (closed || !resumed) return;
        if (!unlocked() || SystemClock.elapsedRealtime() >= deadline) { fail(EXPIRED); return; }
        if (!imported.getBoolean("ok")) {
            fail(switch (imported.getString("code", "")) {
                case "reference_changed" -> REFERENCE_CHANGED;
                case "reference_import_busy" -> IMPORT_BUSY;
                default -> "Could not prepare the character image. Ask again from the current image.";
            });
            return;
        }
        synchronized (TryOnController.class) {
            if (job != null && job.cancelled) { cancelAndFinish(); return; }
            if (!unlocked() || SystemClock.elapsedRealtime() >= deadline) { fail(EXPIRED); return; }
            if (job != null && SystemClock.elapsedRealtime() >= job.expires) { mattingTimeout.run(); return; }
            Bundle current = TryOnController.draft(this, null);
            if (!current.getBoolean("ok") || current.getLong("revision") != imported.getLong("revision")
                    || !current.getString("referenceUri", "").equals(imported.getString("referenceUri", ""))
                    || current.getLong("referenceExpires") != deadline || imported.getLong("referenceExpires") != deadline) {
                fail(REFERENCE_CHANGED);
                return;
            }
            if (!previewReady(selected)) { fail(NOT_READY); return; }
            boolean preparedTikTok = job != null;
            Bundle draft = new Bundle();
            draft.putString("mode", TryOnController.CHARACTER);
            draft.putString("prompt", preparedTikTok ? TikTokOutfitPrompt.CUSTOM
                    : "Transfer only the reference character's outfit and worn accessories to the live person. Preserve the live person's face, hair, skin, identity and body. Do not copy the reference person's face or hair. These outfit-only constraints take priority over the general target-character description.");
            Bundle result = TryOnController.draft(this, draft);
            if (result.getBoolean("ok")) {
                if (job != null && job.cancelled) { cancelAndFinish(); return; }
                result = preparedTikTok ? TryOnController.startPreparedTikTokOutfit(this)
                        : TryOnController.start(this, new Bundle());
            }
            if (!result.getBoolean("ok")) { fail(TryOnFeedback.message(result.getString("code", "unavailable"))); return; }
            if (job != null && endPreparation()) {
                // A Stop may arrive from Binder between the last check and service admission.
                // Cancel this exact admission on the UI thread before Android can deliver its start.
                CallTryOnService.cancelStartup(result.getLong("attemptGeneration"));
                cancelAndFinish();
                return;
            }
            started = true;
            main.post(check);
        }
    }

    private void cancelAndFinish() {
        closed = true;
        endPreparation();
        finish();
    }

    static boolean referencePreparing() {
        MattingJob job = ACTIVE_PREPARATION.get();
        return job != null && !job.cancelled;
    }

    static void cancelActivePreparation() {
        MattingJob job = ACTIVE_PREPARATION.get();
        if (job == null) return;
        job.cancel();
        job.owner.main.post(() -> {
            if (job.owner.preparing == job) job.owner.cancelAndFinish();
        });
    }

    private boolean endPreparation() {
        MattingJob job = preparing;
        if (job == null) return false;
        ACTIVE_PREPARATION.compareAndSet(job, null);
        boolean wasCancelled = job.cancel();
        preparing = null;
        if (preparingWorker != null) preparingWorker.cancel(true);
        preparingWorker = null;
        main.removeCallbacks(mattingTimeout);
        TakuDialog dialog = preparingDialog;
        preparingDialog = null;
        if (dialog != null) dialog.dismiss();
        return wasCancelled;
    }

    private static final class MattingJob {
        final DirectCosplayActivity owner;
        final RealtimeCallConfiguration configuration;
        final long expires;
        final String sourcePackage;
        volatile boolean cancelled;
        private byte[] pendingScreenshot;

        MattingJob(DirectCosplayActivity owner, byte[] screenshot, RealtimeCallConfiguration configuration, long expires, String sourcePackage) {
            this.owner = owner;
            pendingScreenshot = screenshot;
            this.configuration = configuration;
            this.expires = expires;
            this.sourcePackage = sourcePackage;
        }

        synchronized byte[] takeScreenshot() {
            byte[] screenshot = pendingScreenshot;
            pendingScreenshot = null;
            return screenshot;
        }

        synchronized boolean cancel() {
            boolean wasCancelled = cancelled;
            cancelled = true;
            if (pendingScreenshot != null) Arrays.fill(takeScreenshot(), (byte) 0);
            return wasCancelled;
        }
    }
    private final Runnable check=new Runnable(){public void run(){
        if(closed||handedOff)return;
        CallTryOnService.Snapshot state=CallTryOnService.snapshot();
        if(state.active&&!"starting".equals(state.state)){handedOff=true;finish();return;}
        if(!CallTryOnService.busy()){fail(state.detail);return;}
        if(SystemClock.elapsedRealtime()>=deadline){TryOnController.stop(DirectCosplayActivity.this);fail("Character request expired before camera startup.");return;}
        main.postDelayed(this,100);
    }};
    private boolean unlocked(){KeyguardManager keyguard=getSystemService(KeyguardManager.class);PowerManager power=getSystemService(PowerManager.class);
        return power!=null&&power.isInteractive()&&keyguard!=null&&!keyguard.isKeyguardLocked();}
    private void fail(String value){
        if(closed||destroyed)return;
        closed=true;pendingFailure=value==null||value.isBlank()?"Could not start character preview. Return to the image and ask again.":value;
        endPreparation();main.removeCallbacksAndMessages(null);showFailureDialog();
    }
    private void showFailureDialog(){
        // Invalid creation-time envelopes wait only for the first safe resumed frame.
        // Pausing clears the outcome, so a late callback cannot reopen a background Activity.
        if(pendingFailure==null||!resumed||destroyed||isFinishing()||isDestroyed()||failureDialog!=null)return;
        failureDialog = statusDialog("Couldn’t start try-on", pendingFailure, "Close", this::finish);
        failureDialog.show();
    }
    private TakuDialog statusDialog(String title, String message, String label, Runnable action) {
        TakuDialog dialog = new TakuDialog(this);
        dialog.setGlass(true);
        // These are single-action status messages. Back follows the same path as the button.
        dialog.setContent(title, message, "", label, action);
        dialog.cancelButton.setVisibility(View.GONE);
        dialog.setOnCancelListener(ignored -> action.run());
        return dialog;
    }
    private void dismissFailureDialog(){
        TakuDialog previous=failureDialog;failureDialog=null;
        if(previous!=null)previous.dismiss();
    }
    @Override protected void onPause(){resumed=false;pendingFailure=null;endPreparation();dismissFailureDialog();TryOnController.visible(false);if(!handedOff){closed=true;if(started)TryOnController.stop(this);CosplayRequestStore.discard(ticket);ticket=null;}super.onPause();}
    @Override protected void onDestroy(){destroyed=true;closed=true;pendingFailure=null;endPreparation();dismissFailureDialog();CosplayRequestStore.discard(ticket);main.removeCallbacksAndMessages(null);
        for(Runnable dropped:work.shutdownNow())if(dropped==queuedImport)ReferenceImport.abort();
        super.onDestroy();}
}
