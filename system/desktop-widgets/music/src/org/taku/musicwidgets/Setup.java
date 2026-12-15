package org.taku.musicwidgets;
import android.app.*;import android.appwidget.*;import android.content.*;import android.content.res.ColorStateList;import android.graphics.*;import android.graphics.drawable.GradientDrawable;import android.media.MediaMetadata;import android.media.session.MediaController;import android.net.Uri;import android.os.*;import android.provider.Settings;import android.view.*;import android.widget.*;import org.json.*;

public final class Setup extends Activity {
 int id;String style,source;LinearLayout box;boolean initial;int ink=0xff1b1b1b;
 int dp(int v){return Math.round(v*getResources().getDisplayMetrics().density);}
 GradientDrawable bg(int color,int radius){GradientDrawable g=new GradientDrawable();g.setColor(color);g.setCornerRadius(dp(radius));return g;}
 TextView text(String s,int size,boolean display){TextView v=new TextView(this);v.setText(s);v.setTextSize(size);v.setTextColor(ink);v.setTypeface(getResources().getFont(display?R.font.space_grotesk_regular:R.font.hanken_grotesk_regular));return v;}
 public void onCreate(Bundle b){super.onCreate(b);setResult(RESULT_CANCELED);id=getIntent().getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID,-1);if(!Widget.owns(this,id)){finish();return;}style=Widget.kind(this,id);source=Widget.source(this,id);initial=source.isEmpty();if("open".equals(getIntent().getStringExtra("op"))){launch(Sessions.valid(getIntent().getStringExtra("src"))?getIntent().getStringExtra("src"):Sessions.Y);finish();return;}if(initial||"entry".equals(style))sources();else menu();}
 void panel(String title){box=new LinearLayout(this);box.setOrientation(1);box.setPadding(dp(16),dp(10),dp(16),dp(14));box.setBackground(bg(0xf8f1f1f3,24));LinearLayout head=new LinearLayout(this);head.setGravity(Gravity.CENTER_VERTICAL);box.addView(head);head.addView(text(title,18,true),new LinearLayout.LayoutParams(0,-2,1));TextView x=text("×",21,false);x.setGravity(17);x.setContentDescription("Cancel");x.setOnClickListener(v->finish());head.addView(x,dp(44),dp(44));setContentView(box);Window win=getWindow();win.setBackgroundDrawableResource(android.R.color.transparent);win.setLayout(Math.min(dp(370),getResources().getDisplayMetrics().widthPixels-dp(24)),WindowManager.LayoutParams.WRAP_CONTENT);win.setGravity(Gravity.BOTTOM);WindowManager.LayoutParams lp=win.getAttributes();lp.y=dp(12);win.setAttributes(lp);}
 TextView action(String label,boolean primary,Runnable fn){TextView t=text(label,14,false);t.setGravity(17);t.setBackground(bg(primary?ink:0xffffffff,16));if(primary)t.setTextColor(-1);t.setOnClickListener(v->fn.run());LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,dp(44));lp.topMargin=dp(5);box.addView(t,lp);return t;}
 void note(String s){TextView t=text(s,14,false);t.setPadding(dp(5),dp(6),dp(5),dp(6));box.addView(t);}
 void sources() { sources(style); }

 void sources(String requestedStyle) {
     boolean entry = "entry".equals(requestedStyle);
     boolean video = "video".equals(requestedStyle);
     boolean multi = entry;
     panel(entry ? "Connect your music" : initial ? "Add " + Bindings.name(requestedStyle) : "Change music source");
     String[] packages = {Sessions.S, Sessions.Y};
     boolean[] allowed = new boolean[2];
     boolean[] selected = new boolean[2];
     for (int i = 0; i < packages.length; i++) {
         allowed[i] = Bindings.available(this, id, requestedStyle, packages[i]);
         selected[i] = allowed[i] && (packages[i].equals(source) || (multi && "both".equals(source)));
     }
     if (!entry && !selected[0] && !selected[1]) {
         int preferred = "vinyl".equals(requestedStyle) ? 0 : 1;
         if (allowed[preferred]) selected[preferred] = true;
         else if (allowed[1-preferred]) selected[1-preferred] = true;
     }
     CompoundButton[] buttons = new CompoundButton[2];
     for (int i = 0; i < packages.length; i++) {
         if (video && i == 0) continue;
         int index = i;
         CompoundButton button = multi ? new CheckBox(this) : new RadioButton(this);
         buttons[i] = button;
         String label = Sessions.name(packages[i]);
         if (!allowed[i]) label += " · In use by " + Bindings.name(Bindings.owner(this, id, packages[i]));
         button.setText(label);
         button.setTypeface(getResources().getFont(R.font.hanken_grotesk_regular));
         button.setTextSize(16);
         button.setTextColor(allowed[i] ? ink : 0xff686868);
         button.setMinHeight(dp(48));
         button.setButtonTintList(ColorStateList.valueOf(allowed[i] ? ink : 0xff999999));
         button.setChecked(selected[i]); button.setEnabled(allowed[i]);
         box.addView(button);
         button.setOnClickListener(v -> {
             if (!multi) {
                 if (buttons[1-index] != null) buttons[1-index].setChecked(false);
                 selected[1-index] = false;
             }
             selected[index] = button.isChecked();
         });
     }
     if (!Sessions.access(this)) action("Allow playback access",false,()->startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)));
     TextView confirm = action(entry ? "Connect" : initial ? "Sync and add" : "Save source", true, () -> {
         if (!selected[0] && !selected[1]) {toast("Choose a music source."); return;}
         if (entry && selected[0] && selected[1]) { paired(); return; }
         String chosen = packages[selected[0] ? 0 : 1];
         String target = entry ? (selected[0] ? "vinyl" : "video") : requestedStyle;
         apply(target, chosen);
     });
     if (!allowed[0] && !allowed[1]) {
         confirm.setEnabled(false); confirm.setAlpha(.45f);
         note("Change the source on the other widget first.");
     }
 }

 boolean checkBinding(String target, String pkg) {
     if (Bindings.available(this, id, target, pkg)) return true;
     sources(target);
     toast(Sessions.name(pkg) + " is in use by " + Bindings.name(Bindings.owner(this,id,pkg)) + ".");
     return false;
 }
 void paired(){try{JSONArray list=host("widgets/list",new JSONObject()).getJSONArray("widgets");for(int i=0;i<list.length();i++){JSONObject r=list.getJSONObject(i);if("org.taku.widgets/org.taku.widgets.MusicShelfWidget".equals(r.optString("provider"))){panel("Both sources selected");int page=r.getInt("page")+1;note("Your existing record shelf is on home page "+page+". Its collection is unchanged.");action("Done",true,()->finishSave("entry","both"));return;}}}catch(Exception ignored){}panel("Both sources selected");note("Your record shelf is available in the Taku Widgets picker.");action("Done",true,()->finishSave("entry","both"));}
 void menu(){panel("Widget options");LinearLayout strip=new LinearLayout(this);box.addView(strip);String[] opt={"Reset to Now playing","Glass Vinyl","Video Window"};for(int i=0;i<3;i++){final int n=i;Glyph g=new Glyph(i);g.setContentDescription(opt[i]);g.setTooltipText(opt[i]);if((i==1&&style.equals("vinyl"))||(i==2&&style.equals("video")))g.setBackground(bg(0x14000000,12));g.setOnClickListener(v->apply(n==0?"entry":n==1?"vinyl":"video",n==0?"":source));strip.addView(g,new LinearLayout.LayoutParams(0,dp(44),1));}
 action("Change music source",false,this::sources);for(String p:("video".equals(style)?new String[]{Sessions.Y}:new String[]{Sessions.S,Sessions.Y})){MediaController m=Sessions.pick(this,source);boolean other=m!=null&&!p.equals(m.getPackageName());String song=Widget.field(m==null?null:m.getMetadata(),MediaMetadata.METADATA_KEY_TITLE);action((other&&!song.isEmpty()?"Find in ":"Open in ")+Sessions.name(p),false,()->launch(p));}}
 final class Glyph extends View{final int n;Glyph(int n){super(Setup.this);this.n=n;}protected void onDraw(Canvas c){super.onDraw(c);float d=dp(20);c.save();c.translate((getWidth()-d)/2,(getHeight()-d)/2);c.scale(d/24,d/24);Paint p=new Paint(1);p.setStyle(Paint.Style.STROKE);p.setStrokeWidth(1.8f);p.setColor(ink);p.setStrokeCap(Paint.Cap.ROUND);if(n==0){c.drawLine(4,9,9,4,p);c.drawLine(4,9,9,14,p);Path a=new Path();a.moveTo(4,9);a.lineTo(15,9);a.cubicTo(24,9,23,20,15,20);a.lineTo(8,20);c.drawPath(a,p);}else{float y=n==1?6:4;c.drawRoundRect(2,y,22,24-y,3,3,p);if(n==1){c.drawCircle(16,12,3,p);c.drawLine(5,13,9,13,p);}else c.drawLine(3,15,21,15,p);}c.restore();}}
 void launch(String p){if(!Sessions.valid(p))return;MediaController m=Sessions.pick(this,source);try{String title=Widget.field(m==null?null:m.getMetadata(),MediaMetadata.METADATA_KEY_TITLE);if(m!=null&&!p.equals(m.getPackageName())&&!title.isEmpty()){String q=Uri.encode(title+" "+Widget.field(m.getMetadata(),MediaMetadata.METADATA_KEY_ARTIST));startActivity(new Intent(Intent.ACTION_VIEW,Uri.parse(p.equals(Sessions.S)?"https://open.spotify.com/search/"+q:"https://music.youtube.com/search?q="+q)).setPackage(p));return;}}catch(Exception ignored){}
 Intent i=getPackageManager().getLaunchIntentForPackage(p);if(i!=null)startActivity(i);else toast(Sessions.name(p)+" is unavailable.");}
 JSONObject host(String method,JSONObject args)throws Exception{Bundle b=getContentResolver().call(Uri.parse("content://org.agentos.agent.home-layout"),method,args.toString(),null);if(b==null)throw new Exception("Taku Home is unavailable.");JSONObject out=new JSONObject(b.getString("result","{}"));if(!out.optBoolean("ok"))throw new Exception(out.optString("message","Layout unavailable."));return out.getJSONObject("result");}
 JSONObject arg()throws Exception{return new JSONObject().put("appWidgetId",id);}
 int height(String k){return "vinyl".equals(k)?2:"video".equals(k)?3:1;}
 void apply(String k,String pkg){if(("video".equals(k) && !Sessions.Y.equals(pkg)) || ("vinyl".equals(k) && !Sessions.valid(pkg))){sources(k);return;}if(!checkBinding(k,pkg))return;if(style.equals(k)){finishSave(k,pkg);return;}try{JSONArray pages=host("layout/get",new JSONObject()).getJSONArray("pages");for(int i=0;i<pages.length();i++){JSONArray a=pages.getJSONObject(i).getJSONArray("items");for(int j=0;j<a.length();j++){JSONObject item=a.getJSONObject(j);if(item.optInt("appWidgetId",-99)!=id)continue;int h=height(k),y=item.optInt("cellY",0);boolean crowded=y+h>(i==0?7:6);for(int t=0;t<a.length();t++){if(t==j)continue;JSONObject o=a.getJSONObject(t);int yy=o.optInt("cellY",-1);if(yy>=y+item.optInt("spanY",1)&&yy<y+h)crowded=true;}if(h>item.optInt("spanY",1)&&crowded){panel("More space needed");note(("video".equals(k)?"Video Window":"Glass Vinyl")+" needs 4 × "+h+" cells. Other widgets will stay in place.");action("Keep current widget",false,()->finish());action("Move and switch",true,()->{try{host("widgets/move",arg().put("page",pages.length()));try{resize(h);}catch(Exception e){host("widgets/move",arg().put("page",pages.getJSONObject(itemPage(pages,item)).optInt("page")).put("index",item.optInt("index")));throw e;}finishSave(k,pkg);}catch(Exception e){toast(e.getMessage());}});return;}resize(h);finishSave(k,pkg);return;}}toast("Place the widget before changing its size.");}catch(Exception e){if(String.valueOf(e.getMessage()).contains("denied")||String.valueOf(e.getMessage()).contains("PERMISSION_DENIED")){panel("Resize on your home screen");note("Taku Home manages the grid. Apply this style, then long-press the widget and choose Resize widget to set it to 4 × "+height(k)+".");action("Apply style",true,()->finishSave(k,pkg));}else toast(e.getMessage());}}
 int itemPage(JSONArray pages,JSONObject item)throws Exception{for(int i=0;i<pages.length();i++){JSONArray a=pages.getJSONObject(i).getJSONArray("items");for(int j=0;j<a.length();j++)if(a.getJSONObject(j).optInt("appWidgetId",-1)==id)return i;}throw new Exception("Previous page unavailable.");}
 void resize(int h)throws Exception{host("widgets/resize",arg().put("spanX",4).put("spanY",h));}
 void finishSave(String k,String p){try { Bindings.save(this,id,k,p); } catch (Bindings.Failure e) { sources(k); toast(e.getMessage()); return; } Widget.all(this);setResult(RESULT_OK,new Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID,id));finish();}
 void toast(String s){android.util.Log.i("TakuMusicSetup",String.valueOf(s));Toast.makeText(this,s,Toast.LENGTH_LONG).show();}
}
