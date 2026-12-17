package org.agentos.assistant;

import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.os.*;
import org.json.*;

/** Local, caller-restricted mail classification. No mailbox access or credentials. */
public final class MailProvider extends ContentProvider {
    @Override public boolean onCreate(){return true;}
    @Override public Bundle call(String method,String arg,Bundle extras) {
        Bundle out=new Bundle(); JSONObject response;
        try {
            MailOperations.requireUid(Binder.getCallingUid());
            if(arg!=null&&arg.length()>100000)throw new IllegalArgumentException("MAIL_REQUEST_TOO_LARGE");
            JSONObject in=arg==null?new JSONObject():new JSONObject(arg),result;
            if("execute".equals(method)) {
                JSONObject arguments=in.getJSONObject("arguments");
                result=MailOperations.run(arguments,in.optString("permissionMode","readOnly"),in.optBoolean("approved",false));
            } else throw new IllegalArgumentException("MAIL_METHOD_INVALID");
            response=new JSONObject().put("ok",true).put("result",result);
        } catch(Exception failure) {
            String message=failure.getMessage();
            try{response=new JSONObject().put("ok",false).put("code",message!=null&&message.matches("MAIL_[A-Z0-9_]+")?message:"MAIL_UNAVAILABLE");}
            catch(Exception impossible){response=new JSONObject();}
        }
        out.putString("result",response.toString());return out;
    }
    @Override public Cursor query(Uri u,String[] p,String s,String[] a,String o){throw new UnsupportedOperationException();}
    @Override public String getType(Uri u){return "application/vnd.taku.mail+json";}
    @Override public Uri insert(Uri u,ContentValues v){throw new UnsupportedOperationException();}
    @Override public int delete(Uri u,String s,String[] a){throw new UnsupportedOperationException();}
    @Override public int update(Uri u,ContentValues v,String s,String[] a){throw new UnsupportedOperationException();}
}
