package android.app;
public final class KeyguardManager {
    public boolean locked, showing;
    public boolean isKeyguardLocked(){return showing;}
    public boolean isDeviceLocked(){return locked;}
}
