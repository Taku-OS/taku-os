package org.agentos.memory;

import android.content.*;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Process;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import org.agentos.notebook.LibraryAccess;
import org.json.JSONObject;

/**
 * CLI and authorized-app access to the same store and management operations as the Memory UI.
 *
 * System, Agent shell and platform-signed callers pass through directly
 * (still respecting `queryEnabled` on reads);
 * external third-party UIDs are authorized against the central Taku App Permission Center
 * (`content://org.agentos.assistant.permissions`) and may never modify global Memory settings.
 */
public final class MemoryOpenAccessProvider extends ContentProvider {
 private static final Set<String> METHODS=new HashSet<>(Arrays.asList("status","search","get","board","profile","agenda","nudges","maintain","clearDerived","deleteBoardItem","deleteProfileItem","update","forget"));
 private static final Uri PERMISSION_GATE=Uri.parse("content://org.agentos.assistant.permissions");
 public boolean onCreate(){return true;}

 private boolean isTrustedCaller(int uid){
  if(uid==0||uid==Process.SYSTEM_UID||uid==Process.SHELL_UID||uid==Process.myUid())return true;
  Context ctx=getContext();
  return ctx!=null&&ctx.getPackageManager().checkSignatures(uid,Process.SYSTEM_UID)==PackageManager.SIGNATURE_MATCH;
 }

 private boolean checkExternalPermission(int uid,String scope){
  Context ctx=getContext();if(ctx==null)return false;
  if("memory.read".equals(scope)&&ctx.checkPermission("org.agentos.memory.ACCESS_MEMORY",Binder.getCallingPid(),uid)==PackageManager.PERMISSION_GRANTED){
   return true;
  }
  try(var client=ctx.getContentResolver().acquireUnstableContentProviderClient(PERMISSION_GATE)){
   if(client==null)return false;
   Bundle res=client.call("check",new JSONObject().put("uid",uid).put("scope",scope).toString(),null);
   if(res==null)return false;
   String raw=res.getString("result");if(raw==null||raw.isEmpty())return false;
   JSONObject verdict=new JSONObject(raw);
   return verdict.optBoolean("ok",false)&&verdict.optBoolean("allowed",false);
  }catch(Exception failClosed){return false;}
 }

 @Override public Bundle call(String method,String arg,Bundle extras){
  int callerUid=Binder.getCallingUid();
  if(method==null||method.isEmpty())return denied("INVALID_ARGUMENT","Missing memory method");
  boolean trusted=isTrustedCaller(callerUid);
  boolean personal=method.startsWith("decisions/");
  if(personal&&!trusted)return denied("PERMISSION_DENIED","Trusted decision controls only");
  boolean library="librarySearch".equals(method)||"libraryWrite".equals(method)||LibraryControls.METHODS.contains(method);
  if(library&&!trusted)return denied("PERMISSION_DENIED","Trusted personal library callers only");
  boolean invitation="invitationHome".equals(method)||"invitationAction".equals(method)||"invitationStatus".equals(method)||"invitationSource".equals(method)||"invitationCheck".equals(method)||"invitationChanges".equals(method);
  if(invitation&&!trusted)return denied("PERMISSION_DENIED","Trusted Memory settings only");
  if(!trusted){
   if("explicitRevokeAll".equals(method))return denied("PERMISSION_DENIED","Only trusted callers can revoke all individual grants");
   if("configure".equals(method)){
    return denied("PERMISSION_DENIED","Memory configuration is restricted to system settings and Agent CLI");
   }
   boolean isRead="status".equals(method)||MemoryStore.QUERY_METHODS.contains(method);
   String requiredScope=isRead?"memory.read":"memory.write";
   if(!checkExternalPermission(callerUid,requiredScope)){
    return denied("PERMISSION_DENIED","Memory access denied by App Permission Center");
   }
  }
  long identity=Binder.clearCallingIdentity();
  try{
   JSONObject p=arg==null||arg.isEmpty()?new JSONObject():new JSONObject(arg);
   if(!LibraryAccess.readable(getContext())){
    JSONObject allowed=whileLocked(MemoryStore.get(getContext()),method,p);
    return allowed==null||!trusted&&!"lockStatus".equals(method)?locked():MemoryProvider.answer(allowed);
   }
   Bundle result=open(method,p,trusted,personal,library,invitation);
   return LibraryAccess.readable(getContext())?result:locked();   // Locked while this was being read.
  }catch(Exception e){if(LibraryAccess.refused(e))return locked();Bundle b=new Bundle();try{b.putString("result",new JSONObject().put("ok",false).put("message",e.getMessage()==null?e.getClass().getSimpleName():e.getMessage()).toString());}catch(Exception ignored){}return b;}
  finally{Binder.restoreCallingIdentity(identity);}
 }

 static Bundle locked(){return denied(LibraryAccess.LOCKED,LibraryAccess.LOCKED);}

 /**
  * What may still be answered on a locked phone: that it is locked, an empty context so a conversation goes on without
  * memory, and withdrawing permission. Nothing here opens the library. Null means refused.
  */
 static JSONObject whileLocked(MemoryStore store,String method,JSONObject p)throws Exception{
  switch(method){
   case "lockStatus":return new JSONObject().put("locked",true);
   case "context":return new JSONObject().put("state","locked").put("items",new org.json.JSONArray()).put("revokedAt",System.currentTimeMillis()).put("recallMs",0);
   case "explicitRevokeAll":
    LibraryAccess.whenReadable(store.context,()->{synchronized(store){store.explicit.revokeAll();}});
    return store.withdraw(new JSONObject().put("queryEnabled",false)).put("revoked","afterUnlock");
   case "configure":
    for(var keys=p.keys();keys.hasNext();)if(!Boolean.FALSE.equals(p.opt(keys.next())))return null;
    return p.length()==0?null:store.withdraw(p);
   default:return null;
  }
 }

 private Bundle open(String method,JSONObject p,boolean trusted,boolean personal,boolean library,boolean invitation)throws Exception{
   if("lockStatus".equals(method))return MemoryProvider.answer(new JSONObject().put("locked",false));
   if(personal){
    JSONObject result=MemoryStore.get(getContext()).personal.call(method,p);
    Bundle out=new Bundle();
    out.putString("result",new JSONObject().put("ok",true).put("result",result).toString());
    return out;
   }
   if(library){
    MemoryStore store=MemoryStore.get(getContext());
    JSONObject result=switch(method){
     case "librarySearch" -> new PersonalLibrary(store).search(p);
     case "libraryWrite" -> new PersonalLibrary(store).write(p);
     default -> new LibraryControls(store).call(method,p,false);
    };
    Bundle out=new Bundle();
    out.putString("result",new JSONObject().put("ok",true).put("result",result).toString());
    return out;
   }
   if(invitation){
    MemoryStore store=MemoryStore.get(getContext());
    if("invitationSource".equals(method))store.invitations.select(p.getString("packageName"));
    JSONObject result;
    if("invitationHome".equals(method))result=store.conflictCards.snapshot();
    else if("invitationAction".equals(method))result=store.conflictCards.action(p);
    else synchronized(store){
     JSONObject snapshot=store.invitationStatus();
     result=switch(method){
      case "invitationCheck" -> InvitationConflicts.resolve(snapshot,p);
      case "invitationChanges" -> store.decisions.changes(p.optLong("after",0));
      case "invitationStatus" -> snapshot.put("home",store.conflictCards.setup(
              snapshot.getString("source"),snapshot.getBoolean("notificationAccess")).json());
      default -> snapshot;
     };
    }
    Bundle out=new Bundle();
    out.putString("result",new JSONObject().put("ok",true).put("result",result).toString());
    return out;
   }
   boolean explicitWrite = "explicitSave".equals(method) || "explicitManage".equals(method)
           || "explicitRevokeAll".equals(method);
   if(trusted && (explicitWrite
      ||"context".equals(method)||"explicitList".equals(method)||"get".equals(method)||"search".equals(method))){
    MemoryStore store=MemoryStore.get(getContext());
    JSONObject result=explicitWrite
        ?store.explicitAction(method,p,false):store.agentQuery(method,p);
    Bundle b=new Bundle();
    b.putString("result",new JSONObject().put("ok",true).put("result",result).toString());
    return b;
   }
   if(MemoryStore.QUERY_METHODS.contains(method)){
    // This exported API must not inherit the app's own-UID exemption after clearCallingIdentity.
    JSONObject r=MemoryStore.get(getContext()).query(method,p,true,true);
    Bundle b=new Bundle();b.putString("result",new JSONObject().put("ok",true).put("result",r).toString());return b;
   }
   if(method.equals("update")){
    JSONObject r=MemoryStore.get(getContext()).updateFromOpenAccess(p);
    Bundle b=new Bundle();b.putString("result",new JSONObject().put("ok",true).put("result",r).toString());return b;
   }
   if("configure".equals(method))return MemoryProvider.answer(new LibraryControls(MemoryStore.get(getContext())).configure(p));
   if(!METHODS.contains(method))throw new IllegalArgumentException("Unknown memory method: "+method);
   return getContext().getContentResolver().call(Uri.parse("content://org.agentos.memory"),method,p.toString(),null);
 }

 private static Bundle denied(String code,String message){
  Bundle b=new Bundle();
  try{b.putString("result",new JSONObject().put("ok",false).put("code",code).put("message",message).toString());}catch(Exception ignored){}
  return b;
 }
 public Cursor query(Uri u,String[] p,String s,String[] a,String order){throw new UnsupportedOperationException("Use content call");}
 public String getType(Uri u){return "application/json";}
 public Uri insert(Uri u,ContentValues v){throw new UnsupportedOperationException();}
 public int update(Uri u,ContentValues v,String s,String[] a){throw new UnsupportedOperationException();}
 public int delete(Uri u,String s,String[] a){throw new UnsupportedOperationException();}
}
