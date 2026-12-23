package android.view.accessibility;
import java.util.*;
import android.os.Bundle;
public final class AccessibilityNodeInfo {
 public static final int ACTION_SET_TEXT=2097152,ACTION_PASTE=32768,FOCUS_INPUT=1;
 public static final String ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE="text";
 public boolean editable,visible=true,enabled=true,focused,password;
 public String clazz="View",text=""; public AccessibilityNodeInfo parent;
 public final List<AccessibilityNodeInfo> children=new ArrayList<>();
 public AccessibilityNodeInfo add(AccessibilityNodeInfo child){children.add(child);child.parent=this;return this;}
 public boolean isEditable(){return editable;} public boolean isVisibleToUser(){return visible;}
 public boolean isEnabled(){return enabled;} public boolean isFocused(){return focused;}
 public boolean isPassword(){return password;} public CharSequence getClassName(){return clazz;}
 public AccessibilityNodeInfo getParent(){return parent;} public int getChildCount(){return children.size();}
 public AccessibilityNodeInfo getChild(int i){return children.get(i);} public CharSequence getText(){return text;}
 /** The window's input focus: the first focused node, depth first, as one window has at most one. */
 public AccessibilityNodeInfo findFocus(int kind){if(focused)return this;for(AccessibilityNodeInfo child:children){AccessibilityNodeInfo found=child.findFocus(kind);if(found!=null)return found;}return null;}
 public boolean refresh(){return true;} public boolean performAction(int action){throw new AssertionError("Unexpected paste");}
 public boolean performAction(int action,Bundle args){throw new AssertionError("Unexpected input");}
}
