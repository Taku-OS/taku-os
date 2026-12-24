package org.agentos.assistant;

import android.content.Context;
import android.provider.Settings;
import org.json.*;

/**
 * Scene bindings are the shared routing selection; group membership stays in Magpie settings.
 * This class's monitor guards every change this process makes to the configuration, and Jev's switch, which
 * depends on the `jev` binding: whoever reads, checks and then writes holds it for all three. It is only
 * ever held for local settings, never while waiting for the Broker.
 */
final class SceneRoutes {
 static JSONArray groups(Context context)throws Exception{
  String config=Settings.Global.getString(context.getContentResolver(),"taku_system_ai_config");
  if(config!=null)return new JSONObject(config).getJSONArray("groups");
  String raw=Settings.Global.getString(context.getContentResolver(),"taku_magpie_groups");
  return new JSONArray(raw==null?"[]":raw);
 }
 static String get(Context context,String scene)throws Exception{
  String config=Settings.Global.getString(context.getContentResolver(),"taku_system_ai_config");
  if(config!=null)return new JSONObject(config).getJSONObject("scenes").optString(scene,"");
  String raw=Settings.Global.getString(context.getContentResolver(),"taku_magpie_scene_bindings");
  return new JSONObject(raw==null?"{}":raw).optString(scene,"");
 }
 static synchronized String bind(Context context,String scene,String model,boolean overwrite)throws Exception{
  String rawConfig=Settings.Global.getString(context.getContentResolver(),"taku_system_ai_config");
  if(rawConfig!=null){
   JSONObject config=new JSONObject(rawConfig);String result=bindUnified(config,scene,model,overwrite);
   save(context,rawConfig,config);
   return result;
  }
  String raw=Settings.Global.getString(context.getContentResolver(),"taku_magpie_scene_bindings");
  JSONObject bindings=new JSONObject(raw==null?"{}":raw);
  if(!overwrite&&bindings.has(scene))return bindings.getString(scene);
  String target=model;
  if(!model.startsWith("group/")){
   raw=Settings.Global.getString(context.getContentResolver(),"taku_magpie_groups");JSONArray groups=new JSONArray(raw==null?"[]":raw);
   String base="route-"+scene.replaceAll("[^a-zA-Z0-9_-]","-"),id=base;int suffix=2;
   for(;;){JSONObject found=null;for(int i=0;i<groups.length();i++){JSONObject g=groups.getJSONObject(i);if(id.equals(g.optString("id"))){found=g;break;}}
    if(found==null){groups.put(new JSONObject().put("id",id).put("name",scene.equals("jev")?"Jev route":id).put("members",new JSONArray().put(model)).put("routing","order"));break;}
    JSONArray members=found.optJSONArray("members");if(members!=null&&members.length()==1&&model.equals(members.optString(0)))break;id=base+"-"+suffix++;
   }
   if(!Settings.Global.putString(context.getContentResolver(),"taku_magpie_groups",groups.toString()))throw new IllegalStateException("SETTINGS_WRITE_FAILED");
   target="group/"+id;
  }
  raw=Settings.Global.getString(context.getContentResolver(),"taku_magpie_scene_bindings");bindings=new JSONObject(raw==null?"{}":raw);
  if(overwrite||!bindings.has(scene)){bindings.put(scene,target);if(!Settings.Global.putString(context.getContentResolver(),"taku_magpie_scene_bindings",bindings.toString()))throw new IllegalStateException("SETTINGS_WRITE_FAILED");}
  return bindings.getString(scene);
 }
 /** Adds the public record of a provider whose key the Broker holds, unless its id is already there. */
 static synchronized void addProvider(Context context,JSONObject provider)throws Exception{
  String raw=Settings.Global.getString(context.getContentResolver(),"taku_system_ai_config");
  if(raw==null)throw new IllegalStateException("CONFIG_NOT_READY");
  JSONObject config=new JSONObject(raw);JSONArray providers=config.getJSONArray("providers");
  for(int i=0;i<providers.length();i++)if(provider.getString("id").equals(providers.getJSONObject(i).optString("id")))return;
  providers.put(provider);save(context,raw,config);
 }
 /** Writes [config], which was made from [before]; a change by another process since then is reported, not overwritten. */
 private static void save(Context context,String before,JSONObject config)throws Exception{
  if(!before.equals(Settings.Global.getString(context.getContentResolver(),"taku_system_ai_config")))throw new IllegalStateException("SETTINGS_CHANGED");
  config.put("updated_at",System.currentTimeMillis()).put("updated_by","taku");
  if(!Settings.Global.putString(context.getContentResolver(),"taku_system_ai_config",config.toString()))throw new IllegalStateException("SETTINGS_WRITE_FAILED");
 }
 static String bindUnified(JSONObject config,String scene,String model,boolean overwrite)throws Exception{
  JSONObject bindings=config.getJSONObject("scenes");JSONArray groups=config.getJSONArray("groups");
  if(!overwrite&&bindings.has(scene))return bindings.getString(scene);
  String target=model;
  if(!model.startsWith("group/")){
   String base="route-"+scene.replaceAll("[^a-zA-Z0-9_-]","-"),id=base;int suffix=2;
   for(;;){JSONObject found=null;for(int i=0;i<groups.length();i++){JSONObject g=groups.getJSONObject(i);if(id.equals(g.optString("id"))){found=g;break;}}
    if(found==null){groups.put(new JSONObject().put("id",id).put("name",scene.equals("jev")?"Jev route":id).put("members",new JSONArray().put(model)).put("routing","order"));break;}
    JSONArray members=found.optJSONArray("members");if(members!=null&&members.length()==1&&model.equals(members.optString(0)))break;id=base+"-"+suffix++;
   }
   target="group/"+id;
  }
  bindings.put(scene,target);return target;
 }
}
