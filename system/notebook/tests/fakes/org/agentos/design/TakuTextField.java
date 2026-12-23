package org.agentos.design;

import android.view.View;
import android.widget.EditText;

/** Host stand-in: like the shared field, it passes its enabled state to the text it wraps. */
public class TakuTextField extends View {
    public final EditText editText = new EditText();
    public CharSequence error;

    public void setError(CharSequence value) { error = value; }
    @Override public void setEnabled(boolean value) { super.setEnabled(value); editText.setEnabled(value); }
}
