package org.agentos.lab;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONObject;

/** Pixel 9 regression: the overlay expired 1,477 ms after start and the turn was locked out. */
public final class ForegroundHeartbeatTest {
    private static int checks;
    static void check(boolean value,String message){if(!value)throw new AssertionError(message);checks++;}
    public static void main(String[] args)throws Exception {
        // Measured on Pixel 9 (build 20261207165444): WMS state read 99 ms, one forked
        // `content call` 1,221 ms. One monitor round is pause + both; leave several rounds.
        long round=ForegroundHeartbeat.MONITOR_PAUSE_MS+99+1_221;
        check(ForegroundHeartbeat.OVERLAY_TIMEOUT_MS>=5_000,"timeout below 5 s");
        check(ForegroundHeartbeat.OVERLAY_TIMEOUT_MS>=3*round,"timeout covers fewer than three heartbeat rounds");

        Path overlay=Path.of("system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/ui/assistant/ForegroundControlOverlay.kt");
        String kotlin=Files.readString(overlay);
        Matcher timeout=Pattern.compile("HEARTBEAT_TIMEOUT_MS = ([0-9_]+)L").matcher(kotlin);
        check(timeout.find()&&Long.parseLong(timeout.group(1).replace("_",""))==ForegroundHeartbeat.OVERLAY_TIMEOUT_MS,"overlay timeout differs from broker");
        check(!kotlin.matches("(?s).*postDelayed\\(expire, [0-9].*"),"overlay hard-codes its expiry");
        check(kotlin.contains("HEARTBEAT_LOST = \""+ForegroundHeartbeat.LOST+"\"")&&kotlin.contains("USER_TAKEOVER = \""+ForegroundHeartbeat.USER+"\""),"overlay reason strings differ");
        check(kotlin.contains("stop(HEARTBEAT_LOST)")&&kotlin.contains("setOnClickListener { stop(USER_TAKEOVER) }"),"overlay does not distinguish expiry from Take Over");

        // Heartbeat replies.
        check(ForegroundHeartbeat.ended(new JSONObject().put("visible",true).put("uid",10291))==null,"visible overlay ended");
        check("TAKEN_OVER".equals(ForegroundHeartbeat.ended(new JSONObject().put("visible",false))),"missing overlay is not a takeover");
        check("TAKEN_OVER".equals(ForegroundHeartbeat.ended(new JSONObject().put("visible",false).put("ended",ForegroundHeartbeat.USER))),"user takeover misread");
        check(ForegroundHeartbeat.LOST.equals(ForegroundHeartbeat.ended(new JSONObject().put("visible",false).put("ended","HEARTBEAT_LOST"))),"expiry misread");
        check("TAKEN_OVER".equals(ForegroundHeartbeat.ended(new JSONObject().put("visible",false).put("ended","forged"))),"unknown end is not fail-closed");
        check(ForegroundHeartbeat.HIDDEN.equals(ForegroundHeartbeat.ended(new JSONObject().put("visible",false).put("ended","OVERLAY_HIDDEN"))),"broker hide misread as takeover");
        check(!ForegroundHeartbeat.revokes(ForegroundHeartbeat.HIDDEN),"broker hide revokes");
        check(kotlin.contains("OVERLAY_HIDDEN = \""+ForegroundHeartbeat.HIDDEN+"\"")&&kotlin.contains("ended = OVERLAY_HIDDEN"),"overlay does not report broker hides");

        // foreground/stop reasons: only the overlay's own expiry avoids revocation.
        check(ForegroundHeartbeat.LOST.equals(ForegroundHeartbeat.stopOutcome(new JSONObject().put("reason","HEARTBEAT_LOST"))),"expiry stop");
        check("TAKEN_OVER".equals(ForegroundHeartbeat.stopOutcome(new JSONObject().put("reason","USER_TAKEOVER"))),"takeover stop");
        for(String legacy:new String[]{"User took over","Control connection lost",""})
            check("STOPPED".equals(ForegroundHeartbeat.stopOutcome(new JSONObject().put("reason",legacy))),"legacy reason "+legacy);
        check("STOPPED".equals(ForegroundHeartbeat.stopOutcome(new JSONObject())),"agent stop");

        // Revocation is reserved for the user's own actions; unknown codes fail closed.
        for(String user:new String[]{"TAKEN_OVER","STOPPED","PHYSICAL_KEY","DEVICE_LOCKED","SCREEN_OFF","FOREGROUND_CHANGED","SENSITIVE_APP","SOMETHING_NEW"})
            check(ForegroundHeartbeat.revokes(user),user+" must revoke");
        for(String transport:new String[]{"HEARTBEAT_LOST","FOREGROUND_UI_UNAVAILABLE","FOREGROUND_TIMEOUT","FOREGROUND_COMMAND_FAILED","FOREGROUND_UNAVAILABLE","FOREGROUND_FRAMEWORK_REQUIRED","RESULT_LIMIT"})
            check(!ForegroundHeartbeat.revokes(transport),transport+" must not revoke");
        System.out.println("Foreground overlay heartbeat/revocation checks: "+checks);
    }
}
