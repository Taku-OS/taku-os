package android.os;
public class Binder implements IBinder {
    public volatile DeathRecipient linked;
    public static long clearCallingIdentity() { return 0; }
    public static void restoreCallingIdentity(long token) {}
    public void linkToDeath(DeathRecipient recipient, int flags) throws RemoteException { linked = recipient; }
    public boolean unlinkToDeath(DeathRecipient recipient, int flags) { linked = null; return true; }
    /** Test hook: the owning process died. */
    public void die() { DeathRecipient r = linked; if (r != null) r.binderDied(); }
}
