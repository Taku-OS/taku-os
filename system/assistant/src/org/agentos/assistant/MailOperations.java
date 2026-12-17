package org.agentos.assistant;

import java.io.IOException;
import java.util.Set;
import org.json.*;

/** Shared provider validation; permission/approval inputs must come from the trusted broker, never tool arguments. */
final class MailOperations {
    static void requireUid(int uid) { if(uid!=0&&uid!=1000&&uid!=2000)throw new SecurityException("MAIL_CALLER_DENIED"); }
    static void gate(String action, String mode, boolean approved) {
        if(!"extract_signals".equals(action))throw new IllegalArgumentException("MAIL_ACTION_INVALID");
        if(!Set.of("readOnly","ask","full").contains(mode))throw new SecurityException("MAIL_PERMISSION_DENIED");
    }
    static JSONObject run(JSONObject in, String mode, boolean approved) throws Exception {
        String action=in.getString("action"); gate(action,mode,approved);
        return MailSignalExtractor.extract(in);
    }
}
