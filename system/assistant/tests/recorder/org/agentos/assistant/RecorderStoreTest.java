package org.agentos.assistant;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.media.MediaMetadataRetriever;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Bundle;
import android.os.CancellationSignal;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/** Production store tests with MediaProvider and capture boundaries substituted, never a device. */
public final class RecorderStoreTest {
    private static final String MATCH_TRASHED = "android:query-arg-match-trashed";
    private static int checks;
    private static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
    private interface Work { void run() throws Exception; }
    private static void fails(String code, Work work) throws Exception {
        try { work.run(); throw new AssertionError("Expected " + code); }
        catch (IllegalArgumentException | IllegalStateException | IOException | SecurityException expected) {
            check(code.equals(expected.getMessage()), expected.toString());
        }
    }
    private static Object[] row(long id, String path, int trash, int pending) {
        return new Object[]{id,"Memo", "Memo.m4a",path,"audio/mp4",1234L,4L,100L,200L,trash,pending};
    }
    private static final class Resolver extends ContentResolver {
        final List<Object[]> rows = new ArrayList<>(List.of(row(1,"Recordings/",0,0),row(2,"Recordings/Sound records/",1,0),
                row(3,"Music/",0,0),row(4,"Ringtones/",0,0),row(5,"Recordings/",0,1)));
        boolean nullCursor, ignoreWrite, failPublish, failInsert, failOutput, failReadback;
        int writes, inserts, deletes;
        volatile CountDownLatch output, copying;
        long nextId = 100;
        int fullRowsRead, largeCollection;
        boolean idOnly, lookupFailed;
        @Override public Cursor query(Uri uri, String[] columns, Bundle args, CancellationSignal signal) {
            if (uri.toString().startsWith("content://media/external/file/")) {
                check(args.getInt(MATCH_TRASHED)==1 && args.getInt("android:query-arg-match-pending")==1
                        && args.getString(QUERY_ARG_SQL_SELECTION)==null,"Probe all states and paths by ID");
                if (lookupFailed) return null;
                long id=ContentUris.parseId(uri);
                return (Cursor) Proxy.newProxyInstance(Cursor.class.getClassLoader(),new Class<?>[]{Cursor.class},(proxy,method,values)->switch(method.getName()) {
                    case "getCount" -> rows.stream().anyMatch(row->(long)row[0]==id) ? 1 : 0;
                    case "close" -> null;
                    default -> throw new AssertionError(method.getName());
                });
            }
            check(uri.toString().equals("content://media/external/audio/media"),"Authoritative audio collection");
            if (nullCursor) return null;
            String selection = args.getString(QUERY_ARG_SQL_SELECTION);
            String[] bindings = args.getStringArray(QUERY_ARG_SQL_SELECTION_ARGS);
            check(selection.contains("relative_path LIKE ?") && bindings[0].equals("Recordings/%"),"Restrict paths in provider");
            check(selection.contains("is_pending=0"),"Pending audio is never part of the recording library");
            boolean byId = selection.contains("_id=?");
            idOnly = columns.length==1 && columns[0].equals("_id");
            int limit=args.getInt(QUERY_ARG_LIMIT), offset=args.getInt(QUERY_ARG_OFFSET);
            if (!idOnly) check(limit>0 && limit<=50,"Every full-row query is paged");
            if (!byId && !idOnly) check("date_modified DESC, _id DESC".equals(args.getString(QUERY_ARG_SQL_SORT_ORDER)),"Deterministic page");
            List<Object[]> selected = new ArrayList<>();
            for (Object[] row : rows) {
                if ((int) row[10] != 0 || !RecorderLogic.isRecordingPath((String)row[3])) continue;
                if ((int) row[9] != 0 && (args.getInt(MATCH_TRASHED) != 1 || selection.contains("is_trashed=0"))) continue;
                if (byId && (long) row[0] != Long.parseLong(bindings[1])) continue;
                selected.add(row);
            }
            int[] position = {offset-1};
            int count = largeCollection==0?selected.size():largeCollection;
            return (Cursor) Proxy.newProxyInstance(Cursor.class.getClassLoader(),new Class<?>[]{Cursor.class},(proxy,method,values)->switch(method.getName()) {
                case "getCount" -> count;
                case "moveToNext" -> {
                    if (columns.length == 1) throw new AssertionError("Status/count cannot materialize rows");
                    boolean found=++position[0]<count && position[0]-offset<limit;
                    if (found) fullRowsRead++;
                    yield found;
                }
                case "getString" -> selected.get(largeCollection==0?position[0]:0)[(int) values[0]];
                case "getLong" -> largeCollection!=0 && (int)values[0]==0 ? (long)count-position[0]
                        : ((Number) selected.get(largeCollection==0?position[0]:0)[(int) values[0]]).longValue();
                case "getInt" -> ((Number) selected.get(largeCollection==0?position[0]:0)[(int) values[0]]).intValue();
                case "close" -> null;
                default -> throw new AssertionError(method.getName());
            });
        }
        @Override public int update(Uri uri, ContentValues values, Bundle extras) {
            check(extras.getInt(MATCH_TRASHED)==1,"Restore/trash explicitly matches trashed rows on Android 17");
            writes++;
            for (Object[] row : rows) if ((long) row[0]==ContentUris.parseId(uri)) {
                check(RecorderLogic.isRecordingPath((String)row[3]),"No mutation outside Recordings");
                if (!ignoreWrite) row[9]=values.get("is_trashed");
                if (failReadback) nullCursor=true;
                check(values.containsKey("date_expires"),"Trash expiry is set/cleared");
                return 1;
            }
            return 0;
        }
        @Override public int update(Uri uri, ContentValues values, String selection, String[] args) {
            check(values.get("is_pending").equals(0),"Legacy update only publishes new rows");
            if (failPublish) return 0;
            for (Object[] row : rows) if ((long)row[0]==ContentUris.parseId(uri) && (int)row[10]==1) { row[10]=0;return 1; }
            return 0;
        }
        @Override public Uri insert(Uri uri, ContentValues values) {
            check(!RecorderCapture.running&&!VoiceRecorderService.visible,"Stop capture/foreground host before publishing");
            check(values.get("relative_path").equals("Recordings/")&&values.get("mime_type").equals("audio/mp4")
                    &&values.get("is_pending").equals(1),"New item pending in shared recordings folder");
            if (failInsert) return null;
            inserts++;Object[] row=row(nextId++,"Recordings/",0,1);
            row[1]=values.get("title");row[2]=values.get("_display_name");row[5]=0L;rows.add(row);
            return ContentUris.withAppendedId(uri,(long)row[0]);
        }
        @Override public OutputStream openOutputStream(Uri uri) {
            if (output != null) {
                copying.countDown();
                try { if (!output.await(3, TimeUnit.SECONDS)) throw new AssertionError("Copy timeout"); }
                catch (InterruptedException e) { throw new AssertionError(e); }
            }
            if (failOutput) return null;
            check(rows.stream().anyMatch(r->(long)r[0]==ContentUris.parseId(uri)&&(int)r[10]==1),"Copy only into the new pending item");
            return new ByteArrayOutputStream();
        }
        @Override public int delete(Uri uri, String selection, String[] args) {
            check(ContentUris.parseId(uri)>=100,"Rollback deletes only a newly inserted item");
            deletes++;rows.removeIf(r->(long)r[0]==ContentUris.parseId(uri));return 1;
        }
    }
    // The real checkpoint path fsyncs on the runner. Give the worker a bounded
    // I/O budget without changing the provider's 100 ms synchronous deadline.
    private static final int WORKER_TIMEOUT_SECONDS = 15;
    private static int seq;
    private static JSONObject startArgs(String title, int seconds) {
        String key = "rec-card-" + (++seq);
        JSONObject args = new JSONObject().put("title", title).put("maxDurationSeconds", seconds);
        JSONObject params = new JSONObject().put("tool", "taku_phone.recorder")
                .put("arguments", new JSONObject(args.toString()).put("action", "start"));
        String decision = UiConfirmationVouchers.phoneApprovalDecision(params);
        String voucher = UiConfirmationVouchers.issue(key, "rec-thread", "rec-turn", decision);
        return args.put("confirmation", new JSONObject().put("key", key)
                .put("threadId", "rec-thread").put("turnId", "rec-turn").put("voucher", voucher));
    }
    private static JSONObject request(Context context,String method,JSONObject input) throws Exception { return RecorderStore.call(context,method,input,2000); }
    private static JSONObject call(Context context,String method,JSONObject input) throws Exception {
        JSONObject result=request(context,method,input);
        if (result.has("operationId")) return awaitPlayback(context, result);
        return result.optBoolean("pending") ? awaitResult(context,method,result) : result;
    }
    private static JSONObject awaitPlayback(Context context, JSONObject ticket) throws Exception {
        for (int i = 0; i < 1000; i++) {
            JSONObject value = request(context, "operation/status", ticket);
            if (!value.optBoolean("pending")) return value;
            Thread.sleep(10);
        }
        throw new AssertionError("Playback ticket did not settle");
    }
    // A busy host can exceed the provider's short synchronous wait even for a successful
    // start or stop. Observe that session without sending a second mutation.
    private static JSONObject awaitResult(Context context,String method,JSONObject ticket) throws Exception {
        String id=ticket.getString("sessionId");
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(WORKER_TIMEOUT_SECONDS);
        do {
            JSONObject state=request(context,"status",new JSONObject());
            JSONObject active=state.optJSONObject("activeSession"), save=state.optJSONObject("pendingSave");
            if ("start".equals(method) && state.getBoolean("recording") && active!=null && id.equals(active.getString("sessionId")))
                return active.put("recording",true);
            // lastResult may still contain the previous failure of a retry in progress.
            if (active==null && (save==null || "PENDING_SAVE".equals(save.getString("phase")))) {
                JSONObject result=state.getJSONObject("lastResult");
                if (!id.equals(result.getString("sessionId"))) throw new AssertionError("Result belongs to another recording");
                if (result.has("error")) throw new IOException(result.getString("error"));
                return result;
            }
            Thread.sleep(10);
        } while (System.nanoTime()<deadline);
        throw new AssertionError("Timed out waiting for recorder "+method+" for "+id
                +": "+request(context,"status",new JSONObject()));
    }
    private static JSONObject call(Context context,String method) throws Exception { return call(context,method,new JSONObject()); }
    private static JSONObject waitFor(Context context, String state) throws Exception {
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(WORKER_TIMEOUT_SECONDS);
        JSONObject status;
        do {
            status=call(context,"status");
            if (status.isNull("activeSession") && (state == null ? status.isNull("pendingSave")
                    : !status.isNull("pendingSave") && state.equals(status.getJSONObject("pendingSave").getString("phase")))) return status;
            Thread.sleep(10);
        } while(System.nanoTime()<deadline);
        throw new AssertionError("Timed out waiting for " + state + ": " + status);
    }
    private static void stopped(Context context) throws Exception {
        check(!waitFor(context,null).getBoolean("recording"),"Session eventually stops");
        check(!RecorderCapture.running&&!VoiceRecorderService.visible&&!RecorderCapture.claimed,"Mic/claim and notification released");
        check(context.getNoBackupFilesDir().list().length==0,"No private staging files remain");
    }
    private static void retryFailure(Context context, Resolver resolver, boolean automatic, String failure) throws Exception {
        String sessionId=call(context,"start",startArgs("Preserve",300)).getString("sessionId");
        JSONObject stop=new JSONObject().put("sessionId",sessionId);
        resolver.failInsert=failure.equals("insert");
        resolver.failOutput=failure.equals("output");
        resolver.failPublish=failure.equals("publish");
        MediaMetadataRetriever.fail=failure.equals("metadata");
        if (automatic) RecorderSessions.finish(context,sessionId,null);
        else fails(resolver.failOutput||resolver.failInsert?"RECORDER_SAVE_FAILED":"RECORDER_SAVE_NOT_VERIFIED",()->call(context,"stop",stop));
        JSONObject status=waitFor(context,"PENDING_SAVE");
        check(sessionId.equals(status.getJSONObject("pendingSave").getString("sessionId")),"Retain exact failed session");
        check(status.getJSONObject("lastResult").has("error")&&!status.getBoolean("recording"),"Surface save failure");
        check(!RecorderCapture.running&&!VoiceRecorderService.visible&&!RecorderCapture.claimed,"No microphone held during retry");
        check(Files.size(context.getNoBackupFilesDir().toPath().resolve("voice-memo.m4a"))==4,"Finalized data survives save failure");
        fails("RECORDER_SAVE_PENDING",()->call(context,"start",startArgs("No overwrite",300)));
        fails("RECORDING_SESSION_MISMATCH",()->call(context,"stop",new JSONObject().put("sessionId","wrong")));
        fails("RECORDER_SAVE_PENDING",()->call(context,"stop"));
        int inserts=resolver.inserts;
        if (automatic && MediaMetadataRetriever.fail) {
            restart();
            check(sessionId.equals(call(context,"status").getJSONObject("pendingSave").getString("sessionId")),"Restore retry marker");
        }
        resolver.failInsert=resolver.failOutput=resolver.failPublish=MediaMetadataRetriever.fail=false;
        JSONObject saved=call(context,"stop",stop);
        check(saved.getBoolean("stopped")&&saved.getJSONObject("recording").getLong("sizeBytes")==4,"Retry publishes original data");
        check(call(context,"stop",stop).similar(saved),"Repeated stop is idempotent");
        check(resolver.inserts==inserts+(failure.equals("output")||failure.equals("insert")?1:0),"No duplicate visible row after metadata read failed");
        stopped(context);
    }
    private static void restart() throws Exception {
        for (String field : new String[]{"current","loaded"}) { // Simulate process recreation before retry.
            var slot=RecorderSessions.class.getDeclaredField(field);
            slot.setAccessible(true);
            if (field.equals("current")) slot.set(null,null); else slot.setBoolean(null,false);
        }
    }
    private static void retryLostTarget(Context context, Resolver resolver, boolean pending) throws Exception {
        String id=call(context,"start",startArgs("Lost target",300)).getString("sessionId");
        JSONObject stop=new JSONObject().put("sessionId",id);
        resolver.failPublish=pending;
        MediaMetadataRetriever.fail=!pending;
        fails("RECORDER_SAVE_NOT_VERIFIED",()->call(context,"stop",stop));
        resolver.failPublish=MediaMetadataRetriever.fail=false;
        int inserts=resolver.inserts;
        Object[] target=resolver.rows.get(resolver.rows.size()-1);
        check((int)target[10]==(pending?1:0),"Exercise both pending expiry and loss of a published item");
        if (!pending) {
            target[3]="Music/";
            fails("RECORDER_SAVE_NOT_VERIFIED",()->call(context,"stop",stop));
            check(resolver.inserts==inserts,"A moved item is not a deleted item");
        }
        resolver.rows.remove(target);
        restart();
        resolver.lookupFailed=true;
        fails("RECORDER_SAVE_NOT_VERIFIED",()->call(context,"stop",stop));
        resolver.lookupFailed=false;
        android.provider.MediaStore.mounted=false;
        fails("RECORDER_SAVE_NOT_VERIFIED",()->call(context,"stop",stop));
        android.provider.MediaStore.mounted=true;
        check(resolver.inserts==inserts,"An unavailable query or volume never creates another copy");
        JSONObject saved=call(context,"stop",stop);
        check(saved.getJSONObject("recording").getLong("id")!=(long)target[0] && saved.getJSONObject("recording").getLong("sizeBytes")==4,
                "A missing row is republished from the private copy");
        check(call(context,"stop",stop).similar(saved)&&resolver.inserts==inserts+1,"Republish exactly once");
        stopped(context);
    }
    private static void concurrentOperations(Context context, Resolver resolver) throws Exception {
        VoiceRecorderService.ready=new CountDownLatch(1);
        JSONObject starting=request(context,"start",startArgs("Delayed service",300));
        check(starting.getBoolean("pending"),"Slow service returns a job without blocking Binder");
        String sessionId=starting.getString("sessionId");
        check(call(context,"status").getJSONObject("activeSession").getString("phase").equals("STARTING"),"Startup observable");
        check(request(context,"stop",new JSONObject().put("sessionId",sessionId)).getBoolean("pending"),"Cancellation accepted during startup");
        VoiceRecorderService.ready.countDown();
        stopped(context);
        check("RECORDING_CANCELLED".equals(call(context,"status").getJSONObject("lastResult").getString("error")),"No mic opened after cancellation");

        JSONObject next=call(context,"start",startArgs("Delayed output",300));
        RecorderSessions.finish(context,sessionId,null);
        check(call(context,"status").getBoolean("recording"),"Stale notification cannot stop a newer recording");
        resolver.output=new CountDownLatch(1);
        resolver.copying=new CountDownLatch(1);
        JSONObject stop=new JSONObject().put("sessionId",next.getString("sessionId"));
        JSONObject saving=request(context,"stop",stop);
        check(saving.getBoolean("pending"),"Slow save returns pending");
        check(resolver.copying.await(WORKER_TIMEOUT_SECONDS,TimeUnit.SECONDS),"Worker is copying");
        check(call(context,"status").getJSONObject("pendingSave").getString("phase").equals("SAVING"),"Save status is available");
        check(!VoiceRecorderService.visible&&!RecorderCapture.claimed,"Release microphone before publishing");
        int inserts=resolver.inserts;
        check(request(context,"stop",stop).getBoolean("pending"),"Concurrent stop coalesces");
        resolver.output.countDown();
        JSONObject saved=awaitResult(context,"stop",saving);
        check(saved.getBoolean("stopped") && saved.getJSONObject("recording").getLong("sizeBytes")==4
                && next.getString("sessionId").equals(saved.getString("sessionId")),"Slow save returns the completed recording for this session");
        stopped(context);
        check(resolver.inserts==inserts,"No duplicate publish");
        resolver.output=null;
        RecorderCapture.busy=true;
        fails("RESOURCE_BUSY",()->call(context,"start",startArgs("Mic in use",300)));
        RecorderCapture.busy=false;
        call(context,"start",startArgs("Silenced",300));
        RecorderCapture.failed.accept("CAPTURE_SILENCED");
        JSONObject result=waitFor(context,null).getJSONObject("lastResult");
        check(result.getBoolean("interrupted")&&"CAPTURE_SILENCED".equals(result.getString("warning"))
                &&result.has("recording")&&VoiceRecorderService.warnings==1,"Report silencing and retain partial audio");
    }
    public static void main(String[] argv) throws Exception {
        Path cache=Files.createDirectory(Path.of(argv[0],"capture-cache"));
        Resolver resolver=new Resolver();Context context=new Context(resolver,cache.toFile());
        check(call(context,"status").getInt("recordingsCount")==1,"Count excludes trash, pending and unrelated audio");
        resolver.largeCollection=100_000;
        check(call(context,"status").getInt("recordingsCount")==100_000 && resolver.fullRowsRead==0 && resolver.idOnly,
                "Large library status reads a narrow count without walking recordings");
        JSONObject smallPage=call(context,"list",new JSONObject().put("limit",2).put("offset",17));
        check(smallPage.getInt("total")==100_000 && smallPage.getInt("nextOffset")==19 && resolver.fullRowsRead==2
                && smallPage.getJSONArray("items").getJSONObject(0).getLong("id")==99983L,"Only the requested page is materialized");
        resolver.largeCollection=0;
        check(call(context,"list").getInt("total")==1,"Default list scope");
        check(call(context,"list",new JSONObject().put("includeTrashed",true)).getInt("total")==2,"List includes trash with query bundle");
        check(call(context,"get",new JSONObject().put("recordingId",2)).getBoolean("isTrashed"),"Get resolves trash");
        for (int id:new int[]{3,4,5,999}) fails("RECORDING_NOT_FOUND",()->call(context,"trash",new JSONObject().put("recordingId",id)));
        check(resolver.writes==0,"Unrelated audio never updated");
        JSONObject restored=call(context,"restore",new JSONObject().put("recordingId",2));
        check(!restored.getBoolean("trashed")&&!restored.getJSONObject("recording").getBoolean("isTrashed"),"Verified restore");
        call(context,"restore",new JSONObject().put("recordingId",2));check(resolver.writes==1,"Idempotent restore");
        call(context,"trash",new JSONObject().put("recordingId",2));call(context,"trash",new JSONObject().put("recordingId",2));
        check(resolver.writes==2,"Idempotent trash");
        resolver.ignoreWrite=true;fails("RECORDER_UPDATE_NOT_VERIFIED",()->call(context,"restore",new JSONObject().put("recordingId",2)));resolver.ignoreWrite=false;
        check(call(context,"playback_status").getString("state").equals("idle")
                && call(context,"status").getJSONObject("playback").isNull("recordingId"), "Idle observable in both status methods");
        for (String action : new String[]{"play", "pause", "stop_playback"}) fails("NO_ACTIVE_PLAYBACK", () -> call(context, action));
        for (int invalid : new int[]{3,4,5,999}) fails("RECORDING_NOT_FOUND", () -> call(context,"play",new JSONObject().put("recordingId",invalid)));
        fails("RECORDING_IS_TRASHED", () -> call(context,"play",new JSONObject().put("recordingId",2)));
        for (Object position : new Object[]{-1,1.5,"1",JSONObject.NULL}) fails("INVALID_POSITION", () -> call(context,"play",new JSONObject().put("recordingId",1).put("positionMs",position)));
        for (boolean prepare : new boolean[]{true, false}) {
            MediaPlayer.delayPrepare = prepare;
            MediaPlayer.delaySeek = !prepare;
            int starts = MediaPlayer.starts;
            MediaPlayer previous = MediaPlayer.last;
            JSONObject ticket = request(context, "play", new JSONObject().put("recordingId",1).put("positionMs",400));
            for (int i=0; i<200 && (MediaPlayer.last == previous || (prepare ? MediaPlayer.last.prepared == null
                    : MediaPlayer.last.seek == null)); i++) Thread.sleep(5);
            MediaPlayer delayed = MediaPlayer.last;
            check(delayed != null && delayed != previous && (prepare ? delayed.prepared != null : delayed.seek != null),
                    "Player registered the delayed callback");
            fails("OPERATION_NOT_FOUND", () -> RecorderStore.call(context, "operation/status", ticket, 2001));
            fails("OPERATION_BUSY", () -> request(context, "play", new JSONObject().put("recordingId",1)));
            var prepared = delayed.prepared;
            var sought = delayed.seek;
            check(ticket.getBoolean("pending") && call(context,"playback_status").getString("state").equals("preparing"),
                    "Status remains available while preparing or seeking");
            check(call(context,"stop_playback").getBoolean("stopped"), "Stop during pending playback");
            if (prepare) prepared.onPrepared(delayed); else sought.onSeekComplete(delayed);
            fails("OPERATION_CANCELLED", () -> awaitPlayback(context, ticket));
            check(MediaPlayer.starts == starts && delayed.released && call(context,"playback_status").getString("state").equals("idle"),
                    "A late callback cannot start a cancelled player");
        }
        MediaPlayer.delayPrepare = MediaPlayer.delaySeek = false;
        JSONObject playing=call(context,"play",new JSONObject().put("recordingId",1).put("positionMs",400));
        check(playing.getBoolean("playing") && playing.getString("state").equals("playing") && playing.getLong("recordingId")==1
                && playing.getLong("positionMs")==400 && playing.getLong("durationMs")==1234, "Actual player position/duration exposed");
        MediaPlayer first=MediaPlayer.last;
        var oldCompletion=first.completion;
        check(call(context,"pause").getString("state").equals("paused"), "Pause retains playback");
        fails("NO_ACTIVE_PLAYBACK", () -> call(context,"pause"));
        check(call(context,"play").getLong("positionMs")==400 && MediaPlayer.last==first, "Omitted ID resumes existing paused memo");
        call(context,"play",new JSONObject().put("recordingId",1).put("positionMs",100));
        check(first.released && MediaPlayer.live==1, "New memo releases previous player");
        oldCompletion.onCompletion(first);
        check(call(context,"playback_status").getBoolean("playing"), "Stale completion cannot stop new player");
        MediaPlayer.last.completion.onCompletion(MediaPlayer.last);
        check(call(context,"playback_status").getString("state").equals("idle") && MediaPlayer.live==0, "Completion releases and resets idle");
        call(context,"play",new JSONObject().put("recordingId",1));
        MediaPlayer.last.error.onError(MediaPlayer.last,1,2);
        check(call(context,"playback_status").getString("state").equals("idle") && MediaPlayer.live==0, "Error releases and resets idle");
        for (boolean prepare : new boolean[]{true,false}) {
            MediaPlayer.failPrepare=prepare; MediaPlayer.failStart=!prepare;
            fails("RECORDER_PLAYBACK_FAILED", () -> call(context,"play",new JSONObject().put("recordingId",1)));
            check(MediaPlayer.live==0, "Failed prepare/start releases resources");
        }
        MediaPlayer.failPrepare=false;MediaPlayer.failStart=false;
        fails("INVALID_POSITION", () -> call(context,"play",new JSONObject().put("recordingId",1).put("positionMs",1235)));
        check(MediaPlayer.live==0,"Invalid seek cleans up new player");
        call(context,"play",new JSONObject().put("recordingId",1).put("positionMs",1234));
        check(call(context,"stop_playback").getBoolean("stopped") && MediaPlayer.live==0,"Stop releases including end-position playback");
        call(context,"play",new JSONObject().put("recordingId",1));call(context,"pause");
        resolver.rows.get(0)[9]=1;
        fails("RECORDING_IS_TRASHED", () -> call(context,"play"));
        check(MediaPlayer.live==0,"Resume re-verifies non-trashed memo");resolver.rows.get(0)[9]=0;
        resolver.failReadback=true;fails("RECORDER_UPDATE_NOT_VERIFIED",()->call(context,"restore",new JSONObject().put("recordingId",2)));
        resolver.failReadback=false;resolver.nullCursor=false;
        resolver.nullCursor=true;fails("RECORDER_SOURCE_UNAVAILABLE",()->call(context,"list"));resolver.nullCursor=false;
        // Provider-side voucher enforcement: raw CLI start fails BEFORE mic/service/cache access.
        fails("RECORDER_CONFIRMATION_REQUIRED",()->call(context,"start",new JSONObject().put("title","Unconfirmed").put("maxDurationSeconds",60)));
        fails("RECORDER_CONFIRMATION_REQUIRED",()->call(context,"start",new JSONObject().put("title","Forged").put("maxDurationSeconds",60)
                .put("confirmation",new JSONObject().put("key","k").put("threadId","t").put("turnId","u").put("voucher","forged"))));
        JSONObject mismatched=startArgs("Approved title",60);
        mismatched.put("title","Swapped title");
        fails("RECORDER_CONFIRMATION_REQUIRED",()->call(context,"start",mismatched));
        JSONObject mismatchedDuration=startArgs("Approved title",60);
        mismatchedDuration.put("maxDurationSeconds",300);
        fails("RECORDER_CONFIRMATION_REQUIRED",()->call(context,"start",mismatchedDuration));
        check(!VoiceRecorderService.visible&&cache.toFile().list().length==0,"Unconfirmed/forged start never touches mic or cache");

        context.micGranted=false;fails("MICROPHONE_PERMISSION_DENIED",()->call(context,"start",startArgs("No mic",300)));context.micGranted=true;
        check(!VoiceRecorderService.visible&&cache.toFile().list().length==0,"No capture resource before permission");
        VoiceRecorderService.failAcquire=true;fails("RECORDER_SERVICE_UNAVAILABLE",()->call(context,"start",startArgs("No service",300)));VoiceRecorderService.failAcquire=false;stopped(context);
        RecorderCapture.failStart=true;fails("RECORDING_NOT_STARTED",()->call(context,"start",startArgs("No capture",300)));RecorderCapture.failStart=false;stopped(context);
        call(context,"play",new JSONObject().put("recordingId",1));
        JSONObject validStart=startArgs("../../Voice / memo",300);
        JSONObject started=call(context,"start",validStart);
        check(MediaPlayer.live==0,"Starting mic capture stops playback under shared monitor");
        fails("RECORDING_ALREADY_ACTIVE", () -> call(context,"play",new JSONObject().put("recordingId",1)));
        check(started.getString("title").equals("Voice memo")&&started.getInt("maxDurationSeconds")==300,"Sanitized title/default duration");
        fails("RECORDER_CONFIRMATION_REQUIRED",()->call(context,"start",validStart)); // Voucher cannot be replayed.
        fails("RECORDING_ALREADY_ACTIVE",()->call(context,"start",startArgs("Second",300)));
        fails("RECORDING_SESSION_MISMATCH",()->call(context,"stop",new JSONObject().put("sessionId","different")));
        check(RecorderCapture.running,"Mismatched stop keeps current capture");
        JSONObject saved=call(context,"stop",new JSONObject().put("sessionId",started.getString("sessionId"))).getJSONObject("recording");
        check(saved.getLong("id")==100&&saved.getLong("sizeBytes")==4&&saved.getLong("durationMs")==1234
                &&saved.getString("contentUri").endsWith("/100"),"Return exact published row and fallback file duration");
        check(MediaMetadataRetriever.reads==1,"Read published metadata when duration not scanned");stopped(context);
        fails("NO_ACTIVE_RECORDING",()->call(context,"stop"));
        call(context,"start",startArgs("Fail stop",300));RecorderCapture.failStop=true;fails("RECORDING_FINALIZE_FAILED",()->call(context,"stop"));RecorderCapture.failStop=false;stopped(context);
        for (boolean automatic : new boolean[]{false,true}) {
            retryFailure(context,resolver,automatic,"insert");
            retryFailure(context,resolver,automatic,"output");
            retryFailure(context,resolver,automatic,"metadata");
            retryFailure(context,resolver,automatic,"publish");
        }
        check(resolver.deletes==2,"Only the two failed copies roll back their pending rows");
        retryLostTarget(context,resolver,false);
        retryLostTarget(context,resolver,true);
        concurrentOperations(context,resolver);
        int before=resolver.inserts;call(context,"start",startArgs("Deadline",1));stopped(context);
        check(resolver.inserts==before+1,"Deadline stops and publishes automatically");
        RecorderSessions.finish(context,call(context,"start",startArgs("Notif",300)).getString("sessionId"),null);stopped(context);
        RecorderSessions.finish(context,call(context,"start",startArgs("Host",300)).getString("sessionId"),null);stopped(context);
        call(context,"start",startArgs("Limit",300));RecorderCapture.failed.accept("RECORDING_SIZE_LIMIT");stopped(context);
        check(resolver.inserts==before+4,"Notification, destroyed host and size limit all publish finalized data");
        var oldFailure=RecorderCapture.failed;
        call(context,"start",startArgs("Fresh",300));oldFailure.accept("RECORDING_FAILED");
        check(call(context,"status").getBoolean("recording"),"Old callback cannot stop a new session");
        call(context,"stop");stopped(context);
        Files.delete(cache);
        System.out.println("RecorderStoreTest: " + checks + " checks passed (no capture/device)");
    }
}
