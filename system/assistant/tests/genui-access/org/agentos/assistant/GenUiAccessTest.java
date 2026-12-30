package org.agentos.assistant;

import android.content.Context;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Predicate;

/**
 * Who reaches the owner's cards. The rules are the ones both providers apply: {@link AgentOpenAccessPolicy}
 * with the trust {@link AppPermissionCatalog} finds, and then {@link ComposerState#userError}.
 */
public final class GenUiAccessTest {
    private static final int GRANTED_APP = 10_201, OTHER_APP = 10_202, PLATFORM_APP = 10_100, SHARED_UID = 10_300, OTHER_USER = 1_000_000;
    private static final List<String> SHARED = List.of("genui/turns/active", "genui/turns/ended", "genui/projects/find", "genui/projects/get", "genui/projects/recompile",
            "genui/cards/compose", "genui/builds/submit", "genui/builds/list", "genui/builds/get", "genui/builds/cancel", "genui/builds/open", "genui/views/get",
            "genui/views/settle", "genui/views/pushData", "genui/views/dispatch", "genui/views/receipts/get", "genui/views/future", "genui/capabilities/future", "genui/");

    private static final Context phone = new Context();

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    /** Null when the caller is let in. */
    private static String refusal(String method, int uid, Predicate<String> grants) {
        String denied = AgentOpenAccessPolicy.denial(method, AppPermissionCatalog.isTrustedSubject(phone, uid, AppPermissionCatalog.SCOPE_TAKU_CONTROL), grants);
        return denied != null ? denied : ComposerState.userError(phone, uid);
    }

    public static void main(String[] args) throws Exception {
        phone.packages.installed.put(GRANTED_APP, new String[] {"com.example.granted"});
        phone.packages.installed.put(OTHER_APP, new String[] {"com.example.other"});
        phone.packages.installed.put(PLATFORM_APP, new String[] {"org.agentos.agent"});
        phone.packages.installed.put(SHARED_UID, new String[] {"org.agentos.agent", "com.example.guest"});
        phone.packages.installed.put(OTHER_USER + PLATFORM_APP, new String[] {"org.agentos.agent"});
        phone.packages.platformSigned.add("org.agentos.agent");
        Predicate<String> unasked = scope -> { throw new AssertionError("no grant is looked up"); };

        for (String method : SHARED) {
            check(AgentOpenAccessPolicy.isSharedGenUi(method), method + " is shared");
            for (int app : new int[] {GRANTED_APP, OTHER_APP, SHARED_UID})
                check("PERMISSION_DENIED".equals(refusal(method, app, unasked)), app + " is refused " + method + " whatever it was granted");
            check("PERMISSION_DENIED".equals(refusal(method, GRANTED_APP, scope -> true)), "also with taku.root: " + method);
            for (int trusted : new int[] {0, 1000, 2000, PLATFORM_APP}) check(refusal(method, trusted, unasked) == null, trusted + " may call " + method);
            check("USER_UNAVAILABLE".equals(refusal(method, OTHER_USER + PLATFORM_APP, unasked)), "another user's " + method);
            phone.users.unlocked = false;
            check("USER_LOCKED".equals(refusal(method, PLATFORM_APP, unasked)), "before the first unlock: " + method);
            phone.users.unlocked = true;
        }

        String open = "genui/capabilities";
        check(!AgentOpenAccessPolicy.isSharedGenUi(open) && !AgentOpenAccessPolicy.isSharedGenUi("panels/list"), "neither is a shared card method");
        check(refusal(open, GRANTED_APP, "taku.control"::equals) == null && "PERMISSION_DENIED".equals(refusal(open, OTHER_APP, scope -> false)), "what the phone can compile goes by taku.control");

        // Refused before the request is read and while the caller is still known.
        String provider = Files.readString(Path.of("system/assistant/src/org/agentos/assistant/AgentOpenAccessProvider.java"));
        int policy = provider.indexOf("AgentOpenAccessPolicy.denial(method, trusted"), user = provider.indexOf("method.startsWith(\"genui/\")"),
                cleared = provider.indexOf("long identity = Binder.clearCallingIdentity();\n        JSONObject envelope;"), read = provider.indexOf("JSONObject input = arg == null");
        check(0 < policy && policy < user && user < cleared && cleared < read, "open access: policy, user, identity, request");
        String gateway = Files.readString(Path.of("system/assistant/src/org/agentos/assistant/AgentGatewayProvider.kt"));
        int locked = gateway.indexOf("method.startsWith(\"genui/\")"), signed = gateway.indexOf("} else enforceCaller()"), forgotten = gateway.indexOf("val identity = Binder.clearCallingIdentity()", signed);
        check(0 < locked && locked < signed && signed < forgotten, "gateway: user, signature, identity");
        System.out.println("GenUiAccessTest passed");
    }
}
