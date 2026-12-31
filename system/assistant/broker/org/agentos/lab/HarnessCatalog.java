package org.agentos.lab;

import org.json.*;
import java.io.*;
import java.util.zip.*;

/** The installed assistant APK is the single distribution source for context and builtin skills. */
final class HarnessCatalog {
    static String apk() throws Exception {
        String result=TaskBroker.command("/system/bin/pm","path","org.agentos.assistant").trim();
        for(String line:result.split("\n"))if(line.startsWith("package:")&&line.endsWith(".apk"))return line.substring(8);
        throw new IOException("Assistant package unavailable");
    }
    static String asset(String path) throws Exception {
        try(ZipFile apk=new ZipFile(apk())) { return asset(apk,path); }
    }
    // Read every member of a skill from the same APK snapshot, with the same per-file cap.
    static String asset(ZipFile apk,String path) throws Exception {
        int limit = path.startsWith("assets/skills/")
                ? 256 * 1024 : 128 * 1024;
        // The offline cabinet includes its own Three.js runtime. Keep other skill files bounded.
        if (path.equals("assets/skills/taku-sticker-claw/scripts/game/shell.html")) limit = 768 * 1024;
        ZipEntry entry=apk.getEntry(path);
        if(entry==null)throw new IOException("Harness asset missing: "+path);
        try(InputStream input=apk.getInputStream(entry)) {
            ByteArrayOutputStream output=new ByteArrayOutputStream();byte[] buffer=new byte[4096];int n;
            while((n=input.read(buffer))!=-1){output.write(buffer,0,n);if(output.size()>limit)throw new IOException("Harness asset too large: "+path);}
            return output.toString("UTF-8");
        }
    }
    static JSONArray modules() throws Exception {
        JSONArray source=new JSONObject(asset("res/raw/taku_harness.json")).getJSONArray("modules");
        JSONArray result=new JSONArray();
        for(int i=0;i<source.length();i++) {
            JSONObject module=new JSONObject(source.getJSONObject(i).toString());
            module.put("source","assistant-apk/res/raw/taku_harness.json");
            module.put("data",new JSONObject());module.put("hash",HarnessStore.hash(HarnessStore.canonical(module)));
            result.put(module);
        }
        return result;
    }
    static String compose(JSONArray modules) throws Exception {
        StringBuilder text=new StringBuilder("<taku_harness version=\"1\">\n");
        for(int i=0;i<modules.length();i++) {
            JSONObject module=modules.getJSONObject(i);
            text.append("\n[Module ").append(module.getString("id")).append(" / ").append(module.getString("version")).append("]\n")
                    .append(module.getString("content")).append('\n');
            if(module.getJSONObject("data").length()>0)text.append(HarnessStore.canonical(module.getJSONObject("data"))).append('\n');
        }
        return text.append("</taku_harness>").toString();
    }
}
