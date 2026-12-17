package ai.taku.lab.claw;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/** Replaces a blocked preview. Carries no channel, work, previous account or share request. */
public final class AccountHelp extends Activity {
    static boolean show(Activity from, Exception error, boolean importing) {
        String code = error.getMessage();
        if (!"account_required".equals(code) && !"owner_permission_required".equals(code)
                && !"account_changed".equals(code)) return false;
        if (!from.isFinishing() && !from.isDestroyed()) {
            from.startActivity(new Intent(from, AccountHelp.class)
                    .putExtra("reason", code).putExtra("importing", importing));
            from.finish();
        }
        return true;
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        boolean importing = getIntent().getBooleanExtra("importing", false);
        String reason = getIntent().getStringExtra("reason");
        boolean permission = "owner_permission_required".equals(reason);
        boolean changed = "account_changed".equals(reason);
        ScrollView screen = new ScrollView(this);
        screen.setFillViewport(true);
        screen.setBackgroundColor(0xfffff6e6);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setGravity(Gravity.CENTER);
        int margin = Math.round(30 * getResources().getDisplayMetrics().density);
        content.setPadding(margin, margin * 2, margin, margin * 2);
        screen.addView(content);
        setContentView(screen);
        TextView title = new TextView(this);
        title.setText(changed ? "Taku account changed" : permission ? "Allow account verification" : "Sign in to Taku");
        title.setTextSize(22);
        title.setTextColor(0xff684736);
        content.addView(title);
        TextView detail = new TextView(this);
        detail.setTextColor(0xff684736);
        detail.setTextSize(16);
        detail.setLineSpacing(0, 1.2f);
        detail.setPadding(0, margin, 0, margin);
        String instructions = changed ? "Switch to the Taku account that created this game."
                : permission ? "Open Taku AI → App permissions → Claw Club and turn on “Use Taku modules & AI”."
                  + " If third-party apps are blocked, select manual approval first.\n\nThis also lets Claw Club use Taku modules and AI. Root and memory access aren’t needed."
                : "We couldn’t verify your account. Sign in to Taku AI with the account that created this game.";
        detail.setText(instructions + (importing
                ? "\n\nImport stopped. Return to your chat and ask Taku to reopen the game. Your toys are already saved."
                : "\n\nYour imported games are safe. Return here to open games for this account."));
        content.addView(detail);
        Button settings = new Button(this);
        settings.setAllCaps(false);
        settings.setText("Open Taku AI");
        settings.setOnClickListener(v -> {
            String uri = permission ? "taku-agent://system-ai" : "taku-agent://system-ai?section=account";
            try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(uri)).setPackage("org.agentos.agent")); }
            catch (ActivityNotFoundException | SecurityException unavailable) {
                Toast.makeText(this, "Open Taku AI manually.", Toast.LENGTH_LONG).show();
            }
        });
        content.addView(settings);
        Button done = new Button(this);
        done.setText(importing ? "Close" : "Reopen game");
        done.setOnClickListener(v -> {
            if (!importing) startActivity(new Intent(this, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP));
            finish();
        });
        content.addView(done);
    }
}
