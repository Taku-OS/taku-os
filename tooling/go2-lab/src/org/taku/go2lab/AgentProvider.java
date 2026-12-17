package org.taku.go2lab;

import android.content.*;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import org.json.JSONObject;

/** Binder caller identity, never a uid supplied by the command. */
public final class AgentProvider extends ContentProvider {
  @Override public boolean onCreate() { Session.restore(getContext()); return true; }

  private void enforce(boolean credential) {
    int uid=Binder.getCallingUid();
    Context context=getContext();
    if(uid==0 || uid==1000 || uid==2000 || uid==android.os.Process.myUid()
        || context.getPackageManager().checkSignatures(1000,uid)==PackageManager.SIGNATURE_MATCH) return;
    if(!credential && uid>=10000) {
      long identity=Binder.clearCallingIdentity();
      try {
        String arg=new JSONObject().put("uid",uid).put("scope","taku.control").toString();
        Bundle reply=context.getContentResolver().call(Uri.parse("content://org.agentos.assistant.permissions"),
            "check",arg,null);
        JSONObject result=new JSONObject(reply.getString("result"));
        if(result.optBoolean("ok") && result.optBoolean("allowed")) return;
      } catch(Exception denied) { /* A dev-signed permission host fails closed. */ }
      finally { Binder.restoreCallingIdentity(identity); }
    }
    throw new SecurityException("PERMISSION_DENIED");
  }

  @Override public ParcelFileDescriptor openFile(Uri uri,String mode) throws FileNotFoundException {
    boolean session="/session".equals(uri.getPath());
    enforce(session);
    if(!"r".equals(mode)) throw new FileNotFoundException("READ_ONLY");
    return openPipeHelper(uri,"application/octet-stream",null,uri,(fd,request,mime,extras,value)->{
      try(OutputStream out=new ParcelFileDescriptor.AutoCloseOutputStream(fd)) {
        byte[] data;
        try {
          String result=session ? getContext().getSharedPreferences("runtime",0).getString("session","")
              : dispatch(value).toString();
          data=result.getBytes(StandardCharsets.UTF_8);
        } catch(Exception e) {
          String message=e.getMessage();
          if(message==null || !message.matches("[A-Z_0-9]{1,70}")) message=e instanceof IllegalStateException?"FOREGROUND_REQUIRED":
              "OPERATION_FAILED_"+e.getClass().getSimpleName();
          data=("{\"error\":\""+message+"\"}").getBytes(StandardCharsets.UTF_8);
        }
        out.write(data);
      } catch(IOException closed) { /* reader disconnected */ }
    });
  }

  private JSONObject dispatch(Uri uri) throws Exception {
    Context context=getContext();
    String action=uri.getPath();
    String value=uri.getQueryParameter("value");
    if("/language".equals(action)) {
      if(value!=null) {
        if(!"en".equals(value) && !"zh".equals(value)) throw new IOException("INVALID_LANGUAGE");
        AppLocale.save(context,value);
      }
    } else if("/start".equals(action) || "/stop".equals(action)) {
      boolean start="/start".equals(action);
      if(start && value==null) throw new IOException("INVALID_MODE_OR_IP");
      String ip=uri.getQueryParameter("ip");
      PhoneRuntime.transact(context,start?value:null,ip==null?"":ip,"",()->{},()->{},s->s);
    } else if(!"/settings".equals(action)) throw new IOException("INVALID_ACTION");
    SharedPreferences prefs=PhoneRuntime.settings(context);
    return new JSONObject().put("language",AppLocale.language(context))
        .put("mode",prefs.getBoolean("real",false)?"real":"simulation")
        .put("robotIp",prefs.getString("robotIp",""));
  }

  public String getType(Uri uri) { return "application/octet-stream"; }
  public Cursor query(Uri u,String[] p,String s,String[] a,String o) { throw new UnsupportedOperationException(); }
  public Uri insert(Uri u,ContentValues v) { throw new UnsupportedOperationException(); }
  public int delete(Uri u,String s,String[] a) { throw new UnsupportedOperationException(); }
  public int update(Uri u,ContentValues v,String s,String[] a) { throw new UnsupportedOperationException(); }
}
