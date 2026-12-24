package org.agentos.assistant;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.media.MediaMetadataRetriever;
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
        boolean nullCursor, ignoreWrite, failPublish, failOutput, failReadback;
        int writes, inserts, deletes;
        long nextId = 100;
        @Override public Cursor query(Uri uri, String[] columns, Bundle args, CancellationSignal signal) {
            check(uri.toString().equals("content://media/external/audio/media"),"Authoritative audio collection");
            if (nullCursor) return null;
            String selection = args.getString(QUERY_ARG_SQL_SELECTION);
            String[] ids = args.getStringArray(QUERY_ARG_SQL_SELECTION_ARGS);
            List<Object[]> selected = new ArrayList<>();
            for (Object[] row : rows) {
                if ((int) row[10] != 0) continue;
                if ((int) row[9] != 0 && (args.getInt(MATCH_TRASHED) != 1 || selection.contains("is_trashed=0"))) continue;
                if (ids != null && (long) row[0] != Long.parseLong(ids[0])) continue;
                selected.add(row);
            }
            int[] position = {-1};
            return (Cursor) Proxy.newProxyInstance(Cursor.class.getClassLoader(),new Class<?>[]{Cursor.class},(proxy,method,values)->switch(method.getName()) {
                case "moveToNext" -> ++position[0]<selected.size();
                case "getString" -> selected.get(position[0])[(int) values[0]];
                case "getLong" -> ((Number) selected.get(position[0])[(int) values[0]]).longValue();
                case "getInt" -> ((Number) selected.get(position[0])[(int) values[0]]).intValue();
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
            for (Object[] row : rows) if ((long)row[0]==ContentUris.parseId(uri)) { row[10]=0;return 1; }
            return 0;
        }
        @Override public Uri insert(Uri uri, ContentValues values) {
            check(!RecorderCapture.running&&!VoiceRecorderService.visible,"Stop capture/foreground host before publishing");
            check(values.get("relative_path").equals("Recordings/")&&values.get("mime_type").equals("audio/mp4")
                    &&values.get("is_pending").equals(1),"New item pending in shared recordings folder");
            inserts++;Object[] row=row(nextId++,"Recordings/",0,1);
            row[1]=values.get("title");row[2]=values.get("_display_name");row[5]=0L;rows.add(row);
            return ContentUris.withAppendedId(uri,(long)row[0]);
        }
        @Override public OutputStream openOutputStream(Uri uri) {
            if (failOutput) return null;
            check(rows.stream().anyMatch(r->(long)r[0]==ContentUris.parseId(uri)&&(int)r[10]==1),"Copy only into the new pending item");
            return new ByteArrayOutputStream();
        }
        @Override public int delete(Uri uri, String selection, String[] args) {
            check(ContentUris.parseId(uri)>=100,"Rollback deletes only a newly inserted item");
            deletes++;rows.removeIf(r->(long)r[0]==ContentUris.parseId(uri));return 1;
        }
    }
    private static JSONObject call(Context context,String method,JSONObject input) throws Exception { return RecorderStore.call(context,method,input); }
    private static JSONObject call(Context context,String method) throws Exception { return call(context,method,new JSONObject()); }
    private static void stopped(Context context) throws Exception {
        long deadline=System.nanoTime()+3_000_000_000L;
        while (call(context,"status").getBoolean("recording")&&System.nanoTime()<deadline) Thread.sleep(20);
        check(!call(context,"status").getBoolean("recording"),"Session eventually stops");
        check(!RecorderCapture.running&&!VoiceRecorderService.visible,"Microphone and notification are released");
        check(context.getCacheDir().list().length==0,"No temporary cache files remain");
    }
    public static void main(String[] argv) throws Exception {
        Path cache=Files.createDirectory(Path.of(argv[0],"capture-cache"));
        Resolver resolver=new Resolver();Context context=new Context(resolver,cache.toFile());
        check(call(context,"status").getInt("recordingsCount")==1,"Count excludes trash, pending and unrelated audio");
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
        resolver.failReadback=true;fails("RECORDER_UPDATE_NOT_VERIFIED",()->call(context,"restore",new JSONObject().put("recordingId",2)));
        resolver.failReadback=false;resolver.nullCursor=false;
        resolver.nullCursor=true;fails("RECORDER_SOURCE_UNAVAILABLE",()->call(context,"list"));resolver.nullCursor=false;
        context.micGranted=false;fails("MICROPHONE_PERMISSION_DENIED",()->call(context,"start"));context.micGranted=true;
        check(!VoiceRecorderService.visible&&cache.toFile().list().length==0,"No capture resource before permission");
        VoiceRecorderService.failAcquire=true;fails("RECORDER_SERVICE_UNAVAILABLE",()->call(context,"start"));VoiceRecorderService.failAcquire=false;stopped(context);
        RecorderCapture.failStart=true;fails("RECORDING_NOT_STARTED",()->call(context,"start"));RecorderCapture.failStart=false;stopped(context);
        JSONObject started=call(context,"start",new JSONObject().put("title","../../Voice / memo"));
        check(started.getString("title").equals("Voice memo")&&started.getInt("maxDurationSeconds")==300,"Sanitized title/default duration");
        fails("RECORDING_ALREADY_ACTIVE",()->call(context,"start"));
        fails("RECORDING_SESSION_MISMATCH",()->call(context,"stop",new JSONObject().put("sessionId","different")));
        check(RecorderCapture.running,"Mismatched stop keeps current capture");
        JSONObject saved=call(context,"stop",new JSONObject().put("sessionId",started.getString("sessionId"))).getJSONObject("recording");
        check(saved.getLong("id")==100&&saved.getLong("sizeBytes")==4&&saved.getLong("durationMs")==1234
                &&saved.getString("contentUri").endsWith("/100"),"Return exact published row and fallback file duration");
        check(MediaMetadataRetriever.reads==1,"Read published metadata when duration not scanned");stopped(context);
        fails("NO_ACTIVE_RECORDING",()->call(context,"stop"));
        call(context,"start");RecorderCapture.failStop=true;fails("RECORDING_FINALIZE_FAILED",()->call(context,"stop"));RecorderCapture.failStop=false;stopped(context);
        resolver.failPublish=true;call(context,"start");fails("RECORDER_SAVE_NOT_VERIFIED",()->call(context,"stop"));resolver.failPublish=false;stopped(context);
        resolver.failOutput=true;call(context,"start");fails("RECORDER_SAVE_FAILED",()->call(context,"stop"));resolver.failOutput=false;stopped(context);
        check(resolver.deletes==2,"Failed publications rolled back");
        int before=resolver.inserts;call(context,"start",new JSONObject().put("maxDurationSeconds",1));stopped(context);
        check(resolver.inserts==before+1,"Deadline stops and publishes automatically");
        call(context,"start");RecorderStore.stopFromNotification(context);stopped(context);
        call(context,"start");RecorderStore.hostDestroyed(VoiceRecorderService.last);stopped(context);
        call(context,"start");RecorderCapture.failed.accept("RECORDING_SIZE_LIMIT");stopped(context);
        check(resolver.inserts==before+4,"Notification, destroyed host and size limit all publish finalized data");
        var oldFailure=RecorderCapture.failed;
        call(context,"start");oldFailure.accept("RECORDING_FAILED");
        check(call(context,"status").getBoolean("recording"),"Old callback cannot stop a new session");
        call(context,"stop");stopped(context);
        Files.delete(cache);
        System.out.println("RecorderStoreTest: " + checks + " checks passed (no capture/device)");
    }
}
