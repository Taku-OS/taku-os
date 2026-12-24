#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Run the Android summary formatter against fixed transport measurements without an SDK or network."""
import os
from pathlib import Path
import subprocess
import tempfile

SOURCE = Path(__file__).resolve().parents[2] / 'app/src/org/taku/tryon/realtime/VideoDiagnosticSummary.java'
JDK = Path(os.environ['JAVA_HOME']) / 'bin' if os.environ.get('JAVA_HOME') else Path()

JSON = '''package org.json;
public final class JSONObject {
    private final java.util.Map<String, Object> fields = new java.util.HashMap<>();
    public JSONObject put(String key, Object value) { fields.put(key, value); return this; }
    public Object opt(String key) { return fields.get(key); }
    public boolean has(String key) { return fields.containsKey(key); }
    public JSONObject optJSONObject(String key) { return opt(key) instanceof JSONObject obj ? obj : null; }
    public int optInt(String key) { return opt(key) instanceof Number n ? n.intValue() : 0; }
}'''

TEST = '''package org.taku.tryon.realtime;
import org.json.JSONObject;
public class VideoDiagnosticSummaryTest {
    public static void main(String[] args) {
        JSONObject root = new JSONObject();
        assert VideoDiagnosticSummary.text(root).equals("No measured video yet.");
        JSONObject rtc = new JSONObject().put("agoraSentBitrateKbps", 612).put("agoraReceivedBitrateKbps", 1003)
                .put("agoraSentFps", 14).put("agoraDecoderFps", 23).put("agoraRendererFps", 0)
                .put("inputWidth", 480).put("inputHeight", 640)
                .put("remoteDecodedWidth", 720).put("remoteDecodedHeight", 1280);
        String xmax = VideoDiagnosticSummary.text(root.put("provider", "xmax").put("rtc", rtc));
        assert xmax.contains("Upload bitrate: 612 kbit/s") && xmax.contains("Return bitrate: 1003 kbit/s");
        assert xmax.contains("Upload frame rate: 14 fps") && xmax.contains("Decoder frame rate: 23 fps");
        assert !xmax.contains("0 fps") && !xmax.contains("Not measured");
        assert xmax.contains("Camera input: 480 × 640") && xmax.contains("Decoded return: 720 × 1280");
        assert !xmax.contains("Encoded upload") && !xmax.contains("Local return image");
        rtc.put("outputWidth", 540).put("outputHeight", 960);
        assert VideoDiagnosticSummary.text(root).contains("Local return image: 540 × 960");

        rtc = new JSONObject().put("sentVideoBitrateBps", 678000.0).put("receivedVideoBitrateBps", 0L)
                .put("videoBitrateIntervalMs", 1500).put("sentVideoWidth", 640).put("sentVideoHeight", 480);
        String rtcText = VideoDiagnosticSummary.text(root.put("provider", "lucy").put("rtc", rtc));
        assert rtcText.contains("Encoded upload: 640 × 480") && rtcText.contains("Measured interval: 1.5 seconds");
        assert rtcText.contains("Upload bitrate: 678 kbit/s") && rtcText.contains("Return bitrate: 0 kbit/s");
        assert !rtcText.contains("fps");

        rtc = new JSONObject().put("sentVideoBitrateBps", Double.NaN).put("agoraSentBitrateKbps", 0)
                .put("agoraReceivedBitrateKbps", -1).put("videoBitrateIntervalMs", Double.POSITIVE_INFINITY)
                .put("agoraSentFps", 0).put("agoraDecoderFps", "private-value").put("token", "private-value");
        String partial = VideoDiagnosticSummary.text(root.put("provider", "xmax").put("rtc", rtc));
        assert partial.contains("Upload bitrate: 0 kbit/s") && partial.contains("Return bitrate: Not measured");
        assert partial.contains("Upload frame rate: 0 fps") && !partial.contains("Decoder frame rate");
        assert !partial.contains("Measured interval") && !partial.contains("private-value");
        System.out.println("Video diagnostics: Agora and WebRTC rates, absent, zero and invalid samples passed");
    }
}'''

with tempfile.TemporaryDirectory() as tmp:
    out = Path(tmp)
    (out / 'JSONObject.java').write_text(JSON)
    (out / 'VideoDiagnosticSummaryTest.java').write_text(TEST)
    subprocess.run([JDK / 'javac', '--release', '17', '-encoding', 'UTF-8', '-d', out, SOURCE,
                    out / 'JSONObject.java', out / 'VideoDiagnosticSummaryTest.java'], check=True)
    subprocess.run([JDK / 'java', '-ea', '-cp', out, 'org.taku.tryon.realtime.VideoDiagnosticSummaryTest'], check=True)
