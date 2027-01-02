#!/usr/bin/env python3
# SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
"""Execute production relay policy and complete poll/apply flows on a JVM.

The complete class runs against explicit Java2D/clock/JSON endpoint doubles using
synthetic JPEGs. Android Canvas/decoder fidelity, system-camera writeback and real
video-call motion still require separate device verification.
"""
from pathlib import Path
import subprocess
import tempfile
import unittest

from test_config_generation import production_member
from test_vela_compositor import java_home

HERE = Path(__file__).resolve().parents[1]
SOURCE = HERE / 'java/org/taku/camera/effect/CloudFrameRelay.java'

HARNESS = r'''
package org.taku.camera.effect;
import android.system.Os;
import android.system.OsConstants;
import java.io.InputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.util.Set;
import java.util.Properties;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.Arrays;
public final class CloudRelayPolicyHostTest implements AutoCloseable {
    static final long SESSION_LIMIT_MS=210000, REMOTE_TTL_MS=1000,FUTURE_SLOP_MS=100;
    static final int MAX_PIXELS=1280*960;
    static final int SYSTEM_UID=1000;
    final boolean pixel=false;
    static final Set<PosixFilePermission> FILE_MODE=PosixFilePermissions.fromString("rw-------");
    static final Set<PosixFilePermission> DIR_MODE=PosixFilePermissions.fromString("rwx------");
    static final Set<PosixFilePermission> PIXEL_FILE_MODE=PosixFilePermissions.fromString("rw-r-----");
    final Path directory;
    final Object publishLock=new Object();
    final AtomicLong cacheDeleted=new AtomicLong(),exported=new AtomicLong();
    final ScheduledExecutorService worker=Executors.newSingleThreadScheduledExecutor();
    Session session; Object identity,latest; boolean closed;
    static final class Session { final String token; final long expires=90000; Session(String value){token=value;} }
    static final class Source { final Session session; Source(Session value){session=value;} }
    static final class SystemClock { static long elapsedRealtime(){return 10000;} }
    // Explicit flat-JSON endpoint double; production cleanup/file/lifecycle methods
    // below are executed unchanged. Android's JSON parser is not under test here.
    static final class JSONObject {
        final String text;
        JSONObject(String text) { this.text=text; }
        String getString(String field) {
            String quote=Character.toString((char)34);
            java.util.regex.Matcher matcher=java.util.regex.Pattern.compile(quote+field+quote+"\\s*:\\s*"+quote+"([a-f0-9]{32})"+quote).matcher(text);
            if(!matcher.find())throw new IllegalArgumentException("invalid metadata");
            return matcher.group(1);
        }
    }
    CloudRelayPolicyHostTest(Path path) { directory=path; }
    interface Call { void run() throws Exception; }
    static void check(boolean value,String message) { if(!value)throw new AssertionError(message); }
    static void rejected(Call call,String message) throws Exception {
        try { call.run(); } catch (IllegalArgumentException expected) { return; }
        throw new AssertionError(message);
    }
    /* METHODS */
    static void lifetime() {
        String token=String.format("%032x", 0x5ab68cd1L);
        check(validSession(token,100001,100000),"positive one millisecond window");
        check(validSession(token,310000,100000),"exact 210 second upper bound");
        check(!validSession(token,310001,100000),"no longer session");
        check(!validSession(token,100000,100000),"expiry is exclusive");
        check(!validSession(token,99999,100000),"old control cannot reopen");
        for(String invalid:new String[]{null,"",token.toUpperCase(),"/"+token,token+"x"})
            check(!validSession(invalid,100100,100000),"token syntax boundary");
        check(fresh(99000,100000),"exact remote TTL permitted");
        check(!fresh(98999,100000),"one millisecond expired");
        check(fresh(100100,100000),"bounded clock skew");
        check(!fresh(100101,100000),"far-future timestamps do not create immortal frames");
        check(!fresh(-1,0),"negative time rejected");
    }
    static void geometry() throws Exception {
        check(Arrays.equals(sourceDimensions(640,480,90),new int[]{480,640}),"sensor rotation makes portrait");
        check(Arrays.equals(sourceDimensions(1280,960,270),new int[]{720,960}),"bounded downscale before rotation");
        check(Arrays.equals(sourceDimensions(1280,720,0),new int[]{960,540}),"16:9 source retains aspect");
        check(Arrays.equals(sourceDimensions(480,640,0),new int[]{480,640}),"already upright source retains aspect");
        check(Arrays.equals(sourceDimensions(960,1280,0),new int[]{720,960}),"upright high resolution retains portrait budget");
        check(Arrays.equals(sourceDimensions(320,240,0),new int[]{320,240}),"low resolution source is never upscaled");
        check(containScale(480,640,640,480,90)==1f,"upright remote inversely rotated to exact sensor size");
        check(containScale(480,640,1280,720,90)==1.5f,"16:9 consumer receives bars, no crop");
        check(containScale(640,480,480,640,0)==.75f,"portrait destination does not stretch landscape");
        for(int rotation:new int[]{-90,1,45,360}) rejected(()->sourceDimensions(640,480,rotation),"unknown rotation");
        rejected(()->sourceDimensions(1280,1280,0),"source pixel allocation cap");
        rejected(()->sourceDimensions(0,480,0),"zero geometry");
    }
    static void files(Path root) throws Exception {
        Files.setPosixFilePermissions(root,DIR_MODE);
        Path dir=root.resolve("cloud-relay"); Files.createDirectory(dir,PosixFilePermissions.asFileAttribute(DIR_MODE));
        CloudRelayPolicyHostTest relay=new CloudRelayPolicyHostTest(dir);
        relay.requireDirectory(); relay.atomic("source.jpg",new byte[]{1,2,3});
        check(Arrays.equals(relay.read("source.jpg",3),new byte[]{1,2,3}),"atomic private-file roundtrip");
        rejected(()->relay.read("source.jpg",2),"oversized JPEG rejected before unbounded read");
        check(Files.getPosixFilePermissions(dir.resolve("source.jpg")).equals(FILE_MODE),"owner-only JPEG");
        relay.atomic("source.jpg",new byte[]{4});
        check(Arrays.equals(relay.read("source.jpg",3),new byte[]{4}),"replacement updates one current file");
        Files.setPosixFilePermissions(dir.resolve("source.jpg"),PosixFilePermissions.fromString("rw-r--r--"));
        rejected(()->relay.read("source.jpg",3),"public source refused");
        Files.delete(dir.resolve("source.jpg"));
        Path outside=root.resolve("outside"); Files.write(outside,new byte[]{9});
        Files.createSymbolicLink(dir.resolve("source.jpg"),outside);
        rejected(()->relay.read("source.jpg",3),"read symlink refused");
        rejected(()->relay.atomic("source.jpg",new byte[]{0}),"atomic target symlink refused");
        check(Arrays.equals(Files.readAllBytes(outside),new byte[]{9}),"no overwrite of symlink target");
        Files.setPosixFilePermissions(dir,PosixFilePermissions.fromString("rwxr-xr-x"));
        rejected(relay::requireDirectory,"public mailbox refused");
    }
    static void cleanup(Path root) throws Exception {
        Files.createDirectory(root,PosixFilePermissions.asFileAttribute(DIR_MODE));
        Path dir=root.resolve("cloud-relay"); Files.createDirectory(dir,PosixFilePermissions.asFileAttribute(DIR_MODE));
        CloudRelayPolicyHostTest relay=new CloudRelayPolicyHostTest(dir);
        String owner="0123456789abcdef0123456789abcdef", other="ffffffffffffffffffffffffffffffff";
        relay.atomic("status.json",new byte[]{1});
        for(String prefix:new String[]{"source","remote"}) {
            relay.atomic(prefix+".jpg",new byte[]{1,2,3});
            relay.atomic(prefix+".json",("{\"session\":\""+owner+"\"}").getBytes(StandardCharsets.UTF_8));
        }
        relay.session=new Session(owner);relay.identity=new Object();relay.latest=new Object();
        relay.disable();
        check(relay.session==null&&relay.identity==null&&relay.latest==null,"expiry first invalidates live references");
        for(String name:new String[]{"source.jpg","source.json","remote.jpg","remote.json"})
            check(!Files.exists(dir.resolve(name)),"expiry removes this session's fixed cache");
        check(relay.cacheDeleted.get()==4&&Files.exists(dir.resolve("status.json")),"pixel cleanup retains numeric status");
        relay.atomic("source.jpg",new byte[]{4});
        relay.atomic("source.json",("{\"session\":\""+other+"\"}").getBytes(StandardCharsets.UTF_8));
        relay.cleanupOwnedCaches(owner);
        check(Files.exists(dir.resolve("source.jpg")),"other session's metadata prevents deletion");
        relay.atomic("source.json",("{\"session\":\""+owner+"\"}").getBytes(StandardCharsets.UTF_8));
        relay.atomic("session.properties",("session="+other+"\n").getBytes(StandardCharsets.UTF_8));
        relay.cleanupOwnedCaches(owner);
        check(Files.exists(dir.resolve("source.jpg")),"new control protects a concurrently starting owner");
        Files.delete(dir.resolve("session.properties"));
        Files.setPosixFilePermissions(dir.resolve("source.jpg"),PosixFilePermissions.fromString("rw-r--r--"));
        relay.cleanupOwnedCaches(owner);
        check(Files.exists(dir.resolve("source.jpg")),"unproven file permissions cannot be cleaned");
        Files.delete(dir.resolve("source.jpg"));
        Path outside=root.resolve("outside");Files.write(outside,new byte[]{8});
        Files.createSymbolicLink(dir.resolve("source.jpg"),outside);
        relay.cleanupOwnedCaches(owner);
        check(Files.isSymbolicLink(dir.resolve("source.jpg"))&&Files.exists(outside),"cleanup never follows a pixel symlink");
        Files.delete(dir.resolve("source.jpg"));relay.atomic("source.jpg",new byte[]{9});
        relay.session=new Session(owner);
        Source queued=new Source(relay.session);relay.identity=queued;
        Thread waiting;
        synchronized(relay.publishLock) {
            waiting=new Thread(()->{
                try { relay.publishSource(queued,new byte[]{7},("{\"session\":\""+owner+"\"}").getBytes(StandardCharsets.UTF_8)); }
                catch(Exception failure){throw new AssertionError(failure);}
            });
            waiting.start();
            relay.disable();
        }
        waiting.join(1000);
        check(!waiting.isAlive()&&!Files.exists(dir.resolve("source.jpg")),"queued export cannot resurrect an expired cache");
        relay.atomic("source.jpg",new byte[]{9});
        relay.atomic("source.json",("{\"session\":\""+owner+"\"}").getBytes(StandardCharsets.UTF_8));
        relay.session=new Session(owner);relay.close();
        check(relay.closed&&relay.session==null&&!Files.exists(dir.resolve("source.jpg")),"close cleans before returning");
        check(relay.worker.isShutdown(),"close stops its worker");
        relay.cleanupOwnedCaches(owner); // idempotent normal cleanup
    }
    public static void main(String[] args) throws Exception {
        lifetime();geometry();files(Path.of(args[0]));cleanup(Path.of(args[1]));
        System.out.println("PASS production session TTL, frame freshness, aspect bounds, private mailbox and session-owned cleanup");
    }
}
'''


class CloudFrameRelayTests(unittest.TestCase):
    def test_production_poll_and_apply_publication_races(self):
        """Compile the entire production relay, not copied policy-only methods."""
        java = java_home()
        doubles = sorted((HERE / 'tests/cloud-relay-host').rglob('*.java'))
        with tempfile.TemporaryDirectory() as temporary:
            work = Path(temporary).resolve()
            subprocess.run([str(java / 'bin/javac'), '--release', '17', '-Xlint:all',
                            '-d', str(work), str(SOURCE), *(str(path) for path in doubles)],
                           check=True, timeout=30)
            subprocess.run([str(java / 'bin/java'), '-Djava.awt.headless=true', '-cp', str(work),
                            'org.taku.camera.effect.CloudRelayPublicationHostTest', str(work / 'private')],
                           check=True, timeout=15)

    def test_actual_guards_and_private_mailbox(self):
        source = SOURCE.read_text()
        signatures = [
            'static boolean validSession(String token, long expires, long now) {',
            'static boolean fresh(long timestamp, long now) {',
            'static boolean validRotation(int rotation) {',
            'static int[] sourceDimensions(int width, int height, int rotation) {',
            'static float containScale(int sourceWidth, int sourceHeight, int destinationWidth, int destinationHeight, int rotation) {',
            'private void requireDirectory() throws Exception {',
            'private Path relayFile(String name) {',
            'private static void requirePixelIdentity(Path path, boolean directory, int uid, int mode, String role)',
            'private void requireFile(Path path) throws Exception {',
            'private byte[] read(String name, int limit) throws Exception {',
            'private void atomic(String name, byte[] bytes) throws Exception {',
            'private boolean enabled(Session value, long now) {',
            'private void publishSource(Source source, byte[] jpeg, byte[] metadata) throws Exception {',
            'private void disable() {',
            'private void cleanupOwnedCaches(String token) {',
            'private void cleanupPair(String prefix, String token) throws Exception {',
            '@Override public void close() {',
        ]
        methods = '\n'.join(production_member(source, signature) for signature in signatures)
        java = java_home()
        with tempfile.TemporaryDirectory() as temporary:
            work = Path(temporary).resolve()
            harness = work / 'CloudRelayPolicyHostTest.java'
            harness.write_text(HARNESS.replace('/* METHODS */', methods))
            mailbox = work / 'private'; mailbox.mkdir()
            os_doubles = sorted((HERE / 'tests/cloud-relay-host/android/system').glob('*.java'))
            subprocess.run([str(java / 'bin/javac'), '--release', '17', '-Xlint:all', '-d', str(work), str(harness),
                            *(str(path) for path in os_doubles)], check=True, timeout=30)
            subprocess.run([str(java / 'bin/java'), '-cp', str(work), 'org.taku.camera.effect.CloudRelayPolicyHostTest', str(mailbox), str(work / 'cleanup-private')], check=True, timeout=15)


if __name__ == '__main__':
    unittest.main()
