package org.agentos.design;

/** Host stand-in with the ways android.app.Dialog lets a user leave: Cancel, Back, an outside tap and Escape. */
public class TakuBottomSheet {
    public final TakuButton cancelButton = new TakuButton();
    private boolean showing = true;
    private boolean cancelable = true;
    private boolean closesOnOutsideTap = true;

    public TakuBottomSheet() { cancelButton.setOnClickListener(view -> dismiss()); }

    public void setCancelable(boolean value) { cancelable = value; }
    public void setCanceledOnTouchOutside(boolean value) {
        if (value) cancelable = true;
        closesOnOutsideTap = value;
    }
    public boolean isShowing() { return showing; }
    public void dismiss() { showing = false; }

    public void pressBack() { if (cancelable) dismiss(); }
    public void tapOutside() { if (cancelable && closesOnOutsideTap) dismiss(); }
    public void pressEscape() { if (cancelable || closesOnOutsideTap) dismiss(); }
}
