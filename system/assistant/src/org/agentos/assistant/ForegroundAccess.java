package org.agentos.assistant;

import android.content.Context;
import android.content.pm.PackageManager;

/** Foreground v1 has no ordinary-app grant path, including a granted taku.root scope. */
final class ForegroundAccess {
    static boolean allowed(Context context,int uid) {
        PackageManager pm=context.getPackageManager();
        return allowedIdentity(uid,pm.getPackagesForUid(uid),
                name -> pm.checkSignatures("android",name)==PackageManager.SIGNATURE_MATCH);
    }
    static boolean allowedIdentity(int uid,String[] packages,java.util.function.Predicate<String> platformSigned) {
        if(uid==0||uid==1000||uid==2000)return true;
        if(uid<10000||uid>=100000||packages==null||packages.length==0)return false;
        for(String name:packages)if(name==null||!name.startsWith("org.agentos.")||!platformSigned.test(name))return false;
        return true;
    }
}
