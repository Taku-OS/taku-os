package org.agentos.lab;
import android.view.accessibility.*;
import java.lang.reflect.*;
import java.io.IOException;
import java.util.*;
public final class PhoneTextInputSelectionTest {
 static int checks; static Method find;
 static AccessibilityNodeInfo editor(boolean focused){var n=new AccessibilityNodeInfo();n.editable=true;n.focused=focused;return n;}
 static AccessibilityWindowInfo window(AccessibilityNodeInfo... nodes){var root=new AccessibilityNodeInfo();root.clazz="android.webkit.WebView";for(var n:nodes)root.add(n);return new AccessibilityWindowInfo(root);}
 static AccessibilityNodeInfo select(boolean web,AccessibilityWindowInfo... windows)throws Exception{
  try{return (AccessibilityNodeInfo)find.invoke(null,7,Arrays.asList(windows),web);}catch(InvocationTargetException e){throw (Exception)e.getCause();}
 }
 static void check(boolean value){checks++;if(!value)throw new AssertionError();}
 static void rejects(String code,boolean web,AccessibilityWindowInfo... windows)throws Exception{
  try{select(web,windows);throw new AssertionError("Accepted "+code);}catch(IOException e){check(code.equals(e.getMessage()));}
 }
 public static void main(String[] args)throws Exception{
  find=PhoneTextInput.class.getDeclaredMethod("find",int.class,List.class,boolean.class);find.setAccessible(true);
  var n=editor(true);var good=window(n);check(select(true,good)==n);
  var other=new AccessibilityWindowInfo(null);other.display=0;check(select(true,other,good)==n);
  var system=new AccessibilityWindowInfo(null);system.type=2;check(select(true,system,good)==n);
  // An unknown application window must never permit a paste, even alongside a focused editor.
  rejects("BACKGROUND_WINDOW_UNAVAILABLE",true,new AccessibilityWindowInfo(null),good);
  rejects("BACKGROUND_WINDOW_UNAVAILABLE",true,good,new AccessibilityWindowInfo(null));
  rejects("BACKGROUND_WINDOW_UNAVAILABLE",false,good,new AccessibilityWindowInfo(null));
  rejects("BACKGROUND_WINDOW_UNAVAILABLE",true,new AccessibilityWindowInfo(null));
  rejects("AMBIGUOUS_BACKGROUND_INPUT",true,good,window(editor(true)));
  check(select(true,window(editor(false)))==null);
  n.password=true;check(select(true,good)==null);n.password=false;
  n.visible=false;check(select(true,good)==null);n.visible=true;
  n.enabled=false;check(select(true,good)==null);n.enabled=true;
  good.root.clazz="NativeContainer";check(select(true,good)==null);check(select(false,good)==n);
  n.focused=false;check(select(false,good)==n);
  rejects("AMBIGUOUS_BACKGROUND_INPUT",false,window(editor(false),editor(false)));
  // A large native screen (OpenTable's search, TAKU-583 P1·04): its focused field is found without walking the tree.
  var large=window();for(int i=0;i<3000;i++)large.root.add(new AccessibilityNodeInfo());
  var field=editor(true);large.root.add(field);
  check(select(false,large)==field);
  var wide=window();for(int i=0;i<600;i++)wide.root.add(new AccessibilityNodeInfo());
  var lone=editor(false);wide.root.add(lone);
  check(select(false,wide)==lone);
  rejects("AMBIGUOUS_BACKGROUND_INPUT",false,window(editor(true)),window(editor(true)));
  var huge=window();for(int i=0;i<=PhoneTextInput.MAX_NODES;i++)huge.root.add(new AccessibilityNodeInfo());
  rejects("BACKGROUND_INPUT_TREE_LIMIT",true,huge);
  System.out.println("PhoneTextInputSelectionTest: "+checks+" checks passed");
 }
}
