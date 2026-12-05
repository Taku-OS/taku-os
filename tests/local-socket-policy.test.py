#!/usr/bin/env python3
"""Run the component-local policy methods on the JVM without Android services."""
import os
import re
import subprocess
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


def java_gate(path, binding):
    source = (ROOT / path).read_text()
    binding(source)
    return re.search(r"    static boolean isCallerAuthorized\(.*?\n    }", source, re.S)[0]


def display_binding(source):
    # Comments and string literals must not satisfy the executable-code check.
    code = re.sub(r'"(?:\\.|[^"\\])*"|//[^\n]*|/\*.*?\*/', " ", source, flags=re.S)
    method = re.search(r"    private static void startServer\(.*?\n    }", code, re.S)
    assert method, "Display startServer method is missing"
    body = re.sub(r"\s+", "", method[0])
    # Require filesystem-socket binding plus the complete accept -> peer-UID check ->
    # close/continue -> dispatch sequence in the live loop.
    assert "LocalSocketAddress.Namespace.FILESYSTEM" in body, "Display must bind a filesystem socket"
    assert "server=newLocalServerSocket(raw.getFileDescriptor());" in body, "Display must wrap the bound filesystem socket"
    expected_loop = (
        "Threadaccept=newThread(()->{"
        "while(running){try{"
        "LocalSocketclient=server.accept();"
        "intuid=client.getPeerCredentials().getUid();"
        "if(!isCallerAuthorized(uid)){"
        "client.close();continue;}"
        "Threadworker=newThread(()->serve(client,handler,shutdown),);"
        "worker.setDaemon(true);worker.start();"
    )
    assert expected_loop in body, "Display must reject and close unauthorized peers before dispatch"
    assert body.count("server.accept()") == 1, "Unexpected Display accept path"
    assert body.count("serve(") == 1, "Unexpected Display serve path"
    assert body.count("newThread(") == 2, "Unexpected Display worker path"


def plugins_binding(source):
    assert "if (!isCallerAuthorized(peerUid, AndroidServer::hasRootPermission))" in source, \
        "Policy is no longer wired into AndroidServer"


def check_display_binding_regressions():
    # A fixed fixture keeps mutation setup independent of production formatting.
    source = '''    private static void startServer(Handler handler, Runnable shutdown) throws IOException {
        LocalSocket raw = new LocalSocket(LocalSocket.SOCKET_STREAM);
        raw.bind(new LocalSocketAddress(slot.socketFile.getPath(), LocalSocketAddress.Namespace.FILESYSTEM));
        server = new LocalServerSocket(raw.getFileDescriptor());
        Thread accept = new Thread(() -> {
            while (running) { try {
                LocalSocket client = server.accept();
                int uid = client.getPeerCredentials().getUid();
                if (!isCallerAuthorized(uid)) {
                    client.close();
                    continue;
                }
                Thread worker = new Thread(() -> serve(client, handler, shutdown), "mirror-client");
                worker.setDaemon(true); worker.start();
            } catch (IOException ignored) {} }
        }, "mirror-server");
        accept.setDaemon(true); accept.start();
    }'''
    display_binding(source)
    # Layout changes and explanatory comments are harmless.
    display_binding(source.replace("client.close();", "client . close ( ) ; // denied peer"))
    mutations = {
        "missing close": ("client.close();", ""),
        "missing continue": ("continue;", ""),
        "wrong UID": ("client.getPeerCredentials().getUid()", "1000"),
        "inverted gate": ("if (!isCallerAuthorized", "if (isCallerAuthorized"),
        "commented gate": (
            "if (!isCallerAuthorized(uid))",
            "// if (!isCallerAuthorized(uid))",
        ),
        "serve before gate": ("LocalSocket client = server.accept();",
                              "LocalSocket client = server.accept(); serve(client, handler, shutdown);"),
        "worker before gate": ("LocalSocket client = server.accept();",
                               "LocalSocket client = server.accept();"
                               "new Thread(() -> serve(client, handler, shutdown)).start();"),
        "dead gate": ("if (!isCallerAuthorized", "if (false && !isCallerAuthorized"),
    }
    for name, (old, new) in mutations.items():
        assert old in source, f"Mutation fixture is stale: {name}"
        try:
            display_binding(source.replace(old, new))
        except AssertionError:
            continue
        raise AssertionError(f"Display wiring check accepted {name}")
    print(f"Display wiring checks rejected {len(mutations)} unsafe mutations")


check_display_binding_regressions()
display = java_gate(
    "system/display/src/org/agentos/lab/VirtualDisplayHost.java",
    display_binding,
)
plugins = java_gate(
    "system/plugins/android/org/taku/plugins/host/AndroidServer.java",
    plugins_binding,
)
audio = (ROOT / "system/audio-engine/src/org/agentos/audio/AudioSocket.kt").read_text()
assert 'LocalServerSocket("taku-audio-engine")' not in audio, "AudioSocket must not bind an abstract socket"
assert "if (closed.get() || !isCallerAuthorized(uid))" in audio, "AudioSocket attach gate missing"
audio_provider = (ROOT / "system/audio-engine/src/org/agentos/audio/AudioOpenAccessProvider.kt").read_text()
assert "if (!AudioSocket.isCallerAuthorized(callerUid))" in audio_provider, "AudioOpenAccessProvider openFile gate missing"
audio_gate = re.search(r"fun isCallerAuthorized\(uid: Int\): Boolean = ([^\n]+)", audio)[1]

display_source = (ROOT / "system/display/src/org/agentos/lab/VirtualDisplayHost.java").read_text()
assert "LocalSocketAddress.Namespace.FILESYSTEM" in display_source, "VirtualDisplayHost must bind a filesystem socket"
assert "new LocalServerSocket(SOCKET)" not in display_source, "VirtualDisplayHost must not bind an abstract socket"

token_server = (ROOT / "system/assistant/src/org/agentos/assistant/TakuAccountTokenServer.java").read_text()
assert "LocalSocketAddress.Namespace.FILESYSTEM" in token_server, "TakuAccountTokenServer must bind a filesystem socket"
assert "new LocalServerSocket(SOCKET_NAME)" not in token_server, "TakuAccountTokenServer must not bind an abstract socket"

with tempfile.TemporaryDirectory(prefix="taku-socket-policy-") as directory:
    root = Path(directory)
    (root / "SocketPolicyTest.java").write_text("""
public class SocketPolicyTest {
    static class Display {
""" + display + """
    }
    static class Plugins {
""" + plugins + """
    }
    public static void main(String[] args) {
        for (int uid : new int[]{0, 1000, 2000}) {
            if (!Display.isCallerAuthorized(uid)) throw new AssertionError("Display " + uid);
            if (!Plugins.isCallerAuthorized(uid, ignored -> {
                throw new AssertionError("Privileged Plugins caller queried provider");
            })) throw new AssertionError("Plugins " + uid);
        }
        for (int uid : new int[]{-1, 1001, 9999, 10000, 110042}) {
            if (Display.isCallerAuthorized(uid)) throw new AssertionError("Display " + uid);
            if (Plugins.isCallerAuthorized(uid, ignored -> false)) throw new AssertionError("Plugins " + uid);
        }
        if (Plugins.isCallerAuthorized(9999, ignored -> {
            throw new AssertionError("Non-app Plugins caller queried provider");
        })) throw new AssertionError("Unexpected system caller");
        for (int grantedUid : new int[]{10000, 110042}) {
            if (!Plugins.isCallerAuthorized(grantedUid, uid -> uid == grantedUid)) {
                throw new AssertionError("Plugins denied granted app " + grantedUid);
            }
        }
        System.out.println("Display and Plugins socket policy tests passed");
    }
}
""")
    (root / "AudioSocketPolicyTest.kt").write_text("fun isCallerAuthorized(uid: Int): Boolean = (" + audio_gate + ")\n" + """

fun main() {
    for (uid in listOf(0, 2000)) check(isCallerAuthorized(uid)) { "Audio denied UID $uid" }
    for (uid in listOf(-1, 1000, 1001, 9999, 10000, 110042)) check(!isCallerAuthorized(uid)) {
        "Audio allowed UID $uid"
    }
    println("AudioSocket policy tests passed")
}
""")
    subprocess.run(
        ["bash", "-ec", '''
source scripts/android-env.sh
source scripts/compile-jvm.sh
compile_jvm "$1/classes" "" "$1/SocketPolicyTest.java" "$1/AudioSocketPolicyTest.kt"
"$JDK/bin/java" -cp "$1/classes" SocketPolicyTest
"$JDK/bin/java" -cp "$1/classes:$KOTLIN_LIB/kotlin-stdlib.jar" AudioSocketPolicyTestKt
''', "socket-policy", directory],
        cwd=ROOT, env=os.environ, check=True,
    )
