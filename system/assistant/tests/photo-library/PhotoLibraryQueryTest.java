package org.agentos.assistant;
import java.util.*;
public final class PhotoLibraryQueryTest {
 static int checks;
 static void check(boolean v){checks++;if(!v)throw new AssertionError();}
 static void rejects(String id,Map<String,String> p){try{new PhotoLibraryQuery(id,p);throw new AssertionError(p);}catch(IllegalArgumentException expected){checks++;}}
 public static void main(String[] args){
  var q=new PhotoLibraryQuery(null,Map.of("album","NightLamp","from","100","before","200","afterId","12","limit","2"));
  check(q.limit==2);check(q.selection.equals("is_pending = 0 AND is_trashed = 0 AND mime_type LIKE 'image/%' AND bucket_display_name = ? AND datetaken >= ? AND datetaken < ? AND _id > ?"));
  check(Arrays.equals(q.arguments,new String[]{"NightLamp","100","200","12"}));
  String injection="x' OR 1=1 --";q=new PhotoLibraryQuery("42",Map.of("album",injection,"name","lamp.jpg"));
  check(!q.selection.contains(injection));check(Arrays.equals(q.arguments,new String[]{"42",injection,"lamp.jpg"}));check(q.limit==50);
  check(!Arrays.asList(PhotoLibraryQuery.COLUMNS).contains("_data"));
  for(String key:new String[]{"selection","sort","uri","path","user","offset"})rejects(null,Map.of(key,"1"));
  for(String n:new String[]{"0","101","-1","1 OR 1=1","9223372036854775808",""})rejects(null,Map.of("limit",n));
  for(String n:new String[]{"0","../1","1/2","-1","9223372036854775808"})rejects(n,Map.of());
  rejects(null,Map.of("from","2","before","2"));rejects(null,Map.of("from","3","before","2"));
  rejects(null,Map.of("album",""));rejects(null,Map.of("name","x".repeat(256)));rejects(null,Map.of("name","a\0b"));
  check(new PhotoLibraryQuery(null,Map.of("limit","100")).limit==100);
  check(PhotoLibraryQuery.MAX_BYTES==67108864);
  System.out.println("PhotoLibraryQueryTest: "+checks+" checks passed");
 }
}
