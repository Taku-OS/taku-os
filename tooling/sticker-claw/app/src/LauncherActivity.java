package ai.taku.lab.claw;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

/** Public launcher has no authority to select an account or request a share. */
public final class LauncherActivity extends Activity {
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        startActivity(new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP));
        finish();
    }
}
