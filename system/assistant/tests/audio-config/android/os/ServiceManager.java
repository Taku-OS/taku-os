// SPDX-License-Identifier: Apache-2.0
package android.os;

import android.content.pm.IPackageManager;
import java.lang.reflect.Proxy;

public final class ServiceManager {
    public static IPackageManager current;
    public static IBinder getService(String name) {
        if (!"package".equals(name)) throw new AssertionError(name);
        if (current == null) return null;
        IPackageManager snapshot = current;
        return (IBinder) Proxy.newProxyInstance(IBinder.class.getClassLoader(),
                new Class<?>[]{IBinder.class}, (proxy, method, args) -> {
                    if (!method.getName().equals("queryLocalInterface")) throw new AssertionError(method);
                    return snapshot;
                });
    }
}
