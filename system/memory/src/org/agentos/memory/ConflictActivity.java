package org.agentos.memory;

import android.app.Activity;
import android.app.DatePickerDialog;
import android.app.TimePickerDialog;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.database.ContentObserver;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;
import android.text.InputFilter;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.time.LocalDateTime;
import java.util.List;
import org.json.JSONObject;
import static org.agentos.memory.MemoryUi.*;

/** Only an opaque handle and a read-only destination can come from Home. */
public final class ConflictActivity extends Activity {
    private MemoryUi ui;
    private ConflictCards cards;
    private record Handle(String id,long revision) {}
    private Handle handle;
    private boolean active;
    private final ConflictRequests requests=new ConflictRequests(new Handler(Looper.getMainLooper())::post);
    private LinearLayout content;
    private boolean opened;
    private List<String> displayed;
    private boolean draftFirst;
    private final ContentObserver observer=new ContentObserver(new Handler(Looper.getMainLooper())){
        @Override public void onChange(boolean self){refresh();}
    };

    @Override protected void onCreate(Bundle saved){
        super.onCreate(saved);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        ui=new MemoryUi(this);
        cards=MemoryStore.get(this).conflictCards;
        Uri uri=getIntent().getData();
        if(uri==null || !"taku-memory".equals(uri.getScheme()) || !"conflict".equals(uri.getHost())){
            finish();return;
        }
        List<String> path=uri.getPathSegments();
        if(path.size()!=3 || !List.of("detail","draft").contains(path.get(2))){finish();return;}
        try{
            handle=new Handle(path.get(0),Long.parseLong(path.get(1)));
        }catch(Exception invalid){finish();return;}
        draftFirst=path.get(2).equals("draft");
        LinearLayout root=ui.col();
        root.setBackgroundColor(BG);
        root.setOnApplyWindowInsetsListener((v,insets)->{
            var bars=insets.getInsets(WindowInsets.Type.systemBars()|WindowInsets.Type.ime());
            v.setPadding(bars.left,bars.top,bars.right,bars.bottom);
            return insets;
        });
        LinearLayout bar=ui.row();
        bar.addView(ui.iconButton("back",getString(R.string.back),this::finish));
        bar.addView(ui.bold(getString(R.string.conflict_title),18,INK));
        root.addView(bar);
        ScrollView scroll=new ScrollView(this);
        content=ui.col();
        content.setPadding(ui.dp(20),ui.dp(12),ui.dp(20),ui.dp(24));
        scroll.addView(content);
        root.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        setContentView(root);
        int light=WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS|WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
        getWindow().getInsetsController().setSystemBarsAppearance(light,light);
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(0,this::finish);
    }

    @Override protected void onStart(){
        super.onStart();
        if(handle==null)return;
        getContentResolver().registerContentObserver(ScheduleDecisions.URI,false,observer);
    }

    @Override protected void onResume(){
        super.onResume();
        active=handle!=null;
        if(active)refresh();
    }

    @Override protected void onPause(){
        active=false;
        requests.pause();
        super.onPause();
    }

    @Override protected void onDestroy(){
        requests.close();
        super.onDestroy();
    }

    @Override protected void onStop(){
        getContentResolver().unregisterContentObserver(observer);
        super.onStop();
    }

    private void close(int text){
        content.removeAllViews();
        Toast.makeText(this,text,Toast.LENGTH_SHORT).show();
        finish();
    }

    private interface Completion { void apply(JSONObject result) throws Exception; }

    private void run(String action,JSONObject args,boolean refresh,EditText field,Completion done){
        if(!active || isFinishing())return;
        Handle selected=handle;
        List<String> expected=displayed;
        requests.submit(refresh,()->{
            args.put("action",action).put("decisionId",selected.id()).put("decisionRevision",selected.revision());
            if(expected!=null)args.put("expectedMatches",new org.json.JSONArray(expected));
            return cards.action(args);
        },result->{
            if(!active || isFinishing() || !selected.equals(handle))return;
            try{
                if("unavailable".equals(result.getString("state")))close(R.string.conflict_stale);
                else done.apply(result);
            }catch(Exception failure){failed(failure);}
        },error->{
            if(!active || isFinishing() || !selected.equals(handle))return;
            if(field!=null && error instanceof IllegalArgumentException)field.setError(error.getMessage());
            else failed(error);
        });
    }

    private void failed(Exception failure){
        android.util.Log.w("TakuMemory","Conflict view failed: "+failure.getClass().getSimpleName());
        close(R.string.conflict_error);
    }

    private void refresh(){
        run("detail",new JSONObject(),true,null,result->{
            // Every visible quotation must remain authorized, including secondary overlaps.
            var matches=result.getJSONArray("matches");
            var version=new java.util.ArrayList<String>();
            for(int i=0;i<matches.length();i++){
                var ref=matches.getJSONObject(i);
                version.add(ref.getString("decisionId")+"/"+ref.getLong("decisionRevision"));
            }
            if(opened){
                if(!version.equals(displayed))close(R.string.conflict_stale);
                return;
            }
            displayed=List.copyOf(version);
            opened=true;
            show(result,draftFirst);
        });
    }

    private void add(LinearLayout parent,View view,int gap){
        var layout=new LinearLayout.LayoutParams(-1,-2);
        layout.topMargin=ui.dp(gap);
        parent.addView(view,layout);
    }

    private LinearLayout panel(){
        LinearLayout box=ui.col();
        int pad=ui.dp(16);
        box.setPadding(pad,pad,pad,pad);
        box.setBackground(ui.shape(Color.WHITE,18,LINE));
        add(content,box,16);
        return box;
    }

    private String appName(String pkg) throws Exception {
        var manager=getPackageManager();
        return manager.getApplicationLabel(manager.getApplicationInfo(pkg,0)).toString();
    }

    private void show(JSONObject result,boolean draft) throws Exception {
        content.removeAllViews();
        var matches=result.getJSONArray("matches");
        var invite=ScheduleMemory.Slot.parse(result.getJSONObject("invitation"));
        long minutes=result.getLong("overlapMinutes");
        add(content,ui.bold(ConflictPresentation.overlap(this,minutes),26,INK),0);
        if(draft)draft(result.getString("draft"));
        else add(content,ui.text(getString(R.string.conflict_why),14,MUTED),8);
        LinearLayout box=panel();
        add(box,ui.bold(getString(R.string.conflict_source,appName(result.getString("source"))),13,ORANGE),0);
        add(box,ui.bold(ConflictPresentation.range(this,invite,invite.zone()),18,INK),6);
        add(box,ui.text(invite.zone().getId(),12,MUTED),8);
        for(int i=0;i<matches.length();i++){
            var ref=matches.getJSONObject(i);
            var memory=ref.getJSONObject("memory");
            var plan=ScheduleMemory.Slot.parse(memory.getJSONObject("schedule"));
            View divider=new View(this);
            divider.setBackgroundColor(LINE);
            divider.setMinimumHeight(ui.dp(1));
            add(box,divider,14);
            add(box,ui.bold(getString(R.string.conflict_citation,memory.getInt("revision")),13,GREEN),14);
            add(box,ui.bold(ConflictPresentation.range(this,plan,invite.zone()),18,INK),6);
            add(box,ui.text(memory.getString("body"),16,INK),6);
            var target=new Handle(ref.getString("decisionId"),ref.getLong("decisionRevision"));
            add(box,ui.action(getString(R.string.conflict_edit),false,()->{
                run("detail",new JSONObject(),false,null,fresh->{
                    handle=target;
                    edit(memory);
                });
            }),14);
        }
        if(!draft)add(content,ui.action(getString(R.string.conflict_draft),true,()->{
            run("detail",new JSONObject(),false,null,fresh->show(fresh,true));
        }),16);
        add(content,ui.action(getString(R.string.conflict_ignore),false,()->{
            run("ignore",new JSONObject(),false,null,resultIgnored->close(R.string.conflict_ignored));
        }),10);
    }

    private EditText editor(LinearLayout box,String initial,int label){
        EditText field=new EditText(this);
        field.setSaveEnabled(false);
        field.setContentDescription(getString(label));
        field.setText(initial);
        field.setTextSize(16);
        field.setTextColor(INK);
        field.setGravity(Gravity.TOP);
        field.setMinLines(2);
        field.setPadding(ui.dp(12),ui.dp(12),ui.dp(12),ui.dp(12));
        field.setBackground(ui.shape(BG,12,LINE));
        add(box,field,10);
        return field;
    }

    private void draft(String reply) {
        var box=panel();
        add(box,ui.bold(getString(R.string.conflict_draft),16,INK),0);
        var field=editor(box,reply,R.string.conflict_draft);
        add(box,ui.text(getString(R.string.conflict_copy_help),13,MUTED),8);
        add(box,ui.action(getString(R.string.conflict_copy),true,()->{
            String text=field.getText().toString().trim();
            if(text.isEmpty()){field.requestFocus();return;}
            run("draft",new JSONObject(),false,null,checked->{
                if(!text.equals(field.getText().toString().trim()))return;
                ClipData data=ClipData.newPlainText(getString(R.string.conflict_draft),text);
                PersistableBundle extras=new PersistableBundle();
                extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE,true);
                data.getDescription().setExtras(extras);
                getSystemService(ClipboardManager.class).setPrimaryClip(data);
                close(R.string.conflict_copied);
            });
        }),12);
    }

    private void time(LinearLayout box,int label,LocalDateTime[] times,int index){
        TextView button=ui.action(timeLabel(label,times[index]),false,null);
        button.setOnClickListener(v->{
            LocalDateTime t=times[index];
            new DatePickerDialog(this,(picker,y,m,d)->
                new TimePickerDialog(this,(clock,h,min)->{
                    times[index]=LocalDateTime.of(y,m+1,d,h,min);
                    button.setText(timeLabel(label,times[index]));
                },t.getHour(),t.getMinute(),true).show(),
                t.getYear(),t.getMonthValue()-1,t.getDayOfMonth()).show();
        });
        add(box,button,10);
    }

    private String timeLabel(int label,LocalDateTime value){
        return getString(label)+"   "+value.toString().replace('T',' ');
    }

    private void edit(JSONObject memory){
        try{
            var slot=memory.getJSONObject("schedule");
            LocalDateTime[] times={LocalDateTime.parse(slot.getString("start")),LocalDateTime.parse(slot.getString("end"))};
            String zone=slot.getString("zone");
            content.removeAllViews();
            add(content,ui.bold(getString(R.string.conflict_edit),24,INK),0);
            add(content,ui.text(getString(R.string.conflict_edit_help),14,MUTED),8);
            var box=panel();
            add(box,ui.bold(getString(R.string.conflict_citation,memory.getInt("revision")),14,GREEN),0);
            EditText field=editor(box,memory.getString("body"),R.string.conflict_edit);
            field.setFilters(new InputFilter[]{new InputFilter.LengthFilter(ExplicitMemory.MAX_TEXT)});
            add(box,ui.text(zone,13,MUTED),14);
            time(box,R.string.conflict_start,times,0);
            time(box,R.string.conflict_end,times,1);
            add(content,ui.action(getString(R.string.save),true,()->{
                try{
                    var schedule=new JSONObject().put("start",times[0].toString()).put("end",times[1].toString()).put("zone",zone);
                    try{ScheduleMemory.Slot.parse(schedule);}
                    catch(IllegalArgumentException invalid){Toast.makeText(this,R.string.conflict_time_error,Toast.LENGTH_SHORT).show();return;}
                    JSONObject edit=new JSONObject().put("text",field.getText().toString()).put("schedule",schedule);
                    run("correct",edit,false,field,result->{
                        if("unchanged".equals(result.getString("state"))){opened=false;refresh();}
                        else close(R.string.conflict_saved);
                    });
                }catch(IllegalArgumentException invalid){field.setError(invalid.getMessage());}
                catch(Exception failure){failed(failure);}
            }),16);
            add(content,ui.action(getString(R.string.cancel),false,()->{opened=false;refresh();}),10);
        }catch(Exception failure){failed(failure);}
    }
}
