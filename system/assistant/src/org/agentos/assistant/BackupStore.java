package org.agentos.assistant;

import android.content.ComponentName;
import android.content.Context;
import android.os.IBinder;
import android.provider.Settings;
import java.util.ArrayList;
import java.util.List;
import org.agentos.lab.SensitiveActionConfirmation;
import org.json.JSONArray;
import org.json.JSONObject;

/** Approval is consumed in the provider process before any BackupManager calls; no shell fallback. */
final class BackupStore {
    record State(Boolean enabled, Boolean autoRestore, String activeTransport, List<String> transports, boolean transportsAvailable) {}
    interface Source {
        State state();
        JSONObject seedvault() throws Exception;
        void trigger(String scope) throws Exception;
    }
    static JSONObject call(Context context, String method, JSONObject input) throws Exception { return call(new Device(context), method, input); }
    static synchronized JSONObject call(Source source, String method, JSONObject input) throws Exception {
        BackupLogic.validate(method, P3AppStatus.fields(input));
        if (method.equals("status")) return status(source);
        String scope = input.optString("scope", "all");
        if (method.equals("resolve_action")) {
            State state = source.state(); String transport = BackupLogic.transport(state.activeTransport());
            BackupLogic.ready(state.enabled(), transport);
            return new JSONObject().put("scope", scope).put("activeTransport", transport);
        }
        // No service discovery, status read, or backend mutation occurs before this atomic consume.
        if (!(input.opt("activeTransport") instanceof String transport) || BackupLogic.transport(transport) == null)
            throw new IllegalArgumentException("BACKUP_CONFIRMATION_REQUIRED");
        JSONObject confirmation = input.optJSONObject("confirmation");
        if (confirmation == null || !UiConfirmationVouchers.consume(confirmation.optString("key"), confirmation.optString("threadId"),
                confirmation.optString("turnId"), SensitiveActionConfirmation.backupTriggerDecision(scope, transport), confirmation.optString("voucher")))
            throw new IllegalArgumentException("BACKUP_CONFIRMATION_REQUIRED");
        State state = source.state();
        if (!Boolean.TRUE.equals(state.enabled()) || !transport.equals(BackupLogic.transport(state.activeTransport())))
            throw new IllegalStateException("BACKUP_STATE_CHANGED");
        try { source.trigger(scope); }
        catch (Exception refused) { throw new IllegalStateException("BACKUP_TRIGGER_UNAVAILABLE"); }
        return new JSONObject().put("scope", scope).put("activeTransport", transport).put("requested", true).put("completed", false)
                .put("message", "Android accepted the backup scheduling request; completion is not exposed or verified.");
    }
    private static JSONObject status(Source source) throws Exception {
        State state = source.state(); String transport = BackupLogic.transport(state.activeTransport());
        JSONObject seedvault = source.seedvault();
        seedvault.put("isActiveTransport", transport != null && (transport.startsWith("com.stevesoltys.seedvault/")
                || transport.indexOf('/') < 0 && transport.startsWith("com.stevesoltys.seedvault.")));
        return new JSONObject().put("backupEnabled", P3AppStatus.nullable(state.enabled())).put("autoRestoreEnabled", P3AppStatus.nullable(state.autoRestore()))
                .put("activeTransport", P3AppStatus.nullable(transport)).put("availableTransports", new JSONArray(BackupLogic.transports(state.transports())))
                .put("availableTransportsAvailable", state.transportsAvailable())
                .put("availableTransportsReason", state.transportsAvailable() ? JSONObject.NULL : "Android did not expose transport components to this caller.")
                .put("seedvault", seedvault).put("lastBackupMs", JSONObject.NULL).put("lastBackupReason", BackupLogic.LAST_BACKUP_REASON);
    }
    private static final class Device implements Source {
        private final Context context;
        private final int user = android.os.Process.myUid() / 100000;
        Device(Context context) { this.context = context; }
        private Boolean flag(String key) {
            try {
                int value = Settings.Secure.getInt(context.getContentResolver(), key);
                if (value == 0) return false;
                if (value == 1) return true;
                return null;
            }
            catch (Settings.SettingNotFoundException | SecurityException unavailable) { return null; }
        }
        private Object invoke(String name, Class<?>[] types, Object... args) throws Exception {
            IBinder binder = (IBinder) Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, "backup");
            if (binder == null) throw new IllegalStateException("BACKUP_TRIGGER_UNAVAILABLE");
            Object manager = Class.forName("android.app.backup.IBackupManager$Stub").getMethod("asInterface", IBinder.class).invoke(null, binder);
            return Class.forName("android.app.backup.IBackupManager").getMethod(name, types).invoke(manager, args);
        }
        @Override public State state() {
            Boolean enabled = null; String active = null; List<String> available = new ArrayList<>(); boolean listed = false;
            try { enabled = (Boolean) invoke("isBackupEnabledForUser", new Class<?>[]{int.class}, user); } catch (Exception unavailable) { enabled = flag("backup_enabled"); }
            try {
                ComponentName component = (ComponentName) invoke("getCurrentTransportComponentForUser", new Class<?>[]{int.class}, user);
                if (component != null) active = component.flattenToString();
            } catch (Exception unavailable) {
                try { active = (String) invoke("getCurrentTransportForUser", new Class<?>[]{int.class}, user); } catch (Exception ignored) { /* Try the authoritative setting below. */ }
            }
            if (active == null) try { active = Settings.Secure.getString(context.getContentResolver(), "backup_transport"); } catch (SecurityException ignored) { /* unavailable */ }
            try {
                ComponentName[] components = (ComponentName[]) invoke("listAllTransportComponentsForUser", new Class<?>[]{int.class}, user);
                if (components != null) { for (ComponentName component : components) if (component != null) available.add(component.flattenToString()); listed = true; }
            } catch (Exception unavailable) { /* Empty with an explicit availability flag, never a dumpsys fallback. */ }
            return new State(enabled, flag("backup_auto_restore"), active, available, listed);
        }
        @Override public JSONObject seedvault() throws Exception { return P3AppStatus.read(context, "com.stevesoltys.seedvault"); }
        @Override public void trigger(String scope) throws Exception {
            if (scope.equals("settings")) {
                // Targeted request cannot accidentally run a device-wide pending queue.
                Object result = invoke("requestBackupForUser", new Class<?>[]{int.class, String[].class,
                        Class.forName("android.app.backup.IBackupObserver"), Class.forName("android.app.backup.IBackupManagerMonitor"), int.class},
                        user, new String[]{"android", "@pm@"}, null, null, 0);
                if (!(result instanceof Integer code) || code != 0) throw new IllegalStateException("BACKUP_TRIGGER_UNAVAILABLE");
            } else {
                // backupNow schedules the current eligible pending backup pass, not a synchronous completed backup.
                invoke("backupNowForUser", new Class<?>[]{int.class}, user);
            }
        }
    }
    private BackupStore() {}
}
