package android.telecom;
import android.net.Uri;
import android.os.Bundle;
public final class TelecomManager {
    public int calls;
    public String target;
    public boolean denied;
    public void placeCall(Uri number,Bundle extras){if(denied)throw new SecurityException();calls++;target=number.toString();}
}
