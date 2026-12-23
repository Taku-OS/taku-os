package android.content;
import org.json.JSONObject; import android.os.Bundle;
public class ContentResolver {
 public interface Answer { JSONObject call(JSONObject input) throws Exception; }
 public Answer answer;
 public Bundle call(android.net.Uri uri,String method,String arg,Bundle extras){
  try { Bundle b=new Bundle(); b.putString("result",new JSONObject().put("ok",true).put("result",answer.call(new JSONObject(arg).getJSONObject("fields"))).toString());return b; }
  catch(Exception e){ throw new IllegalStateException(e); }
 }
}
