// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.agentos.assistant;

import android.content.*;
import android.content.pm.*;
import android.database.Cursor;
import android.net.Uri;
import android.os.*;
import org.json.JSONObject;
import java.util.*;

/** Narrow development-image bridge. The actual Binder caller is authenticated on every call. */
public final class TryOnGatewayProvider extends ContentProvider {
 public static final String AUTHORITY="org.agentos.assistant.camera-tryon";
 private static final int MAX_JPEG=400*1024, MAX_JSON=2048;
 private static final Object LOCK=new Object();
 private static IBinder anchor;private static IBinder.DeathRecipient death;private static String owned="";
 public boolean onCreate(){return true;}
 private boolean trustedCaller()throws Exception {
  int uid=Binder.getCallingUid();
  // No shell or public control operation may bypass the private preview's Apply button.
  if (!"org.taku.tryon".equals(getCallingPackage()) ||
      getContext().checkCallingPermission("org.agentos.assistant.permission.CALL_TRY_ON") != PackageManager.PERMISSION_GRANTED) return false;
  return uid==getContext().getPackageManager().getPackageUid("org.taku.tryon",0)
   && AppPermissionProvider.isAllowedLocal(getContext(),uid,AppPermissionCatalog.SCOPE_TAKU_CONTROL);
 }
 static Bundle failure(String code){Bundle out=new Bundle();out.putBoolean("ok",false);out.putString("code",code);out.putString("json","{}");return out;}
 static boolean integer(Object v){return v instanceof Integer||v instanceof Long;}
 private static JSONObject request(String method,Bundle extras)throws Exception {
  if("available".equals(method)){
   if(extras==null||!extras.isEmpty())throw new IllegalArgumentException();
   return new JSONObject().put("op","cameraTryOn").put("args",new JSONObject().put("action",method));
  }
  if(!Arrays.asList("start","status","source","return","stop").contains(method))throw new IllegalArgumentException();
  Set<String> allowed=new HashSet<>();if(method.equals("start")){allowed.add("durationMs");allowed.add("clientToken");}
  else {allowed.add("session");if(method.equals("source"))allowed.add("lastSourceSeq");if(method.equals("return")){allowed.add("json");allowed.add("jpeg");}}
  if(extras==null)throw new IllegalArgumentException();for(String key:extras.keySet())if(!allowed.contains(key))throw new IllegalArgumentException();
  JSONObject args=new JSONObject().put("action",method);
  if(method.equals("start")){
   Object duration=extras.get("durationMs");if(!integer(duration)||((Number)duration).longValue()<1||((Number)duration).longValue()>180000)throw new IllegalArgumentException();
   if(extras.getBinder("clientToken")==null)throw new IllegalArgumentException();args.put("durationMs",((Number)duration).longValue());
  }else {
   Object session=extras.get("session");if(!(session instanceof String)||!((String)session).matches("[0-9a-f]{32}"))throw new IllegalArgumentException();args.put("session",session);
   if(method.equals("source")){Object n=extras.get("lastSourceSeq");if(!integer(n)||((Number)n).longValue()< -1)throw new IllegalArgumentException();args.put("lastSourceSeq",((Number)n).longValue());}
   if(method.equals("return")){
    Object raw=extras.get("json");byte[] jpeg=extras.getByteArray("jpeg");
    if(!(raw instanceof String)||((String)raw).length()>MAX_JSON||jpeg==null||jpeg.length<4||jpeg.length>MAX_JPEG)throw new IllegalArgumentException();
    args.put("header",new JSONObject((String)raw));args.put("jpegBase64",Base64.getEncoder().encodeToString(jpeg));
   }
  }
  return new JSONObject().put("op","cameraTryOn").put("args",args);
 }
 private static void releaseAnchor(){synchronized(LOCK){if(anchor!=null&&death!=null)try{anchor.unlinkToDeath(death,0);}catch(NoSuchElementException alreadyGone){}anchor=null;death=null;owned="";}}
 private static void stopDeadClient(String session){NativeClient.io.execute(()->{try{NativeClient.exchange(new JSONObject().put("op","cameraTryOn").put("args",new JSONObject().put("action","stop").put("session",session)));}catch(Exception ignored){}synchronized(LOCK){if(owned.equals(session))releaseAnchor();}});}
 @Override public Bundle call(String method,String arg,Bundle extras){
  try {
   if(!trustedCaller())return failure("caller_denied");
   if(arg!=null)return failure("invalid_request");
   JSONObject input=request(method,extras);IBinder client=method.equals("start")?extras.getBinder("clientToken"):null;
   if(client!=null&&!client.isBinderAlive())return failure("client_gone");
   final long identity=Binder.clearCallingIdentity();
   try {
    synchronized(LOCK){
     JSONObject result=NativeClient.exchange(input);boolean ok=result.optBoolean("ok",false);String session=result.optString("session","");
     if(method.equals("start")&&ok){
      if(!session.matches("[0-9a-f]{32}")){return failure("invalid_result");}
      releaseAnchor();owned=session;anchor=client;death=()->stopDeadClient(session);
      try {client.linkToDeath(death,0);}catch(RemoteException gone){stopDeadClient(session);return failure("client_gone");}
     }
     if(method.equals("stop")&&ok&&owned.equals(extras.getString("session")))releaseAnchor();
     Bundle out=new Bundle();out.putBoolean("ok",ok);String code=result.optString("code","bridge_failed");
     if(!code.matches("[a-z_]{1,48}"))code="bridge_failed";out.putString("code",code);
     if(result.has("jpegBase64")){
      if(!method.equals("source")||!ok)return failure("invalid_result");
      String encoded=result.getString("jpegBase64");if(encoded.length()>(MAX_JPEG+2)/3*4)return failure("invalid_result");
      byte[] jpeg=Base64.getDecoder().decode(encoded);if(jpeg.length<4||jpeg.length>MAX_JPEG)return failure("invalid_result");out.putByteArray("jpeg",jpeg);result.remove("jpegBase64");
     }
     out.putBoolean("available",result.optBoolean("available",false));
     String json=result.has("header")?result.getJSONObject("header").toString():result.toString();if(json.length()>8192)return failure("invalid_result");out.putString("json",json);return out;
    }
   }finally {Binder.restoreCallingIdentity(identity);}
  }catch(IllegalArgumentException bad){return failure("invalid_request");}
  catch(Exception failure){return failure("bridge_unavailable");}
 }
 public Cursor query(Uri u,String[] p,String s,String[] a,String sort){throw new UnsupportedOperationException();}
 public String getType(Uri u){return "application/vnd.taku.camera-tryon+json";}
 public Uri insert(Uri u,ContentValues v){throw new UnsupportedOperationException();}
 public int delete(Uri u,String s,String[] a){throw new UnsupportedOperationException();}
 public int update(Uri u,ContentValues v,String s,String[] a){throw new UnsupportedOperationException();}
}
