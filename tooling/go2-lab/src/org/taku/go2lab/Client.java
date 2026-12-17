package org.taku.go2lab;
import java.net.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import org.json.JSONObject;

/** Fixed loopback tool. Navigation actuation is restricted to simulation by the bridge. */
public final class Client {
  private static byte[] request(String path, String body, int limit) throws Exception {
    return send(path,body==null?null:body.getBytes(StandardCharsets.UTF_8),limit,false);
  }
  private static byte[] send(String path, byte[] data, int limit, boolean binary) throws Exception {
    return exchange(path,data,limit,binary,false,false);
  }
  private static byte[] exchange(String path,byte[] data,int limit,boolean binary,
                                 boolean probe,boolean foreign) throws Exception {
    HttpURLConnection c=path.startsWith("map/")?Session.open(18846,"/"+path.substring(4)):
        Session.open(18845,path.isEmpty()?"/":"/api/"+path);
    if(foreign)c.setRequestProperty("Origin","https://example.com");
    c.setConnectTimeout(3000);c.setReadTimeout(path.startsWith("map/")?35000:15000);c.setInstanceFollowRedirects(false);
    try {
      if(data!=null){
        if(data.length>(binary?10485760:path.equals("navigation/geo-prepare")?262144:4096))throw new IOException("Request too large");
        c.setRequestMethod("POST");c.setDoOutput(true);c.setRequestProperty("Content-Type",binary?"application/octet-stream":"application/json");c.setFixedLengthStreamingMode(data.length);
        try(OutputStream out=c.getOutputStream()){out.write(data);}
      }
      int status=c.getResponseCode();
      try(InputStream in=status==200?c.getInputStream():c.getErrorStream();ByteArrayOutputStream out=new ByteArrayOutputStream()){
        byte[] buffer=new byte[8192];int n;
        while((n=in.read(buffer))!=-1){out.write(buffer,0,n);if(out.size()>limit)throw new IOException("Response too large");}
        byte[] reply=out.toByteArray();
        if(probe) {
          out.write(("\n"+status).getBytes(StandardCharsets.US_ASCII));
          return out.toByteArray();
        }
        if(status!=200)throw new IOException(new String(reply,StandardCharsets.UTF_8));
        return reply;
      }
    }finally{c.disconnect();}
  }
  private static String provider(String path) throws Exception {
    // Read the app-private session via a Binder-checked pipe only. Never print it.
    Process proc=new ProcessBuilder("/system/bin/content","read","--uri","content://org.taku.go2lab.agent/"+path).start();
    try(InputStream in=proc.getInputStream()) {
      String value=new String(in.readNBytes(4097),StandardCharsets.UTF_8).trim();
      if(value.length()>4096 || proc.waitFor()!=0 || value.isEmpty()) throw new IOException("PHONE_SESSION_REQUIRED");
      return value;
    } finally { proc.destroy(); }
  }

  public static void main(String[] args) {
    try { run(args); }
    catch (Exception failure) {
      String message=failure.getMessage();
      System.err.println(message==null ? "REQUEST_FAILED":message);
      System.exit(1);
    }
  }
  private static void run(String[] args) throws Exception {
    if(args.length<1||args.length>2)throw new IllegalArgumentException("go2 ACTION [VALUE]");
    String action=args[0],path,body=null;
    String value=args.length==2?args[1]:"";
    if(java.util.Set.of("settings","language","start","stop").contains(action)) {
      path=action;
      if(action.equals("start")) path+=value.equals("simulation")?"?value=simulation":"?value=real&ip="+android.net.Uri.encode(value);
      if(action.equals("language") && !value.isEmpty())path+="?value="+android.net.Uri.encode(value);
      JSONObject response=new JSONObject(provider(path));
      if(response.has("error")) throw new IOException(response.getString("error"));
      System.out.println(response);
      return;
    }
    Session.use(provider("session"));
    switch(action){
      // On-device verification uses the same pinned client. Binary and JSON bodies
      // arrive on stdin, and the final line carries the HTTP status for negative tests.
      case "probe-get": case "probe-post": case "probe-foreign": case "probe-import": {
        if(!value.equals("/") && !value.equals("map/status") && !value.startsWith("api/"))
          throw new IOException("INVALID_ROUTE");
        path=value.equals("/")?"":value.startsWith("api/")?value.substring(4):value;
        boolean upload=action.equals("probe-import");
        if(upload && !path.startsWith("audio/import?"))throw new IOException("INVALID_ROUTE");
        byte[] payload=action.equals("probe-get")?null:System.in.readNBytes(upload?10485761:4097);
        System.out.write(exchange(path,payload,5000000,upload,true,action.equals("probe-foreign")));
        System.out.flush();
        return;
      }
      case "phone": case "audio": path=action;break;
      case "device-key":
        if(args.length!=1) throw new IOException("STDIN_ONLY");
        String key=new String(System.in.readNBytes(35),StandardCharsets.US_ASCII).trim();
        if(!key.matches("[a-fA-F0-9]{32}")) throw new IOException("INVALID_DEVICE_KEY");
        path="phone/key";body=new JSONObject().put("key",key).toString();break;
      case "audio-import":
        byte[] imported=System.in.readNBytes(10485761);
        byte[] reply=send("audio/import?name="+android.net.Uri.encode(value),imported,65536,true);
        System.out.println(new String(reply,StandardCharsets.UTF_8));return;
      case "audio-library":path="audio/library";break;
      case "audio-select":path="audio/select";body=new JSONObject().put("id",value).toString();break;
      case "audio-volume":path="audio/volume";body=new JSONObject().put("volume",Integer.parseInt(value)).toString();break;
      case "audio-play":case "audio-stop":case "audio-prepare":case "audio-refresh":
      case "camera-start":case "camera-stop":case "follow-stop":
        path=action.replace('-','/');body="{}";break;
      case "camera-frame":System.out.write(request("camera/frame",null,5000000));System.out.flush();return;
      case "follow-start":path="follow/start";body=new JSONObject().put("requestId",value).toString();break;
      case "assistant-start":case "assistant-observe":case "assistant-cancel":
        path=action.replace('-','/');body="{}";break;
      case "assistant-plan":case "assistant-confirm":case "assistant-heartbeat":
        path=action.replace('-','/');body=new JSONObject(value).toString();break;
      case "follow-state":case "assistant-state":case "navigator-state":path=action.replace('-','/');break;
      case "mode":path="assistant/mode";body=new JSONObject().put("mode",value).toString();break;
      case "navigator-prepare":case "navigator-sensors":case "navigator-clear":case "assistant-stop":
        path=action.replace('-','/');body="{}";break;
      case "navigator-map":case "navigator-calibrate":case "navigator-observe":case "navigator-phone-anchor":
      case "follow-observe":
        path=action.replaceFirst("-","/");body=new JSONObject(value).toString();break;
      case "inspect":path="state";break;
      case "connect":case "disconnect":path=action;body="{}";break;
      case "nav-state":case "geo-state":path="navigation";break;
      case "map-state":path="map/status";break;
      case "map-search":case "map-route":
        if(args.length!=2)throw new IllegalArgumentException("JSON required");path="map/"+action.substring(4);body=new JSONObject(args[1]).toString();break;
      case "geo-calibrate":case "geo-start":case "geo-heartbeat":
        if(args.length!=2)throw new IllegalArgumentException("JSON required");path="navigation/"+action;body=new JSONObject(args[1]).toString();break;
      case "geo-prepare-route":
        if(args.length!=2)throw new IllegalArgumentException("name and scope JSON required");
        JSONObject options=new JSONObject(args[1]);
        if(options.length()!=2||!options.has("name")||!options.has("scope"))throw new IllegalArgumentException("name and scope only");
        File routeFile=new File("/data/local/agentos/go2-lab/map-route.json");
        if(routeFile.length()>262144)throw new IOException("Saved route too large");
        JSONObject saved;
        try(InputStream in=new FileInputStream(routeFile);ByteArrayOutputStream bytes=new ByteArrayOutputStream()){
          byte[] buffer=new byte[8192];int n;
          while((n=in.read(buffer))!=-1){bytes.write(buffer,0,n);if(bytes.size()>262144)throw new IOException("Saved route too large");}
          saved=new JSONObject(new String(bytes.toByteArray(),StandardCharsets.UTF_8));
        }
        if(!"GCJ-02".equals(saved.getString("coordinateSystem")))throw new IOException("Wrong coordinate system");
        options.put("points",saved.getJSONArray("points"));path="navigation/geo-prepare";body=options.toString();break;
      case "nav-prepare":case "nav-observe":case "nav-stop":path="navigation/"+action.substring(4);body="{}";break;
      case "nav-place":case "nav-goal":case "nav-visual":
        if(args.length!=2)throw new IllegalArgumentException("JSON required");path="navigation/"+action.substring(4);body=new JSONObject(args[1]).toString();break;
      case "nav-scan":
        if(args.length!=2)throw new IllegalArgumentException("Direction required");path="navigation/scan";body=new JSONObject().put("direction",args[1]).toString();break;
      default:throw new IllegalArgumentException("Unknown command");
    }
    JSONObject result=new JSONObject(new String(request(path,body,path.startsWith("map/")?5000000:1000000),StandardCharsets.UTF_8));
    if(action.equals("map-route")){
      org.json.JSONArray points=new org.json.JSONArray(),steps=result.getJSONArray("steps");
      for(int i=0;i<steps.length();i++){
        org.json.JSONArray line=steps.getJSONObject(i).getJSONArray("polyline");
        for(int j=0;j<line.length();j++){
          String[] p=line.getString(j).split(",");points.put(new org.json.JSONArray().put(Double.parseDouble(p[0])).put(Double.parseDouble(p[1])));
        }
      }
      File file=new File("/data/local/agentos/go2-lab/map-route.json");
      JSONObject saved=new JSONObject().put("points",points).put("coordinateSystem",result.getString("coordinateSystem"));
      try(FileOutputStream out=new FileOutputStream(file)){out.write(saved.toString().getBytes(StandardCharsets.UTF_8));}
      file.setReadable(false,false);file.setReadable(true,true);
      result.remove("mapImage");result.remove("steps");result.put("routeFile",file.getPath());result.put("pointCount",points.length());
    }
    if(action.equals("nav-observe")){
      String id=result.getString("observationId");if(!id.matches("[a-f0-9]{32}"))throw new IOException("Invalid observation ID");
      File image=new File("/data/local/agentos/go2-lab/observation.jpg");
      // A single replaceable local image; the assistant can pass it to view_image.
      byte[] jpeg=request("navigation/image?id="+id,null,1048576);
      try(FileOutputStream out=new FileOutputStream(image)){out.write(jpeg);}
      image.setReadable(false,false);image.setReadable(true,true);
      result.put("localImage",image.getPath());
      result.getJSONObject("navigation").remove("map");
    }
    if(result.has("map")){result.put("mapReady",!result.isNull("map"));result.remove("map");}
    if(result.has("geo"))result.getJSONObject("geo").remove("route");
    System.out.println(result.toString());
  }
}
