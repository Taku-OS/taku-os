package org.taku.tryon.realtime;

import android.content.*;
import android.hardware.display.DisplayManager;
import android.graphics.Rect;
import android.graphics.Region;
import android.os.*;
import android.view.*;
import android.widget.FrameLayout;
import java.util.function.Consumer;

/** The system owns the island window; this process retains the same camera/video View tree. */
public final class SystemIslandHost {
    /** Isolated in-Activity fixtures never bind to the real system window. */
    public interface LocalOnly {}
    public static boolean localOnly(Context c){
        while(c!=null){if(c instanceof LocalOnly)return true;if(!(c instanceof ContextWrapper))break;Context next=((ContextWrapper)c).getBaseContext();if(next==c)break;c=next;}return false;
    }
    private static final int OPEN=1,SURFACE=2,LAYOUT=3,CLOSE=4,READY=10,ERROR=11;
    private final Context context;private final View root;private final Runnable ready;private final Consumer<String> failure;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final Messenger inbox=new Messenger(new Handler(Looper.getMainLooper(),this::receive));
    private final WindowManager.LayoutParams latest=new WindowManager.LayoutParams();
    private Messenger remote;private SurfaceControlViewHost embedded;private boolean bound,closed,opening;
    private int embeddedWidth,embeddedHeight;
    private FrameLayout stage;private Context displayContext;
    private final Rect touchBounds=new Rect();
    private final Runnable timeout=()->fail("system_island_timeout");
    private final ServiceConnection connection=new ServiceConnection(){
        @Override public void onServiceConnected(ComponentName name,IBinder service){if(closed)return;remote=new Messenger(service);send(OPEN,geometry());}
        @Override public void onServiceDisconnected(ComponentName name){fail("system_island_disconnected");}
        @Override public void onBindingDied(ComponentName name){fail("system_island_binding_died");}
        @Override public void onNullBinding(ComponentName name){fail("system_island_unavailable");}
    };
    public SystemIslandHost(Context context,View root,Runnable ready,Consumer<String> failure){
        this.context=context;this.root=root;this.ready=ready;this.failure=failure;
    }
    public void attach(WindowManager.LayoutParams params){
        if(closed||opening)return;opening=true;latest.copyFrom(params);
        try{
            Intent intent=new Intent().setComponent(new ComponentName("org.agentos.assistant","org.agentos.surfaces.IslandViewHostService"));
            bound=context.bindService(intent,connection,Context.BIND_AUTO_CREATE);
            if(!bound){fail("system_island_unavailable");return;}
            main.postDelayed(timeout,5000);
        }catch(RuntimeException error){fail("system_island_bind: "+error.getClass().getSimpleName());}
    }
    public void update(WindowManager.LayoutParams params){
        if(closed)return;latest.copyFrom(params);
        if(embedded!=null)place();
        if(remote!=null)send(LAYOUT,geometry());
    }
    private void place(){
        Rect display=displayContext.getSystemService(WindowManager.class).getMaximumWindowMetrics().getBounds();
        if(display.width()!=embeddedWidth||display.height()!=embeddedHeight){embeddedWidth=display.width();embeddedHeight=display.height();embedded.relayout(embeddedWidth,embeddedHeight);}
        int w=Math.max(1,Math.min(embeddedWidth,latest.width)),h=Math.max(1,Math.min(embeddedHeight,latest.height));
        int x=Math.max(0,Math.min(embeddedWidth-w,latest.x)),y=Math.max(0,Math.min(embeddedHeight-h,latest.y));
        FrameLayout.LayoutParams p=new FrameLayout.LayoutParams(w,h,Gravity.TOP|Gravity.LEFT);p.leftMargin=x;p.topMargin=y;root.setLayoutParams(p);
        touchBounds.set(x,y,x+w,y+h);applyTouchRegion();
    }
    private void applyTouchRegion(){
        AttachedSurfaceControl control=stage.getRootSurfaceControl();
        if(control!=null)control.setTouchableRegion(latest.alpha<=0||(latest.flags&WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)!=0?new Region():new Region(touchBounds));
    }
    private Bundle geometry(){Bundle b=new Bundle();b.putInt("x",latest.x);b.putInt("y",latest.y);b.putInt("width",Math.max(1,latest.width));b.putInt("height",Math.max(1,latest.height));b.putFloat("alpha",latest.alpha);b.putBoolean("hidden",(latest.flags&WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)!=0);return b;}
    private boolean receive(Message m){
        if(closed)return true;
        if(m.what==ERROR){fail(m.getData().getString("error","system_island_error"));return true;}
        if(m.what!=READY||embedded!=null)return true;
        try{
            IBinder token=m.getData().getBinder("token");Display display=context.getSystemService(DisplayManager.class).getDisplay(m.getData().getInt("display",Display.DEFAULT_DISPLAY));
            if(token==null||display==null)throw new IllegalStateException("missing_host_display");
            displayContext=context.createDisplayContext(display);
            embedded=new SurfaceControlViewHost(displayContext,display,token);
            Rect bounds=displayContext.getSystemService(WindowManager.class).getMaximumWindowMetrics().getBounds();
            embeddedWidth=bounds.width();embeddedHeight=bounds.height();
            stage=new FrameLayout(displayContext){
                @Override protected void onAttachedToWindow(){super.onAttachedToWindow();applyTouchRegion();}
                @Override protected void onLayout(boolean changed,int left,int top,int right,int bottom){super.onLayout(changed,left,top,right,bottom);applyTouchRegion();}
            };stage.setClipChildren(true);stage.addView(root);
            embedded.setView(stage,embeddedWidth,embeddedHeight);place();
            SurfaceControlViewHost.SurfacePackage surface=embedded.getSurfacePackage();
            if(surface==null)throw new IllegalStateException("missing_child_surface");
            try{Bundle b=new Bundle();b.putParcelable("surface",surface);send(SURFACE,b);}finally{surface.release();}
            main.removeCallbacks(timeout);if(!closed)ready.run();
        }catch(RuntimeException error){fail("system_island_attach: "+error.getClass().getSimpleName()+": "+error.getMessage());}
        return true;
    }
    private void send(int what,Bundle data){if(remote==null)return;try{Message m=Message.obtain(null,what);m.replyTo=inbox;m.setData(data);remote.send(m);}catch(RemoteException error){fail("system_island_connection_lost");}}
    private void fail(String error){if(closed)return;close();failure.accept(error);}
    public void close(){
        if(closed)return;closed=true;main.removeCallbacks(timeout);
        if(remote!=null){try{Message m=Message.obtain(null,CLOSE);m.replyTo=inbox;remote.send(m);}catch(RemoteException ignored){}remote=null;}
        if(embedded!=null){embedded.release();embedded=null;}
        if(bound){bound=false;try{context.unbindService(connection);}catch(IllegalArgumentException ignored){}}
    }
}
