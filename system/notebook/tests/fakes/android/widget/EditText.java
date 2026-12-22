package android.widget;

import android.view.View;

/** Host stand-in: text the user can change only while the field is enabled. */
public class EditText extends View {
    private String text = "";

    public CharSequence getText() { return text; }
    public void type(String value) { if (isEnabled()) text = value; }
}
