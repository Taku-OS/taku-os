// SPDX-License-Identifier: Apache-2.0
package android.content.pm;

import android.os.IBinder;
import android.os.IInterface;

public final class IPackageManager implements IInterface {
    @Override public IBinder asBinder() { throw new UnsupportedOperationException(); }
    private final boolean signed;
    public IPackageManager(boolean signed) { this.signed = signed; }
    public String[] getPackagesForUid(int uid) {
        return new String[]{uid == 10290 ? "org.agentos.audio" : "other"};
    }
    public int checkUidSignatures(int uid, int platform) {
        return signed && uid == 10290 && platform == 1000 ? 0 : -1;
    }
    public static class Stub {
        public static IPackageManager asInterface(IBinder binder) {
            return (IPackageManager) binder.queryLocalInterface("android.content.pm.IPackageManager");
        }
    }
}
