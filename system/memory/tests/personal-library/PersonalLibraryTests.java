package org.agentos.memory;

import android.app.Instrumentation;
import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import java.util.*;
import java.util.concurrent.*;
import org.agentos.notebook.NotebookStore;
import org.json.JSONObject;

public final class PersonalLibraryTests extends Instrumentation {
    private static void check(boolean condition,String name){
        if (!condition) throw new AssertionError(name);
    }

    @Override public void onCreate(Bundle b){super.onCreate(b);start();}

    @Override public void onStart(){
        Bundle result = new Bundle();
        try {
            NotebookStore catalog = new NotebookStore(getTargetContext());
            for (int i=0;i<100 && catalog.transferStatus(false).getString("state").equals("pending");i++)
                Thread.sleep(50);
            MemoryStore memory = MemoryStore.get(getTargetContext());
            concurrentChange(memory, catalog, false);
            concurrentChange(memory, catalog, true);
            pages(memory);
            result.putString("result","PASS serialized edit/delete, stale selections, unchanged editor, nonblocking launch and navigation, pagination, late filter and destination changes");
            finish(-1,result);
        } catch(Throwable failure){
            result.putString("error",android.util.Log.getStackTraceString(failure));
            finish(0,result);
        }
    }

    // Pause the save at the callback while a real Notebook edit/removal waits.
    // Once the edit wins, a fresh attempt against the old selection must be refused.
    private void concurrentChange(MemoryStore memory, NotebookStore catalog, boolean delete) throws Exception {
        var note = catalog.saveNote(new JSONObject().put("title","Trip").put("summary","Morning train"));
        var request = new JSONObject().put("text","Morning train").put("noteId",note.id)
                .put("noteRevision",note.revision).put("operationId",UUID.randomUUID().toString());
        FutureTask<Integer> change = new FutureTask<>(()->{
            if (delete) { catalog.deleteNote(note.id,note.revision); return 0; }
            return catalog.updateNote(note.id,note.revision,new JSONObject().put("title","Changed")).revision;
        });
        Thread editor = new Thread(change);
        int revision = note.revision;
        try {
            synchronized(memory) {
                catalog.withCurrentNote(note.id, note.revision, (current, removals) -> {
                    editor.start();
                    long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
                    while(editor.getState()!=Thread.State.BLOCKED && !change.isDone() && System.nanoTime()<until)
                        Thread.sleep(2);
                    check(editor.getState()==Thread.State.BLOCKED, "writer changed the selected note inside save");
                    return null;
                });
            }
            revision = change.get(3,TimeUnit.SECONDS);
            try {
                new PersonalLibrary(memory).excerpt(request,false);
                throw new AssertionError("stale selection accepted");
            } catch(IllegalArgumentException expected){
                check("NOTE_CHANGED".equals(expected.getMessage()), "expected NOTE_CHANGED: "+expected);
            }
        } finally {
            if(revision>0)catalog.deleteNote(note.id,revision);
        }
    }

    private static View find(View v, String text){
        if(v instanceof TextView t && text.contentEquals(t.getText()))return v;
        if(v instanceof ViewGroup g)for(int i=0;i<g.getChildCount();i++){
            View match=find(g.getChildAt(i),text);
            if(match!=null)return match;
        }
        return null;
    }

    private void drain(MemoryActivity a)throws Exception{
        a.io.submit(()->{}).get(10,TimeUnit.SECONDS);
        waitForIdleSync();
    }

    private void editButton(MemoryActivity activity, JSONObject item) throws Exception {
        runOnMainSync(()->activity.explicitEditor(item));
        waitForIdleSync();
        runOnMainSync(()->{
            for(View window:android.view.inspector.WindowInspector.getGlobalWindowViews()){
                View text=find(window,item.optString("body"));
                if(!(text instanceof android.widget.EditText field))continue;
                View save=window.findViewById(android.R.id.button1);
                check(save!=null && !save.isEnabled(),"unchanged editor starts with Save disabled");
                field.append(" changed");
                check(save.isEnabled(),"changed text enables Save");
                field.setText(" "+item.optString("body")+" ");
                check(!save.isEnabled(),"reverting to the original text disables Save");
                window.findViewById(android.R.id.button2).performClick();
                return;
            }
            throw new AssertionError("missing memory editor");
        });
        waitForIdleSync();
    }

    private MemoryActivity openWhileBusy(MemoryStore memory) throws Exception {
        var locked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        FutureTask<Boolean> busy = new FutureTask<>(()->{
            synchronized(memory){
                locked.countDown();
                return release.await(5,TimeUnit.SECONDS);
            }
        });
        new Thread(busy,"test-memory-reader").start();
        MemoryActivity activity;
        try {
            check(locked.await(2,TimeUnit.SECONDS),"store lock acquired");
            activity=(MemoryActivity)startActivitySync(new Intent(getTargetContext(),MemoryActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("page","settings"));
            runOnMainSync(()->{
                activity.onNewIntent(new Intent().putExtra("tab","suggestions"));
                activity.screen="diagnostics";
                activity.render();
                activity.onNewIntent(new Intent().putExtra("tab","suggestions"));
            });
        } finally {
            release.countDown();
        }
        check(busy.get(),"launch or navigation waited on MemoryStore");
        drain(activity);
        check(find(activity.body,activity.getString(R.string.suggestions_intro))!=null
                && find(activity.body,activity.getString(R.string.capture_section))==null
                && find(activity.body,activity.getString(R.string.analysis_queue))==null,
                "only the latest suggestions view received its results");
        runOnMainSync(()->activity.onNewIntent(new Intent().putExtra("page","settings")));
        drain(activity);
        check(find(activity.body,activity.getString(R.string.capture_section))!=null,"settings loaded");
        return activity;
    }

    private void pages(MemoryStore memory) throws Exception {
        List<String> saved = new ArrayList<>();
        String prefix=UUID.randomUUID().toString().substring(0,8)+" row ";
        try {
            for(int i=0;i<23;i++)synchronized(memory){
                saved.add(memory.explicit.manual(UUID.randomUUID().toString(),prefix+i,false).getString("id"));
            }
            MemoryActivity a=openWhileBusy(memory);
            runOnMainSync(()->a.onNewIntent(new Intent().putExtra("page","explicit")));
            drain(a);
            View first=find(a.body,prefix+22);
            View more=find(a.body,a.getString(R.string.explicit_more));
            check(first!=null && more!=null && find(a.body,prefix+1)==null,"first page");
            editButton(a,memory.explicit.get(saved.get(22),true,true));
            runOnMainSync(()->more.performClick());
            drain(a);
            check(first==find(a.body,prefix+22) && find(a.body,prefix+1)!=null,"append with stable views");
            CountDownLatch resume = new CountDownLatch(1);
            a.io.submit(()->{resume.await(5,TimeUnit.SECONDS);return null;});
            try {
                runOnMainSync(()->{
                    a.showShared=false;
                    a.render();
                    a.showShared=true;
                    a.render();
                });
            } finally { resume.countDown(); }
            drain(a);
            check(find(a.body,prefix+22)==null,"superseded private filter");
            // Simulate a slow catalog read on the same single worker as the page.
            NotebookStore catalog = new NotebookStore(getTargetContext());
            var busy = catalog.saveNote(new JSONObject().put("title",prefix+"busy"));
            try {
                CountDownLatch reading = new CountDownLatch(1), release = new CountDownLatch(1);
                Future<?> read = a.io.submit(() -> catalog.withCurrentNote(busy.id,busy.revision, (row, removals) -> {
                    reading.countDown();
                    return release.await(5,TimeUnit.SECONDS);
                }));
                try {
                    check(reading.await(3,TimeUnit.SECONDS),"catalog read started");
                    runOnMainSync(()->{
                        a.showShared=false;
                        a.render();
                        a.onNewIntent(new Intent().putExtra("page","saved"));
                    });
                    check(!read.isDone(),"navigation waited for the blocked catalog");
                } finally { release.countDown(); }
                read.get(3,TimeUnit.SECONDS);
            } finally { catalog.deleteNote(busy.id,busy.revision); }
            drain(a);
            check("saved".equals(a.tab) && find(a.body,prefix+22)==null,"late results after navigation");
            runOnMainSync(a::finish);
        } finally {
            for(String id:saved)memory.explicitAction("explicitManage",new JSONObject().put("action","forget")
                    .put("id",id).put("revision",1),true);
        }
    }
}
