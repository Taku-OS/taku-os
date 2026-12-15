package android.view.accessibility;
public final class AccessibilityWindowInfo {
 public static final int TYPE_APPLICATION=1;
 public int display=7,type=TYPE_APPLICATION; public AccessibilityNodeInfo root;
 public AccessibilityWindowInfo(AccessibilityNodeInfo root){this.root=root;}
 public int getDisplayId(){return display;} public int getType(){return type;}
 public AccessibilityNodeInfo getRoot(){return root;}
}
