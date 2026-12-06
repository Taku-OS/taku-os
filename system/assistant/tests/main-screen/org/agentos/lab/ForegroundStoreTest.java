package org.agentos.lab;

import java.nio.file.Files;
import java.nio.file.Path;
import org.json.JSONArray;
import org.json.JSONObject;

public final class ForegroundStoreTest {
    private static int checks;
    private static void check(boolean value){if(!value)throw new AssertionError();checks++;}
    public static void main(String[] args)throws Exception {
        Path directory=Path.of(args[0]);Files.createDirectories(directory);
        var store=new ForegroundStore(directory.toFile());
        check(store.denied().contains("com.android.settings"));
        check(store.denied().contains("com.x8bit.bitwarden"));
        check(store.denied().contains("com.eg.android.AlipayGphone"));
        check(store.denied().contains("com.chase.sig.android"));
        store.settings(new JSONArray().put("example.bank"));
        var reopened=new ForegroundStore(directory.toFile());
        check(reopened.denied().equals(java.util.Set.of("example.bank")));
        try{store.settings(new JSONArray().put("../escape"));throw new AssertionError();}catch(java.io.IOException expected){checks++;}
        check(reopened.denied().equals(java.util.Set.of("example.bank")));
        String revision=store.settings(null).getString("revision");
        store.configure(new JSONArray().put("other.bank"),revision);
        try{store.configure(new JSONArray(),revision);throw new AssertionError();}catch(java.io.IOException expected){check(expected.getMessage().equals("SETTINGS_CHANGED"));}
        check(store.denied().equals(java.util.Set.of("other.bank")));
        long now=1_800_000_000_000L,week=7L*24*60*60*1000;
        store.append(now-week,"2000","thread","observe",null,"","OBSERVED","hash-old");
        store.append(now-week+1,"2000","thread","tap",null,"button","ATTEMPTED","hash-boundary");
        store.append(now,"2000","thread","type",null,"editor","DISPATCHED","hash-current");
        JSONArray rows=reopened.audit(now,100);
        check(rows.length()==2);check(rows.getJSONObject(0).getString("screenshotHash").equals("hash-boundary"));
        check(reopened.audit(now,1).getJSONObject(0).getString("screenshotHash").equals("hash-current"));
        check(reopened.audit(now+1,100).length()==1);
        try(var files=Files.list(directory)){
            for(Path file:files.toList())if(file.toString().endsWith("jsonl")) {
                String body=Files.readString(file);check(!body.contains("hash-old"));check(!body.contains("hash-boundary"));
                JSONObject row=new JSONObject(body.strip());
                check(row.keySet().equals(java.util.Set.of("at","caller","threadId","action","packageName","activity","node","outcome","screenshotHash")));
            }
        }
        check(reopened.audit(now+week,100).isEmpty());
        Files.writeString(directory.resolve("settings.json"),"corrupt");
        try{reopened.denied();throw new AssertionError();}catch(org.json.JSONException expected){checks++;}
        System.out.println("Foreground persistent settings/audit checks: "+checks);
    }
}
