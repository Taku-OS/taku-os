package org.agentos.assistant;

import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

public final class MediaDownloadTest {
    static int checks;
    static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
    interface Action { void run() throws Exception; }
    static void rejects(String code, Action action) throws Exception {
        try { action.run(); throw new AssertionError("Expected " + code); }
        catch (IOException expected) { check(code.equals(expected.getMessage()), "expected " + code + ", got " + expected.getMessage()); }
    }
    static final byte[] MP4 = {0,0,0,24,'f','t','y','p','i','s','o','m',0,0,0,0,'m','p','4','2',0,0,0,0};
    static final class Response extends HttpURLConnection {
        final int status; final byte[] bytes; final long length; final String location;
        Response(int status, byte[] bytes, long length, String location) throws Exception {
            super(new URL("https://example.com/video")); this.status=status; this.bytes=bytes; this.length=length; this.location=location;
        }
        public int getResponseCode() { return status; }
        public long getContentLengthLong() { return length; }
        public String getHeaderField(String name) { return location; }
        public InputStream getInputStream() { return new ByteArrayInputStream(bytes); }
        public void connect() { } public void disconnect() { } public boolean usingProxy() { return false; }
    }
    static Response response(int status) throws Exception { return new Response(status,MP4,MP4.length,null); }
    public static void main(String[] args) throws Exception {
        File dir = Files.createTempDirectory("media-download-test").toFile();
        AtomicInteger calls = new AtomicInteger(), pauses = new AtomicInteger();
        try {
            for (String address : List.of("http://example.com/x", "file:///tmp/x", "https://user:pass@example.com/x", "https://example.com/x#secret", "bad"))
                rejects("MEDIA_HTTPS_URL_REQUIRED", () -> MediaDownload.url(address));
            for (String blocked : List.of("https://localhost/x", "https://sub.localhost/x", "https://printer.local/x",
                    "https://127.0.0.1/x", "https://10.0.0.1/x", "https://169.254.169.254/latest", "https://192.168.1.1/x",
                    "https://172.16.0.1/x", "https://100.64.0.1/x", "https://0.0.0.0/x", "https://[::1]/x", "https://[fe80::1]/x", "https://[fc00::1]/x"))
                rejects("MEDIA_HOST_NOT_ALLOWED", () -> MediaDownload.url(blocked));
            check(MediaDownload.url("https://example.com/x?token=private").getProtocol().equals("https"), "signed HTTPS accepted");
            check(MediaDownload.url("https://1.1.1.1/video.mp4").getProtocol().equals("https"), "public IP HTTPS accepted");
            rejects("MEDIA_ID_INVALID", () -> MediaDownload.filename(" "));
            rejects("MEDIA_SIZE_LIMIT_INVALID", () -> MediaDownload.limit(15));
            rejects("MEDIA_SIZE_LIMIT_INVALID", () -> MediaDownload.limit(MediaDownload.MAX_BYTES+1));
            check(MediaDownload.filename("../../job").matches("Taku-[a-f0-9]{64}\\.mp4"), "id cannot traverse path");
            check(!MediaDownload.filename("job1").equals(MediaDownload.filename("job2")), "stable IDs distinct");
            Response good = response(200);
            File first = MediaDownload.fetch("https://example.com/signed?a=1", "job", 1024,dir,u->{calls.incrementAndGet();return good;},m->pauses.incrementAndGet());
            check(MediaDownload.valid(first,1024) && first.length()==24,"verified atomic file");
            File again = MediaDownload.fetch("https://example.com/signed?a=2","job",1024,dir,u->{throw new AssertionError("dedupe must not fetch");},m->{});
            check(first.equals(again)&&calls.get()==1,"rotated URL deduplicates by stable id");
            for (int status : new int[]{408,429,500,502,503,599}) {
                calls.set(0); pauses.set(0); Response retry=response(status);
                MediaDownload.fetch("https://example.com/x", "retry"+status,1024,dir,u->calls.incrementAndGet()<3?retry:good,m->pauses.incrementAndGet());
                check(calls.get()==3 && pauses.get()==2,"transient HTTP retries bounded: "+status);
            }
            for (int status : new int[]{400,401,403,404,410,422}) {
                calls.set(0); Response bad=response(status);
                rejects("MEDIA_HTTP_"+status,()->MediaDownload.fetch("https://example.com/x","fail"+status,1024,dir,u->{calls.incrementAndGet();return bad;},m->{throw new AssertionError("permanent retry");}));
                check(calls.get()==1,"fail fast: "+status);
            }
            calls.set(0);
            MediaDownload.fetch("https://example.com/x","network",1024,dir,u->{if(calls.incrementAndGet()<3)throw new SocketTimeoutException("secret URL");return good;},m->{});
            check(calls.get()==3,"network recovers third attempt");
            calls.set(0);
            rejects("MEDIA_TRANSFER_FAILED",()->MediaDownload.fetch("https://example.com/x","exhausted",1024,dir,u->{calls.incrementAndGet();throw new IOException("signed secret");},m->{}));
            check(calls.get()==3,"network exhausted sanitized after three attempts");
            Response shortBody = new Response(200,MP4,100,null);calls.set(0);
            MediaDownload.fetch("https://example.com/x","truncated",1024,dir,u->calls.incrementAndGet()<3?shortBody:good,m->{});
            check(calls.get()==3,"truncation retries");
            Response large = new Response(200,MP4,2000,null);
            rejects("MEDIA_TOO_LARGE",()->MediaDownload.fetch("https://example.com/x","large",1024,dir,u->large,m->{}));
            Response streamed = new Response(200,new byte[1025],-1,null);
            rejects("MEDIA_TOO_LARGE",()->MediaDownload.fetch("https://example.com/x","streamed",1024,dir,u->streamed,m->{}));
            Response invalid = new Response(200,new byte[24],24,null);
            rejects("MEDIA_INVALID_MP4",()->MediaDownload.fetch("https://example.com/x","invalid",1024,dir,u->invalid,m->{}));
            Response downgrade = new Response(302,MP4,24,"http://example.com/x");
            rejects("MEDIA_HTTPS_URL_REQUIRED",()->MediaDownload.fetch("https://example.com/x","downgrade",1024,dir,u->downgrade,m->{}));
            Response ssrfRedirect = new Response(302,MP4,24,"https://169.254.169.254/meta");
            rejects("MEDIA_HOST_NOT_ALLOWED",()->MediaDownload.fetch("https://example.com/x","ssrf-redirect",1024,dir,u->ssrfRedirect,m->{}));
            Response redirect = new Response(302,MP4,24,"/next"); calls.set(0);
            MediaDownload.fetch("https://example.com/x","redirect",1024,dir,u->calls.incrementAndGet()==1?redirect:good,m->{});
            check(calls.get()==2,"relative HTTPS redirect");
            rejects("MEDIA_TOO_MANY_REDIRECTS",()->MediaDownload.fetch("https://example.com/x","loop",1024,dir,u->redirect,m->{}));
            for (File file : Objects.requireNonNull(dir.listFiles())) check(!file.getName().endsWith(".part"),"partial cleaned");
            check(!MediaDownload.header(new ByteArrayInputStream(new byte[]{1,2}),2),"short header refused");
            byte[] wrongBox=MP4.clone();wrongBox[3]=100;
            check(!MediaDownload.header(new ByteArrayInputStream(wrongBox),24),"ftyp size beyond file refused");
            check(MediaImageRows.screenshot("Pictures/ScreenShots/"),"screenshot filter case independent");
            check(!MediaImageRows.screenshot("DCIM/Camera/"),"camera photo included");
            check(!MediaImageRows.screenshot("Pictures/Imported/"),"album photo included");
            check(MediaImageRows.hold(true,100,699),"pending holds watermark");
            check(!MediaImageRows.hold(true,100,700),"abandoned pending releases watermark");
            check(!MediaImageRows.hold(false,100,101),"finished row advances watermark");
        } finally {
            try(var paths=Files.walk(dir.toPath())) { for(Path path:paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path); }
        }
        System.out.println("MediaDownloadTest: " + checks + " checks passed");
    }
}
