package org.agentos.assistant;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.database.Cursor;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import java.io.ByteArrayOutputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.json.JSONObject;

public final class CameraVideoStoreTest {
    static int checks;
    static void check(boolean ok, String message) { checks++; if (!ok) throw new AssertionError(message); }
    interface Work { void run() throws Exception; }
    static void fails(String code, Work work) throws Exception {
        try { work.run(); throw new AssertionError(code); }
        catch (IllegalArgumentException | IllegalStateException | IOException expected) { check(code.equals(expected.getMessage()), expected.toString()); }
    }
    static final class Resolver extends ContentResolver {
        Object[] row; int deletes, inserts; String bad=""; Path pendingFile;
        @Override public Uri insert(Uri uri, ContentValues v) {
            check(uri.toString().equals("content://media/external/video/media"),"Video collection, never Images");
            check(v.get("is_pending").equals(1),"Publish pending first");
            check(v.get("relative_path").equals("DCIM/Camera") || v.get("relative_path").equals("Movies/Taku"),"Android-valid video path");
            inserts++; row=new Object[]{42L,v.get("_display_name"),v.get("relative_path")+"/",v.get("mime_type"),
                    pendingFile==null?0L:pendingFile.toFile().length(),
                    v.get("width"),v.get("height"),v.get("duration"),v.get("datetaken"),0,1};
            return ContentUris.withAppendedId(uri,42);
        }
        @Override public ParcelFileDescriptor openFileDescriptor(Uri uri, String mode) throws FileNotFoundException {
            if (bad.equals("pfd") || pendingFile == null) return null;
            try { return ParcelFileDescriptor.open(pendingFile.toFile(), 0); }
            catch (IOException e) { throw new FileNotFoundException(e.getMessage()); }
        }
        @Override public OutputStream openOutputStream(Uri uri) {
            if(bad.equals("output"))return null;
            return new ByteArrayOutputStream(){ @Override public void close(){ row[4]=(long)size(); } };
        }
        @Override public int update(Uri uri,ContentValues v,String s,String[] a) {
            if (v.get("width") != null) row[5] = v.get("width");
            if (v.get("height") != null) row[6] = v.get("height");
            if (v.get("duration") != null) row[7] = v.get("duration");
            check((long)row[4]>0 && v.get("is_pending").equals(0),"Publish after copy");row[10]=0;
            switch(bad){ case "size"->row[4]=1L;case "duration"->row[7]=0L;case "dimensions"->row[5]=42;case "path"->row[2]="Pictures/Taku/";
                case "mime"->row[3]="image/jpeg";case "trash"->row[9]=1;case "pending"->row[10]=1;case "id"->row[0]=43L;default->{} }
            return bad.equals("update")?0:1;
        }
        @Override public Cursor query(Uri uri,String[] p,String s,String[] a,String sort) {
            if(bad.equals("missing"))return null;
            return (Cursor)Proxy.newProxyInstance(Cursor.class.getClassLoader(),new Class<?>[]{Cursor.class},(o,m,v)->switch(m.getName()){
                case "moveToFirst"->true;case "moveToNext"->false;case "getString"->row[(int)v[0]];
                case "getLong"->((Number)row[(int)v[0]]).longValue();case "getInt"->((Number)row[(int)v[0]]).intValue();case "close"->null;default->throw new AssertionError(m);});
        }
        @Override public int delete(Uri uri,String s,String[] a){ check(ContentUris.parseId(uri)==42,"Only new row rolled back");deletes++;return 1; }
    }
    public static void main(String[] args)throws Exception {
        check(CameraLogic.durationSeconds(null)==5 && CameraLogic.durationSeconds(60L)==60,"Bounded duration default");
        for(Object v:new Object[]{0,61,Long.MAX_VALUE,1.5,"5",true}) fails("INVALID_VIDEO_DURATION",()->CameraLogic.durationSeconds(v));
        check(CameraLogic.videoPath("taku").equals("Movies/Taku") && CameraLogic.videoPath("camera").equals("DCIM/Camera"),"Video folders");
        check(CameraLogic.chooseVideoSize(List.of(new int[]{3840,2160},new int[]{1920,1080},new int[]{1280,720}))[0]==1920,"Largest supported bounded size");
        fails("CAMERA_OUTPUT_UNSUPPORTED",()->CameraLogic.chooseVideoSize(List.of(new int[]{3840,2160},new int[]{1920,1440})));
        JSONObject request=new JSONObject().put("lens","front").put("durationSeconds",5).put("withAudio",false).put("saveTo","taku");
        fails("CAMERA_CONFIRMATION_REQUIRED",()->CameraStore.call(null,1000,"record_video",request));
        String decision=UiConfirmationVouchers.phoneApprovalDecision(new JSONObject().put("tool","taku_phone.camera").put("arguments",new JSONObject(request.toString()).put("action","record_video")));
        String voucher=UiConfirmationVouchers.issue("video","thread","turn",decision);
        request.put("confirmation",new JSONObject().put("key","video").put("threadId","thread").put("turnId","turn").put("voucher",voucher));
        for(Object[] mutation:new Object[][]{{"lens","back"},{"durationSeconds",6},{"withAudio",true},{"saveTo","camera"}})
            fails("CAMERA_CONFIRMATION_REQUIRED",()->CameraStore.consumeVideoConfirmation(new JSONObject(request.toString()).put((String)mutation[0],mutation[1])));
        CameraStore.consumeVideoConfirmation(request);fails("CAMERA_CONFIRMATION_REQUIRED",()->CameraStore.consumeVideoConfirmation(request));
        Path file=Path.of(args[0],"video.mp4");Files.write(file,new byte[]{0,0,0,20,'f','t','y','p','i','s','o','m',0,0,0,0});
        for(String path:new String[]{"DCIM/Camera","Movies/Taku"}) {
            Resolver r=new Resolver();JSONObject saved=CameraVideoCapture.publish(r,file.toFile(),path,1234,true);
            check(saved.getLong("durationMs")==5000 && saved.getLong("mediaId")==42 && saved.getLong("sizeBytes")==16 && saved.getInt("width")==1920,"Verified MP4 metadata");
            check(saved.getString("relativePath").equals(path+"/") && r.deletes==0,"Successful publication retained");
        }
        for(String bad:new String[]{"output","update","size","duration","dimensions","path","mime","trash","pending","id","missing"}) {
            Resolver r=new Resolver();r.bad=bad;
            fails(bad.equals("output")?"CAMERA_SAVE_FAILED":"CAMERA_SAVE_NOT_VERIFIED",()->CameraVideoCapture.publish(r,file.toFile(),"Movies/Taku",1,true));
            check(r.deletes==1,"Rollback on "+bad);
        }
        fails("CAMERA_CAPTURE_FAILED",()->CameraVideoCapture.publish(new Resolver(),file.toFile(),"Movies/Taku",1,false));
        MediaMetadataRetriever.audio=null;
        CameraVideoCapture.publish(new Resolver(),file.toFile(),"Movies/Taku",1,false);
        MediaMetadataRetriever.width="3840";fails("CAMERA_CAPTURE_FAILED",()->CameraVideoCapture.publish(new Resolver(),file.toFile(),"Movies/Taku",1,false));
        MediaMetadataRetriever.width="1920";MediaMetadataRetriever.duration="0";
        fails("CAMERA_CAPTURE_FAILED",()->CameraVideoCapture.publish(new Resolver(),file.toFile(),"Movies/Taku",1,false));
        Files.write(file,new byte[16]);fails("CAMERA_CAPTURE_FAILED",()->CameraVideoCapture.publish(new Resolver(),file.toFile(),"Movies/Taku",1,false));
        // Direct MediaStore pending-FD recording publication & rollback path (used on real Android to avoid mediaserver cache SELinux denial).
        Files.write(file,new byte[]{0,0,0,20,'f','t','y','p','i','s','o','m',0,0,0,0});
        MediaMetadataRetriever.duration="5000";MediaMetadataRetriever.width="1920";MediaMetadataRetriever.height="1080";MediaMetadataRetriever.audio="yes";
        Resolver direct=new Resolver();direct.pendingFile=file;
        Uri pending=CameraVideoCapture.createPending(direct,"DCIM/Camera",5678);
        JSONObject published=CameraVideoCapture.publishPending(direct,pending,"DCIM/Camera",true);
        check(published.getLong("mediaId")==42 && published.getLong("sizeBytes")==16 && published.getInt("width")==1920 && direct.deletes==0,"Direct pending-FD publication verified");
        Resolver badDirect=new Resolver();badDirect.pendingFile=file;badDirect.bad="pfd";
        Uri badPending=CameraVideoCapture.createPending(badDirect,"Movies/Taku",5679);
        fails("CAMERA_CAPTURE_FAILED",()->CameraVideoCapture.publishPending(badDirect,badPending,"Movies/Taku",true));
        check(badDirect.deletes==1,"Direct pending-FD rollback on unreadable PFD");
        for (String missing : new String[]{null, "no", "unknown"}) {
            MediaMetadataRetriever.audio = missing;
            Resolver silent = new Resolver(); silent.pendingFile = file;
            Uri row = CameraVideoCapture.createPending(silent, "Movies/Taku", 5680);
            fails("CAMERA_CAPTURE_FAILED", () -> CameraVideoCapture.publishPending(silent, row, "Movies/Taku", true));
            check(silent.deletes == 1 && silent.row[10].equals(1), "Requested audio must be confirmed before publication");
        }
        MediaMetadataRetriever.audio = "yes";
        Resolver stopped = new Resolver(); stopped.pendingFile = file;
        Uri row = CameraVideoCapture.createPending(stopped, "Movies/Taku", 5681);
        var reading = new java.util.concurrent.CountDownLatch(1);
        MediaMetadataRetriever.onAudio = () -> {
            reading.countDown();
            try { Thread.sleep(5000); }
            catch (InterruptedException cancelled) { /* Platform call consumed the interrupt. */ }
        };
        try {
            NativeProviderJobs captures = new NativeProviderJobs("camera-test", 1, 1);
            JSONObject ticket = captures.call(2000, "record_video", new JSONObject(), null, true,
                    () -> CameraVideoCapture.publishPending(stopped, row, "Movies/Taku", true));
            check(reading.await(2, java.util.concurrent.TimeUnit.SECONDS), "Paused in metadata extraction");
            captures.call(2000, "operation/cancel", ticket, null, true, null);
            fails("OPERATION_CANCELLED", () -> {
                for (int i = 0; i < 200; i++) {
                    if (!captures.call(2000, "operation/status", ticket, null, true, null).optBoolean("pending")) break;
                    Thread.sleep(10);
                }
            });
            check(stopped.deletes == 1 && stopped.row[10].equals(1), "Cancelled pending recording was never published");
        } finally { MediaMetadataRetriever.onAudio = null; }
        Files.delete(file);
        System.out.println("CameraVideoStoreTest: "+checks+" checks passed (no camera/device)");
    }
}
