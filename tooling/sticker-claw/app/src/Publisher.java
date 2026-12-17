package ai.taku.lab.claw;

import android.content.Context;
import android.net.Uri;
import android.util.Log;
import android.system.Os;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;
import java.util.function.Consumer;
import java.util.concurrent.*;
import org.json.*;

final class Publisher {
    static final String LOG="ClawLab";
    private final String owner;
    private final File accountHome;
    private File publisherHome;
    private String sanitizedError;
    private boolean preferSingleFamily;
    private Consumer<String> transfer;
    private boolean serialUpload;
    volatile PublishIsland island;
    final File home, cli, node, run, links, tmp, libs;
    final Context context;
    static void check(boolean ok,String code) throws IOException { if(!ok) throw new IOException(code); }
    Publisher(Context c, String owner)throws Exception {
        context=c.getApplicationContext(); home=c.getFilesDir().getCanonicalFile(); tmp=c.getCacheDir();
        check(owner.matches(Works.HEX),"invalid_owner");
        this.owner=owner;
        accountHome=new File(home,"accounts/"+owner+"/publisher");
        publisherHome=accountHome;
        libs=new File(c.getApplicationInfo().nativeLibraryDir);
        node=new File(libs,"libnodeexec.so");
        links=new File(home,"liblinks"); links.mkdirs();
        for(File lib:Objects.requireNonNull(libs.listFiles())){
            String n=lib.getName();
            if(n.matches("lib[+_a-z0-9]+[.]so[.][0-9]+[.]so")){
                File dst=new File(links,n.substring(0,n.length()-3));
                if(!lib.equals(dst.getCanonicalFile())){
                    Files.deleteIfExists(dst.toPath()); Os.symlink(lib.toString(),dst.toString());
                }
            }
        }
        String rev;
        try(InputStream in=c.getAssets().open("rev")){ rev=new String(in.readAllBytes()).trim(); }
        run=new File(home,"tool-"+rev); cli=new File(run,"taku-sites");
        if(!cli.isDirectory()){
            File stage=Files.createTempDirectory(home.toPath(),"new").toFile();
            File skill=new File(stage,"taku-sites"); skill.mkdir();
            try(ZipInputStream zip=new ZipInputStream(c.getAssets().open("skill.zip"))){
                for(ZipEntry e;(e=zip.getNextEntry())!=null;){
                    File f=new File(skill,e.getName());
                    check(f.getCanonicalPath().startsWith(skill.getCanonicalPath()+"/"),"invalid_skill");
                    if(e.isDirectory()){f.mkdirs();continue;}
                    f.getParentFile().mkdirs(); Files.copy(zip,f.toPath());
                }
            }
            try(InputStream in=c.getAssets().open("pack.mjs")){ Files.copy(in,new File(stage,"pack.mjs").toPath()); }
            check(stage.renameTo(run),"install_failed");
        }
    }
    static void safeLog(String kind, String data){
        if(data.matches("[a-zA-Z0-9_.:-]{1,100}"))Log.i(LOG,kind+" "+data);
    }
    static boolean loginUri(Uri u){
        if(!"https".equals(u.getScheme())||!"taku.ai".equals(u.getEncodedAuthority())||
           !"/profile".equals(u.getPath())||!"publish_site".equals(u.getQueryParameter("intent"))||
           !"https://worker.taku.ai".equals(u.getQueryParameter("worker_url"))||
           !"local_code".equals(u.getQueryParameter("auth_flow"))||!"S256".equals(u.getQueryParameter("code_challenge_method")))return false;
        return String.valueOf(u.getQueryParameter("return_to")).matches("http://127[.]0[.]0[.]1:[0-9]{1,5}/callback");
    }
    JSONObject execute(boolean local,Consumer<Uri> open,String... args)throws Exception{
        return executeWithin(open != null ? 620_000 : 260_000, local, open, args);
    }
    JSONObject readStatus(String id, long remainingMs)throws Exception {
        check(id.matches(Works.PROJECT) && remainingMs > 0, "invalid_project");
        PublishIsland active = island;
        if (active != null) active.post("deploy");
        return executeWithin(Math.min(remainingMs, 30_000), false, null, "sites-status", "--project-id", id);
    }
    private JSONObject executeWithin(long timeoutMs,boolean local,Consumer<Uri> open,String... args)throws Exception{
        List<String> cmd=new ArrayList<>(List.of(node.toString(),local?new File(run,"pack.mjs").toString():"scripts/taku-publisher.mjs"));
        cmd.addAll(Arrays.asList(args)); if(!local)cmd.add("--json");
        ProcessBuilder b=new ProcessBuilder(cmd).directory(cli);
        Map<String,String> env=b.environment();env.clear();
        env.put("PATH","/system/bin");env.put("LD_LIBRARY_PATH",links+":"+libs);env.put("HOME",home.toString());
        env.put("TMPDIR",tmp.toString());env.put("TAKU_PUBLISHER_HOME",publisherHome.toString());
        env.put("LANG","C.UTF-8");env.put("ANDROID_ROOT","/system");env.put("ANDROID_DATA","/data");
        if(serialUpload)env.put("CLAW_SERIAL_UPLOAD","1");
        env.put("NODE_OPTIONS","--use-bundled-ca --dns-result-order=ipv4first"
                + (preferSingleFamily ? " --no-network-family-autoselection" : ""));
        Consumer<String> observer=transfer;
        Process p=b.start(); p.getOutputStream().close();
        String command=local?"pack":args[0];
        sanitizedError=null;
        java.util.concurrent.atomic.AtomicReference<String> packError = new java.util.concurrent.atomic.AtomicReference<>();
        Thread events=new Thread(()->{
          try(BufferedReader reader=new BufferedReader(new InputStreamReader(p.getErrorStream()))){
             for(String msg;(msg=reader.readLine())!=null;){
                if(msg.startsWith("{")){
                  JSONObject event=new JSONObject(msg);
                  if(observer!=null&&"claw_upload_progress".equals(event.optString("status"))){
                    String progress=Works.transferProgress(event);
                    if(progress!=null){
                        safeLog("transfer",event.optString("stage")+"."+event.optInt("completed")+"."+event.optInt("total"));
                        observer.accept(progress);
                        PublishIsland active = island;
                        if (active != null) active.transfer(event);
                    }
                  }else if(open!=null&&event.optString("status").equals("authorization_required")){
                    Uri u=Uri.parse(event.getString("authorization_url"));
                    if(loginUri(u))open.accept(u); else {Log.w(LOG,"unexpected_login_origin");p.destroy();}
                  }else if(local && event.optString("message").matches("[A-Z0-9_]{1,75}")){
                    packError.set(event.getString("message"));
                  }
                }else if(msg.contains("CANNOT LINK EXECUTABLE"))Log.e(LOG,"link_failed");
                else if(msg.contains("Error:")&&!msg.contains("://")) {
                    String clue=msg.split("[: ]")[0];
                    safeLog("node_failure",clue);
                }
             }
          }catch(Exception ignored){Log.e(LOG,"event_read_error");}
        });events.start();
        FutureTask<byte[]> capture=new FutureTask<>(()->p.getInputStream().readNBytes(2097152));
        new Thread(capture).start();
        try{
            check(p.waitFor(timeoutMs,TimeUnit.MILLISECONDS),"timeout");
            events.join(1500);
            if(packError.get()!=null)throw new IOException(packError.get());
            String output=new String(capture.get(3,TimeUnit.SECONDS)).trim();
            check(output.startsWith("{"),"exit_"+p.exitValue()+"_"+command);
            JSONObject o=new JSONObject(output);
            String status=o.optString("status","unknown");safeLog(command,status);
            if(!local && (!o.optBoolean("ok")||status.equals("error")) && !status.equals("needs_input")){
                JSONObject err=o.optJSONObject("error");
                safeLog("action",o.optString("action_type"));
                JSONObject details=err==null?null:err.optJSONObject("details");
                StringBuilder summary=new StringBuilder();
                if(details!=null)for(String k:new String[]{"http_status","request_id"}){
                    String v=details.optString(k);
                    if(v.matches(k.equals("http_status") ? "[1-5][0-9]{2}" : "[0-9a-fA-F-]{16,36}")){
                        summary.append("\n").append(k).append(" ").append(v);
                        safeLog(k,v);
                    }
                }
                sanitizedError=summary.toString();
                String code=err!=null?err.optString("code",status):o.optString("code",status);
                safeLog("error",code);
                throw new IOException(code.matches("[a-zA-Z0-9_]{1,75}")?code:"publish_tool_error");
            }
            if(local)check(p.exitValue()==0&&"project_assembled".equals(status),"pack_failed");
            else if(o.optBoolean("requires_action"))check(Set.of("needs_input","sites_publishing",
                "sites_published","login_required").contains(status),"unexpected_action");
            return o;
        }finally{
            if(p.isAlive()){
                p.destroyForcibly();
                check(p.waitFor(5,TimeUnit.SECONDS),"publisher_still_running");
                events.join(1500);
            }
        }
    }
    JSONObject upload(String[] args,boolean serial,Consumer<String> progress)throws Exception {
        transfer=progress;
        serialUpload=serial;
        try{return cli(args);}
        finally{transfer=null;serialUpload=false;}
    }
    JSONObject cli(String... args)throws Exception {
        try {return execute(false,null,args);}
        catch(IOException e) {
            if(!"publisher_refresh_unavailable".equals(e.getMessage()))throw e;
            // The official CLI persists a refresh request ID. A prompt retry of
            // this exact invocation recovers a lost response without resetting state.
            preferSingleFamily=true;
            sanitizedError=null;
            safeLog("authorization","retry_refresh");
            return execute(false,null,args);
        }
    }
    boolean hasSession()throws Exception{
        try{ return "authenticated".equals(cli("auth-status").optString("status")); }
        catch(IOException ex){if(Set.of("not_authenticated","auth_required","sites_login_required","login_required","unauthenticated","authorization_required").contains(ex.getMessage()))return false;throw ex;}
    }
    void login(Consumer<Uri> open)throws Exception {
        android.content.Intent service=new android.content.Intent(context,ConnectionService.class);
        context.startForegroundService(service);
        JSONObject reply;
        try {reply=execute(false,open,"sites-login","--no-open-browser","--wait","--timeout","600");}
        finally{context.stopService(service);}
        check(reply.optString("status").equals("authenticated")&&hasSession(),"login_required");
    }
    String errorDetails() {
        String details=sanitizedError;
        sanitizedError=null;
        return details==null?"":details;
    }
    boolean authenticated()throws Exception {
        if(!hasSession())return false;
        JSONObject identity=cli("sites-whoami");
        check("sites_identity".equals(identity.optString("status")),"identity_missing");
        boolean match=owner.equals(Works.owner(identity));
        safeLog("owner_match",Boolean.toString(match));
        return match;
    }
    // v1 used a single CLI home. Reuse it only after the official CLI has verified
    // its subject. Never read, copy, log or overwrite another account's session.
    boolean connect()throws Exception {
        if(authenticated())return true;
        File legacy=new File(home,"publisher");
        if(!legacy.isDirectory())return false;
        boolean matches=false;
        publisherHome=legacy;
        try {matches=authenticated();return matches;}
        catch(IOException e){
            if(Set.of("sites_login_required","sites_scope_required").contains(e.getMessage()))return false;
            throw e;
        } finally {if(!matches)publisherHome=accountHome;}
    }
    void reconnect(Consumer<Uri> open)throws Exception {
        publisherHome=accountHome;
        login(open);
    }
    JSONObject capacity()throws Exception {
        JSONObject contract=cli("sites-contract");
        JSONObject list=cli("sites-list");
        check(owner.equals(Works.owner(list)),"account_changed");
        JSONArray sites=list.getJSONArray("sites");
        int occupied=0;
        for(int i=0;i<sites.length();i++)if(Set.of("draft","provisioning","active","suspended","error")
                .contains(sites.getJSONObject(i).optString("status")))occupied++;
        Log.i(LOG,"occupied="+occupied+" max=unknown availableBytes="+contract.getJSONObject("owner_assets")
                .getJSONObject("policy").getLong("availableBytes")+" releaseBytes="+contract
                .getJSONObject("artifact_limits").getLong("releaseBytes"));
        return contract;
    }
    // Eligibility probe only. A fresh random project root cannot resume any
    // previous CLI publish. It never becomes the source of a real release.
    void availability(String slug)throws Exception {
        String hostname=Works.host(slug);
        if(!connect()){safeLog("availability","login_required");return;}
        capacity();
        File project=Files.createTempDirectory(tmp.toPath(),"slug-check-").toFile();
        try {
            check("sites_project_created".equals(cli("sites-init","--project",project.toString())
                    .optString("status")),"init_failed");
            JSONObject valid=cli("sites-validate","--project",project.toString());
            check("sites_valid".equals(valid.optString("status"))&&!valid.optBoolean("requires_action"),
                    "invalid_project");
            JSONObject pre=cli("sites-publish","--project",project.toString(),"--slug",slug);
            check("needs_input".equals(pre.optString("status"))&&pre.getBoolean("requires_action")
                    &&"ask_user_for_marketplace_listing".equals(pre.optString("action_type"))
                    &&hostname.equals(pre.optString("confirm_target"))
                    &&hostname.equals(pre.getJSONObject("target").optString("hostname"))
                    &&valid.getString("content_digest").equals(pre.optString("content_digest")),
                    "target_changed");
            safeLog("availability","available_unconfirmed");
        } finally {
            try(java.util.stream.Stream<Path> walk=Files.walk(project.toPath())){
                for(Path path:walk.sorted(Comparator.reverseOrder()).toArray(Path[]::new))
                    Files.deleteIfExists(path);
            }
        }
    }
}
