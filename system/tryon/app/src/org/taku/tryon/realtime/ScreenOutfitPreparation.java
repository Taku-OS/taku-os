// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;
import org.taku.cosplay.api.CosplayContract;
import org.taku.tryon.contract.OutfitContract;

/** One main-thread connection per confirmed screen attempt. Home alone renders the working animation. */
final class ScreenOutfitPreparation implements ServiceConnection {
    private static final ComponentName HOME = new ComponentName(
            CosplayContract.ASSISTANT_PACKAGE, OutfitContract.PREPARING_SERVICE);
    private static final long ACK_TIMEOUT_MS = 2_500;
    private final Context context;
    private final Runnable stop, unavailable;
    private final Handler main = new Handler(Looper.getMainLooper(), this::receive);
    private final Messenger replies = new Messenger(main);
    private final Runnable timeout = this::lost;
    private Messenger home;
    private int homeUid = -1;
    private boolean bound, closed;

    ScreenOutfitPreparation(Context context, Runnable stop, Runnable unavailable) {
        this.context = context;
        this.stop = stop;
        this.unavailable = unavailable;
    }

    private int trustedUid() {
        try {
            var info = context.getPackageManager().getServiceInfo(HOME, 0);
            if (!info.enabled || !info.exported || info.applicationInfo == null || !info.applicationInfo.enabled
                    || !HOME.getPackageName().equals(info.packageName) || !HOME.getClassName().equals(info.name)) return -1;
            int uid = info.applicationInfo.uid;
            return LegacyCosplayGateway.trustedAssistant(context, uid, info.packageName) ? uid : -1;
        } catch (PackageManager.NameNotFoundException | RuntimeException missing) {
            return -1;
        }
    }

    /** Suppress local controls during the bounded handshake. Failure restores them without ending video. */
    boolean bind() {
        if (closed || bound) return bound;
        homeUid = trustedUid();
        if (homeUid < 0) return false;
        main.postDelayed(timeout, ACK_TIMEOUT_MS);
        try {
            bound = context.bindService(new Intent().setComponent(HOME), this, Context.BIND_AUTO_CREATE);
        } catch (RuntimeException denied) {
            bound = false;
        }
        if (!bound) close();
        // Android can register the dispatcher even when binding fails. Also handle an inline close.
        if (closed) unbind();
        return bound;
    }

    @Override public void onServiceConnected(ComponentName name, IBinder binder) {
        if (closed || home != null) return;
        if (!HOME.equals(name) || binder == null || homeUid != trustedUid()) { lost(); return; }
        home = new Messenger(binder);
        if (!send(OutfitContract.PREPARING_SHOW)) lost();
    }

    @Override public void onServiceDisconnected(ComponentName name) { lost(); }
    @Override public void onBindingDied(ComponentName name) { lost(); }
    @Override public void onNullBinding(ComponentName name) { lost(); }

    private boolean send(int what) {
        // The reply Binder is the attempt identity. Neither image data nor a start capability crosses here.
        Message message = Message.obtain(null, what);
        message.replyTo = replies;
        try { home.send(message); return true; }
        catch (RemoteException | RuntimeException disconnected) { return false; }
    }

    private boolean receive(Message message) {
        if (closed || home == null || message.sendingUid != homeUid) return true;
        switch (message.what) {
            case OutfitContract.PREPARING_READY -> main.removeCallbacks(timeout);
            case OutfitContract.PREPARING_UNAVAILABLE -> lost();
            case OutfitContract.PREPARING_STOP -> { close(); stop.run(); }
        }
        return true;
    }

    private void lost() {
        if (closed) return;
        close();
        unavailable.run();
    }

    void close() {
        if (closed) return;
        closed = true;
        main.removeCallbacks(timeout);
        if (home != null) {
            send(OutfitContract.PREPARING_HIDE);
            home = null;
        }
        if (bound) unbind();
    }

    private void unbind() {
        bound = false;
        try { context.unbindService(this); }
        catch (RuntimeException disconnected) { /* Already gone. */ }
    }
}
