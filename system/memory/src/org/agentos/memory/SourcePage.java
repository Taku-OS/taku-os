package org.agentos.memory;

import android.app.AlertDialog;
import android.widget.ArrayAdapter;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.Switch;
import java.util.ArrayList;
import org.json.JSONArray;
import org.json.JSONObject;
import static org.agentos.memory.MemoryUi.*;

/** Source grants are independent of the notification invitation preset. */
final class SourcePage {
    private final MemoryActivity a;
    private final MemoryUi ui;
    private long revision;
    private AlertDialog active;
    SourcePage(MemoryActivity activity){a=activity;ui=a.ui;}
    private String s(int id){return a.s(id);}
    private String title(JSONObject row){
        return row.optString("title").isBlank()?s(R.string.source_unnamed):row.optString("title");
    }

    private String calendarLabel(JSONObject row){
        String name=row.optString("calendarName");
        return (name.isBlank()?"":name+" · ")+"#"+row.optLong("calendarId")+"/"+row.optLong("eventId")+" · "
                +a.time(row.optLong("begin"))+" – "+a.time(row.optLong("end"));
    }

    void show(){a.loadPage(a.store.sources::snapshot,this::render);}
    void close(){
        if(active!=null)active.dismiss();
        active=null;
    }

    private void render(JSONObject data)throws Exception{
        revision=data.getLong("revision");
        var calendar=a.card(a.body);
        calendar.addView(ui.bold(s(R.string.source_calendar),18,INK));
        a.add(calendar,ui.text(s(R.string.source_help),13,MUTED),6,6);
        if(data.optString("calendarState").equals("permission"))
            a.add(calendar,ui.text(s(R.string.source_permission),13,ORANGE),0,8);
        var items=data.getJSONArray("items");
        for(int i=0;i<items.length();i++){
            var item=items.getJSONObject(i);
            if(!item.optString("kind").equals("calendar"))continue;
            a.rule(calendar);
            String status=state(item);
            if(item.optBoolean("hasAlarm"))status=s(R.string.source_system);
            else if("task_notification".equals(item.optString("owner")))status=s(R.string.source_delegated);
            else if(!item.optBoolean("notify") && !item.optString("state").equals("unavailable"))status=s(R.string.source_review);
            a.settingRow(calendar,title(item),calendarLabel(item)+"  ·  "+status,()->open(item));
        }
        a.add(calendar,ui.action(s(R.string.source_choose),true,()->pick(0)),6,0);
        a.section(s(R.string.source_manage));
        var settings=a.card(a.body);
        toggle(settings,data,"task",R.string.source_task,R.string.source_task_help);
        a.rule(settings);
        toggle(settings,data,"arrival",R.string.source_arrival,R.string.source_arrival_help);
        a.rule(settings);
        toggle(settings,data,"plugin",R.string.source_plugin,
                data.optBoolean("pluginAvailable")?R.string.source_plugin_help:R.string.source_not_installed);
        a.add(a.body,ui.text(s(R.string.source_activity_help),12,MUTED),0,10);
        a.section(s(R.string.source_recent));
        boolean empty=true;
        if(data.optString("taskState").equals("unavailable"))
            a.add(a.body,ui.text(s(R.string.source_unavailable),13,ORANGE),0,8);
        var recent=new ArrayList<JSONObject>();
        for(int i=0;i<items.length();i++)if(!items.getJSONObject(i).getString("kind").equals("calendar"))
            recent.add(items.getJSONObject(i));
        recent.sort((left,right)->Long.compare(right.optLong("at"),left.optLong("at")));
        for(var item:recent){
            String kind=item.getString("kind");
            empty=false;
            var card=a.card(a.body);
            int source=switch(kind){
                case "task" -> R.string.source_task;
                case "arrival" -> R.string.source_arrival;
                default -> R.string.source_plugin;
            };
            card.addView(ui.text(s(source)+"  ·  "+a.time(item.getLong("at")),12,MUTED));
            a.add(card,ui.bold(state(item),16,INK),5,0);
            if(kind.equals("arrival"))a.add(card,ui.text(item.optString("placeId"),14,INK),4,0);
            if(kind.equals("task")){
                a.add(card,ui.text("#"+item.getString("taskId"),12,MUTED),4,0);
                a.add(card,ui.action(s(R.string.source_details),false,()->{
                    a.async(()->a.store.sources.taskResult(item),result->{
                        if(a.sourcePage==this && item.optString("taskId").equals(result.optString("taskId")))a.showResult(result);
                    });
                }),8,0);
            }
        }
        if(empty)a.add(a.body,ui.text(s(R.string.source_recent_empty),14,MUTED),0,12);
    }

    private String state(JSONObject item){
        return s(switch(item.optString("state")){
            case "scheduled" -> R.string.source_scheduled;
            case "approaching" -> R.string.source_approaching;
            case "posted" -> R.string.source_posted;
            case "blocked" -> R.string.source_blocked;
            case "claimed" -> R.string.source_claimed;
            case "completed" -> R.string.task_completed;
            case "failed" -> R.string.task_failed;
            case "cancelled" -> R.string.source_cancelled;
            case "arrived" -> R.string.source_arrived;
            case "accepted" -> R.string.source_accepted;
            case "presented" -> R.string.source_presented;
            default -> R.string.source_unavailable;
        });
    }

    private void toggle(LinearLayout box,JSONObject data,String key,int label,int summary){
        var row=ui.row();
        row.setPadding(0,ui.dp(10),0,ui.dp(10));
        var words=ui.col();
        words.addView(ui.bold(s(label),16,INK));
        a.add(words,ui.text(s(summary),13,MUTED),4,0);
        row.addView(words,new LinearLayout.LayoutParams(0,-2,1));
        Switch choice=new Switch(a);
        choice.setContentDescription(s(label));
        choice.setChecked(data.optBoolean(key));
        choice.setOnClickListener(v->{
            boolean enabled=choice.isChecked();
            choice.setChecked(!enabled);
            apply(()->new JSONObject().put("action","toggle").put("source",key).put("enabled",enabled));
        });
        row.addView(choice);
        box.addView(row);
    }

    private void apply(MemoryActivity.Throwing changes){
        a.async(()->a.store.sources.update(changes.run().put("revision",revision)),ignored->{
            if(a.screen.equals("sources"))a.render();
        });
    }

    private void pick(int offset){
        a.async(()->a.store.sources.calendar(new JSONObject().put("offset",offset)),page->{
            if(a.sourcePage!=this)return;
            if(!page.optString("state").equals("ready")){
                a.message(s(page.optString("state").equals("permission")?R.string.source_permission:R.string.source_unavailable));
                return;
            }
            var rows=page.optJSONArray("items");
            if(rows.length()==0){a.message(s(R.string.source_empty));return;}
            var names=new String[rows.length()];
            for(int i=0;i<names.length;i++){
                var event=rows.optJSONObject(i);
                names[i]=title(event)+"  "+calendarLabel(event)+(event.has("version")?"  ✓":"");
            }
            var dialog=new AlertDialog.Builder(a).setTitle(R.string.source_picker)
                    .setItems(names,(d,i)->configure(rows.optJSONObject(i))).setNegativeButton(R.string.cancel,null);
            if(page.optBoolean("more"))dialog.setNeutralButton(R.string.source_more,(d,i)->pick(offset+rows.length()));
            active=dialog.show();
        });
    }

    // A visible row is not permission to show a cached excerpt. Re-resolve the
    // exact selection and close its dialog when the observed store changes.
    private void open(JSONObject row){
        a.async(a.store.sources::snapshot,data->{
            if(a.sourcePage!=this)return;
            var items=data.optJSONArray("items");
            for(int i=0;i<items.length();i++){
                var item=items.optJSONObject(i);
                if(row.optString("occurrenceId").equals(item.optString("occurrenceId"))
                        && row.optLong("version")==item.optLong("version")){
                    manage(item);
                    return;
                }
            }
            a.render();
        });
    }

    private void manage(JSONObject event){
        StringBuilder text=new StringBuilder(a.time(event.optLong("begin"))+" – "+a.time(event.optLong("end")));
        for(String key:new String[]{"plan","note"}){
            var ref=event.optJSONObject(key);
            if(ref!=null)text.append("\n\n").append(s(key.equals("plan")?R.string.source_plan:R.string.source_note))
                    .append("\n").append(ref.optString("text"));
        }
        var dialog=new AlertDialog.Builder(a).setTitle(title(event)).setMessage(text)
                .setNegativeButton(R.string.cancel,null).setNeutralButton(R.string.source_remove,(d,i)->
                        apply(()->new JSONObject().put("action","remove").put("occurrenceId",event.getString("occurrenceId"))));
        if(!event.optString("state").equals("unavailable"))
            dialog.setPositiveButton(R.string.source_change,(d,i)->configure(event));
        active=dialog.show();
    }

    private Spinner options(LinearLayout box,int title,int empty,JSONArray items,JSONObject current){
        a.add(box,ui.bold(s(title),14,INK),14,4);
        var labels=new ArrayList<String>();
        labels.add(s(items.length()==0?empty:R.string.source_none));
        int selected=0;
        for(int i=0;i<items.length();i++){
            var item=items.optJSONObject(i);
            labels.add(item.optString("text"));
            if(current!=null && current.optString("id").equals(item.optString("id"))
                    && current.optInt("revision")==item.optInt("revision"))selected=i+1;
        }
        var field=new Spinner(a);
        field.setContentDescription(s(title));
        field.setAdapter(new ArrayAdapter<>(a,android.R.layout.simple_spinner_dropdown_item,labels));
        field.setEnabled(items.length()>0);
        field.setSelection(selected);
        box.addView(field);
        return field;
    }

    private void configure(JSONObject event){
        a.async(()->a.store.sources.references(event),refs->{
            if(a.sourcePage!=this)return;
            var box=ui.col();
            box.setPadding(ui.dp(22),ui.dp(8),ui.dp(22),ui.dp(14));
            box.addView(ui.text(calendarLabel(event),14,MUTED));
            if(event.optString("subscription").equals("possible"))a.add(box,ui.text(s(R.string.source_overlap),14,ORANGE),8,0);
            if(event.optString("subscription").equals("delivered"))a.add(box,ui.text(s(R.string.source_delegated),14,GREEN),8,0);
            CheckBox notify=new CheckBox(a);
            notify.setText(s(R.string.source_notify));
            notify.setChecked(event.optBoolean("notify"));
            if(event.optBoolean("hasAlarm"))a.add(box,ui.text(s(R.string.source_system),14,GREEN),12,0);
            box.addView(notify);
            JSONArray plans=refs.optJSONArray("plans"),notes=refs.optJSONArray("notes");
            var plan=options(box,R.string.source_plan,R.string.source_none_plan,plans,event.optJSONObject("plan"));
            var note=options(box,R.string.source_note,R.string.source_none_note,notes,event.optJSONObject("note"));
            var scroll=new ScrollView(a);scroll.addView(box);
            active=new AlertDialog.Builder(a).setTitle(title(event)).setView(scroll).setNegativeButton(R.string.cancel,null)
                    .setPositiveButton(R.string.source_save,(d,i)->{
                        try{
                            a.saveCalendar(SourceDecisions.selection(event,revision,notify.isChecked(),
                                    plans.optJSONObject(plan.getSelectedItemPosition()-1),
                                    notes.optJSONObject(note.getSelectedItemPosition()-1)));
                        }catch(org.json.JSONException e){a.message(s(R.string.read_error));}
                    }).show();
        });
    }
}
