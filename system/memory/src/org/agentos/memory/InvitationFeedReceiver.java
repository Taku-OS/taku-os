package org.agentos.memory;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Binder;
import android.os.Bundle;
import android.os.ResultReceiver;
import java.util.concurrent.Executors;

/** Signature-only, asynchronous transport for the same projection as invitationHome.
 * A reader never has to wait on a synchronous call into Memory. */
public final class InvitationFeedReceiver extends BroadcastReceiver {
    private static final Binder owner=new Binder();
    private static final java.util.concurrent.ExecutorService reads=Executors.newSingleThreadExecutor();

    @Override public void onReceive(Context context,Intent intent){
        ResultReceiver reply=intent.getParcelableExtra("reply",ResultReceiver.class);
        if(reply==null)return;
        Context app=context.getApplicationContext();
        PendingResult pending=goAsync();
        reads.execute(()->{
            try{
                Bundle data=new Bundle();
                data.putBinder("owner",owner);
                data.putString("snapshot",MemoryStore.get(app).conflictCards.snapshot().toString());
                reply.send(1,data);
            }catch(Exception failure){
                // Also the answer on a locked phone: Home then has no live invitation to show.
                reply.send(0,Bundle.EMPTY);
            }finally{pending.finish();}
        });
    }
}
