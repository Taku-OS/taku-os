package org.agentos.lab;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONObject;

/** Production single-session controller, with only process/Android IPC replaced at the boundary. */
public final class QuickActionsCaptureTest {
    private static int checks;
    private static void check(boolean ok,String message){checks++;if(!ok)throw new AssertionError(message);}
    private interface Work{void run()throws Exception;}
    private static void fails(String code,Work work)throws Exception{
        try{work.run();throw new AssertionError("Expected "+code);}catch(IOException expected){check(code.equals(expected.getMessage()),expected.toString());}
    }
    static final class FakeProcess extends Process {
        final CountDownLatch done=new CountDownLatch(1); volatile int exit;
        public OutputStream getOutputStream(){return new ByteArrayOutputStream();}
        public InputStream getInputStream(){return new ByteArrayInputStream(new byte[0]);}
        public InputStream getErrorStream(){return new ByteArrayInputStream(new byte[0]);}
        public int waitFor()throws InterruptedException{done.await();return exit;}
        public boolean waitFor(long timeout,TimeUnit unit)throws InterruptedException{return done.await(timeout,unit);}
        public int exitValue(){if(isAlive())throw new IllegalThreadStateException();return exit;}
        public void destroy(){exit=137;done.countDown();}
        public Process destroyForcibly(){destroy();return this;}
        public boolean isAlive(){return done.getCount()!=0;}
    }
    static final class Runtime implements QuickActionsCapture.Runtime {
        String lease,stopId;
        final File root;volatile FakeProcess process;int spawns,consumes,releases;volatile int user=10;
        final AtomicInteger publications=new AtomicInteger(), signals=new AtomicInteger();
        boolean badExit,stillAlive,deny,wrongEcho,spawnFail,exitEarly,wrongResult,publishFail,timeout;File file;
        Runtime(File root){this.root=root;}
        public int currentUser(){return user;}
        public File stage(String name)throws Exception{file=new File(root,name);Files.write(file.toPath(),new byte[32]);return file;}
        public Process capture(File file,int seconds)throws Exception{
            check(consumes>0||seconds==0,"No capture before voucher consume");
            if(spawnFail)throw new IOException("RECORDING_FAILED");
            spawns++;process=new FakeProcess();if(seconds==0 || exitEarly)process.done.countDown();return process;
        }
        public void interrupt(Process process,File file)throws Exception{signals.incrementAndGet();
            JSONObject status=QuickActionsCapture.control("status",new JSONObject());
            check(status.getBoolean("finalizing")&&!status.getBoolean("recording"),"Stop owns live process during finalization");
            if(stillAlive)return;
            ((FakeProcess)process).exit=badExit?1:0;
            ((FakeProcess)process).done.countDown();if(timeout)throw new IOException("RECORDING_FINALIZE_TIMEOUT");}
        public JSONObject provider(int user,String method,JSONObject args)throws Exception{
            check(user==10,"Publish to original user");
            if(method.equals("consume_screen_record_voucher")){
                check(!QuickActionsCapture.control("status",new JSONObject()).getBoolean("recording"),"No recording while waiting for approval");
                lease=args.getString("lease");
                check(!lease.equals(args.getString("sessionId")),"Private indicator credential");
                consumes++;if(deny)throw new IOException("QUICK_ACTIONS_CONFIRMATION_REQUIRED");
                JSONObject result=new JSONObject(args.toString()).put("authorized",true);
                if(wrongEcho)result.put("title","wrong");return result;
            }
            check(lease.equals(args.getString("lease")),"Same broker lease owns save and release");
            if(method.equals("release_screen_record")){releases++;return new JSONObject();}
            if(method.equals("finish_screen_record")){
                stopId=args.optString("stopOperationId",null);
                check(!process.isAlive(),"Process exited before publication");
                if(publishFail)throw new IOException("MEDIA_SAVE_FAILED");
                if(wrongResult)return new JSONObject().put("stopped",true).put("sessionId","other").put("mediaId",42);
                publications.incrementAndGet();return new JSONObject().put("stopped",true).put("withAudio",false).put("sessionId",args.optString("sessionId")).put("mediaId",42);
            }
            throw new AssertionError(method);
        }
    }
    static JSONObject start(){return new JSONObject().put("title","Exact screen").put("maxDurationSeconds",1).put("withAudio",false).put("relativePath","Movies/ScreenRecordings/").put("confirmation",new JSONObject().put("voucher","real"));}
    static void idle()throws Exception{
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
        while(true){
            JSONObject status=QuickActionsCapture.control("status",new JSONObject());
            if(!status.getBoolean("recording")&&!status.getBoolean("finalizing"))return;
            if(System.nanoTime()>deadline)throw new AssertionError("Automatic finish timed out");Thread.sleep(10);
        }
    }
    public static void main(String[] args)throws Exception{
        Runtime runtime=new Runtime(new File(args[0]));QuickActionsCapture.runtime=runtime;
        fails("QUICK_ACTIONS_CONFIRMATION_REQUIRED",()->QuickActionsCapture.control("start",new JSONObject().put("title","x")));
        check(runtime.spawns==0,"Raw start cannot spawn");
        runtime.deny=true;fails("QUICK_ACTIONS_CONFIRMATION_REQUIRED",()->QuickActionsCapture.control("start",start()));runtime.deny=false;
        check(runtime.spawns==0&&!runtime.file.exists(),"Failed voucher cleans staging and never captures");
        runtime.wrongEcho=true;fails("QUICK_ACTIONS_CONFIRMATION_REQUIRED",()->QuickActionsCapture.control("start",start()));runtime.wrongEcho=false;
        check(runtime.spawns==0,"Require exact provider echo");
        runtime.spawnFail=true;fails("RECORDING_FAILED",()->QuickActionsCapture.control("start",start()));runtime.spawnFail=false;
        check(!runtime.file.exists()&&!QuickActionsCapture.control("status",new JSONObject()).getBoolean("recording"),"Spawn failure releases reservation and file");
        runtime.exitEarly=true;fails("RECORDING_FAILED",()->QuickActionsCapture.control("start",start()));runtime.exitEarly=false;
        check(!runtime.file.exists()&&!QuickActionsCapture.control("status",new JSONObject()).getBoolean("recording"),"Exited before startup, no successful recording");
        JSONObject session=QuickActionsCapture.control("start",start());
        check(!session.has("lease")&&session.getBoolean("recording")&&session.getString("title").equals("Exact screen"),"Start returns exact session");
        fails("SCREEN_RECORDING_ALREADY_ACTIVE",()->QuickActionsCapture.control("start",start()));
        fails("RECORDING_SESSION_MISMATCH",()->QuickActionsCapture.control("stop",new JSONObject().put("sessionId","wrong")));
        int saved=runtime.publications.get();
        JSONObject result=QuickActionsCapture.control("stop",new JSONObject().put("sessionId",session.getString("sessionId")).put("stopOperationId","manual"));
        check("manual".equals(runtime.stopId),"Only manual completion links the submitting stop ticket");
        check(result.getLong("mediaId")==42&&runtime.signals.get()==1&&runtime.publications.get()==saved+1,"SIGINT then publish exactly once");
        check(!runtime.file.exists(),"Delete completed staging file");
        fails("NO_ACTIVE_RECORDING",()->QuickActionsCapture.control("stop",new JSONObject()));
        QuickActionsCapture.control("start",start());saved=runtime.publications.get();runtime.process.done.countDown();idle();
        check(runtime.stopId==null&&runtime.publications.get()==saved+1&&runtime.signals.get()==1,"Automatic completion publishes without a later tool call");
        check(QuickActionsCapture.control("status",new JSONObject()).getJSONObject("lastCompleted").getLong("mediaId")==42,"Completed state remains discoverable");
        JSONObject racing=QuickActionsCapture.control("start",start());saved=runtime.publications.get();
        CountDownLatch begin=new CountDownLatch(1);AtomicInteger unexpected=new AtomicInteger();java.util.List<Thread> stoppers=new java.util.ArrayList<>();
        for(int i=0;i<8;i++) {
            Thread stopper=new Thread(()->{try{begin.await();QuickActionsCapture.control("stop",new JSONObject().put("sessionId",racing.getString("sessionId")));}
                catch(IOException expected){if(!"NO_ACTIVE_RECORDING".equals(expected.getMessage()))unexpected.incrementAndGet();}
                catch(Exception failure){unexpected.incrementAndGet();}});stoppers.add(stopper);stopper.start();
        }
        begin.countDown();runtime.process.done.countDown();for(Thread stopper:stoppers)stopper.join();idle();
        check(unexpected.get()==0&&runtime.publications.get()==saved+1,"Concurrent stops and automatic exit publish exactly once");
        QuickActionsCapture.control("start",start());runtime.wrongResult=true;fails("MEDIA_SAVE_NOT_VERIFIED",()->QuickActionsCapture.control("stop",new JSONObject()));runtime.wrongResult=false;
        check(!QuickActionsCapture.control("status",new JSONObject()).getJSONObject("lastCompleted").getBoolean("saved"),"Do not report a different session's result");
        QuickActionsCapture.control("start",start());runtime.publishFail=true;fails("MEDIA_SAVE_FAILED",()->QuickActionsCapture.control("stop",new JSONObject()));runtime.publishFail=false;
        check(!runtime.file.exists()&&!QuickActionsCapture.control("status",new JSONObject()).getBoolean("recording"),"Publication failure still cleans file and host");
        QuickActionsCapture.control("start",start());runtime.timeout=true;saved=runtime.publications.get();fails("RECORDING_FINALIZE_TIMEOUT",()->QuickActionsCapture.control("stop",new JSONObject()));runtime.timeout=false;
        check(runtime.publications.get()==saved,"Timed-out finalization is not published");
        fails("QUICK_ACTIONS_CONFIRMATION_REQUIRED",()->QuickActionsCapture.control("start",start().put("withAudio",true)));
        fails("QUICK_ACTIONS_CONFIRMATION_REQUIRED",()->QuickActionsCapture.control("start",start().put("relativePath","Movies/unapproved/")));
        saved=runtime.publications.get();
        QuickActionsCapture.control("start",start());runtime.badExit=true;
        fails("RECORDING_FAILED",()->QuickActionsCapture.control("stop",new JSONObject()));runtime.badExit=false;
        QuickActionsCapture.control("start",start());runtime.stillAlive=true;
        fails("RECORDING_FAILED",()->QuickActionsCapture.control("stop",new JSONObject()));runtime.stillAlive=false;
        check(!runtime.process.isAlive()&&!runtime.file.exists(),"Kill unresponsive process before releasing reservation");
        check(runtime.publications.get()==saved,"Failed process exits never publish");
        QuickActionsCapture.control("start",start());runtime.user=11;runtime.process.done.countDown();
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);
        while(runtime.file.exists()&&System.nanoTime()<until)Thread.sleep(10);
        runtime.user=10;idle();
        check(runtime.publications.get()==saved,"Never publish after a user switch");
        QuickActionsCapture.control("start",start());idle();
        check(!runtime.process.isAlive()&&runtime.publications.get()==saved+1,"Watchdog enforces approved duration");
        fails("INVALID_STAGED_FILE",()->QuickActionsCapture.screenshot("../foo.png"));
        QuickActionsCapture.screenshot(java.util.UUID.randomUUID()+".png");
        check(runtime.file.exists()&&runtime.file.delete(),"Only the provider owns publication after capture");
        runtime.spawnFail=true;
        fails("RECORDING_FAILED",()->QuickActionsCapture.screenshot(java.util.UUID.randomUUID()+".png"));
        check(!runtime.file.exists(),"Failed capture removes staging");
        check(runtime.releases>=6,"Terminal recording paths release visible host");
        System.out.println("QuickActionsCaptureTest: "+checks+" checks passed");
    }
}
