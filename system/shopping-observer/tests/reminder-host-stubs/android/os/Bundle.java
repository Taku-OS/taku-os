package android.os; public class Bundle extends java.util.HashMap<String,String> {
 public void putString(String k,String v){put(k,v);} public String getString(String k,String fallback){return getOrDefault(k,fallback);}
}
