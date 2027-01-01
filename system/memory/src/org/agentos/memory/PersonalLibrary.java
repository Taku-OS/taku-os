package org.agentos.memory;

import java.util.List;
import org.agentos.notebook.NotebookStore;
import org.json.JSONArray;
import org.json.JSONObject;

/** One first-party interface over two stores. A saved reference never becomes a user assertion. */
final class PersonalLibrary {
    private final MemoryStore memory;
    private final NotebookStore notebook;

    PersonalLibrary(MemoryStore memory){
        this.memory=memory;
        notebook=new NotebookStore(memory.context);
    }

    JSONArray saved(String query,int limit,int offset)throws Exception{
        JSONArray result=new JSONArray();
        for(var item:notebook.queryEntries(query,null,null,null,null,"newest",limit,offset)){
            result.put(new JSONObject().put("id",item.id).put("kind",item.kind).put("revision",item.revision).put("title",item.title)
                    .put("summary",item.summary).put("description",item.description)
                    .put("listId",item.listId).put("savedAt",item.savedAt).put("source",item.sourceLabel)
                    .put("sourceUrl",item.sourceUrl).put("hasImage",item.hasImage()));
        }
        return result;
    }

    JSONObject search(JSONObject request)throws Exception{
        String query=request.getString("query").strip();
        if(query.length()>500)throw new IllegalArgumentException("QUERY_TOO_LONG");
        int limit=Math.max(1,Math.min(request.optInt("limit",8),20));
        JSONObject result = new JSONObject();
        try {
            result.put("saved", saved(query, limit, 0));
        } catch (java.io.IOException unavailable) {
            result.put("saved", new JSONArray()).put("savedAvailable", false);
        }
        synchronized(memory){
            memory.prune();
            boolean enabled=memory.prefs.getBoolean("queryEnabled",false);
            boolean shared=memory.explicit.shared();
            result.put("memoryScope",enabled?"all_authorized":shared?"shared_only":"disabled");
            JSONArray items=new JSONArray();
            if(enabled||shared){
                JSONObject args=new JSONObject().put("query",query).put("limit",limit);
                for(String key:List.of("excludeThread","excludeTurn"))if(request.has(key))args.put(key,request.getString(key));
                items=memory.agentQuery("search",args).getJSONArray("items");
            }
            if (!memory.explicit.notesAvailable()) result.put("noteEvidenceAvailable", false);
            return result.put("memories",items);
        }
    }

    static String normalized(String text) {
        return text.strip().replaceAll("[\\r\\n\\t]+"," ");
    }

    JSONObject excerpt(JSONObject request,boolean local)throws Exception{
        synchronized(memory){
            memory.prune();
            String quote = normalized(request.getString("text"));
            String operation = request.getString("operationId");
            boolean allow = !local || request.optBoolean("allowUse", true);
            var details = memory.explicit.details(request, new JSONObject());
            if (request.has("captureId")) {
                JSONObject record = capture(request.getString("captureId"), request.getInt("captureRevision"), local);
                String text = record.optString("lines").isEmpty() ? record.getString("text") : memory.fullText(record.getString("lines"));
                requireQuote(quote, record.optString("title"), record.optString("head"), text);
                return memory.explicit.excerpt(operation, quote, allow, new ExplicitMemory.Note(record.getString("id"),
                        record.getInt("revision"), ExplicitMemory.CAPTURE), record.optString("title"), details, !local);
            }
            String id=request.getString("noteId");
            int revision=request.getInt("noteRevision");
            return notebook.withCurrentNote(id, revision, item -> {
                requireQuote(quote, item.summary, item.title, item.description, item.originalText);
                return memory.explicit.excerpt(operation, quote, allow, new ExplicitMemory.Note(id, revision, item.kind),
                        item.title, details, !local);
            });
        }
    }

    /** The automatic record an excerpt is taken from, at the version the user saw. The Agent reaches only records it may read. */
    private JSONObject capture(String id,int revision,boolean local)throws Exception{
        if(!local && !memory.prefs.getBoolean("queryEnabled",false))throw new SecurityException("Agent memory queries are disabled");
        // A record the user has had forgotten is refused here, as it is in every other reading the Agent makes.
        if(!local)id=memory.readAny(id,false).getString("id");
        JSONObject record=memory.read(id,false);
        if(record.getInt("revision")!=revision)throw new IllegalStateException("NOTE_CHANGED");
        return record;
    }

    private static void requireQuote(String quote,String... texts){
        if(quote.isEmpty() || java.util.Arrays.stream(texts).noneMatch(text->normalized(text).contains(quote)))
            throw new IllegalArgumentException("NOTE_EXCERPT_REQUIRED");
    }

    JSONObject write(JSONObject request)throws Exception{
        String kind=request.getString("kind"),op=request.getString("action");
        if(!List.of("create","edit","delete").contains(op))throw new IllegalArgumentException("INVALID_LIBRARY_ACTION");
        if("note".equals(kind)){
            if("delete".equals(op)){
                String id=request.getString("id");
                notebook.deleteNote(id,request.getInt("revision"));
                return new JSONObject().put("id",id).put("deleted",true);
            }
            JSONObject note=new JSONObject().put("title",request.getString("title"));
            for(String key:List.of("summary","sourceUrl"))if(request.has(key))note.put(key,request.getString(key));
            return ("create".equals(op)?notebook.saveNote(note):notebook.updateNote(request.getString("id"),request.getInt("revision"),note)).toJson();
        }
        if("capture".equals(kind)){
            if(!"delete".equals(op))throw new IllegalArgumentException("INVALID_LIBRARY_ACTION");
            String id=request.getString("id");
            memory.delete(id);
            return new JSONObject().put("id",id).put("deleted",true).put("restorableMs",MemoryStore.UNDO_MS);
        }
        if(!"memory".equals(kind))throw new IllegalArgumentException("INVALID_LIBRARY_KIND");
        synchronized(memory){
            if(request.has("noteId") || request.has("noteRevision") || request.has("captureId") || request.has("captureRevision")){
                if(!"create".equals(op))throw new IllegalArgumentException("INVALID_LIBRARY_ACTION");
                return excerpt(request,false);
            }
            if("create".equals(op))return memory.explicitAction("agentSave",request,false);
            boolean describe="edit".equals(op) && !request.has("text") && ExplicitMemory.Details.in(request);
            JSONObject change=new JSONObject().put("id",request.getString("id")).put("revision",request.getInt("revision"))
                    .put("action","delete".equals(op)?"forget":describe?"describe":"edit");
            if("edit".equals(op)){
                for(String key:List.of("category","image"))if(request.has(key))change.put(key,request.getString(key));
                if(!describe)change.put("text",request.getString("text")).put("editor","agent");
            }
            return memory.explicitAction("explicitManage",change,false);
        }
    }
}
