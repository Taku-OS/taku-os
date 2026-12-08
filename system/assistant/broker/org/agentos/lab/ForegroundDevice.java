package org.agentos.lab;

import android.app.UiAutomation;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.InputEvent;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/** Android adapter. No accessibility reads or input happen before an authoritative WMS guard. */
final class ForegroundDevice {
    @FunctionalInterface interface Guard { void check() throws Exception; }
    static ForegroundSession.State state(JSONObject j)throws Exception {
        String code=j.getString("code");
        if(j.getInt("version")!=1)throw new IOException("FOREGROUND_FRAMEWORK_REQUIRED");
        if(!code.equals("OK"))throw new IOException(code);
        return new ForegroundSession.State(j.getInt("uid"),j.getInt("userId"),j.getString("packageName"),
                j.getString("activity"),j.getString("window")+"@"+j.getInt("left")+","+j.getInt("top"),j.getLong("keyEpoch"),j.getLong("focusEpoch"),
                j.getInt("width"),j.getInt("height"),j.getInt("rotation"),code);
    }
    static JSONObject system(String operation)throws Exception {
        JSONObject result=ForegroundPlatform.read(operation);
        state(result).requireSafe();return result;
    }

    /** One accessibility read of the application window that matches an authoritative WMS state. */
    static final class Tree implements AutoCloseable {
        final JSONArray rows=new JSONArray();
        final Map<String,AccessibilityNodeInfo> nodes=new LinkedHashMap<>();
        final List<AccessibilityWindowInfo> windows=new ArrayList<>();
        public void close(){for(var node:nodes.values())node.recycle();for(var window:windows)window.recycle();nodes.clear();windows.clear();}
    }
    static final class Snapshot implements AutoCloseable {
        final JSONObject system;
        final ForegroundSession.State state;
        final JSONArray tree;
        final Map<String,AccessibilityNodeInfo> nodes;
        private final Tree source;
        String png, imageHash, content;
        Snapshot(JSONObject value,Tree read)throws Exception {
            system=value;state=state(value);png=value.getString("png");imageHash=imageHash(png);
            source=read;tree=read.rows;nodes=read.nodes;
        }
        public void close(){source.close();}
    }
    /**
     * Screenshot and tree must describe the same page. The tree is read before and after the
     * screenshot under one unchanged WMS state (window, activity, UID, user, size, rotation,
     * key/focus epochs, lock/secure); an identical tree on both sides brackets the pixels.
     * Pixel-only motion (cursor, spinner, video) is tolerated; see ForegroundFrame.
     */
    static Snapshot capture(Guard guard)throws Exception {
        guard.check(); // Includes caller/turn, sensitive-app policy, lock, secure and display state.
        JSONObject before=system("state");
        ForegroundSession.State expected=state(before);
        try(Tree settled=tree(before,expected)) {
            guard.check();
            JSONObject shot=system("capture");
            if(!expected.equals(state(shot)))throw new IOException("FRAME_CHANGED");
            guard.check();
            Snapshot snapshot=new Snapshot(shot,tree(shot,expected));
            try {
                ForegroundFrame.requireSettled(expected,state(system("state")),settled.rows,snapshot.tree);
                guard.check();
                snapshot.content=ForegroundFrame.content(snapshot.imageHash,snapshot.tree);
                return snapshot;
            }catch(Exception failure){snapshot.close();throw failure;}
        }
    }
    private static Tree tree(JSONObject system,ForegroundSession.State state)throws Exception {
        Tree read=new Tree();
        try {
            UiAutomation ui=BrokerUiAutomation.get();
            var all=ui.getWindowsOnAllDisplays();
            List<AccessibilityWindowInfo> windows=all.get(0);
            // Recycle every returned display, not just the selected one.
            for(int i=0;i<all.size();i++)read.windows.addAll(all.valueAt(i));
            AccessibilityWindowInfo selected=null;
            if(windows!=null)for(var window:windows) {
                if(window.getType()!=AccessibilityWindowInfo.TYPE_APPLICATION)continue;
                Rect rect=new Rect();window.getBoundsInScreen(rect);
                if(rect.left!=system.getInt("left")||rect.top!=system.getInt("top")
                        ||rect.width()!=state.width()||rect.height()!=state.height())continue;
                AccessibilityNodeInfo root=window.getRoot();
                if(root==null)continue;
                boolean matches=state.app().contentEquals(root.getPackageName());root.recycle();
                if(matches&&(selected==null||window.getLayer()>selected.getLayer()))selected=window;
            }
            if(selected!=null) {
                AccessibilityNodeInfo root=selected.getRoot();
                if(root!=null)walk(read,root,"0",false,0);
            }
            return read;
        }catch(Exception failure){read.close();throw failure;}
    }
    private static void walk(Tree snapshot,AccessibilityNodeInfo node,String id,boolean inherited,int depth)throws Exception {
        if(snapshot.nodes.size()>=512||depth>50){node.recycle();throw new IOException("UI_TREE_LIMIT");}
        snapshot.nodes.put(id,node);
        boolean sensitive=inherited||node.isPassword()||node.isAccessibilityDataSensitive();
        Rect bounds=new Rect();node.getBoundsInScreen(bounds);
        JSONObject row=new JSONObject().put("id",id).put("class",value(node.getClassName()))
                .put("viewId",value(node.getViewIdResourceName()))
                .put("bounds",new JSONArray().put(bounds.left).put(bounds.top).put(bounds.right).put(bounds.bottom))
                .put("enabled",node.isEnabled()).put("visible",node.isVisibleToUser())
                .put("clickable",node.isClickable()).put("editable",node.isEditable())
                .put("focused",node.isFocused()).put("password",node.isPassword()).put("sensitive",sensitive)
                .put("scrollable",node.isScrollable()).put("checked",node.isChecked());
        if(!sensitive) {
            row.put("text",bounded(node.getText())).put("description",bounded(node.getContentDescription()));
        }
        snapshot.rows.put(row);
        for(int i=0;i<node.getChildCount();i++) {
            AccessibilityNodeInfo child=node.getChild(i);
            if(child!=null)walk(snapshot,child,id+"."+i,sensitive,depth+1);
        }
    }
    private static String value(CharSequence value){return value==null?"":value.toString();}
    private static String bounded(CharSequence value){String text=value(value);return text.substring(0,Math.min(1000,text.length()));}
    static String hash(String value)throws Exception {
        return hash(value.getBytes(StandardCharsets.UTF_8));
    }
    private static String imageHash(String base64)throws Exception {
        return hash(java.util.Base64.getDecoder().decode(base64));
    }
    private static String hash(byte[] input)throws Exception {
        byte[] bytes=MessageDigest.getInstance("SHA-256").digest(input);
        StringBuilder out=new StringBuilder();for(byte b:bytes)out.append(String.format("%02x",b&255));return out.toString();
    }
    static void inject(InputEvent event,int uid,Guard guard)throws Exception {
        guard.check();
        if(uid<10000)throw new IOException("INPUT_TARGET_PROTECTED");
        try {
            InputEvent.class.getMethod("setDisplayId",int.class).invoke(event,0);
            Class<?> type=Class.forName("android.hardware.input.InputManagerGlobal");
            Object manager=type.getMethod("getInstance").invoke(null);
            // No fallback to unrestricted injection, even on older builds.
            boolean accepted=(Boolean)type.getMethod("injectInputEvent",InputEvent.class,int.class,int.class)
                    .invoke(manager,event,2,uid);
            if(!accepted)throw new IOException("INPUT_TARGET_REJECTED");
        }finally{if(event instanceof MotionEvent motion)motion.recycle();}
    }
    static void touch(String action,JSONObject args,Snapshot snapshot,Guard guard)throws Exception {
        long down=SystemClock.uptimeMillis();
        int x=args.getInt("x"),y=args.getInt("y");
        coordinate(snapshot,x,y);
        int toX=action.equals("swipe")?args.getInt("toX"):x,toY=action.equals("swipe")?args.getInt("toY"):y;
        coordinate(snapshot,toX,toY);
        int duration=action.equals("swipe")?args.getInt("durationMs"):60;
        if(duration<50||duration>2000)throw new IOException("INVALID_DURATION");
        boolean downSent=false;
        try {
            motion(MotionEvent.ACTION_DOWN,down,x,y,snapshot.state.uid(),guard);downSent=true;
            if(action.equals("swipe"))for(int step=1;step<=12;step++) {
                Thread.sleep(Math.max(1,duration/12));
                motion(MotionEvent.ACTION_MOVE,down,x+(toX-x)*step/12,y+(toY-y)*step/12,snapshot.state.uid(),guard);
            }
            motion(MotionEvent.ACTION_UP,down,toX,toY,snapshot.state.uid(),guard);downSent=false;
        }finally {
            // Cancellation is still UID targeted. Never inject into a newly focused app for cleanup.
            if(downSent)try{motion(MotionEvent.ACTION_CANCEL,down,toX,toY,snapshot.state.uid(),()->{});}catch(Exception ignored){}
        }
    }
    private static void motion(int phase,long down,int x,int y,int uid,Guard guard)throws Exception {
        MotionEvent event=MotionEvent.obtain(down,SystemClock.uptimeMillis(),phase,x,y,phase==MotionEvent.ACTION_UP?0:1,1,0,1,1,0,0);
        event.setSource(InputDevice.SOURCE_TOUCHSCREEN);inject(event,uid,guard);
    }
    static void coordinate(Snapshot snapshot,int x,int y)throws Exception {
        int left=snapshot.system.getInt("left"),top=snapshot.system.getInt("top");
        if(x<left||x>=left+snapshot.state.width()||y<top||y>=top+snapshot.state.height())throw new IOException("INVALID_COORDINATE");
    }
    static void back(int uid,Guard guard)throws Exception {
        long down=SystemClock.uptimeMillis();boolean pressed=false;
        try {
            inject(new KeyEvent(down,down,KeyEvent.ACTION_DOWN,KeyEvent.KEYCODE_BACK,0),uid,guard);pressed=true;
            inject(new KeyEvent(down,SystemClock.uptimeMillis(),KeyEvent.ACTION_UP,KeyEvent.KEYCODE_BACK,0),uid,guard);pressed=false;
        }finally {
            // Release an interrupted key without completing the Back action in the old app.
            // As with gesture cancellation, cleanup remains targeted at the original UID.
            if(pressed)try{inject(KeyEvent.changeFlags(new KeyEvent(down,SystemClock.uptimeMillis(),
                    KeyEvent.ACTION_UP,KeyEvent.KEYCODE_BACK,0),KeyEvent.FLAG_CANCELED),uid,()->{});}
            catch(Exception ignored){}
        }
    }
    static void type(JSONObject args,Snapshot snapshot,Guard guard)throws Exception {
        String text=args.getString("text");if(text.length()>4000)throw new IOException("INVALID_TEXT");
        String id=args.getString("nodeId");AccessibilityNodeInfo node=snapshot.nodes.get(id);
        JSONObject row=null;for(int i=0;i<snapshot.tree.length();i++)if(snapshot.tree.getJSONObject(i).getString("id").equals(id))row=snapshot.tree.getJSONObject(i);
        if(node==null||row==null||row.getBoolean("sensitive")||!node.isFocused()||!node.isEditable()
                ||!node.isEnabled()||!node.isVisibleToUser())throw new IOException("EDITOR_UNVERIFIED");
        guard.check();
        Bundle values=new Bundle();values.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,text);
        if(!node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,values))throw new IOException("TEXT_ACTION_REJECTED");
        guard.check(); // Readback is another observation, and may race a lock or takeover.
        if(!node.refresh()||!text.contentEquals(node.getText()==null?"":node.getText()))throw new IOException("TEXT_READBACK_UNVERIFIED");
    }
    static JSONObject provider(String uri,String method,JSONObject args)throws Exception {
        JSONObject value=MemoryBridge.contentResult(command("/system/bin/content","call","--user","0","--uri",uri,"--method",method,"--arg",uri.equals(ForegroundControl.RECENTS)&&method.equals("open")?Integer.toString(args.getInt("taskId")):args.toString()));
        if(value==null||!value.optBoolean("ok"))throw new IOException("FOREGROUND_UI_UNAVAILABLE");
        return value.optJSONObject("result")==null?value:value.getJSONObject("result");
    }
    static String command(String... args)throws Exception { return ForegroundPlatform.command(args); }

}
