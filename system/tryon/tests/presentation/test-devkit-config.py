#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Offline host contract test for XMax defaults, DevKit/BYOK resolution, and Vidu/DevKit error codes."""
from pathlib import Path
import os, subprocess, tempfile

MODULE = Path(__file__).resolve().parents[2]
SRC = MODULE / "app/src/org/taku/tryon/realtime"
TEST = MODULE / "tests/host/realtime/TryOnDevkitConfigTest.java"

SHIMS = {
    "android/content/Context.java": """package android.content;
public class Context {
    public static final int MODE_PRIVATE = 0;
    public SharedPreferences getSharedPreferences(String name, int mode) { return new SharedPreferences(); }
}
""",
    "android/content/SharedPreferences.java": """package android.content;
public class SharedPreferences {
    public String getString(String k, String d) { return d; }
    public Editor edit() { return new Editor(); }
    public static class Editor {
        public Editor putString(String k, String v) { return this; }
        public boolean commit() { return true; }
    }
}
""",
    "org/taku/tryon/data/FalKeyStore.java": """package org.taku.tryon.data;
import android.content.Context;
public class FalKeyStore {
    public static boolean key, matte;
    boolean forMatte;
    public FalKeyStore(Context c) {}
    public static FalKeyStore forMatting(Context c) { FalKeyStore store=new FalKeyStore(c); store.forMatte=true; return store; }
    public boolean hasKey() { return forMatte ? matte : key; }
}
""",
    "org/taku/tryon/data/XmaxKeyStore.java": """package org.taku.tryon.data;
import android.content.Context;
public class XmaxKeyStore {
    public XmaxKeyStore(Context c) {}
    public boolean hasKey() { return false; }
}
""",
    "org/taku/tryon/data/ViduKeyStore.java": """package org.taku.tryon.data;
import android.content.Context;
public class ViduKeyStore {
    public ViduKeyStore(Context c) {}
    public boolean hasKey() { return false; }
}
""",
    "org/taku/tryon/realtime/TryOnDevkitClient.java": """package org.taku.tryon.realtime;
import android.content.Context;
final class TryOnDevkitClient {
    static Boolean status;
    static Boolean signInStatus(Context c) { return status; }
    static boolean isSignedIn(Context c) { return Boolean.TRUE.equals(status); }
}
""",
}

home = os.environ.get("JAVA_HOME")
javac = str(Path(home) / "bin/javac") if home else "javac"
java = str(Path(home) / "bin/java") if home else "java"

with tempfile.TemporaryDirectory(prefix="tryon-devkit-config-") as work:
    root = Path(work)
    files = [SRC / "RealtimeCallConfiguration.java", SRC / "CallTryOnFailures.java", TEST]
    for rel, content in SHIMS.items():
        path = root / rel
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(content, encoding="utf-8")
        files.append(path)
    subprocess.run([javac, "--release", "17", "-encoding", "UTF-8", "-d", work, *[str(f) for f in files]], check=True, timeout=30)
    subprocess.run([java, "-cp", work, "org.taku.tryon.realtime.TryOnDevkitConfigTest"], check=True, timeout=15)
