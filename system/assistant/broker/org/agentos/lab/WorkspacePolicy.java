package org.agentos.lab;

import java.io.*;
import java.util.*;
import org.json.*;

/** Device-local user policy. A damaged policy is never treated as permission. */
final class WorkspacePolicy {
    static final int MAX_ACTIVE_SCREENS = WorkspaceAccess.MAX_ACTIVE_SCREENS;
    static final class Store {
        final File file;
        private final java.util.concurrent.locks.ReentrantLock lock = new java.util.concurrent.locks.ReentrantLock();
        Store(File file){this.file=file;}
        JSONObject read()throws Exception { try (CleanupWork.Held held = CleanupWork.lock(lock)) {
            return file == null ? WorkspaceAccess.defaults() : WorkspaceAccess.read(file);
        } }
        JSONObject configure(JSONObject patch)throws Exception { try (CleanupWork.Held held = CleanupWork.lock(lock)) {
            if(patch==null)throw new IOException("MISSING_WORKSPACE_PATCH");
            JSONObject value=read();
            for(Iterator<String> keys=patch.keys();keys.hasNext();){String key=keys.next();
                if(!Set.of("allowBackground","maxActiveScreens","blockedPackages","jevCloseEnabled").contains(key))throw new IOException("UNKNOWN_WORKSPACE_SETTING");
                value.put(key,patch.get(key));
            }
            WorkspaceAccess.validate(value);value.put("revision",value.getLong("revision")+1);
            if(file==null)throw new IOException("WORKSPACE_POLICY_STORE_UNAVAILABLE");
            file.getParentFile().mkdirs();TaskBroker.write(file,value.toString());return new JSONObject(value.toString());
        } }
    }
    static Store store=new Store(new File(TaskBroker.ROOT,WorkspaceAccess.FILE_NAME));
    static JSONObject snapshot()throws Exception{return store.read();}
    /** The ranges configure accepts, as workspaces list reports them. */
    static JSONObject limits() throws Exception {
        JSONObject screens = new JSONObject().put("min", WorkspaceAccess.MIN_ACTIVE_SCREENS).put("max", MAX_ACTIVE_SCREENS);
        return new JSONObject().put("maxActiveScreens", screens);
    }
    static JSONObject configure(JSONObject patch)throws Exception{return store.configure(patch);}
    static Set<String> blockedPackages(JSONObject policy)throws Exception {
        Set<String> packages=new LinkedHashSet<>();
        JSONArray denied=policy.getJSONArray("blockedPackages");
        for(int i=0;i<denied.length();i++)packages.add(denied.getString(i));
        return packages;
    }
    static boolean isAppAllowed(String pkg)throws Exception {
        PhoneExecutionScreens.packageName(pkg);
        JSONArray denied=snapshot().getJSONArray("blockedPackages");
        for(int i=0;i<denied.length();i++)if(pkg.equals(denied.getString(i)))return false;
        return true;
    }
    static void requireAppAllowed(String pkg)throws Exception {if(!isAppAllowed(pkg))throw new IOException("APP_NOT_ALLOWED");}
}
