package org.taku.demo.notifications;

import android.app.*;
import android.content.*;
import android.graphics.drawable.Icon;
import android.os.Bundle;
import android.widget.*;
import org.json.JSONObject;
import java.io.File;
import java.nio.file.Files;

/** Ordinary independently signed app: no system UID, Taku privileges or network permission. */
public class Demo extends Activity {
    static final String CHANNEL = "acceptance";
    static final String PREFIX = "org.agentos.taku.";
    static final String MESSAGE = "The Feed scope is still open for today's review. We need to decide whether the travel flow is part of this prototype.";
    NotificationManager manager;
    PendingIntent localAction(String action, boolean reply) {
        return PendingIntent.getBroadcast(this, action.hashCode(), new Intent(this, Receiver.class).setAction(action),
            PendingIntent.FLAG_UPDATE_CURRENT | (reply ? PendingIntent.FLAG_MUTABLE : PendingIntent.FLAG_IMMUTABLE));
    }
    Notification.Builder base(String title, String text) {
        return new Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.app_icon)
            .setContentTitle(title).setContentText(text).setShowWhen(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC).setOnlyAlertOnce(true)
            .setContentIntent(PendingIntent.getActivity(this, 0, new Intent(this, Demo.class), PendingIntent.FLAG_IMMUTABLE));
    }
    Notification.Action ai(String label, String result, String prompt) {
        Bundle extras = new Bundle();
        extras.putString(PREFIX+"AGENT_PROMPT", prompt);
        extras.putString(PREFIX+"AGENT_DATA", "{\"thread\":\"demo-product\",\"context\":\"Synthetic acceptance data only\",\"event\":\"Design review, Thursday 10:00\"}");
        extras.putString(PREFIX+"AGENT_RESULT", result);
        Notification.Action.Builder action = new Notification.Action.Builder(null, label, localAction(label, result.equals("reply"))).addExtras(extras);
        if (result.equals("reply")) action.addRemoteInput(new RemoteInput.Builder("reply_text").setLabel("Reply").build());
        return action.build();
    }
    void publish(String scenario) {
        manager.cancelAll();
        if (scenario.equals("custom")) {
            RemoteViews layout = new RemoteViews(getPackageName(), R.layout.expanded);
            layout.setOnClickPendingIntent(R.id.local_action, localAction("reviewed", false));
            manager.notify(20, base("Design review", "App-owned expanded card").setCustomBigContentView(layout)
                .addAction(ai("Summarize", "show", "Summarize the design review notification in one sentence.")).build());
            return;
        }
        // No large icon: verifies the installed application icon fallback.
        for (int i=6; i>=2; i--) manager.notify(i, base(i==2?"Leave in 20 mins":"Design update "+i,
            i==2?"Meeting at 9:45":"Synthetic notification — swipe to dismiss").build());
        Person sender = new Person.Builder().setName("Mary").setIcon(Icon.createWithResource(this, R.drawable.mary)).build();
        Notification.MessagingStyle messages = new Notification.MessagingStyle(new Person.Builder().setName("You").build())
            .setConversationTitle("#Product").setGroupConversation(true).addMessage(MESSAGE, System.currentTimeMillis(), sender);
        manager.notify(1, base("Mary", MESSAGE).setStyle(messages)
            .addAction(ai("Add to tasks", "task", "Suggest a concise task title and checklist from this message. Do not claim a task has been created."))
            .addAction(ai("Reply", "reply", "Draft a short friendly reply in English agreeing to discuss the travel flow in today's review. Return only the reply text.")).build());
    }
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL, "Synthetic acceptance notifications", NotificationManager.IMPORTANCE_DEFAULT));
        String scenario=getIntent().getStringExtra("scenario");
        if ("clear".equals(scenario)) manager.cancelAll(); else if (scenario!=null) publish(scenario);
        LinearLayout root=new LinearLayout(this); root.setOrientation(1); root.setPadding(36,96,36,36); setContentView(root);
        TextView title=new TextView(this); title.setText("Notification Demo\n\nSynthetic data only. Replies are recorded locally; nothing is sent to a person."); title.setTextSize(20); root.addView(title);
        for (String choice:new String[]{"messages","custom","clear"}) {
            Button button=new Button(this); button.setText(choice); root.addView(button);
            button.setOnClickListener(v->{if(choice.equals("clear"))manager.cancelAll();else publish(choice);});
        }
    }
    public static class Receiver extends BroadcastReceiver {
        @Override public void onReceive(Context context, Intent intent) {
            try {
                Bundle input=RemoteInput.getResultsFromIntent(intent);
                JSONObject event=new JSONObject().put("action",intent.getAction()).put("time",System.currentTimeMillis())
                    .put("reply",input==null?JSONObject.NULL:input.getCharSequence("reply_text"));
                Files.writeString(new File(context.getFilesDir(),"last-event.json").toPath(),event.toString());
                Toast.makeText(context,"Local demo action received",Toast.LENGTH_SHORT).show();
            } catch(Exception e) { throw new IllegalStateException(e); }
        }
    }
}
