package org.agentos.assistant;

import android.app.WallpaperManager;
import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.os.PersistableBundle;
import java.awt.image.BufferedImage;
import java.io.*;
import java.lang.reflect.Proxy;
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
        try{work.run();throw new AssertionError("Expected "+code);}catch(IOException|IllegalArgumentException|SecurityException expected){check(code.equals(expected.getMessage()),expected.toString());}
    }
    private static final class Resolver extends ContentResolver {
        byte[] image,published;Map<String,Object> source=new LinkedHashMap<>(),row;int inserts,deletes;String fail="";
        Resolver(byte[] image){this.image=image;source.put("_id",42L);source.put("_display_name","Image.png");source.put("_size",(long)image.length);source.put("is_pending",0);source.put("is_trashed",0);source.put("mime_type","image/png");}
        public Cursor query(Uri uri,String[] columns,String selection,String[] args,String order){
            Map<String,Object> values=uri.toString().endsWith("/42")?source:row;
            if(values==source)check("is_pending=0 AND is_trashed=0".equals(selection),"Wallpaper excludes pending/trash at source");
            if(fail.equals("cursor")&&values==row)return null;
            int[] position={-1};
            return (Cursor)Proxy.newProxyInstance(Cursor.class.getClassLoader(),new Class[]{Cursor.class},(proxy,method,input)->switch(method.getName()){
                case "moveToFirst"->{position[0]=0;yield values!=null;}
                case "moveToNext"->++position[0]<(fail.equals("duplicate")?2:1);
                case "getString"->String.valueOf(values.get(columns[(int)input[0]]));
                case "getLong"->((Number)values.get(columns[(int)input[0]])).longValue();
                case "getInt"->((Number)values.get(columns[(int)input[0]])).intValue();
                case "close"->null;
                default->throw new AssertionError(method.getName());
            });
        }
        public InputStream openInputStream(Uri uri){return new ByteArrayInputStream(image);}
        public Uri insert(Uri uri,ContentValues values){
            inserts++;check(values.get("is_pending").equals(1),"Publish begins pending");
            row=new LinkedHashMap<>();row.put("_id",43L);row.put("_size",0L);row.put("is_trashed",0);row.put("duration",1234L);
            for(String key:new String[]{"_display_name","relative_path","mime_type","width","height","datetaken","is_pending"})row.put(key,values.get(key));
            return ContentUris.withAppendedId(uri,43);
        }
        public OutputStream openOutputStream(Uri uri){
            check(row.get("is_pending").equals(1),"Write only while pending");
            return new ByteArrayOutputStream(){public void close(){published=toByteArray();row.put("_size",(long)published.length);}};
        }
        public int update(Uri uri,ContentValues values,String selection,String[] args){
            check(published!=null&&values.get("is_pending").equals(0),"Finalize only after output closes");row.put("is_pending",0);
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
    public static void main(String[] args)throws Exception {
        ByteArrayOutputStream png=new ByteArrayOutputStream();ImageIO.write(new BufferedImage(128,256,BufferedImage.TYPE_INT_RGB),"png",png);
        Resolver resolver=new Resolver(png.toByteArray());Context context=new Context(resolver);
        ClipboardManager clipboard=new ClipboardManager();WallpaperManager wallpaper=new WallpaperManager();
        android.app.KeyguardManager keyguard=new android.app.KeyguardManager();
        context.services.put(ClipboardManager.class,clipboard);context.services.put(WallpaperManager.class,wallpaper);
        context.services.put(android.app.KeyguardManager.class,keyguard);
        keyguard.locked=true;fails("CLIPBOARD_LOCKED",()->call(context,"clipboard_get"));keyguard.locked=false;
        context.clipboardPermission=-1;fails("QUICK_ACTIONS_PERMISSION_DENIED",()->call(context,"clipboard_get"));context.clipboardPermission=0;
        check(!call(context,"clipboard_get").getBoolean("hasClip"),"Empty clipboard");
        JSONObject set=QuickActionsStore.call(context,"clipboard_set",new JSONObject().put("text","Safe note"));
        check(set.getBoolean("set")&&set.getInt("charLength")==9,"Verified clipboard set");
        JSONObject get=call(context,"clipboard_get");check(get.getString("text").equals("Safe note")&&!get.getBoolean("redacted")&&get.getLong("timestampMs")==123,"Authoritative safe clipboard");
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
        JSONObject metadata=call(context,"wallpaper_get");check(metadata.getInt("systemWallpaperId")==1&&!metadata.getBoolean("hasSeparateLockWallpaper")&&!metadata.getBoolean("isLiveWallpaper")&&metadata.isNull("systemColors"),"Actual wallpaper metadata and unavailable colors");
        JSONObject resolved=QuickActionsStore.call(context,"resolve_action",new JSONObject().put("action","wallpaper_set").put("mediaId",42).put("target","both"));
        check(resolved.getInt("width")==128&&resolved.getInt("height")==256&&resolved.getString("imageSha256").equals(QuickActionsMedia.sha256(resolver.image)),"Resolve actual decodable image and SHA-256");
        JSONObject changed=approve(resolved);resolver.image=java.util.Arrays.copyOf(resolver.image,resolver.image.length+1);resolver.source.put("_size",(long)resolver.image.length);
        fails("MEDIA_CHANGED",()->QuickActionsStore.call(context,"wallpaper_set",changed));check(wallpaper.writes==0,"Changed image never applied");
        fails("QUICK_ACTIONS_CONFIRMATION_REQUIRED",()->QuickActionsStore.call(context,"wallpaper_set",changed));
        resolver.image=png.toByteArray();resolver.source.put("_size",(long)resolver.image.length);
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
        JSONObject saved=QuickActionsMedia.video(context,file,"Screen",100);
        check(saved.getLong("durationMs")==1234&&saved.getString("relativePath").equals("Movies/ScreenRecordings/"),"Verified shared video row");
        Files.write(file.toPath(),new byte[32]);int inserts=resolver.inserts;fails("RECORDING_FINALIZE_FAILED",()->QuickActionsMedia.video(context,file,"Screen",100));check(resolver.inserts==inserts,"Invalid MP4 never inserted");
        System.out.println("QuickActionsStoreTest: "+checks+" checks passed");
    }
}
