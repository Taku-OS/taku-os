package org.agentos.assistant;

import android.content.ContentProviderOperation;
import android.content.ContentProviderResult;
import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONObject;

/** Production batches and read-only probes, including Android 17's invalid-column behavior. */
public final class ContactsStoreTest {
    private static int checks;
    private static void check(boolean ok,String message) { checks++;if(!ok)throw new AssertionError(message); }
    private static final class Resolver extends ContentResolver {
        final List<Map<String,Object>> raws=new ArrayList<>(), data=new ArrayList<>();
        List<ContentProviderOperation> batch;
        int probes, writes, starred;
        long updated = 1798169522394L;
        boolean starAtCommit, touchAtCommit;
        boolean hidden, concurrent, linkAtCommit, editDuringPreview;
        Resolver() { raw(1,false,"remote"); raw(2,false,""); }
        void raw(long id,boolean readOnly,String account) {
            raws.add(new HashMap<>(Map.of("_id",id,"version",7L,"account_type",account,"account_name",account,
                    "raw_contact_is_read_only",readOnly?1:0)));
        }
        void row(long id,long raw,boolean readOnly,String mime) {
            data.add(new HashMap<>(Map.of("_id",id,"raw_contact_id",raw,"contact_id",42L,"is_read_only",readOnly?1:0,"mimetype",mime,"data1","old")));
        }
        @Override public Cursor query(Uri uri,String[] projection,String selection,String[] args,String sort) {
            String path=uri.toString();
            boolean optional=List.of(projection).contains("raw_contact_is_read_only")||List.of(projection).contains("is_read_only");
            if(optional) { probes++;if(hidden)throw new IllegalArgumentException("Invalid column "+projection[1]); }
            List<Map<String,Object>> rows;
            if(path.endsWith("/contacts")) {
                if (editDuringPreview && List.of(projection).contains("display_name")) raws.get(0).put("version", 8L);
                rows=List.of(Map.of("_id",42L,"display_name","Alice","starred",starred,"contact_last_updated_timestamp",updated));
            }
            else if(path.endsWith("/raw_contacts")) {
                if(!optional)check(List.of(projection).equals(List.of("_id","version","account_type","account_name")),"Android 17 compatible mandatory raw projection");
                rows=raws;
            } else if(path.endsWith("/phones")||path.endsWith("/emails"))rows=List.of();
            else if(path.endsWith("/data")) {
                rows=data;
                if(selection!=null&&selection.contains("mimetype")&&args!=null) {
                    List<String> mimes=List.of(args);
                    rows=rows.stream().filter(row->mimes.contains(row.get("mimetype"))).toList();
                }
            } else throw new AssertionError("Unexpected query "+uri);
            List<Map<String,Object>> result=rows;int[] at={-1};
            return (Cursor)Proxy.newProxyInstance(Cursor.class.getClassLoader(),new Class<?>[]{Cursor.class},(proxy,method,values)->switch(method.getName()) {
                case "moveToNext" -> ++at[0]<result.size();
                case "moveToFirst" -> { at[0]=0;yield !result.isEmpty(); }
                case "getString" -> { Object v=result.get(at[0]).get(projection[(int)values[0]]);yield v==null?null:v.toString(); }
                case "getLong" -> ((Number)result.get(at[0]).get(projection[(int)values[0]])).longValue();
                case "getInt" -> ((Number)result.get(at[0]).get(projection[(int)values[0]])).intValue();
                case "close" -> null;
                default -> throw new AssertionError(method.getName());
            });
        }
        @Override public ContentProviderResult[] applyBatch(String authority,ArrayList<ContentProviderOperation> operations) {
            batch=operations;
            check(authority.equals("com.android.contacts"),"Authoritative batch");
            if (linkAtCommit) raw(3, false, "new");
            if (concurrent) raws.get(0).put("version", 8L);
            var count = operations.get(0);
            check(count.type.equals("assert") && count.selection.equals("contact_id=? AND deleted=0")
                    && List.of(count.args).equals(List.of("42")), "Assert entire non-deleted membership");
            if (count.expected != raws.size()) throw new IllegalStateException("VERSION_CHANGED");
            for(int i=0;i<raws.size();i++) {
                var op=operations.get(i+1);
                check(op.type.equals("assert") && op.expected==1 && op.selection.equals("contact_id=? AND deleted=0 AND _id=?")
                        && List.of(op.args).equals(List.of("42",raws.get(i).get("_id").toString())),
                        "Version assertion scoped to the selected aggregate precedes every write");
                if (!op.values.get("version").equals(raws.get(i).get("version"))) throw new IllegalStateException("VERSION_CHANGED");
            }
            if (starAtCommit) starred = 1;
            if (touchAtCommit) updated++;
            var aggregate = operations.get(raws.size() + 1);
            check(aggregate.type.equals("assert") && aggregate.expected == 1 && aggregate.selection.equals("_id=?")
                    && List.of(aggregate.args).equals(List.of("42")), "Assert aggregate before any write");
            if (!aggregate.values.get("starred").equals(starred)
                    || !aggregate.values.get("contact_last_updated_timestamp").equals(updated))
                throw new IllegalStateException("VERSION_CHANGED");
            writes++;
            for(var op:operations) if(op.type.equals("insert")) {
                Map<String,Object> row=new HashMap<>(op.values);row.put("contact_id",42L);data.add(row);
            }
            return new ContentProviderResult[0];
        }
    }
    private static JSONObject update(Resolver resolver,String json) throws Exception {
        return ContactsStore.call(new Context(resolver),"update",new JSONObject(json).put("contactId",42));
    }
    private interface Action { void run() throws Exception; }
    private static void rejects(String code,Action action) throws Exception {
        try { action.run();throw new AssertionError("Expected "+code); }
        catch(IllegalArgumentException|IllegalStateException error) { check(code.equals(error.getMessage()),error.toString()); }
    }
    public static void main(String[] args) throws Exception {
        for(boolean hidden:new boolean[]{false,true}) {
            Resolver resolver=new Resolver();resolver.hidden=hidden;
            JSONObject saved=update(resolver,"{\"note\":\"new\"}");
            check(saved.getString("note").equals("new")&&resolver.writes==1&&resolver.probes>=2,"Guarded probes preserve ordinary Android 17 writes");
            var insert=resolver.batch.stream().filter(op->op.type.equals("insert")).findFirst().orElseThrow();
            check(insert.values.get("raw_contact_id").equals(2L),"Prefer local writable raw contact");
        }
        Resolver readonly=new Resolver();readonly.raws.get(0).put("raw_contact_is_read_only",1);
        update(readonly,"{\"note\":\"new\"}");
        check(readonly.batch.stream().filter(op->op.type.equals("insert")).allMatch(op->op.values.get("raw_contact_id").equals(2L)),"Skip read-only raw target");
        for(String patch:new String[]{"{\"starred\":true}","{\"note\":\"new\"}"}) {
            Resolver resolver=new Resolver();resolver.raws.get(0).put("raw_contact_is_read_only",1);
            resolver.row(100,1,false,"vnd.android.cursor.item/note");
            rejects("CONTACT_NOT_WRITABLE",()->update(resolver,patch));check(resolver.writes==0,"Reject before batch");
        }
        Resolver dataReadonly=new Resolver();dataReadonly.row(100,1,true,"vnd.android.cursor.item/note");
        rejects("CONTACT_NOT_WRITABLE",()->update(dataReadonly,"{\"note\":\"new\"}"));
        rejects("CONTACT_NOT_WRITABLE",()->ContactsStore.call(new Context(dataReadonly),"delete",new JSONObject().put("contactId",42)));
        check(dataReadonly.writes==0,"Read-only data prevents replacement and delete");
        Resolver allReadonly=new Resolver();allReadonly.raws.forEach(row->row.put("raw_contact_is_read_only",1));
        rejects("CONTACT_NOT_WRITABLE",()->update(allReadonly,"{\"note\":\"new\"}"));
        rejects("CONTACT_NOT_WRITABLE",()->ContactsStore.call(new Context(allReadonly),"delete",new JSONObject().put("contactId",42)));
        Resolver torn = new Resolver(); torn.editDuringPreview = true;
        rejects("CONTACT_CHANGED", () -> ContactsStore.call(new Context(torn), "get", new JSONObject().put("contactId", 42)));
        for (String action : new String[]{"update","delete"}) {
            for (String change : new String[]{"version","member","replacement","starred","timestamp"}) {
                Resolver selected = new Resolver();
                var ctx = new Context(selected);
                JSONObject preview = ContactsStore.call(ctx, "get", new JSONObject().put("contactId", 42));
                var write = new JSONObject().put("contactId", 42).put("note","new")
                        .put("expectedRevision", preview.getString("revision"));
                if (change.equals("version")) selected.raws.get(0).put("version", 8L);
                else if (change.equals("member")) selected.raw(3,false,"sync");
                else if (change.equals("starred")) selected.starred = 1;
                else if (change.equals("timestamp")) selected.updated++;
                else selected.raws.get(1).put("_id", 3L);
                rejects("CONTACT_CHANGED", () -> ContactsStore.call(ctx, action, write));
                check(selected.batch == null && selected.writes == 0, "Fresh approval required after " + change + " on " + action);
            }
            for (boolean star : new boolean[]{false, true}) {
                Resolver race = new Resolver();
                race.starAtCommit = star;
                race.touchAtCommit = !star;
                var request = new JSONObject().put("contactId",42).put("note","new");
                rejects("VERSION_CHANGED", () -> ContactsStore.call(new Context(race), action, request));
                check(race.writes == 0, "Aggregate change aborted " + action + " despite stable raw versions");
            }
        }
        Resolver stable = new Resolver();
        var ctx = new Context(stable);
        String approved = ContactsStore.call(ctx, "get", new JSONObject().put("contactId", 42)).getString("revision");
        check(ContactsStore.call(ctx, "update", new JSONObject().put("contactId", 42).put("note","new")
                .put("expectedRevision",approved)).getString("note").equals("new"), "Unchanged approval remains writable");
        Resolver linked = new Resolver(); linked.linkAtCommit = true;
        rejects("VERSION_CHANGED", () -> update(linked, "{\"note\":\"new\"}"));
        check(linked.writes == 0, "New aggregate members abort the batch");
        Resolver concurrent=new Resolver();concurrent.concurrent=true;
        rejects("VERSION_CHANGED",()->update(concurrent,"{\"note\":\"new\"}"));
        check(concurrent.writes==0&&concurrent.data.isEmpty(),"Concurrent version changes abort before mutation");
        System.out.println("ContactsStoreTest: "+checks+" checks passed (resolver boundary; no device actions)");
    }
}
