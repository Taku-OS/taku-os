package org.agentos.assistant;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

final class TaskRequests {
    static volatile java.util.function.BiConsumer<File,String> beforeWrite;
    static org.json.JSONObject publishedOptions;
    /** The broker's answer to `thread/read`; a test that expects no broker call leaves it null. */
    static java.util.function.UnaryOperator<org.json.JSONObject> threadRead;
    /** The broker's refusal of `account/login/start`; null while no test expects a sign-in. */
    static String loginRefusal;
    static org.json.JSONObject control(String method, org.json.JSONObject params) throws java.io.IOException {
        if (loginRefusal != null && "account/login/start".equals(method)) throw new java.io.IOException(loginRefusal);
        if (threadRead == null || !"thread/read".equals(method)) throw new AssertionError(method);
        return threadRead.apply(params);
    }
    static String submit(String prompt, String foreground, android.graphics.Bitmap image, String thread,
                         org.json.JSONObject options, BeforePublish before) throws Exception {
        before.persist("123");
        publishedOptions = options;
        return "123";
    }
    static final class Refused extends java.io.IOException {
        private final String code;
        Refused(String code) { super(code); this.code = code; }
        String getCode() { return code; }
    }
    interface BeforePublish { void persist(String taskId) throws Exception; }
    static void write(File file, String value) throws java.io.IOException {
        java.util.function.BiConsumer<File,String> observer=beforeWrite;
        if(observer!=null)observer.accept(file,value);
        File temporary = new File(file.getPath() + ".tmp");
        Files.write(temporary.toPath(), value.getBytes(StandardCharsets.UTF_8));
        Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }
}
final class TaskRuntime {
    static final File ROOT = tasks();
    static final File TASKS = new File(ROOT, "tasks");
    static { TASKS.mkdirs(); }
    private static File tasks(){try{return Files.createTempDirectory("taku-gateway-host-tasks-").toFile();}catch(java.io.IOException failure){throw new ExceptionInInitializerError(failure);}}
}
