package android.view;

/** Host stand-in: enabled state, focus and clicks as Android delivers them. */
public class View {
    public interface OnClickListener { void onClick(View view); }

    private boolean enabled = true;
    private OnClickListener listener;
    public int focusRequests;

    public void setEnabled(boolean value) { enabled = value; }
    public boolean isEnabled() { return enabled; }
    public void setOnClickListener(OnClickListener value) { listener = value; }
    public boolean requestFocus() { focusRequests++; return enabled; }
    public WindowInsetsController getWindowInsetsController() { return null; }

    /** A disabled view swallows the tap. */
    public void tap() { if (enabled && listener != null) listener.onClick(this); }
}
