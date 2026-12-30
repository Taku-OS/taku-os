// SPDX-License-Identifier: Apache-2.0
package org.agentos.proactivity;

import android.app.*;
import android.content.*;
import android.os.*;
import java.nio.file.*;
import java.util.*;
import org.agentos.proactivity.api.*;
import org.agentos.surfaces.client.SurfaceClient;
import org.json.JSONObject;

/** Exercises register -> approval -> event -> LIVE notification -> producer receipt. */
public final class LiveChoiceHostTest implements AutoCloseable {
    private static final ObserverSpec LIVE = new ObserverSpec("org.agentos.shopping.tiktok", "TikTok Live Try-On",
        "org.agentos.shopping.garment_ready", 500, 60000, 1, 60000, "Try on the host's outfit?",
        "LIVE image + camera video · Cloud AI\nUp to 60s · Billed by usage", new PromptSpec("Try on", "Not now"));
    private static final String KEY = "org.agentos.shopping/" + LIVE.id();
    private static Path root;
    private static int checks;
    private final Context context;
    private final HostRuntime host;
    private final Messenger peer = new Messenger();
    private final NotificationManager manager;
    private final SurfaceClient surfaces;
    private final long revision;
    private int sequence;

    private LiveChoiceHostTest() throws Exception {
        context = new Context(Files.createTempDirectory(root, "registry-").toFile());
        manager = context.manager;
        host = HostRuntime.get(context);
        surfaces = SurfaceClient.latest;
        revision = register(LIVE);
    }

    private static void check(boolean ok, String label) {
        checks++;
        if (!ok) throw new AssertionError(label);
    }

    private JSONObject request(String op, JSONObject args) {
        Message message = Message.obtain(null, ProactivityWire.REQUEST);
        message.sendingUid = 10100;
        message.replyTo = peer;
        String id = UUID.randomUUID().toString();
        message.getData().putString("payload", new JSONObject().put("version", 1)
            .put("requestId", id).put("op", op).put("args", args).toString());
        host.receive(message);
        JSONObject response = peer.replies.get(peer.replies.size() - 1);
        check(id.equals(response.getString("requestId")) && op.equals(response.getString("type")), "reply correlation");
        return response;
    }

    private long register(ObserverSpec spec) throws Exception {
        return request("register", new JSONObject().put("spec", ProactivityWire.spec(spec)))
            .getJSONObject("result").getLong("pendingRevision");
    }

    private JSONObject event(ObserverSpec spec) {
        return request("event", new JSONObject().put("observerId", spec.id()).put("eventType", spec.eventType())
            .put("eventId", "outfit" + ++sequence).put("pageRevision", sequence));
    }

    private int count(String type) {
        return (int)peer.replies.stream().filter(x -> type.equals(x.getString("type"))).count();
    }

    private JSONObject last(String type) {
        JSONObject message = peer.replies.get(peer.replies.size() - 1);
        check(type.equals(message.getString("type")), "expected " + type + ", got " + message);
        return message.getJSONObject("result");
    }

    private void start() throws Exception {
        host.approve(KEY, revision);
        check(event(LIVE).getJSONObject("result").getBoolean("accepted"), "host queues a valid event");
        Handler.advance(LIVE.quietMs() - 1);
        check(manager.current == null, "no early notification");
        Handler.advance(1);
    }

    private static Notification.Action button(Notification notification, String name) {
        return (Notification.Action)((Bundle)notification.extras.get("taku.island.actions")).get(name);
    }

    private Intent publish() throws Exception {
        start();
        check(manager.current != null && manager.posts == 1, "one notification");
        check(surfaces.connects == 0 && surfaces.posts == 0, "LIVE does not need a Surfaces connection");
        check(count("published") == 1 && count("accepted") == 0, "publication is not acceptance");
        JSONObject receipt = last("published");
        Intent accept = button(manager.current, "accept").callback().intent();
        check(receipt.getString("candidateId").equals(accept.getStringExtra("id"))
            && receipt.getLong("policyRevision") == revision && "choice".equals(receipt.getString("promptType"))
            && !receipt.has("actionId"), "notice bound to declaration, no action yet");
        return accept;
    }

    private void verifyNotification() {
        Notification n = manager.current;
        JSONObject wire = new JSONObject((String)n.extras.get("taku.island.v2"));
        JSONObject card = wire.getJSONObject("expanded");
        check(n.contentIntent == null && "expand".equals(wire.getString("tap")), "card tap can only expand");
        check(n.icon == R.drawable.tryon_island_mark, "monochrome Taku eyes");
        check(n.ongoing && n.visibility == Notification.VISIBILITY_SECRET, "private active choice");
        check(n.timeout == 60000 && wire.getInt("timeoutS") == 60, "matching notification and island deadline");
        check(wire.getInt("version") == 2 && wire.getBoolean("alert"), "v2 alert");
        check(LIVE.title().equals(card.getString("title")) && LIVE.summary().equals(card.getString("body")),
            "full approved summary remains visible");
        check(card.getJSONArray("actions").toList().equals(List.of("cancel","accept"))
            && "accept".equals(card.getString("primaryAction")), "explicit primary button");
        var accept = button(n, "accept");
        var cancel = button(n, "cancel");
        check(n.actions.equals(List.of(cancel, accept)) && n.deleteIntent == cancel.callback(), "same fallback actions");
        check(accept.title().equals("Try on") && cancel.title().equals("Not now"), "approved button labels");
        check(!accept.callback().intent().identifier.equals(cancel.callback().intent().identifier), "separate callback identities");
        for (var action : n.actions) {
            int required = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_ONE_SHOT;
            check((action.callback().flags() & required) == required
                && context.getPackageName().equals(action.callback().intent().pkg), "private one-shot callback");
        }
    }

    private void acceptOnce() throws Exception {
        check("not_authorized".equals(event(LIVE).getString("code")), "no display before approval");
        Intent accept = publish();
        verifyNotification();
        Intent cancel = button(manager.current, "cancel").callback().intent();
        context.deliver(new Intent(accept).putExtra("revision", revision + 1));
        context.deliver(new Intent(accept).putExtra("id", "another"));
        context.deliver(new Intent(accept).putExtra("choice", "viewed"));
        check(manager.current != null && count("accepted") == 0, "malformed actions ignored");
        Handler.advance(59999);
        context.deliver(accept);
        JSONObject receipt = last("accepted");
        check(EventSourceClient.presented==1 && EventSourceClient.accepted==1
                && receipt.getString("candidateId").equals(EventSourceClient.acceptedId)
                && EventSourceClient.acceptedId.equals(EventSourceClient.shownId),
                "choice upgrades the corresponding personal receipt");
        check("accept".equals(receipt.getString("actionId")) && "choice".equals(receipt.getString("promptType"))
            && LIVE.id().equals(receipt.getString("observerId"))
            && accept.getStringExtra("id").equals(receipt.getString("candidateId")), "one bound acceptance");
        // Deliver again despite FLAG_ONE_SHOT to exercise host-side replay handling too.
        context.deliver(accept);
        context.deliver(cancel);
        Handler.advance(1);
        check(manager.current == null && count("accepted") == 1 && count("dismissed") == 0
            && EventSourceClient.events == 0 && EventSourceClient.accepted==1, "no replay, duplicate dismissal or generic nudge");
    }

    private void cancel(boolean delete) throws Exception {
        Intent accept = publish();
        var pending = delete ? manager.current.deleteIntent : button(manager.current, "cancel").callback();
        context.deliver(pending.intent());
        JSONObject receipt = last("dismissed");
        check("cancel".equals(receipt.getString("actionId")) && "declined".equals(receipt.getString("reason")), "decline receipt");
        context.deliver(accept);
        check(manager.current == null && count("accepted") == 0 && count("dismissed") == 1, "declined ticket is spent");
    }

    private void stale(String mode) throws Exception {
        Intent old = publish();
        switch (mode) {
            case "expiry" -> Handler.advance(60000);
            case "late_handler" -> SystemClock.now += 60000;
            case "revoked" -> host.disable(KEY);
            case "disconnect" -> request("disconnect", new JSONObject());
            case "death" -> { peer.getBinder().death.binderDied(); Handler.advance(0); }
            case "screen_off" -> context.deliver(new Intent(Intent.ACTION_SCREEN_OFF));
            case "locked" -> context.getSystemService(KeyguardManager.class).locked = true;
            case "version" -> context.getPackageManager().info.version++;
            case "reregister" -> {
                context.getPackageManager().info.version++;
                long next = register(LIVE);
                check(next > revision && "not_authorized".equals(event(LIVE).getString("code")),
                    "producer upgrade requires explicit approval");
                host.approve(KEY, next);
            }
            case "signer" -> context.getPackageManager().info.signingInfo.signer.value++;
            case "new_event" -> event(LIVE);
            default -> throw new AssertionError(mode);
        }
        context.deliver(old);
        check(manager.current == null && count("accepted") == 0, "invalidated " + mode);
    }

    private void newCard() throws Exception {
        Intent previous = publish();
        Handler.advance(60000);
        check(manager.current == null, "deadline removes the first card");
        event(LIVE);
        Handler.advance(LIVE.quietMs());
        Intent next = button(manager.current, "accept").callback().intent();
        context.deliver(previous);
        check(!previous.identifier.equals(next.identifier) && count("accepted") == 0 && manager.current != null,
            "old callback cannot remove or accept the new card");
        context.deliver(next);
        check(count("accepted") == 1 && manager.current == null, "new card still usable");
    }

    private void blocked(String reason) throws Exception {
        switch (reason) {
            case "notifications_disabled" -> manager.enabled = false;
            case "channel_disabled" -> manager.channel = new NotificationChannel(
                LiveChoiceIsland.CHANNEL, "Disabled", NotificationManager.IMPORTANCE_NONE);
            case "notification_unavailable" -> manager.fail = true;
            default -> throw new AssertionError(reason);
        }
        start();
        check(manager.posts == 0 && surfaces.connects == 0 && count("published") == 0 && count("accepted") == 0,
            "failed notification cannot silently fall back or acknowledge");
        check(reason.equals(last("error").getString("presentationError")), "specific display error " + reason);
        check(host.registry.item(KEY).getLong("lastOfferWall") == 0, "failed publication cannot start cooldown");
        if (!manager.fail) {
            JSONObject state = peer.replies.stream().filter(r -> "policy_changed".equals(r.getString("type")))
                .findFirst().orElseThrow().getJSONObject("result");
            check(reason.equals(state.getString("presentationError")) && RegistryStore.active(state),
                "display denial does not revoke observer approval");
            JSONObject inspected = request("inspect", new JSONObject().put("observerId", LIVE.id())).getJSONObject("result");
            check("island_v2".equals(inspected.getString("presentation")) && reason.equals(inspected.getString("presentationError")), "inspect reports v2 and the current display gate");
            check(register(LIVE) == 0 && reason.equals(last("register").getString("presentationError")),
                "unchanged registration reports the gate without another approval");
            check(!host.registry.item(KEY).has("presentationError"), "transient error is not persisted on the rule");
        }
        manager.fail = false;
        manager.enabled = true;
        manager.channel = null;
        check(!request("inspect", new JSONObject().put("observerId", LIVE.id())).getJSONObject("result")
            .has("presentationError"), "inspect recovers when the gate clears");
        event(LIVE);
        Handler.advance(LIVE.quietMs());
        check(manager.current != null && count("published") == 1, "new event can publish after display recovery");
    }

    private void coexist() throws Exception {
        Intent accept = publish();
        String id = accept.getStringExtra("id");
        var ordinary = new ObserverSpec("org.agentos.shopping.other", "Other reminder", "org.agentos.shopping.other_event",
            500, 60000, 1, 60000, "Other choice", "Test", new PromptSpec("Yes","No"));
        host.approve("org.agentos.shopping/" + ordinary.id(), register(ordinary));
        event(ordinary);
        Handler.advance(ordinary.quietMs());
        host.onConnected();
        var surface = surfaces.published;
        check(surfaces.posts == 1 && surface.isChoice() && manager.posts == 1, "ordinary choice stays on Surfaces");
        host.onEvent("published",surface.id(),surface.revision(),"");
        host.onAction(new SurfaceClient.ActionEvent(surface.id(),surface.revision(),"cancel",null));
        check(ordinary.id().equals(last("dismissed").getString("observerId")), "ordinary callback still works");
        int replies = peer.replies.size();
        host.onEvent("published",id,revision,"");
        host.onEvent("dismissed",id,revision,"");
        host.onAction(new SurfaceClient.ActionEvent(id,revision,"accept",null));
        host.onEvent("disconnected","",0,"");
        host.onConnected();
        check(peer.replies.size() == replies && manager.current != null && manager.posts == 1,
            "Surfaces cannot publish, consume or withdraw a LIVE offer");
        context.deliver(accept);
        check(LIVE.id().equals(last("accepted").getString("observerId")), "island still owns callback");
    }

    @Override public void close() {
        HostRuntime.release();
        check(context.receivers.isEmpty() && manager.current == null, "release removes callbacks and card");
    }

    public static void main(String[] args) throws Exception {
        root = Path.of(args[0]);
        try (var test = new LiveChoiceHostTest()) { test.acceptOnce(); }
        for (boolean delete : new boolean[]{false,true})
            try (var test = new LiveChoiceHostTest()) { test.cancel(delete); }
        for (String mode : List.of("expiry","late_handler","revoked","disconnect","death","screen_off",
                                   "locked","version","reregister","signer","new_event"))
            try (var test = new LiveChoiceHostTest()) { test.stale(mode); }
        try (var test = new LiveChoiceHostTest()) { test.newCard(); }
        for (String code : List.of("notifications_disabled","channel_disabled","notification_unavailable"))
            try (var test = new LiveChoiceHostTest()) { test.blocked(code); }
        try (var test = new LiveChoiceHostTest()) { test.coexist(); }
        try (var test = new LiveChoiceHostTest()) { test.publish(); }
        System.out.println("LIVE choice host checks: " + checks + " (JVM, simulated Android notifications and time)");
    }
}
