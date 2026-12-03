package org.agentos.lab;

import android.os.SystemClock;
import android.net.Credentials;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.MotionEvent;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.lang.reflect.Method;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/** One pointer stream per display, each owned by its native thread/turn. */
final class PhoneGestures {
    private static final ThreadLocal<GestureGuard> activeGuard=new ThreadLocal<>();
    private static final PhoneExecutionScreensPointers pointers=new PhoneExecutionScreensPointers(SystemClock::uptimeMillis,PhoneGestures::inject,PhoneGestures::current);
    private static boolean current(PhoneExecutionScreens.Screen screen)throws Exception {
        GestureGuard guard=activeGuard.get();
        if(guard!=null&&guard.screen==screen)return guard.current();
        return PhoneExecutionScreens.current(screen);
    }
    /** One read-only connection per gesture, reused for every phase and always closed. */
    private static final class GestureGuard implements AutoCloseable {
        final PhoneExecutionScreens.Screen screen;
        final LocalSocket socket=new LocalSocket();
        final PhoneExecutionScreens.InputLease lease;
        final Credentials peer;
        final PhoneSubgoalDeadline deadline;
        final PhoneSubgoalDeadline.Registration closure;
        final JSONObject initialStatus;
        GestureGuard(PhoneExecutionScreens.Screen screen)throws Exception { this(screen, null); }
        GestureGuard(PhoneExecutionScreens.Screen screen, PhoneSubgoalDeadline deadline)throws Exception {
            this.screen=screen;
            this.deadline=deadline;
            this.closure=deadline==null?null:deadline.closeOnStop(()->{
                try{socket.close();}catch(IOException ignored){}
            });
            try {
                socket.connect(new LocalSocketAddress("/data/local/agentos/runtime/sockets/" + (screen.legacy?"taku-mirror":"taku-mirror-"+screen.screenKey),LocalSocketAddress.Namespace.FILESYSTEM));
                timeout(1000);
                peer=socket.getPeerCredentials();
                lease=new PhoneExecutionScreens.InputLease(screen,new PhoneExecutionScreens.LiveConnection(){
                    public int peerPid(){return peer.getPid();}
                    public int peerUid(){return peer.getUid();}
                    public JSONObject status()throws Exception{return readStatus();}
                    public void close()throws IOException{socket.close();}
                });
                try {
                    initialStatus=readStatus();
                    screen.validateLive(initialStatus,peer.getPid(),peer.getUid());
                } catch(Exception unavailable) { throw new IOException("SCREEN_GENERATION_CHANGED"); }
            }catch(Exception error){if(closure!=null)closure.close();socket.close();throw error;}
        }
        void timeout(int limit)throws Exception {
            socket.setSoTimeout(deadline==null?limit:Math.min(limit,deadline.remainingMs()));
        }
        private byte[] request(String command, int limit, String invalidSize) throws Exception {
            if(deadline!=null)deadline.check();
            OutputStream output=socket.getOutputStream();
            output.write((command+"\n").getBytes(StandardCharsets.UTF_8));
            output.flush();
            DataInputStream input=new DataInputStream(socket.getInputStream());
            int size=input.readInt();
            if(size<1||size>limit)throw new IOException(invalidSize);
            byte[] bytes=new byte[size];
            input.readFully(bytes);
            return bytes;
        }
        JSONObject readStatus()throws Exception {
            return new JSONObject(new String(request("status",65536,"INVALID_SCREEN_STATUS"),StandardCharsets.UTF_8));
        }
        PhoneExecutionScreens.Frame capture(String mode,long sequence,long endNanos)throws Exception {
            timeout(sequence < 0 ? 7500 : 3000);
            byte[] payload=request("model-capture "+screen.generation+" "+mode+" "+sequence+" "+endNanos,
                    4+65536+3_000_000,"INVALID_SCREEN_RESPONSE");
            return PhoneExecutionScreens.Frame.decode(payload,screen,peer.getPid(),peer.getUid(),mode,sequence,endNanos);
        }
        boolean current(){return lease.current();}
        public void close()throws Exception{if(closure!=null)closure.close();lease.close();}
    }
    interface GuardedAction {JSONObject run()throws Exception;}
    private static JSONObject guarded(int display,GuardedAction action)throws Exception {
        return guarded(display,null,action);
    }
    private static JSONObject guarded(int display,PhoneSubgoalDeadline deadline,GuardedAction action)throws Exception {
        try(GestureGuard guard=new GestureGuard(pointers.screen(display),deadline)){
            activeGuard.set(guard);
            try{return action.run();}finally{activeGuard.remove();}
        }
    }
    static void prepare(PhoneExecutionScreens.Screen screen)throws Exception {pointers.prepare(screen);}
    /**
     * The screen's process is up and is the one the screen names: one status read on its own socket,
     * no new process. Fails when the process is gone.
     */
    static void requireLive(PhoneExecutionScreens.Screen screen)throws Exception {
        try(GestureGuard guard=new GestureGuard(screen)){}
    }
    static long observationSequence(PhoneExecutionScreens.Screen screen)throws Exception {
        return observationSequence(screen,null);
    }
    static long observationSequence(PhoneExecutionScreens.Screen screen,PhoneSubgoalDeadline deadline)throws Exception {
        try(GestureGuard host=new GestureGuard(screen,deadline)){
            if(!host.initialStatus.optBoolean("modelCapture"))throw new IOException("MODEL_CAPTURE_UNAVAILABLE");
            return host.initialStatus.getLong("frameSequence");
        }
    }
    static PhoneExecutionScreens.Frame capture(PhoneExecutionScreens.Screen screen,String mode,long sequence,long end)throws Exception {
        return capture(screen,mode,sequence,end,null);
    }
    static PhoneExecutionScreens.Frame capture(PhoneExecutionScreens.Screen screen,String mode,long sequence,long end,
            PhoneSubgoalDeadline deadline)throws Exception {
        try(GestureGuard host=new GestureGuard(screen,deadline)){return host.capture(mode,sequence,end);}
    }
    /**
     * Before an Agent action reaches the screen: the host renews its wake lock (10 minutes idle
     * releases it) and, when the screen's group already went to sleep, wakes it and waits until it is
     * on. Android drops input on a screen that is off; captures alone used to renew the lock.
     */
    static void wake(PhoneExecutionScreens.Screen screen)throws Exception {
        wake(screen,null);
    }
    static void wake(PhoneExecutionScreens.Screen screen,PhoneSubgoalDeadline deadline)throws Exception {
        try(GestureGuard guard=new GestureGuard(screen,deadline)){
            guard.timeout(5000);
            String command=screen.legacy?"wake":"wake "+screen.generation;
            String reply=new String(guard.request(command,65536,"INVALID_SCREEN_STATUS"),StandardCharsets.UTF_8);
            // A display host older than this broker has no wake command: act as before.
            if(reply.equals("error: unsupported mirror command"))return;
            if(reply.startsWith("error: ")){
                String message=reply.substring(7);
                throw new IOException(message.startsWith("SCREEN_OFF")?message:"SCREEN_WAKE_FAILED: "+message);
            }
        }
    }
    private static PhoneGestureSession pointer(int display)throws IOException {return pointers.pointer(display);}
    private static List<PhoneGestureSession> snapshot(){return pointers.snapshot();}
    static {
        Executors.newSingleThreadScheduledExecutor(r->{Thread t=new Thread(r,"phone-touch-release");t.setDaemon(true);return t;})
            .scheduleWithFixedDelay(()->{for(PhoneGestureSession pointer:snapshot())try{pointer.expire();}catch(Exception e){android.util.Log.e("TakuPhoneTouch","Pointer release failed; ownership retained");}},250,250,TimeUnit.MILLISECONDS);
    }
    private static Object manager;
    private static Method inject,setDisplay;
    private static final java.util.concurrent.locks.ReentrantLock INPUT_INIT=new java.util.concurrent.locks.ReentrantLock();
    private static void initializeInput()throws Exception {try(CleanupWork.Held held=CleanupWork.lock(INPUT_INIT)){
        if(manager!=null)return;
        Class<?> type=Class.forName("android.hardware.input.InputManagerGlobal");
        manager=type.getMethod("getInstance").invoke(null);
        inject=type.getMethod("injectInputEvent",InputEvent.class,int.class);
        setDisplay=InputEvent.class.getMethod("setDisplayId",int.class);
    }}
    private static void inject(int display,long downAt,long at,String phase,int x,int y,float pressure) throws Exception {
        initializeInput();
        int action=switch(phase){case "DOWN"->MotionEvent.ACTION_DOWN;case "MOVE"->MotionEvent.ACTION_MOVE;case "UP"->MotionEvent.ACTION_UP;default->MotionEvent.ACTION_CANCEL;};
        MotionEvent event=MotionEvent.obtain(downAt,at,action,x,y,pressure,1f,0,1f,1f,0,0);
        try {
            event.setSource(InputDevice.SOURCE_TOUCHSCREEN);setDisplay.invoke(event,display);
            if(!Boolean.TRUE.equals(inject.invoke(manager,event,2)))throw new IOException("The system rejected the independent-screen touch");
        } finally { event.recycle(); }
    }
    private static String owner(JSONObject call) throws Exception {
        String thread=call.optString("threadId"),turn=call.optString("turnId");
        if(!thread.matches("[a-f0-9-]{36}") || !turn.matches("[a-f0-9-]{36}"))throw new IOException("Current task and execution turn are missing");
        return thread+"\n"+turn;
    }
    static JSONObject touch(JSONObject call,int display,JSONObject args) throws Exception {
        return guarded(display,()->{
            PhoneGestureSession pointer=pointer(display);
            pointer.touch(owner(call),display,args.getString("phase"),PhoneGestureSession.integer(args,"x"),PhoneGestureSession.integer(args,"y"));
            return state(display);
        });
    }
    static JSONObject swipe(JSONObject call,int display,PhoneSwipe swipe,PhoneActionObservation observation) throws Exception {
        String owner=owner(call);
        return guarded(display,observation==null?null:observation.deadline(),()->{
            swipe.dispatch(pointer(display),owner,display,SystemClock::uptimeMillis,observation);
            return state(display);
        });
    }
    static JSONObject state(int display) throws Exception {
        PhoneGestureSession.State state=pointer(display).state();
        JSONObject result=new JSONObject().put("held",state!=null).put("displayId",display).put("idleReleaseMs",PhoneGestureSession.HOLD_MS);
        if(state!=null)result.put("x",state.x()).put("y",state.y())
            .put("downTimeUptimeMs",state.downAt()).put("deadlineUptimeMs",state.expiresAt())
            .put("remainingMillis",Math.max(0,state.expiresAt()-SystemClock.uptimeMillis()));
        return result;
    }
    static void requireIdle(int display) throws Exception {pointer(display).requireIdle();}
    static void requireIdle() throws Exception {for(PhoneGestureSession pointer:snapshot())pointer.requireIdle();}
    static void startTurn(String thread,String turn) {pointers.startOwner(thread+"\n"+turn);}
    static void endTurn(String thread,String turn) {try{pointers.endOwner(thread+"\n"+turn);}catch(Exception e){android.util.Log.e("TakuPhoneTouch","Turn ended but pointer release failed; retrying on timeout");}}
    static void releaseTurn(String thread,String turn) {for(PhoneGestureSession pointer:snapshot())try{pointer.cancelOwner(thread+"\n"+turn);}catch(Exception e){android.util.Log.e("TakuPhoneTouch","Pointer release failed; retrying on timeout");}}
    static void cancelThread(String thread) {for(PhoneGestureSession pointer:snapshot())try{pointer.cancelThread(thread);}catch(Exception e){android.util.Log.e("TakuPhoneTouch","Turn ended but pointer release failed; retrying on timeout");}}
    static void cancelThreadChecked(String thread) throws Exception {
        Exception first=null;
        for(PhoneGestureSession pointer:snapshot())try{pointer.cancelThread(thread);}
        catch(Exception error){if(first==null)first=error;else first.addSuppressed(error);}
        if(first!=null)throw first;
    }
    static void cancelAll() {try{pointers.close();}catch(Exception e){android.util.Log.e("TakuPhoneTouch","Runtime ended but pointer release failed; retrying on timeout");}}
}
