package org.agentos.lab;

import android.app.ActivityManager.RunningTaskInfo;
import android.app.TaskInfo;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.*;
import java.util.regex.*;

/** Android task state for workspace presentation and task lifecycle operations. */
interface PhoneTasks {
    /** id: the task number; packageName: the App the task was started for (its root activity). */
    record Task(int id, String packageName, int displayId) {}

    record AppActivity(int displayId, String packageName, String className) {}

    /**
     * Android dialogs that can be left as a task's base activity after the App itself closed:
     * permission prompts, install and uninstall confirmations, and the resolver and chooser
     * (AOSP and Google builds of each).
     */
    Set<String> SYSTEM_DIALOG_PACKAGES = Set.of("com.android.permissioncontroller",
            "com.google.android.permissioncontroller", "com.android.packageinstaller",
            "com.google.android.packageinstaller", "android", "com.android.intentresolver",
            "com.google.android.intentresolver");

    List<Task> list() throws Exception;

    List<AppActivity> appActivities() throws Exception;

    /**
     * An id Android no longer has is a no-op: removeTask only logs it and `am` still exits 0
     * (android16-release).
     */
    void remove(int id) throws Exception;

    PhoneTasks DEVICE =
            new PhoneTasks() {
                public List<Task> list() throws Exception {
                    return parse(TaskBroker.command("/system/bin/am", "stack", "list"));
                }

                public List<AppActivity> appActivities() throws Exception {
                    try {
                        return baseActivities();
                    } catch (ReflectiveOperationException | RuntimeException hiddenApiChanged) {
                        // getTasks is hidden; a platform that changes it still has `am stack list`.
                        return activities(TaskBroker.command("/system/bin/am", "stack", "list"));
                    }
                }

                private List<AppActivity> baseActivities() throws ReflectiveOperationException {
                    Object service = Class.forName("android.app.ActivityTaskManager")
                            .getMethod("getService").invoke(null);
                    Method getTasks = Class.forName("android.app.IActivityTaskManager")
                            .getMethod("getTasks", int.class, boolean.class, boolean.class, int.class);
                    Field displayId = TaskInfo.class.getField("displayId");
                    List<?> running = (List<?>) getTasks.invoke(service, Integer.MAX_VALUE, false, false, -1);
                    List<AppActivity> activities = new ArrayList<>();
                    for (Object entry : running) {
                        RunningTaskInfo task = (RunningTaskInfo) entry;
                        int display = displayId.getInt(task);
                        if (display > 0 && task.baseActivity != null) {
                            activities.add(new AppActivity(display, task.baseActivity.getPackageName(),
                                    task.baseActivity.getClassName()));
                        }
                    }
                    return activities;
                }

                public void remove(int id) throws Exception {
                    TaskBroker.command("/system/bin/am", "stack", "remove", Integer.toString(id));
                }
            };

    Pattern ROOT = Pattern.compile("^RootTask id=\\d+ .*\\bdisplayId=(-?\\d+)");
    Pattern CHILD = Pattern.compile("^\\s+taskId=(\\d+): (\\S+)");

    /**
     * Each display's tasks top to bottom (Android lists root tasks that way). Tasks without an App
     * are left out: Android names them "unknown" (split-screen containers on the main screen).
     */
    /** The fallback reads each task's root activity, as `am stack list` names it, off the main display. */
    static List<AppActivity> activities(String text) {
        List<AppActivity> out = new ArrayList<>();
        int display = -1;
        for (String line : text.split("\n")) {
            Matcher root = ROOT.matcher(line);
            if (root.find()) {
                display = Integer.parseInt(root.group(1));
                continue;
            }
            Matcher child = CHILD.matcher(line);
            if (display <= 0 || !child.find()) continue;
            String name = child.group(2);
            int slash = name.indexOf('/');
            if (slash <= 0 || slash == name.length() - 1) continue;
            String packageName = name.substring(0, slash), className = name.substring(slash + 1);
            out.add(new AppActivity(display, packageName,
                    className.startsWith(".") ? packageName + className : className));
        }
        return out;
    }

    static List<Task> parse(String text) {
        List<Task> out = new ArrayList<>();
        int display = -1;
        for (String line : text.split("\n")) {
            Matcher root = ROOT.matcher(line);
            if (root.find()) {
                display = Integer.parseInt(root.group(1));
                continue;
            }
            Matcher child = CHILD.matcher(line);
            if (!child.find() || child.group(2).equals("unknown")) continue;
            String name = child.group(2);
            int slash = name.indexOf('/');
            out.add(
                    new Task(
                            Integer.parseInt(child.group(1)),
                            slash < 0 ? name : name.substring(0, slash),
                            display));
        }
        return out;
    }
}
