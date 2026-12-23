#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
python3 - "$JDK/bin" "$ANDROID_JAR" <<'PY'
from pathlib import Path
import subprocess, sys, tempfile, xml.etree.ElementTree as ET

jdk, android = sys.argv[1:]
src = Path("system/assistant/src/org/agentos/assistant")
tests = Path("system/assistant/tests/song-mic")
ns = "{http://schemas.android.com/apk/res/android}"
manifest = ET.parse("system/assistant/AndroidManifest.xml")
activity, = [e for e in manifest.findall("application/activity") if e.get(ns + "name") == ".SongRecognitionActivity"]
assert activity.get(ns + "exported") == "false" and not activity.get(ns + "process")
for locale, required in [("values", ("audio clip", "3 credits")), ("values-zh", ("音频", "3 积分"))]:
    strings = ET.parse(f"system/assistant/res/{locale}/song_recognition.xml")
    disclosure = strings.findtext("string[@name='song_disclosure']")
    assert all(part in disclosure for part in ("Taku", "RapidAPI", "Shazam Core", *required)), locale
    consent = strings.findtext("string[@name='song_file']")
    assert all(part in consent for part in (("first", "temporarily", "entire file") if locale == "values"
                                          else ("开头", "临时", "完整内容"))), locale
    attachment = strings.findtext("string[@name='song_attachment']")
    assert all(part in attachment for part in (("first", "temporarily", "full file", "verify") if locale == "values"
                                               else ("开头", "临时", "完整文件", "核对"))), locale
    info = strings.findtext("string[@name='song_attachment_info']")
    assert "%1$s" in info and "%2$d" in info and required[1] in info, locale
    for source in ("song_ambient", "song_file", "song_attachment"):
        assert "%1$d" in strings.findtext(f"string[@name='{source}']"), (locale, source)
service, = [e for e in manifest.findall("application/service") if e.get(ns + "name") == ".SongMicCaptureService"]
assert service.get(ns + "exported") == "false" and service.get(ns + "foregroundServiceType") == "microphone"
assert not service.get(ns + "process"), "capture requests and service must share a process"
required = {"RECORD_AUDIO", "FOREGROUND_SERVICE", "FOREGROUND_SERVICE_MICROPHONE", "POST_NOTIFICATIONS"}
assert {"android.permission." + name for name in required} <= {e.get(ns + "name") for e in manifest.findall("uses-permission")}
with tempfile.TemporaryDirectory(prefix="song-mic-host-") as out:
    stubs = tests / "org/agentos/assistant"
    # Compile production code against real framework signatures, then substitute deterministic doubles.
    javac = [f"{jdk}/javac", "--release", "17", "-d", out]
    subprocess.run([*javac, "-cp", android, src / "SongFailure.java", src / "SongAudioPcm.java",
                    stubs / "AudioSessionBridge.java", stubs / "R.java", *sorted(src.glob("SongMic*.java"))], check=True)
    cp = f"{out}:{android}"
    subprocess.run([*javac, "-cp", cp, stubs / "SongMicTest.java", *sorted((tests / "android").rglob("*.java"))], check=True)
    subprocess.run([f"{jdk}/java", "-cp", cp, "org.agentos.assistant.SongMicTest"], check=True, timeout=25)
PY
