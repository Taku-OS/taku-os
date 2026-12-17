package ai.taku.lab.claw;
import android.app.*;
import android.content.Intent;
import android.os.IBinder;
public class ConnectionService extends Service {
    @Override public IBinder onBind(Intent i){return null;}
    @Override public int onStartCommand(Intent intent,int flags,int id){
        boolean release = intent != null && "publish".equals(intent.getAction());
        String name = release ? "claw_transfer" : "claw_auth";
        NotificationManager nm=getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(name,release ? "Game uploads" : "Site access",NotificationManager.IMPORTANCE_LOW));
        if (release) {
            startForeground(102,new Notification.Builder(this,name)
                    .setSmallIcon(android.R.drawable.stat_sys_upload).setContentTitle("Publishing Claw Club")
                    .setContentText("You can switch apps. Tap the notification to share when ready.")
                    .setOngoing(true).setOnlyAlertOnce(true).build());
            return START_NOT_STICKY;
        }
        PendingIntent back=PendingIntent.getActivity(this,0,new Intent(this,MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
        startForeground(101,new Notification.Builder(this,name)
            .setContentTitle("Connecting to Taku Sites").setContentText("Approve access in your browser, then return to Claw Club.")
            .setSmallIcon(android.R.drawable.ic_dialog_info).setContentIntent(back).build());
        return START_NOT_STICKY;
    }
}
