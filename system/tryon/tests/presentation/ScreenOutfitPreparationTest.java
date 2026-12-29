// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

import android.content.ComponentName;
import android.content.Context;
import android.os.Handler;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;
import org.taku.cosplay.api.CosplayContract;
import static org.taku.tryon.contract.OutfitContract.*;

/** Runs the actual client against test-system-host.py's deterministic main looper and Binder doubles. */
public final class ScreenOutfitPreparationTest {
    private static final ComponentName HOME = new ComponentName(CosplayContract.ASSISTANT_PACKAGE, PREPARING_SERVICE);
    private static final int UID = 10194;
    private static int checks;

    private static void check(boolean ok, String reason) {
        checks++;
        if (!ok) throw new AssertionError(reason);
    }

    private static final class Fixture implements Messenger.Endpoint {
        final Context context = new Context();
        int stops, fallbacks, shows, hides;
        Messenger replies;
        final ScreenOutfitPreparation client = new ScreenOutfitPreparation(context, () -> stops++, () -> fallbacks++);

        Fixture() {
            Handler.reset();
            context.packages.service.packageName = HOME.getPackageName();
            context.packages.service.name = HOME.getClassName();
        }
        void bind() {
            check(client.bind() && HOME.equals(context.intent.component), "explicit Home binding");
        }
        void connect() {
            context.connection.onServiceConnected(HOME, this);
        }
        @Override public void send(Message message) {
            check(message.getData().isEmpty() && message.replyTo != null, "no payload or image");
            if (message.what == PREPARING_SHOW) {
                shows++;
                replies = message.replyTo;
            } else {
                check(message.what == PREPARING_HIDE && replies == message.replyTo, "hide this attempt only");
                hides++;
            }
        }
        void reply(int uid, int what) throws RemoteException {
            Message message = Message.obtain(null, what);
            message.sendingUid = uid;
            replies.send(message);
        }
    }

    public static void main(String[] ignored) throws Exception {
        Fixture f = new Fixture();
        f.bind(); f.connect(); f.connect();
        check(f.shows == 1, "one show");
        f.reply(UID + 1, PREPARING_STOP);
        f.reply(UID + 1, PREPARING_UNAVAILABLE);
        f.reply(UID, PREPARING_READY);
        Handler.advance(6_000);
        check(f.stops == 0 && f.fallbacks == 0 && f.hides == 0, "Home owns preparation until result");
        f.client.close(); f.client.close();
        check(f.context.unbinds == 1 && f.hides == 1, "result withdraws once");
        Fixture next = new Fixture();
        next.bind(); next.connect();
        check(f.replies != next.replies, "attempt-scoped reply channel");
        f.reply(UID, PREPARING_STOP);
        check(f.stops == 0 && next.stops == 0, "stale Stop ignored");
        next.reply(UID, PREPARING_STOP); next.reply(UID, PREPARING_STOP);
        check(next.stops == 1 && next.hides == 1 && next.context.unbinds == 1, "one Stop");

        f = new Fixture();
        f.context.packages.signature = -1;
        check(!f.client.bind() && f.context.binds == 0, "untrusted publisher");
        for (boolean denied : new boolean[]{false, true}) {
            f = new Fixture();
            f.context.accepted = false;
            f.context.throwBind = denied;
            check(!f.client.bind(), "failed bind falls back immediately");
            f.client.close(); f.connect(); Handler.advance(6_000);
            check(f.context.unbinds == 1 && f.shows == 0 && f.fallbacks == 0, "failed bind unregisters once");
        }
        Fixture inline = new Fixture();
        inline.context.inline = inline.client::close;
        check(!inline.client.bind() && inline.context.unbinds == 1, "inline close unregisters once");
        f = new Fixture();
        f.bind(); f.context.packages.signature = -1; f.connect();
        check(f.shows == 0 && f.fallbacks == 1 && f.context.unbinds == 1, "recheck after bind");
        f = new Fixture();
        f.bind(); f.client.close(); f.connect(); Handler.advance(6_000);
        check(f.shows == 0 && f.fallbacks == 0 && f.context.unbinds == 1, "late connection ignored");
        for (String failure : new String[]{"timeout", "disconnect", "unavailable"}) {
            f = new Fixture();
            f.bind(); f.connect();
            switch (failure) {
                case "timeout" -> f.reply(UID + 1, PREPARING_READY);
                case "disconnect" -> f.context.connection.onServiceDisconnected(HOME);
                case "unavailable" -> f.reply(UID, PREPARING_UNAVAILABLE);
            }
            Handler.advance(6_000);
            f.reply(UID, PREPARING_READY); f.reply(UID, PREPARING_STOP);
            check(f.fallbacks == 1 && f.stops == 0 && f.hides == 1 && f.context.unbinds == 1, failure);
        }
        System.out.println("Preparing Home Messenger checks: " + checks);
    }
}

final class LegacyCosplayGateway {
    static boolean trustedAssistant(Context context, int uid, String name) {
        return CosplayContract.ASSISTANT_PACKAGE.equals(name) && uid == 10194 && context.packages.signature == 0;
    }
}
