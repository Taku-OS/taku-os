#!/usr/bin/env python3
# SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
"""Execute production configuration/stream selection with real files and engine stubs.

Methods are extracted verbatim from EffectService.java. The host JVM exercises
cache publication, temporal-history reset and bounded stream ownership without
loading an Android VM or any model.
"""
import importlib.util
from pathlib import Path
import subprocess
import tempfile
import unittest

HERE = Path(__file__).resolve().parents[1]
ROOT = HERE.parents[2]


def production_member(source, signature):
    start = source.index(signature)
    body = source.index('{', start)
    depth = 1
    end = body + 1
    while depth:
        if source[end] == '{':
            depth += 1
        elif source[end] == '}':
            depth -= 1
        end += 1
    return source[start:end]


class ConfigurationGenerationTest(unittest.TestCase):
    def test_actual_cache_generation_stream_isolation_and_session_reset(self):
        source = (HERE / 'java/org/taku/camera/effect/EffectService.java').read_text()
        self.assertIn('configuration(-1);', source)
        self.assertIn('current = configuration(frame.generation);', source)
        preload = production_member(source, 'private void preloadConfiguration(File source, boolean staged) throws Exception {')
        prepared = production_member(source, 'private static final class PreparedConfiguration {')
        timing = production_member(source, 'private static final class PreloadTiming {')
        configuration = production_member(source, 'private Config configuration(long generation) throws Exception {')
        processor = production_member(source, 'private FrameProcessor processor(Frame frame, Config current) throws Exception {')
        stream = production_member(source, 'private static final class StreamEngine {')
        harness = r'''
import java.io.File;
import java.io.InputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.LinkOption;
import java.io.FileInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

public final class ConfigGenerationTest {
    static int preloadClockCalls;
    static final LutEngine.DiagnosticsClock TIMING_CLOCK=new LutEngine.DiagnosticsClock() {
        public long wallTimeNanos(){preloadClockCalls++;return System.nanoTime();}
        public long threadCpuTimeNanos(){preloadClockCalls++;return System.nanoTime();}
    };
    static final class CrtProfile { static final String CONFIG_KEY="crt_profile"; }
    static final class FilmPreset { static final String CONFIG_KEY="film_preset"; final String sha256=""; }
    final File configFile;
    final Object context = new Object();
    static final int SLOTS = 3;
    final LinkedHashMap<String, StreamEngine> engines = new LinkedHashMap<>(4, .75f, true);
    final ArrayDeque<FrameProcessor> idleProcessors = new ArrayDeque<>();
    final ArrayDeque<LutEngine> idleLutProcessors = new ArrayDeque<>();
    long nextStreamKey;
    long configModified = Long.MIN_VALUE;
    long configGeneration = Long.MIN_VALUE;
    volatile Config config;
    volatile PreparedConfiguration preparedConfiguration;
    Config stagedConfig;
    String loadedConfigDigest="",stagedConfigDigest="";
    Config load(long generation) throws Exception {
        if(config==null || generation!=configGeneration || configFile.lastModified()!=configModified) {
            preloadConfiguration(configFile,false); configModified=configFile.lastModified();
        }
        return configuration(generation);
    }
    static final class Log {
        static String preload;
        static void i(String tag,String text) { if(text.startsWith("{\"event\":\"configuration_load\""))preload=text; }
    }
    static final class LutAsset {
        final Object cube=new Object(); final String lutSha256="",recipeSha256=""; final int builderVersion=0;
        static String sha256(byte[] bytes) throws Exception {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        }
    }
    ConfigGenerationTest(File file) { configFile = file; }
    interface FrameProcessor {
        void close();
        void reset(long key, int rotation);
        void setBackground(int color, Object bitmap);
    }
    static final class MlKitEngine implements FrameProcessor {
        static int instances, closeCalls;
        final int id = ++instances;
        boolean closed;
        int backgroundUpdates, backgroundColor, resetChanges, rotation;
        long lastKey;
        MlKitEngine(Object context) { }
        @Override public void setBackground(int color, Object bitmap) {
            check(!closed, "cannot set background on a closed detector");
            backgroundUpdates++; backgroundColor=color;
        }
        @Override public void reset(long key, int value) {
            check(!closed, "cannot reuse a closed detector");
            if(lastKey!=key || rotation!=value) resetChanges++;
            lastKey=key; rotation=value;
        }
        @Override public void close() {
            check(!closed, "each detector must be closed exactly once");
            closed=true; closeCalls++;
        }
    }
    static final class Frame {
        final int cameraId, streamId, width, height, frameNumber;
        final long copiedNs;
        Frame(int camera, int stream, int w, int h, int number, long timestamp) {
            cameraId=camera; streamId=stream; width=w; height=h;
            frameNumber=number; copiedNs=timestamp;
        }
    }
    static final class WarmLut { static Object cube() { return new Object(); } }
    static final class LutEngine implements FrameProcessor {
        interface DiagnosticsClock {long wallTimeNanos();long threadCpuTimeNanos();}
        LutEngine(Object cube, float intensity) { }
        public void close() { }
        public void reset(long key, int rotation) { }
        public void setBackground(int color, Object bitmap) { }
        public void setIntensity(float intensity) { }
        public void setEffects(Object effects) { }
        public void setPreset(Object preset) { }
        public void setDiagnosticsClock(Object clock) { }
        public void setLut(Object cube) { }
        public boolean matchesDimensions(int width,int height) { return false; }
    }
    static final class Config {
        static int loads;
        static String blockedValue, rejectValue;
        static java.util.concurrent.CountDownLatch constructing, continueConstruction;
        final String mode, value, configSha256;
        final int color, modelRotation = 90;
        final float intensity = 1f;
        int rotationFor(int cameraId) { return modelRotation; }
        final LutAsset asset=new LutAsset();
        final Object effects=null;
        final FilmPreset preset=null;
        final boolean diagnosticTiming;
        final Object background = null;
        Config(Properties values, String digest) throws Exception {
            diagnosticTiming=Boolean.parseBoolean(values.getProperty("diagnostic_timing","false"));
            configSha256=digest;
            mode = values.getProperty("mode", "solid");
            value = values.getProperty("value");
            if (value == null || value.equals("invalid")) throw new IllegalArgumentException("invalid config");
            if (value.equals(rejectValue)) throw new AssertionError("staged configuration was reparsed");
            if (value.equals(blockedValue)) {
                constructing.countDown();
                if (!continueConstruction.await(5,java.util.concurrent.TimeUnit.SECONDS))
                    throw new AssertionError("constructor release timeout");
            }
            color=value.hashCode();
            loads++;
        }
        Config(Properties values,String digest,PreloadTiming timing) throws Exception {this(values,digest);}
    }
    /* PRODUCTION_PRELOAD_METHOD */
    /* PRODUCTION_PREPARED_CLASS */
    /* PRODUCTION_TIMING_CLASS */
    /* PRODUCTION_CONFIGURATION_METHOD */
    /* PRODUCTION_PROCESSOR_METHOD */
    /* PRODUCTION_STREAM_CLASS */
    static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
    static void write(Path file, String value, FileTime time) throws Exception {
        Files.writeString(file, "mode=solid\nvalue=" + value + "\n");
        Files.setLastModifiedTime(file, time);
        check(Files.getLastModifiedTime(file).toMillis() == time.toMillis(), "same mtime setup");
    }
    void poolIsBounded() {
        Set<FrameProcessor> owned=Collections.newSetFromMap(new IdentityHashMap<>());
        for(StreamEngine stream:engines.values()) check(owned.add(stream.processor),"active streams cannot share one processor");
        for(FrameProcessor processor:idleProcessors) check(owned.add(processor),"idle and active ownership cannot overlap");
        check(owned.size()==3 && MlKitEngine.instances==3,"total SDK executor identities remain exactly three");
    }
    static void stagedPublicationIsAtomic(Path file) throws Exception {
        check(preloadClockCalls==0,"diagnostics disabled never read loader clocks");
        Files.writeString(file,"value=stable\ndiagnostic_timing=true\n");
        ConfigGenerationTest service=new ConfigGenerationTest(file.toFile());
        Config first=service.load(400);
        Path candidate=Path.of(file+".new");Files.writeString(candidate,"value=pending\ndiagnostic_timing=true\n");
        Config.blockedValue="pending";Config.constructing=new java.util.concurrent.CountDownLatch(1);
        Config.continueConstruction=new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicReference<Throwable> failure=new java.util.concurrent.atomic.AtomicReference<>();
        Thread loader=new Thread(()->{try{service.preloadConfiguration(candidate.toFile(),true);}catch(Throwable e){failure.set(e);}});
        loader.start();
        try {
            check(Config.constructing.await(5,java.util.concurrent.TimeUnit.SECONDS),"candidate constructor reached controlled barrier");
            for(int i=0;i<1000;i++)check(service.configuration(400)==first,"incomplete staged parse cannot invalidate old live configuration");
            check(!Files.exists(file.getParent().resolve("config-prepared.sha256")),"PREPARED cannot be acknowledged before construction completes");
        } finally {Config.continueConstruction.countDown();loader.join(5000);Config.blockedValue=null;}
        check(!loader.isAlive()&&failure.get()==null,"staged loader completes without rejection");
        check(Log.preload!=null&&Log.preload.contains("\"staged\":true")&&Log.preload.contains("\"configWallNs\":"),
              "diagnostic stage records read/hash/properties/config/asset/receipt without frame timing");
        Config pending=service.stagedConfig;
        check(pending!=null&&pending!=first&&service.preparedConfiguration.config==first,"only staged cache changes after PREPARED");
        int loads=Config.loads;Config.rejectValue="pending";
        try {
            Files.move(candidate,file,java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            Path blockedReceipt=file.getParent().resolve("config-loaded.sha256.tmp");Files.createDirectory(blockedReceipt);
            try {
                try {service.preloadConfiguration(file.toFile(),false);throw new AssertionError("blocked receipt accepted");}
                catch(java.io.IOException expected){}
                check(service.configuration(400)==first&&service.stagedConfig==pending&&Config.loads==loads,
                      "receipt failure retains old generation and reusable staged object without reparsing");
                check(!Files.readString(file.getParent().resolve("config-loaded.sha256")).trim().equals(pending.configSha256),
                      "failed receipt write never acknowledges the pending digest");
                check(Log.preload.contains("\"failure_stage\":\"receipt\""),"receipt failures are diagnosed separately from config/asset loading");
            } finally {Files.delete(blockedReceipt);}
            service.preloadConfiguration(file.toFile(),false);
            check(Config.loads==loads&&service.preparedConfiguration.config==pending,"commit reuses the exact fully constructed staged object");
            check(service.stagedConfig==null,"acknowledged staging cache cannot misclassify a future legacy write");
            check(Log.preload.contains("\"reused_staged\":true")&&Log.preload.contains("\"assetWallNs\":0"),
                  "cached commit diagnostics explicitly report no repeated asset load");
            check(service.configuration(400)==first&&service.configGeneration==400,"old HAL generation keeps its old look until the serial changes");
            check(service.configuration(401)==pending&&service.configGeneration==401,"new HAL generation binds the committed staged look");
            check(Files.readString(file.getParent().resolve("config-loaded.sha256")).trim().equals(pending.configSha256),"LOADED proves the exact published configuration bytes");
        } finally {Config.rejectValue=null;}
        PreparedConfiguration published=service.preparedConfiguration;
        Files.writeString(candidate,"value=invalid\n");
        try{service.preloadConfiguration(candidate.toFile(),true);throw new AssertionError("invalid stage accepted");}
        catch(IllegalArgumentException expected){}
        check(service.preparedConfiguration==published&&service.configuration(401)==pending,"invalid staged candidate preserves published generation and ownership");
        check(Log.preload.contains("\"outcome\":\"rejected\"")&&Log.preload.contains("\"failure_stage\":\"config\"")
              &&Log.preload.contains("\"failure_class\":\"IllegalArgumentException\""),"failed preload diagnostics retain exact failure stage and class");
    }
    public static void main(String[] args) throws Exception {
        Path file = Path.of(args[0]);
        FileTime fixed = FileTime.fromMillis(1700000000000L);
        write(file, "background-A", fixed);
        ConfigGenerationTest service = new ConfigGenerationTest(file.toFile());
        check(service.load(-1).value.equals("background-A"), "constructor loads config");
        check(MlKitEngine.instances==0, "configuration does not eagerly initialize a model");
        Config first=service.config;
        MlKitEngine preview=(MlKitEngine)service.processor(new Frame(1,0,640,480,1,1_000_000_000L),first);
        long previewKey=preview.lastKey;
        check(preview.rotation==90 && preview.backgroundColor=="background-A".hashCode(), "rotation and background snapshot reach actual stream factory");
        check(service.processor(new Frame(1,0,640,480,2,1_033_000_000L),first)==preview,
              "same stream reuses its own detector");
        check(preview.lastKey==previewKey && preview.resetChanges==1, "continuous stream retains SDK history");
        MlKitEngine recording=(MlKitEngine)service.processor(new Frame(1,1,640,480,2,1_033_000_000L),first);
        MlKitEngine otherCamera=(MlKitEngine)service.processor(new Frame(0,0,640,480,2,1_033_000_000L),first);
        check(recording!=preview && otherCamera!=preview && recording!=otherCamera, "camera and output streams never share temporal history");
        check(recording.lastKey!=preview.lastKey && otherCamera.lastKey!=preview.lastKey, "stream keys are unique");
        service.processor(new Frame(1,0,640,480,3,1_066_000_000L),first); // preview becomes most recently used.
        long recordingKey=recording.lastKey;
        MlKitEngine resized=(MlKitEngine)service.processor(new Frame(1,0,1280,720,4,1_099_000_000L),first);
        check(service.engines.size()==3 && resized!=preview, "dimensions isolate detector state and LRU remains bounded");
        check(resized==recording && !recording.closed && resized.lastKey!=recordingKey,
              "LRU reuses only the evicted processor with a fresh history key");
        check(preview.lastKey==previewKey,"LRU reuse does not reset another active stream");
        service.poolIsBounded();
        service.processor(new Frame(1,0,640,480,1,1_099_000_000L),first);
        check(preview.lastKey!=previewKey && preview.resetChanges==2, "frame-number rollback starts a fresh session history");
        long rollbackKey=preview.lastKey;
        service.processor(new Frame(1,0,640,480,2,1_449_000_000L),first);
        check(preview.lastKey==rollbackKey, "exact 350ms capture interval stays within continuity budget");
        service.processor(new Frame(1,0,640,480,3,1_799_000_001L),first);
        check(preview.lastKey==rollbackKey && preview.resetChanges==2,
              "350ms plus one nanosecond is a short detector jitter, not a stale-mask display boundary");
        service.processor(new Frame(1,0,640,480,4,2_549_000_001L),first);
        check(preview.lastKey==rollbackKey && preview.resetChanges==2,
              "750ms capture jitter retains the existing streaming detector history");
        service.processor(new Frame(1,0,640,480,5,3_549_000_001L),first);
        check(preview.lastKey==rollbackKey && preview.resetChanges==2,
              "exact 1000ms capture interval remains within detector continuity budget");
        service.processor(new Frame(1,0,640,480,6,4_549_000_002L),first);
        check(preview.lastKey!=rollbackKey && preview.resetChanges==3,
              "1000ms plus one nanosecond starts a fresh detector history");
        write(file, "background-B", fixed);
        check(service.load(-1).value.equals("background-A"), "same generation uses cache");
        check(Config.loads == 1, "unchanged cache does not reread configuration");
        check(!preview.closed && service.engines.size()==3, "same generation and mtime preserve current stream ownership");
        check(service.load(100).value.equals("background-B"), "new generation reloads same-mtime file");
        check(service.engines.isEmpty() && service.idleProcessors.size()==3,
              "configuration/ON generation retires stream mappings into the bounded processor pool");
        check(preview.resetChanges==4 && !preview.closed && MlKitEngine.closeCalls==0,
              "generation resets history without generating new SDK executor cache keys");
        service.poolIsBounded();
        long nextGenerationFloor=service.nextStreamKey;
        MlKitEngine replacement=(MlKitEngine)service.processor(new Frame(1,0,640,480,7,5_000_000_000L),service.config);
        check(replacement.backgroundColor=="background-B".hashCode(), "next frame receives the current background");
        check(replacement.lastKey>nextGenerationFloor, "reassigned processor cannot reuse a historical stream key");
        check(service.load(100).value.equals("background-B"), "same generation stays cached");
        write(file, "background-C", fixed);
        long beforeReloadKey=replacement.lastKey;
        check(service.load(101).value.equals("background-C"), "next generation selects latest image");
        check(replacement.lastKey!=beforeReloadKey && service.engines.isEmpty(), "next generation invalidates active SDK history");
        write(file, "background-D", FileTime.fromMillis(fixed.toMillis() + 1000));
        check(service.load(101).value.equals("background-D"), "mtime fallback remains supported");
        MlKitEngine beforeInvalid=(MlKitEngine)service.processor(new Frame(1,0,640,480,8,5_033_000_000L),service.config);
        int resetsBeforeInvalid=beforeInvalid.resetChanges;
        long keyBeforeInvalid=beforeInvalid.lastKey;
        write(file, "invalid", fixed);
        try {
            service.load(102);
            throw new AssertionError("invalid config accepted");
        } catch (IllegalArgumentException expected) { }
        check(service.configGeneration == 101, "failed reload does not publish generation");
        check(beforeInvalid.resetChanges==resetsBeforeInvalid && beforeInvalid.lastKey==keyBeforeInvalid && service.engines.size()==1,
              "invalid configuration does not reset valid published SDK history");
        write(file, "background-E", fixed);
        check(service.load(102).value.equals("background-E"), "same failed generation retries valid config");
        check(beforeInvalid.lastKey!=keyBeforeInvalid && service.engines.isEmpty(), "valid retry clears old temporal history");
        check(Config.loads == 5, "only successful distinct loads construct configuration");
        for(int generation=0;generation<20;generation++) {
            write(file,"generation-"+generation,fixed);
            service.load(200+generation);
            check(service.engines.isEmpty(),"every configuration/ON generation invalidates all active mappings");
            service.poolIsBounded();
            for(int stream=0;stream<7;stream++) {
                long keyFloor=service.nextStreamKey;
                MlKitEngine engine=(MlKitEngine)service.processor(new Frame(stream%2,stream,640,480,
                    generation*20+stream,6_000_000_000L+generation*100_000_000L+stream*1_000_000L),service.config);
                check(engine.lastKey>keyFloor,"new stream assignment must start a fresh SDK history");
                check(engine.backgroundColor==("generation-"+generation).hashCode(),"reused processor receives the current configuration");
                service.poolIsBounded();
            }
        }
        check(MlKitEngine.instances==3 && MlKitEngine.closeCalls==0,
              "twenty generations plus stream churn never add SDK options/executor identities");
        check(Config.loads==25,"all twenty additional valid generations were actually executed");
        stagedPublicationIsAtomic(file.getParent().resolve("staged.properties"));
        System.out.println("PASS production cache publication, bounded stream pool across twenty generations, isolated history and session reset");
    }
}
'''.replace('/* PRODUCTION_PRELOAD_METHOD */', preload).replace('/* PRODUCTION_PREPARED_CLASS */', prepared).replace('/* PRODUCTION_TIMING_CLASS */', timing).replace('/* PRODUCTION_CONFIGURATION_METHOD */', configuration).replace(
            '/* PRODUCTION_PROCESSOR_METHOD */', processor).replace('/* PRODUCTION_STREAM_CLASS */', stream)
        spec = importlib.util.spec_from_file_location('taku_camera_service_build', HERE / 'build-service.py')
        build = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(build)
        java, _, _ = build.toolchain()
        output = ROOT / 'out/camera-pipeline-p0/ai-effect/config-generation-tests'
        output.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(dir=output) as temporary:
            work = Path(temporary)
            file = work / 'ConfigGenerationTest.java'
            file.write_text(harness)
            subprocess.run([str(java / 'bin/javac'), '--release', '17', '-Xlint:all',
                            '-d', str(work), str(file)], check=True)
            subprocess.run([str(java / 'bin/java'), '-cp', str(work), 'ConfigGenerationTest',
                            str(work / 'config.properties')], check=True)


if __name__ == '__main__':
    unittest.main()
