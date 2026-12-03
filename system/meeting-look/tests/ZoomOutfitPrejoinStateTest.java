// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

/** Actual production confirmation gate plus the existing camera-handoff state machine. */
public final class ZoomOutfitPrejoinStateTest {
    private static int checks;
    private static void check(boolean value, String label) {
        checks++; if (!value) throw new AssertionError(label);
    }
    private static void display(ZoomOutfitPrejoinState look, long generation) {
        check(look.acceptedFrame(generation, 1, 1_100), "a genuine bridge return is recorded");
        check(!look.ready(generation), "an accepted frame without UI acknowledgement is never ready");
        check(look.acquireFrame(generation, 1, 1_100, 1_120), "the getter reserves the actual delivered frame");
        check(look.displayedFrame(generation, 1, 1_150), "the actual displayed result acknowledges its exact fresh receipt");
    }
    public static void main(String[] args) {
        CallTryOnState media = new CallTryOnState();
        long epoch = media.begin(1_000, true);
        ZoomOutfitPrejoinState look = new ZoomOutfitPrejoinState(epoch);
        check(!look.ready(epoch) && !look.confirm(epoch), "opening a preview is not generated output or confirmation");
        check(!look.mayHandoff(epoch), "unconfirmed look cannot leave for Zoom");
        check(media.source(epoch, 1_100) && media.startCloud(epoch, 1_100), "real source admits existing bounded preview phase");
        check(!look.ready(epoch), "connected cloud still does not imply a returned image");
        look.acceptedFrame(epoch - 1, 1, 1_100);
        check(!look.ready(epoch), "late frames from a retired generation do not unlock confirmation");
        check(look.acceptedFrame(epoch, 1, 1_100), "current model return is accepted");
        check(!look.ready(epoch) && !look.confirm(epoch), "decoder failure or no rendered UI ACK cannot enable confirmation");
        check(!look.displayedFrame(epoch, 1, 1_110), "an accepted but never delivered frame cannot be acknowledged");
        check(!look.acquireFrame(epoch, 2, 1_100, 1_120), "the getter cannot reserve an invented sequence");
        check(!look.acquireFrame(epoch, 1, 1_099, 1_120), "the getter must bind the actual accepted receipt timestamp");
        check(look.acquireFrame(epoch, 1, 1_100, 1_120), "getter delivers the current result without marking it displayed");
        check(!look.displayedFrame(epoch - 1, 1, 1_120), "a stale generation cannot acknowledge a displayed image");
        check(!look.displayedFrame(epoch, 2, 1_120), "an unrelated sequence cannot acknowledge a displayed image");
        check(!look.displayedFrame(epoch, 1, 1_099), "future frame timestamps cannot unlock readiness");
        check(look.displayedFrame(epoch, 1, 1_150), "only the actual displayed returned frame enables readiness");
        check(look.ready(epoch) && !look.confirmed(epoch), "rendered result makes look ready, never automatically confirmed");
        check(!look.confirm(epoch - 1), "stale confirmation callback cannot confirm this run");
        check(look.confirm(epoch) && look.confirmed(epoch), "explicit confirmation records only this generation");
        check(media.phase().equals("preview") && !media.handoffWaiting(), "confirmation alone does not open Zoom or release camera");
        check(look.mayHandoff(epoch), "confirmed current look permits a separate Open Zoom action");
        check(media.beginHandoff(epoch, 1_200) && look.beginHandoff(epoch), "explicit Open Zoom begins ordered handoff");
        check(!look.beginHandoff(epoch), "double Open Zoom cannot consume a second handoff");
        check(look.handoffAdmitted(epoch), "the same confirmed generation survives transport retirement");
        check(!media.completeHandoff(epoch, 1_250), "camera handoff cannot skip restoration receipt");
        check(!media.confirmRestore(epoch, media.segment(), false), "failed restore cannot be called complete");
        check(media.confirmRestore(epoch, media.segment(), true), "exact retired bridge restoration is acknowledged");
        check(media.completeHandoff(epoch, 1_300), "UI completes only after its CameraDevice.onClosed");
        check(media.waitingRemaining(1_300) == 25_000, "user receives the existing bounded Zoom camera opening interval");
        check(media.source(epoch, 1_500) && media.startCloud(epoch, 1_500), "official Zoom source starts the call phase only after ownership transfer");
        check(media.cloudRemaining(1_600) == 59_900, "call phase reuses the existing finite cloud budget");
        check(media.stop(epoch), "explicit stop retires the exact media run");
        look.close(epoch); look.acceptedFrame(epoch, 2, 2_000);
        check(!look.confirm(epoch) && !look.handoffAdmitted(epoch), "late output after stop cannot reopen or confirm a run");

        long nextEpoch = media.begin(3_000, true);
        ZoomOutfitPrejoinState edited = new ZoomOutfitPrejoinState(nextEpoch);
        display(edited, nextEpoch); check(edited.confirm(nextEpoch), "a new generation can be explicitly confirmed");
        edited.draftChanged(nextEpoch);
        check(!edited.ready(nextEpoch) && !edited.confirmed(nextEpoch), "editing invalidates both the old displayed readiness and its confirmation");
        check(!edited.acceptedFrame(nextEpoch, 2, 1_300), "a changed draft rejects old-model receipts");
        check(!edited.displayedFrame(nextEpoch, 1, 1_350), "a changed draft rejects even an earlier displayed result ACK");
        check(!edited.confirm(nextEpoch) && !edited.mayHandoff(nextEpoch), "more old frames cannot reconfirm a changed draft");
        edited.close(nextEpoch); media.stop(nextEpoch);

        long newest = media.begin(4_000, true);
        ZoomOutfitPrejoinState fresh = new ZoomOutfitPrejoinState(newest);
        display(fresh, newest); fresh.close(nextEpoch);
        check(fresh.ready(newest), "a retired generation's close cannot stop a different look");
        check(!fresh.confirm(nextEpoch) && fresh.confirm(newest), "new look requires its own exact confirmation generation");
        media.source(newest, 4_100); media.startCloud(newest, 4_100);
        check(media.beginHandoff(newest, 4_200) && fresh.beginHandoff(newest), "fresh confirmed look begins at most one handoff");
        media.confirmRestore(newest, media.segment(), true);
        check(!media.completeHandoff(newest, 30_000), "expired prepare callback cannot open Zoom");
        fresh.close(newest); media.stop(newest);

        ZoomOutfitPrejoinState unrendered = new ZoomOutfitPrejoinState(99);
        check(unrendered.acceptedFrame(99, 1, 10_000), "a current result can wait for the renderer");
        check(unrendered.acquireFrame(99, 1, 10_000, 10_100), "renderer acquires a fresh result lease");
        check(!unrendered.displayedFrame(99, 1, 12_001) && !unrendered.confirm(99), "expired receipt cannot acknowledge a slow/failed renderer");
        check(unrendered.acceptedFrame(99, 2, 12_100), "a fresh later image replaces the expired receipt");
        check(unrendered.acquireFrame(99, 2, 12_100, 12_110), "renderer acquires the exact new frame");
        check(!unrendered.displayedFrame(99, 1, 12_150), "replaced cache sequence cannot unlock confirmation");
        check(unrendered.acceptedFrame(99, 3, 12_120), "a live remote frame arrives while the delivered image is decoding");
        check(!unrendered.displayedFrame(99, 3, 12_150), "a new but not delivered frame cannot steal the display acknowledgement");
        check(unrendered.displayedFrame(99, 2, 12_150), "fresh current result can be acknowledged");
        check(!unrendered.displayedFrame(99, 2, 12_151), "a successful display lease is consumed exactly once");
        check(unrendered.ready(99), "valid display readiness is retained independently of subsequent frame cadence");
        check(!unrendered.acquireFrame(99, 2, 12_100, 12_160), "an arbitrary older accepted result cannot be newly acquired");
        check(!unrendered.acceptedFrame(99, 1, 12_200), "out-of-order old frames cannot replace the displayed receipt");

        ZoomOutfitPrejoinState superseded = new ZoomOutfitPrejoinState(100);
        superseded.acceptedFrame(100, 1, 20_000); superseded.acquireFrame(100, 1, 20_000, 20_010);
        superseded.acceptedFrame(100, 2, 20_020); superseded.acquireFrame(100, 2, 20_020, 20_030);
        check(!superseded.displayedFrame(100, 1, 20_040), "a second getter acquisition replaces the single outstanding lease");
        check(superseded.displayedFrame(100, 2, 20_040), "only the latest getter acquisition remains acknowledgeable");

        byte[] encoded = {(byte)255, (byte)216, (byte)255, (byte)217};
        ZoomOutfitResultFrame result = new ZoomOutfitResultFrame(encoded, 99, 3, 640, 480, 15_000);
        encoded[0] = 0;
        check((result.jpeg[0] & 255) == 255, "queued model bytes cannot mutate the cached result");
        ZoomOutfitResultFrame resultCopy = result.copy(); resultCopy.jpeg[0] = 0;
        check((result.jpeg[0] & 255) == 255, "the renderer receives a defensive result copy");
        check(result.fresh(17_000) && !result.fresh(17_001) && !result.fresh(14_999), "result retention is bounded to two monotonic seconds");
        boolean rejected = false;
        try { new ZoomOutfitResultFrame(new byte[ZoomOutfitResultFrame.MAX_JPEG + 1], 99, 3, 640, 480, 15_000); }
        catch (IllegalArgumentException expected) { rejected = true; }
        check(rejected, "oversized result pixels cannot enter the transient UI cache");

        String id = CallTryOnRequest.putZoomOutfitPrejoin("A navy suit for an interview", null, 50_000);
        CallTryOnRequest request = CallTryOnRequest.take(id, 50_001);
        check(request != null && request.zoomOutfitPrejoin && !request.zoomCharacter && request.environment == null,
                "outfit mode is distinct from character and preserves provider selection");
        check(CallTryOnRequest.take(id, 50_002) == null, "preview start capability is one-shot");
        String expired = CallTryOnRequest.putZoomOutfitPrejoin("A white shirt", null, 60_000);
        check(CallTryOnRequest.take(expired, 75_000) == null, "an expired start cannot create a later session");
        System.out.println("Zoom outfit prejoin: " + checks + " rendered-frame/confirmation/lifecycle checks passed; no device/camera/cloud");
    }
}
