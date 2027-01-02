package org.agentos.memory;

import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Color;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.*;
import org.agentos.notebook.NotebookLibraryActivity;
import org.agentos.notebook.NotebookStore;
import org.json.JSONArray;
import org.json.JSONObject;
import static org.agentos.memory.MemoryUi.*;

/** Saved references and private notes remain in their original catalog. */
final class LibraryPage {
    private final MemoryActivity a;
    private final MemoryUi ui;
    private final NotebookStore notebook;
    private int generation;

    LibraryPage(MemoryActivity activity){
        a=activity;
        ui=a.ui;
        notebook=new NotebookStore(a);
    }

    void settings(){
        a.startActivity(NotebookLibraryActivity.settingsIntent(a));
    }

    void open(String id){
        a.hideKeyboard();
        a.startActivity(NotebookLibraryActivity.detailIntent(a,id));
    }

    void show(LinearLayout parent,boolean savedTab,int captured){
        int request=++generation;
        if(savedTab){
            LinearLayout actions=ui.row();
            actions.addView(ui.action(a.s(R.string.new_note),true,()->edit(null)),new LinearLayout.LayoutParams(0,-2,1));
            actions.addView(new View(a),new LinearLayout.LayoutParams(ui.dp(10),1));
            actions.addView(ui.action(a.s(R.string.open_lists),false,()->
                    a.startActivity(new Intent(a,NotebookLibraryActivity.class))),new LinearLayout.LayoutParams(0,-2,1));
            a.add(parent,actions,0,14);
        }
        LinearLayout results=ui.col();
        parent.addView(results);
        String query=a.query.strip();
        // The first render can run before onStart attaches this view to its window.
        // View.postDelayed holds that read until attachment. Generation drops superseded queries.
        results.postDelayed(()->{
            if(request!=generation || !results.isAttachedToWindow())return;
            LinearLayout memories=ui.col();
            if(!savedTab){
                results.addView(memories);
                loadMemories(memories,request,query,0);
            }
            LinearLayout saved=ui.col();
            results.addView(saved);
            loadSaved(saved,memories,request,query,savedTab,captured,0);
            if(captured>0)a.add(results,a.label(a.s(R.string.tab_memory)),4,10);
        },query.isEmpty()?0:140);
    }

    private boolean active(LinearLayout section,int request){
        return request==generation && !a.isDestroyed() && section.isAttachedToWindow();
    }

    private void loadMemories(LinearLayout section,int request,String query,int offset){
        int limit=5;
        a.io.execute(()->{
            try{
                JSONArray data;
                synchronized(a.store){
                    a.store.prune();
                    data=a.store.explicit.list(true,query,Recall.Scope.AUTO,limit+1,offset);
                }
                a.main.post(()->{
                    if(!active(section,request))return;
                    if(data.length()>0 && offset==0)a.add(section,a.label(a.s(R.string.explicit_title)),4,10);
                    for(int i=0;i<Math.min(limit,data.length());i++)a.memoryPanel(section,data.optJSONObject(i));
                    if(data.length()>limit)more(section,R.string.more_explicit,
                            ()->loadMemories(section,request,query,offset+limit));
                });
            }catch(Exception error){
                a.main.post(()->{
                    if(active(section,request))a.add(section,ui.text(a.s(R.string.read_error),14,MUTED),8,14);
                });
            }
        });
    }

    private void more(LinearLayout section,int label,Runnable next){
        TextView button=ui.action(a.s(label),false,null);
        button.setOnClickListener(v->{section.removeView(button);next.run();});
        a.add(section,button,0,14);
    }

    private void loadSaved(LinearLayout section,LinearLayout memories,int request,String query,boolean savedTab,int captured,int offset){
        int limit=savedTab?20:5;
        a.io.execute(()->{
            try{
                JSONObject migration = notebook.transferStatus(false);
                if (!"complete".equals(migration.getString("state"))) {
                    boolean failed = "failed".equals(migration.getString("state"));
                    a.main.post(() -> {
                        if (!active(section, request)) return;
                        int label = failed ? R.string.transfer_failed : R.string.transfer_pending;
                        if (failed && "LIBRARY_HARDWARE_KEY_REQUIRED".equals(migration.optString("error"))) {
                            label = R.string.transfer_key_required;
                        }
                        a.add(section, ui.text(a.s(label), 14, MUTED), 8, 14);
                        if (failed) a.add(section, ui.action(a.s(R.string.transfer_retry), false,
                                () -> a.async(() -> notebook.transferStatus(true), ignored -> a.refreshContent())), 0, 14);
                    });
                    return;
                }
                JSONArray saved=new PersonalLibrary(a.store).saved(query,limit+1,offset);
                a.main.post(()->{
                    if(!active(section,request))return;
                    if(saved.length()>0 && offset==0)
                        a.add(section,a.label(a.s(query.isEmpty()?R.string.recent_saved:R.string.tab_saved)),4,10);
                    for(int i=0;i<Math.min(saved.length(),limit);i++)row(section,saved.optJSONObject(i));
                    if(saved.length()>limit)more(section,R.string.saved_more,
                            ()->loadSaved(section,memories,request,query,savedTab,captured,offset+limit));
                    // Memory and collection reads run in order on the activity's single worker.
                    if(offset==0 && saved.length()==0 && captured==0 &&
                            memories.getChildCount()==0)
                        a.empty(section,"saved",a.s(query.isEmpty()?R.string.saved_empty:R.string.no_results),
                                a.s(query.isEmpty()?R.string.saved_help:R.string.search_help),null,null);
                });
            }catch(Exception error){
                a.main.post(()->{
                    if(active(section,request))a.add(section,ui.text(a.s(R.string.saved_unavailable),14,MUTED),8,14);
                });
            }
        });
    }

    private void row(LinearLayout results,JSONObject item){
        boolean note="knowledge".equals(item.optString("kind"));
        String id=item.optString("id");
        LinearLayout panel=a.card(results);
        panel.setBackground(ui.touch(Color.WHITE,20,LINE));
        panel.setFocusable(true);
        panel.setOnClickListener(v->open(id));
        LinearLayout line=ui.row();
        line.addView(ui.icon(note?"document":"saved",note?GREEN:ORANGE,18));
        String type=note?a.s(R.string.text_note):item.optString("source");
        TextView meta=ui.text(type+"  ·  "+a.time(item.optLong("savedAt")),12,MUTED);
        meta.setPadding(ui.dp(8),0,0,0);
        line.addView(meta,new LinearLayout.LayoutParams(0,-2,1));
        if(note)line.addView(ui.iconButton("edit",a.s(R.string.edit_note),()->edit(item)));
        else line.addView(ui.icon("chevron",MUTED,18));
        panel.addView(line);
        a.add(panel,ui.bold(item.optString("title"),17,INK),note?0:10,0);
        String preview=preview(item);
        if(!preview.isBlank()){
            TextView text=ui.text(preview,14,MUTED);
            text.setMaxLines(3);
            text.setEllipsize(TextUtils.TruncateAt.END);
            a.add(panel,text,8,0);
        }
        TextView remember=ui.pill(a.s(R.string.note_remember),false);
        remember.setOnClickListener(v->remember(item.optString("title"),preview(item),"noteId",id,"noteRevision",item.optInt("revision")));
        a.add(panel,remember,12,0);
    }

    private static String preview(JSONObject item){
        String summary=item.optString("summary");
        return summary.isBlank()?item.optString("description"):summary;
    }

    /** An automatic record, from its own page. */
    void remember(JSONObject record){
        String lines=record.optString("lines");
        remember(record.optString("title"),lines.isEmpty()?record.optString("text"):a.store.fullText(lines),
                "captureId",record.optString("id"),"captureRevision",record.optInt("revision"));
    }

    private void remember(String title,String text,String sourceKey,String source,String revisionKey,int revision){
        String original=text.isBlank()?title:text;
        LinearLayout content=ui.col();
        content.setPadding(ui.dp(20),0,ui.dp(20),ui.dp(8));
        a.add(content,ui.bold(a.s(R.string.excerpt_from,title),15,INK),6,8);
        a.add(content,ui.text(a.s(R.string.excerpt_help),14,MUTED),0,8);
        EditText excerpt=field(content,R.string.note_body,8000,original,InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        excerpt.setMaxLines(7);
        CheckBox grant=new CheckBox(a);
        grant.setText(R.string.explicit_allow);
        grant.setChecked(true);
        a.add(content,grant,6,2);
        a.add(content,ui.text(a.s(R.string.excerpt_access),13,MUTED),4,0);
        String operation=java.util.UUID.randomUUID().toString();
        ScrollView scroll=new ScrollView(a);
        scroll.addView(content);
        AlertDialog dialog=new AlertDialog.Builder(a).setTitle(R.string.note_remember)
                .setView(scroll).setNegativeButton(R.string.cancel,null).setPositiveButton(R.string.save,null).create();
        dialog.setOnShowListener(event->dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(button->{
            String quote=PersonalLibrary.normalized(excerpt.getText().toString());
            if(quote.isEmpty() || (!PersonalLibrary.normalized(original).contains(quote) && !PersonalLibrary.normalized(title).contains(quote))){
                excerpt.setError(a.s(R.string.excerpt_invalid));return;
            }
            if(quote.length()>ExplicitMemory.MAX_TEXT){excerpt.setError(a.s(R.string.excerpt_length));return;}
            boolean allow=grant.isChecked();
            button.setEnabled(false);
            a.io.execute(()->{
                try{
                    JSONObject request=new JSONObject().put(sourceKey,source)
                            .put(revisionKey,revision).put("operationId",operation)
                            .put("text",quote).put("allowUse",allow);
                    new PersonalLibrary(a.store).excerpt(request,true);
                    a.main.post(()->{
                        if(a.isDestroyed())return;
                        dialog.dismiss();
                        a.message(a.s(allow?R.string.explicit_saved_shared:R.string.explicit_saved_private));
                    });
                }catch(Exception error){
                    a.main.post(()->{
                        if(!dialog.isShowing())return;
                        button.setEnabled(true);
                        excerpt.setError("NOTE_CHANGED".equals(error.getMessage())?a.s(R.string.note_changed):error.getMessage());
                    });
                }
            });
        }));
        dialog.show();
    }

    private EditText field(LinearLayout content,int label,int length,String value,int type){
        EditText field=new EditText(a);
        field.setHint(a.s(label));
        field.setContentDescription(a.s(label));
        field.setTextSize(16);
        field.setGravity(Gravity.TOP);
        field.setInputType(InputType.TYPE_CLASS_TEXT|type);
        field.setFilters(new InputFilter[]{new InputFilter.LengthFilter(length)});
        field.setText(value);
        a.add(content,field,6,2);
        return field;
    }

    private void edit(JSONObject item){
        boolean create=item==null;
        LinearLayout content=ui.col();
        content.setPadding(ui.dp(20),0,ui.dp(20),ui.dp(8));
        EditText title=field(content,R.string.note_title,300,create?"":item.optString("title"),0);
        EditText summary=field(content,R.string.note_body,4000,create?"":item.optString("summary"),InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        summary.setMinLines(4);
        EditText url=field(content,R.string.note_url,2048,create?"":item.optString("sourceUrl"),InputType.TYPE_TEXT_VARIATION_URI);
        a.add(content,ui.text(a.s(R.string.note_access),13,MUTED),8,2);
        ScrollView scroll=new ScrollView(a);
        scroll.addView(content);
        AlertDialog dialog=new AlertDialog.Builder(a).setTitle(create?R.string.new_note:R.string.edit_note)
                .setView(scroll).setNegativeButton(R.string.cancel,null).setPositiveButton(R.string.save,null).create();
        dialog.setOnShowListener(event->dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(button->{
            String name=title.getText().toString().strip(),body=summary.getText().toString(),link=url.getText().toString().strip();
            if(name.isEmpty()){title.setError(a.s(R.string.note_title));return;}
            button.setEnabled(false);
            a.io.execute(()->{
                try{
                    JSONObject note=new JSONObject().put("title",name).put("summary",body).put("sourceUrl",link);
                    if(create)notebook.saveNote(note);
                    else notebook.updateNote(item.getString("id"),item.getInt("revision"),note);
                    a.main.post(()->{
                        if(a.isDestroyed())return;
                        dialog.dismiss();
                        if(create){a.query="";a.render();}
                        a.message(a.s(R.string.note_saved));
                    });
                }catch(Exception error){
                    a.main.post(()->{
                        if(a.isDestroyed())return;
                        button.setEnabled(true);
                        if("NOTE_CHANGED".equals(error.getMessage()))title.setError(a.s(R.string.note_changed));
                        else if(error instanceof IllegalArgumentException)url.setError(a.s(R.string.note_invalid_url));
                        else a.message(a.s(R.string.saved_unavailable));
                    });
                }
            });
        }));
        dialog.show();
    }
}
