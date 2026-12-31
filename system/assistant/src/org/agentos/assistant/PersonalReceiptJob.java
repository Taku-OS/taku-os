package org.agentos.assistant;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.app.job.JobWorkItem;
import android.content.ComponentName;
import android.content.Context;
import android.net.Uri;
import android.os.PersistableBundle;
import org.json.JSONObject;

/** Android owns pending receipt delivery across process exits. Work items contain
 * only projected identifiers, never location coordinates or plugin content. */
public final class PersonalReceiptJob extends JobService {
    private static final int JOB=4109;
    private volatile JobParameters running;

    static void enqueue(Context context,JSONObject signal)throws java.io.IOException{
        PersistableBundle data=new PersistableBundle();
        data.putString("receipt",signal.toString());
        var job=new JobInfo.Builder(JOB,new ComponentName(context,PersonalReceiptJob.class))
                .setPersisted(true).setOverrideDeadline(0).build();
        var item=new JobWorkItem.Builder().setExtras(data).build();
        if(context.getSystemService(JobScheduler.class).enqueue(job,item)!=JobScheduler.RESULT_SUCCESS)
            throw new java.io.IOException("RECEIPT_QUEUE_UNAVAILABLE");
    }

    @Override public boolean onStartJob(JobParameters params){
        running=params;
        new Thread(()->drain(params),"memory-receipts").start();
        return true;
    }

    private void drain(JobParameters params){
        try{
            while(running==params){
                JobWorkItem item=params.dequeueWork();
                if(item==null)return; // JobScheduler finishes an empty queue atomically.
                String body=item.getExtras().getString("receipt");
                long at=new JSONObject(body).getLong("at");
                if(at>System.currentTimeMillis()-86_400_000L){
                    try(var provider=getContentResolver().acquireUnstableContentProviderClient(
                            Uri.parse("content://org.agentos.memory"))){
                        if(provider==null)throw new java.io.IOException("MEMORY_UNAVAILABLE");
                        var reply=provider.call("sourceSignal",body,null);
                        if(reply==null || !new JSONObject(reply.getString("result","{}")).optBoolean("ok"))
                            throw new java.io.IOException("RECEIPT_UNCOMMITTED");
                    }
                }
                // Rejected by policy, expired and already delivered are terminal.
                if(running==params)params.completeWork(item);
            }
        }catch(Exception unavailable){
            if(running==params)jobFinished(params,true);
        }
    }

    @Override public boolean onStopJob(JobParameters params){
        if(running==params)running=null;
        return true;
    }
}
