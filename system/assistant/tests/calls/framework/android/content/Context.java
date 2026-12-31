package android.content;
import android.telephony.TelephonyManager;
import android.telecom.TelecomManager;
public final class Context {
    public int checks, serviceLookups;
    public boolean callGranted=true;
    public TelephonyManager phone=new TelephonyManager();
    public TelecomManager telecom=new TelecomManager();
    public ContentResolver resolver;
    public int checkSelfPermission(String permission) { checks++;if(!permission.equals("android.permission.CALL_PHONE"))throw new AssertionError(permission);return callGranted?0:-1; }
    public <T> T getSystemService(Class<T> type){serviceLookups++;return type.cast(type==TelephonyManager.class?phone:telecom);}
    public ContentResolver getContentResolver(){return resolver;}
}
