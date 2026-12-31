package org.agentos.assistant;

import java.util.List;
import java.util.Map;

public final class BackupLogicTest {
    public static void main(String[] args) {
        String component = "com.stevesoltys.seedvault/.transport.ConfigurableBackupTransport";
        if (!BackupLogic.transport(component).equals(component) || BackupLogic.transport("com.stevesoltys.seedvault.transport.ConfigurableBackupTransport")==null)
            throw new AssertionError("Real transport representations");
        for (String pii : new String[]{"person@example.com", "Google (person@example.com)", "destination: /private/foo", "x\nsecret", "", "foo/bar", "com.foo/Account person"})
            if (BackupLogic.transport(pii)!=null) throw new AssertionError("Leaked " + pii);
        if (!BackupLogic.transports(List.of(component,component,"person@example.com")).equals(List.of(component))) throw new AssertionError("Sanitized deduplication");
        BackupLogic.validate("status", Map.of()); BackupLogic.validate("resolve_action",Map.of("scope","settings"));
        for (Boolean enabled : new Boolean[]{false,null}) {
            try { BackupLogic.ready(enabled, component); throw new AssertionError(); }
            catch (IllegalStateException e) { if (!e.getMessage().equals("BACKUP_DISABLED")) throw e; }
        }
        try { BackupLogic.ready(true,null); throw new AssertionError(); }
        catch (IllegalStateException e) { if (!e.getMessage().equals("BACKUP_TRANSPORT_UNAVAILABLE")) throw e; }
        for (Map<String,?> input : List.of(Map.of("scope",1), Map.of("scope","private"))) {
            try { BackupLogic.validate("resolve_action",input); throw new AssertionError(); }
            catch (IllegalArgumentException e) { if (!e.getMessage().equals("INVALID_SCOPE")) throw e; }
        }
        System.out.println("BackupLogicTest: validation, unknown state, transport components and PII filtering passed");
    }
}
