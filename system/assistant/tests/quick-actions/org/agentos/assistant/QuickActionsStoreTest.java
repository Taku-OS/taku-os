package org.agentos.assistant;

import android.app.WallpaperManager;
import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.media.MediaExtractor;
import android.media.MediaMetadataRetriever;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import android.os.PersistableBundle;
import java.awt.image.BufferedImage;
import java.io.*;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.imageio.ImageIO;
import org.json.JSONObject;

/** Real provider store/media algorithms; Android services are the only host doubles. */
public final class QuickActionsStoreTest {
    private static int checks;
    private static void check(boolean ok,String message){checks++;if(!ok)throw new AssertionError(message);}
    private interface Work{void run()throws Exception;}
    private static void fails(String code,Work work)throws Exception{
        try{work.run();throw new AssertionError("Expected "+code);}catch(IOException|IllegalArgumentException|IllegalStateException|SecurityException expected){check(code.equals(expected.getMessage()),expected.toString());}
    }
    private static final class Resolver extends ContentResolver {
        byte[] image,published;Map<String,Object> source=new LinkedHashMap<>(),row;int inserts,deletes,updates;Runnable onOpen=()->{},onClose=()->{};String fail="";
        Resolver(byte[] image){this.image=image;source.put("_id",42L);source.put("volume_name","external_primary");source.put("relative_path","Pictures/");source.put("generation_modified",77L);source.put("_display_name","Image.png");source.put("_size",(long)image.length);source.put("is_pending",0);source.put("is_trashed",0);source.put("mime_type","image/png");}
        public Cursor query(Uri uri,String[] columns,String selection,String[] args,String order){
            Map<String,Object> values=uri.toString().endsWith("/42")?source:row;
            if(values==source)check("is_pending=0 AND is_trashed=0".equals(selection),"Wallpaper excludes pending/trash at source");
            if(fail.equals("cursor")&&values==row)return null;
            int[] position={-1};
            return (Cursor)Proxy.newProxyInstance(Cursor.class.getClassLoader(),new Class[]{Cursor.class},(proxy,method,input)->switch(method.getName()){
                case "moveToFirst"->{position[0]=0;yield values!=null;}
                case "moveToNext"->++position[0]<(fail.equals("duplicate")?2:1);
                case "isNull"->values.get(columns[(int)input[0]])==null;
                case "getString"->String.valueOf(values.get(columns[(int)input[0]]));
                case "getLong"->((Number)values.get(columns[(int)input[0]])).longValue();
                case "getInt"->((Number)values.get(columns[(int)input[0]])).intValue();
                case "close"->null;
                default->throw new AssertionError(method.getName());
            });
        }
        public InputStream openInputStream(Uri uri){onOpen.run();return new ByteArrayInputStream(image);}
        public Uri insert(Uri uri,ContentValues values){
            inserts++;check(values.get("is_pending").equals(1),"Publish begins pending");
            row=new LinkedHashMap<>();row.put("_id",43L);row.put("_size",0L);row.put("is_trashed",0);row.put("duration",1234L);
            for(String key:new String[]{"_display_name","relative_path","mime_type","width","height","datetaken","is_pending"})row.put(key,values.get(key));
            return ContentUris.withAppendedId(uri,43);
        }
        public OutputStream openOutputStream(Uri uri){
            check(row.get("is_pending").equals(1),"Write only while pending");
            return new ByteArrayOutputStream(){public void close(){published=toByteArray();row.put("_size",(long)published.length);onClose.run();}};
        }
        public int update(Uri uri,ContentValues values,String selection,String[] args){
            updates++;check(published!=null&&values.get("is_pending").equals(0),"Finalize only after output closes");row.put("is_pending",0);
            switch(fail){case "size"->row.put("_size",1L);case "pending"->row.put("is_pending",1);case "trash"->row.put("is_trashed",1);
                case "path"->row.put("relative_path","Elsewhere/");case "mime"->row.put("mime_type","bad");case "dimensions"->row.put("width",1);}
            return fail.equals("update")?0:1;
        }
        public int delete(Uri uri,String selection,String[] args){deletes++;return 1;}
    }
    static JSONObject call(Context context,String method)throws Exception{return QuickActionsStore.call(context,method,new JSONObject());}
    static JSONObject approve(JSONObject image){
        JSONObject args=new JSONObject(image.toString()).put("action","wallpaper_set");
        String decision=UiConfirmationVouchers.phoneApprovalDecision(new JSONObject().put("tool","quick_actions").put("arguments",args));
        args.remove("action");
        return args.put("confirmation",new JSONObject().put("key","image-card").put("threadId","t").put("turnId","u")
                .put("voucher",UiConfirmationVouchers.issue("image-card","t","u",decision)));
    }
    private static JSONObject submitStatus(Context context) throws Exception {
        JSONObject result = QuickActionsStore.dispatch(context, 1000, "screen_record_status", new JSONObject());
        check(result.getBoolean("pending"), "Binder returns a status ticket");
        return new JSONObject().put("operationId", result.getString("operationId"));
    }

    private static JSONObject await(Context context, JSONObject ticket) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        do {
            JSONObject result = QuickActionsStore.dispatch(context, 1000, "operation/status", ticket);
            if (!result.optBoolean("pending")) return result;
            Thread.sleep(5);
        } while (System.nanoTime() < end);
        throw new AssertionError("Status worker did not release its slot");
    }

    private static void recordingStatus(Context context) throws Exception {
        Thread caller = Thread.currentThread();
        CountDownLatch started = new CountDownLatch(1), interrupted = new CountDownLatch(1), resume = new CountDownLatch(1);
        NativeClient.broker = (request, timeout) -> {
            if (Thread.currentThread() == caller || !request.getString("action").equals("status")
                    || timeout <= 0 || timeout > 3000) throw new AssertionError("Unbounded or inline status");
            started.countDown();
            try { resume.await(timeout, TimeUnit.MILLISECONDS); }
            catch (InterruptedException consumed) {
                interrupted.countDown();
                resume.await(timeout, TimeUnit.MILLISECONDS);
            }
            return new JSONObject().put("recording", true);
        };
        JSONObject ticket = submitStatus(context);
        try {
            check(started.await(2, TimeUnit.SECONDS), "Status reached broker on worker");
            fails("OPERATION_BUSY", () -> submitStatus(context));
            fails("OPERATION_NOT_FOUND", () -> QuickActionsStore.dispatch(context, 2000, "operation/cancel", ticket));
            check(QuickActionsStore.dispatch(context, 1000, "wallpaper_get", new JSONObject()).has("systemWallpaperId"),
                    "Unrelated call can complete during broker stall");
            QuickActionsStore.dispatch(context, 1000, "operation/cancel", ticket);
            check(interrupted.await(2, TimeUnit.SECONDS), "Cancellation interrupts the broker worker");
            fails("OPERATION_BUSY", () -> submitStatus(context));
        } finally { resume.countDown(); }
        fails("OPERATION_CANCELLED", () -> await(context, ticket));
        NativeClient.broker = (request, timeout) -> {
            if (timeout <= 0 || timeout > 3000) throw new AssertionError("Missing whole-exchange bound");
            throw new java.net.SocketTimeoutException();
        };
        fails("OPERATION_TIMEOUT", () -> await(context, submitStatus(context)));
        NativeClient.broker = (request, timeout) -> new JSONObject().put("recording", false);
        check(!await(context, submitStatus(context)).getBoolean("recording"), "Slot reused after timeout and cancellation");
    }

    private static final class Stop implements NativeClient.Exchange {
        final CountDownLatch started = new CountDownLatch(1), resume = new CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        final String id;
        final boolean fail;
        volatile Thread worker;
        Stop(String id, boolean fail) { this.id = id; this.fail = fail; }
        public JSONObject call(JSONObject request, int timeout) throws Exception {
            calls.incrementAndGet();
            if (!request.getString("action").equals("stop") || !id.equals(request.getJSONObject("arguments").getString("sessionId")))
                throw new AssertionError("Wrong stop target");
            worker = Thread.currentThread();
            started.countDown();
            if (!resume.await(5, TimeUnit.SECONDS)) throw new AssertionError("Stop test stalled");
            if (fail) throw new IOException("Broker unavailable");
            return new JSONObject().put("stopped", true);
        }
        void finish() throws Exception {
            resume.countDown();
            worker.join(2000);
            check(!worker.isAlive() && calls.get() == 1, "Exactly one stop worker finishes");
        }
    }

    private static Stop stopBurst(String id, boolean fail) throws Exception {
        Stop stop = new Stop(id, fail);
        NativeClient.broker = stop;
        CountDownLatch go = new CountDownLatch(1);
        Thread[] taps = new Thread[12];
        for (int i = 0; i < taps.length; i++) {
            taps[i] = new Thread(() -> {
                try { go.await(); } catch (InterruptedException e) { throw new AssertionError(e); }
                QuickActionsStore.stopFromIndicator(id);
            });
            taps[i].start();
        }
        go.countDown();
        for (Thread tap : taps) { tap.join(2000); check(!tap.isAlive(), "Stop tap returns without waiting on IPC"); }
        check(stop.started.await(2, TimeUnit.SECONDS), "Active session reaches broker");
        check(stop.calls.get() == 1, "Simultaneous taps coalesced");
        return stop;
    }

    private static void indicatorStops(Context context, JSONObject recording, String decision) throws Exception {
        String first = recording.getString("sessionId");
        stopBurst(first, true).finish();
        check(ScreenRecordIndicatorService.active, "Failure retains indicator for retry");
        stopBurst(first, false).finish();
        Stop late = stopBurst(first, false);
        QuickActionsStore.call(context, "release_screen_record", new JSONObject().put("sessionId", first)
                .put("lease", recording.getString("lease")));
        String next = java.util.UUID.randomUUID().toString(), lease = java.util.UUID.randomUUID().toString();
        JSONObject second = new JSONObject(recording.toString()).put("sessionId", next).put("lease", lease);
        second.getJSONObject("confirmation").put("voucher", UiConfirmationVouchers.issue("record-card","t","u",decision));
        QuickActionsStore.call(context, "consume_screen_record_voucher", second);
        Stop current = stopBurst(next, false);
        late.finish();
        QuickActionsStore.stopFromIndicator(first);
        QuickActionsStore.stopFromIndicator(next);
        current.finish();
        check(ScreenRecordIndicatorService.active, "Late completion did not release the new session");
        QuickActionsStore.call(context, "release_screen_record", new JSONObject().put("sessionId", next).put("lease", lease));
    }

    public static void main(String[] args)throws Exception {
        ByteArrayOutputStream png=new ByteArrayOutputStream();ImageIO.write(new BufferedImage(128,256,BufferedImage.TYPE_INT_RGB),"png",png);
        Resolver resolver=new Resolver(png.toByteArray());Context context=new Context(resolver);
        android.os.UserManager users=new android.os.UserManager();
        context.services.put(android.os.UserManager.class,users);
        users.foreground=false;
        fails("ANDROID_USER_CHANGED",()->call(context,"screenshot"));
        users.foreground=true;
        ClipboardManager clipboard=new ClipboardManager();WallpaperManager wallpaper=new WallpaperManager();
        android.app.KeyguardManager keyguard=new android.app.KeyguardManager();
        context.services.put(ClipboardManager.class,clipboard);context.services.put(WallpaperManager.class,wallpaper);
        context.services.put(android.app.KeyguardManager.class,keyguard);
        context.services.remove(android.app.KeyguardManager.class);
        fails("CLIPBOARD_LOCKED",()->call(context,"clipboard_get"));
        context.services.put(android.app.KeyguardManager.class,keyguard);
        keyguard.showing=true;
        for(String method:new String[]{"clipboard_get","clipboard_clear","clipboard_set"})
            fails("CLIPBOARD_LOCKED",()->QuickActionsStore.call(context,method,method.equals("clipboard_set")?new JSONObject().put("text","x"):new JSONObject()));
        keyguard.showing=false;
        keyguard.locked=true;fails("CLIPBOARD_LOCKED",()->call(context,"clipboard_get"));keyguard.locked=false;
        context.clipboardPermission=-1;fails("QUICK_ACTIONS_PERMISSION_DENIED",()->call(context,"clipboard_get"));context.clipboardPermission=0;
        check(!call(context,"clipboard_get").getBoolean("hasClip"),"Empty clipboard");
        JSONObject set=QuickActionsStore.call(context,"clipboard_set",new JSONObject().put("text","Safe note"));
        check(set.getBoolean("set")&&set.getInt("charLength")==9,"Verified clipboard set");
        JSONObject get=call(context,"clipboard_get");check(get.getString("text").equals("Safe note")&&!get.getBoolean("redacted")&&get.getLong("timestampMs")==123,"Authoritative safe clipboard");
        clipboard.onRead=()->keyguard.showing=true;
        fails("CLIPBOARD_LOCKED",()->call(context,"clipboard_get"));
        clipboard.onRead=()->{};keyguard.showing=false;
        clipboard.clip=new ClipData("safe","123");clipboard.clip.addItem(new ClipData.Item("456"));
        check(call(context,"clipboard_get").isNull("text"),"Split numeric code is redacted");
        clipboard.clip=new ClipData("safe","ordinary");ClipData.Item html=new ClipData.Item(null);html.html="password=secret";
        clipboard.clip.addItem(html);check(call(context,"clipboard_get").isNull("text"),"HTML-only item triggers redaction");
        for(String secret:new String[]{"123456","OTP 111222","password=hunter2","x".repeat(18000)+" api_key=secret"}){
            clipboard.clip=new ClipData("safe",secret);get=call(context,"clipboard_get");
            check(get.getBoolean("redacted")&&get.isNull("text")&&get.isNull("label")&&get.getString("redactionReason").equals("OTP_OR_SECRET_DETECTED"),"Full-content secret redaction");
        }
        clipboard.clip=new ClipData("password=abc","safe");check(call(context,"clipboard_get").isNull("label"),"Sensitive label never leaks");
        clipboard.clip=new ClipData("label","safe");clipboard.clip.addItem(new ClipData.Item("OTP 234567"));check(call(context,"clipboard_get").isNull("text"),"All items scanned");
        clipboard.clip=new ClipData("label","safe");clipboard.clip.getItemAt(0).html="password=hunter2";check(call(context,"clipboard_get").isNull("text"),"HTML credential redaction");
        QuickActionsStore.call(context,"clipboard_set",new JSONObject().put("text","private").put("sensitive",true));
        check(call(context,"clipboard_get").getString("redactionReason").equals("SENSITIVE_CLIPBOARD_FLAG"),"System sensitive flag takes precedence");
        clipboard.clip=new ClipData("safe","x".repeat(16383)+"😀more");get=call(context,"clipboard_get");
        check(get.getBoolean("truncated")&&get.getString("text").length()==16383&&get.getInt("charLength")==16389,"Safe surrogate truncation preserves original length");
        clipboard.reject=true;fails("CLIPBOARD_UPDATE_NOT_VERIFIED",()->QuickActionsStore.call(context,"clipboard_set",new JSONObject().put("text","other")));
        fails("CLIPBOARD_UPDATE_NOT_VERIFIED",()->call(context,"clipboard_clear"));clipboard.reject=false;
        check(call(context,"clipboard_clear").getBoolean("cleared")&&!clipboard.hasPrimaryClip(),"Clear verifies empty");
        recordingStatus(context);
        String sessionId=java.util.UUID.randomUUID().toString(),lease=java.util.UUID.randomUUID().toString();
        JSONObject recording=new JSONObject().put("title","Approved").put("maxDurationSeconds",30)
                .put("relativePath","Movies/ScreenRecordings/").put("withAudio",false);
        String decision=UiConfirmationVouchers.quickActionDecision("screen_record_start",recording);
        recording.put("sessionId",sessionId).put("lease",lease).put("startedAtMs",100).put("confirmation",new JSONObject()
                .put("key","record-card").put("threadId","t").put("turnId","u").put("voucher",UiConfirmationVouchers.issue("record-card","t","u",decision)));
        JSONObject authorized=QuickActionsStore.call(context,"consume_screen_record_voucher",recording);
        check(authorized.getBoolean("authorized")&&!authorized.has("lease"),"Consume real voucher without exposing lease");
        JSONObject publicId=new JSONObject().put("sessionId",sessionId);
        fails("RECORDING_SESSION_MISMATCH",()->QuickActionsStore.call(context,"release_screen_record",publicId));
        fails("RECORDING_SESSION_MISMATCH",()->QuickActionsStore.call(context,"finish_screen_record",publicId.put("lease",sessionId)));
        check(ScreenRecordIndicatorService.active,"A public session ID cannot hide a live indicator");
        indicatorStops(context, recording, decision);
        check(!ScreenRecordIndicatorService.active,"Broker releases indicator");
        fails("QUICK_ACTIONS_CONFIRMATION_REQUIRED",()->QuickActionsStore.call(context,"consume_screen_record_voucher",recording));
        JSONObject stop=QuickActionsStore.dispatch(context,1000,"screen_record_stop",new JSONObject());
        check(NativeClient.sent.await(2,TimeUnit.SECONDS),"Manual stop reached broker");
        String parent=NativeClient.stopId;
        check(parent.equals(stop.getString("operationId")),"Stop carries its own job identity");
        QuickActionsStore.dispatch(context,1000,"operation/cancel",new JSONObject().put("operationId",parent));
        JSONObject callback=QuickActionsStore.dispatch(context,1000,"finish_screen_record",new JSONObject().put("stopOperationId",parent));
        fails("OPERATION_CANCELLED",()->{
            JSONObject key=new JSONObject().put("operationId",callback.getString("operationId"));
            for(int i=0;i<200;i++){
                if(!QuickActionsStore.dispatch(context,1000,"operation/status",key).optBoolean("pending"))break;
                Thread.sleep(5);
            }
        });
        NativeClient.done.countDown();
        JSONObject metadata=call(context,"wallpaper_get");check(metadata.getInt("systemWallpaperId")==1&&!metadata.getBoolean("hasSeparateLockWallpaper")&&!metadata.getBoolean("isLiveWallpaper")&&metadata.isNull("systemColors"),"Actual wallpaper metadata and unavailable colors");
        JSONObject resolved=QuickActionsStore.call(context,"resolve_action",new JSONObject().put("action","wallpaper_set").put("mediaId",42).put("target","both"));
        check(resolved.getInt("width")==128&&resolved.getInt("height")==256&&resolved.getString("imageSha256").equals(QuickActionsMedia.sha256(resolver.image)),"Resolve actual decodable image and SHA-256");
        resolver.image=java.util.Arrays.copyOf(resolver.image,resolver.image.length-1);
        fails("MEDIA_CHANGED",()->QuickActionsMedia.image(resolver,42,"home"));
        resolver.image=png.toByteArray();
        JSONObject changed=approve(resolved);resolver.image=java.util.Arrays.copyOf(resolver.image,resolver.image.length+1);resolver.source.put("_size",(long)resolver.image.length);
        fails("MEDIA_CHANGED",()->QuickActionsStore.call(context,"wallpaper_set",changed));check(wallpaper.writes==0,"Changed image never applied");
        fails("QUICK_ACTIONS_CONFIRMATION_REQUIRED",()->QuickActionsStore.call(context,"wallpaper_set",changed));
        resolver.image=png.toByteArray();resolver.source.put("_size",(long)resolver.image.length);
        for(var change:Map.<String,Object>of("_display_name","Renamed.png","generation_modified",78L,"volume_name","sdcard","relative_path","Elsewhere/").entrySet()){
            Object original=resolver.source.put(change.getKey(),change.getValue());
            fails("MEDIA_CHANGED",()->QuickActionsStore.call(context,"wallpaper_set",approve(resolved)));
            resolver.source.put(change.getKey(),original);
        }
        resolver.source.put("mime_type","image/jpeg");
        fails("MEDIA_UNREADABLE",()->QuickActionsStore.call(context,"wallpaper_set",approve(resolved)));
        resolver.source.put("mime_type","image/png");
        resolver.image[resolver.image.length-1]^=1;
        fails("MEDIA_CHANGED",()->QuickActionsStore.call(context,"wallpaper_set",approve(resolved)));
        resolver.image=png.toByteArray();
        for(String field:new String[]{"is_pending","is_trashed","generation_modified"}){
            Object original=resolver.source.get(field);resolver.onOpen=()->resolver.source.put(field,1);
            fails(field.equals("generation_modified")?"MEDIA_CHANGED":"MEDIA_NOT_FOUND",()->QuickActionsStore.call(context,"wallpaper_set",approve(resolved)));
            resolver.source.put(field,original);
        }
        CountDownLatch reading=new CountDownLatch(1), resume=new CountDownLatch(1);
        resolver.onOpen=()->{
            reading.countDown();
            try{resume.await(5,TimeUnit.SECONDS);}catch(InterruptedException swallowed){/* platform consumed it */}
        };
        JSONObject pending=QuickActionsStore.dispatch(context,1000,"wallpaper_set",approve(resolved));
        JSONObject ticket=new JSONObject().put("operationId",pending.getString("operationId"));
        check(reading.await(2,TimeUnit.SECONDS),"Worker started asynchronously");
        fails("OPERATION_NOT_FOUND",()->QuickActionsStore.dispatch(context,2000,"operation/status",ticket));
        fails("OPERATION_BUSY",()->QuickActionsStore.dispatch(context,1000,"wallpaper_set",approve(resolved)));
        check(QuickActionsStore.dispatch(context,1000,"wallpaper_get",new JSONObject()).has("systemWallpaperId"),"Unrelated read while worker is blocked");
        QuickActionsStore.dispatch(context,1000,"operation/cancel",ticket);resume.countDown();
        fails("OPERATION_CANCELLED",()->{
            for(int i=0;i<200;i++){
                if(!QuickActionsStore.dispatch(context,1000,"operation/status",ticket).optBoolean("pending"))break;
                Thread.sleep(5);
            }
        });
        resolver.onOpen=()->{};
        check(wallpaper.writes==0,"Cancelled and changed wallpaper never applied");
        JSONObject applied=QuickActionsStore.call(context,"wallpaper_set",approve(resolved));check(applied.getBoolean("applied")&&wallpaper.home==wallpaper.lock&&wallpaper.writes==1,"Exact approved bytes applied to both targets");
        for(String target:new String[]{"home","lock"}) {
            int home=wallpaper.home,lock=wallpaper.lock;
            JSONObject result=QuickActionsStore.call(context,"wallpaper_set",approve(new JSONObject(resolved.toString()).put("target",target)));
            check(result.getBoolean("applied")&&(target.equals("home")?wallpaper.lock==lock&&wallpaper.home!=home:wallpaper.home==home&&wallpaper.lock!=lock),"Apply only approved target: "+target);
        }
        wallpaper.allowed=false;fails("WALLPAPER_UNAVAILABLE",()->QuickActionsStore.call(context,"wallpaper_set",approve(resolved)));wallpaper.allowed=true;
        wallpaper.mismatch=true;fails("WALLPAPER_UPDATE_NOT_VERIFIED",()->QuickActionsStore.call(context,"wallpaper_set",approve(resolved)));wallpaper.mismatch=false;
        resolver.source.put("is_trashed",1);fails("MEDIA_NOT_FOUND",()->QuickActionsMedia.image(resolver,42,"home"));resolver.source.put("is_trashed",0);
        resolver.source.put("_size",33554433L);fails("MEDIA_UNREADABLE",()->QuickActionsMedia.image(resolver,42,"home"));resolver.source.put("_size",(long)resolver.image.length);
        File file=new File(args[0],"screen.png");Files.write(file.toPath(),png.toByteArray());
        JSONObject captured=QuickActionsMedia.screenshot(context,file,100);
        check(captured.getString("relativePath").equals("Pictures/Screenshots/")&&captured.getString("readUri").endsWith("/43")&&captured.getLong("sizeBytes")==file.length(),"Screenshot shares Photos source of truth");
        for(String failure:new String[]{"size","pending","trash","path","mime","dimensions","update","cursor","duplicate"}){
            resolver.fail=failure;int deletes=resolver.deletes;fails("MEDIA_SAVE_NOT_VERIFIED",()->QuickActionsMedia.screenshot(context,file,100));check(resolver.deletes==deletes+1,"Rollback failed publication: "+failure);
        }
        resolver.fail="";byte[] video=new byte[32];video[3]=24;video[4]='f';video[5]='t';video[6]='y';video[7]='p';Files.write(file.toPath(),video);
        int updates=resolver.updates;
        int originalInserts=resolver.inserts;
        for (String audio:new String[]{"yes","unknown"}) {
            MediaMetadataRetriever.audio=audio;
            fails("RECORDING_FINALIZE_FAILED",()->QuickActionsMedia.video(context,file,"Screen",100,30));
        }
        MediaMetadataRetriever.audio=null;
        for (String duration:new String[]{null,"invalid","0","99999"}) {
            MediaMetadataRetriever.duration=duration;
            fails("RECORDING_FINALIZE_FAILED",()->QuickActionsMedia.video(context,file,"Screen",100,30));
        }
        MediaMetadataRetriever.duration="1234";
        check(resolver.inserts==originalInserts,"Contradictory or missing metadata rejected before insertion");
        String meta="application/octet-stream", avc="video/avc";
        for(String[] tracks:new String[][]{{},{"audio/aac"},{avc,"audio/aac"},{null},{meta},{avc,meta},
                {avc,avc},{avc,avc,meta},{avc,meta,"AuDiO/opus"},{avc,"audio/aac",meta},
                {avc,meta,null},{avc,"",meta},{avc,"text/plain",meta},{avc,"application/meta",meta},
                {avc,meta,meta,meta},{"video/"},{"video/avc;audio=aac"}}){
            MediaExtractor.tracks=tracks;int before=resolver.deletes;
            fails("RECORDING_FINALIZE_FAILED",()->QuickActionsMedia.video(context,file,"Screen",100,30));
            check(resolver.updates==updates&&resolver.deletes==before+1,"Unknown or audible tracks never visible");
        }
        byte[] v1=ByteBuffer.allocate(28).order(ByteOrder.LITTLE_ENDIAN)
                .put("#VV1NSC0PET1ME!#".getBytes(StandardCharsets.US_ASCII)).putInt(1).putLong(42).array();
        byte[] v2=ByteBuffer.allocate(40).order(ByteOrder.LITTLE_ENDIAN)
                .put("#VV1NSC0PET1ME2#".getBytes(StandardCharsets.US_ASCII)).putInt(2).putLong(0).putInt(1).putLong(42).array();
        MediaExtractor.tracks=new String[]{meta,avc,meta};
        for(byte[][] samples:new byte[][][]{{},{v1},{v1,v1},{v1,new byte[40]},{v2,java.util.Arrays.copyOf(v1,27)},{v1,v2,v1}}){
            MediaExtractor.samples=samples;
            int before=resolver.deletes;
            fails("RECORDING_FINALIZE_FAILED",()->QuickActionsMedia.video(context,file,"Screen",100,30));
            check(resolver.updates==updates&&resolver.deletes==before+1,"Unrecognized metadata never visible");
        }
        MediaExtractor.samples=new byte[][]{v2,v1};
        check(!QuickActionsMedia.video(context,file,"Screen",100,30).getBoolean("withAudio"),"Silent Android 16 recording");
        updates=resolver.updates;
        MediaExtractor.tracks=new String[]{avc};
        MediaMetadataRetriever.onClose=()->Thread.currentThread().interrupt();
        int before=resolver.inserts;
        fails("OPERATION_CANCELLED",()->QuickActionsMedia.video(context,file,"Screen",100,30));
        check(Thread.interrupted()&&before==resolver.inserts,"Metadata cancellation precedes insert");
        MediaMetadataRetriever.onClose=()->{};
        MediaExtractor.onRelease=()->Thread.currentThread().interrupt();
        int deleted=resolver.deletes;
        fails("OPERATION_CANCELLED",()->QuickActionsMedia.video(context,file,"Screen",100,30));
        check(Thread.interrupted()&&resolver.deletes==deleted+1&&resolver.updates==updates,"Cancel after track inspection rolls back pending output");
        MediaExtractor.onRelease=()->{};
        Files.write(file.toPath(),png.toByteArray());resolver.onClose=()->Thread.currentThread().interrupt();
        fails("OPERATION_CANCELLED",()->QuickActionsMedia.screenshot(context,file,100));
        check(Thread.interrupted()&&resolver.deletes==deleted+2&&resolver.updates==updates,"Cancel after PNG copy rolls back");
        resolver.onClose=()->users.foreground=false;
        fails("ANDROID_USER_CHANGED",()->QuickActionsMedia.screenshot(context,file,100));
        check(resolver.deletes==deleted+3&&resolver.updates==updates,"User change while saving discards pending image");
        users.foreground=true;
        resolver.onClose=()->{};Files.write(file.toPath(),video);
        JSONObject saved=QuickActionsMedia.video(context,file,"Screen",100,30);
        check(saved.getLong("durationMs")==1234&&saved.getString("relativePath").equals("Movies/ScreenRecordings/"),"Verified shared video row");
        Files.write(file.toPath(),new byte[32]);int inserts=resolver.inserts;fails("RECORDING_FINALIZE_FAILED",()->QuickActionsMedia.video(context,file,"Screen",100,30));check(resolver.inserts==inserts,"Invalid MP4 never inserted");
        System.out.println("QuickActionsStoreTest: "+checks+" checks passed");
    }
}

/** Android service boundary only. The store still reserves, consumes and checks the lease. */
final class ScreenRecordIndicatorService {
    static boolean active;
    static void acquire(Context context,String id){active=true;}
    static void expire(Runnable cleanup,int seconds){}
    static void release(Context context,String id){active=false;}
}
