package org.agentos.assistant;

import java.io.*;
import java.net.*;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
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
    static final class Target implements MediaDownload.Target {
        ByteArrayOutputStream output;
        boolean verified;
        public OutputStream open() {
            output = new ByteArrayOutputStream();
            return output;
        }
        public void verify(long bytes) throws IOException {
            if (output.size() != bytes || !MediaDownload.header(new ByteArrayInputStream(output.toByteArray()), bytes)) {
                throw new IOException("MEDIA_INVALID_MP4");
            }
            verified = true;
        }
    }
    static Response response(int status) throws Exception { return new Response(status,MP4,MP4.length,null); }
    static Target fetch(MediaDownload.Connection connector, MediaDownload.Pause pause) throws Exception {
        Target target = new Target();
        MediaDownload.fetch(MediaDownload.url("https://example.com/signed?a=1"), 1024, target,
                host -> new InetAddress[]{InetAddress.getByName("1.1.1.1")}, connector, pause);
        return target;
    }
    public static void main(String[] args) throws Exception {
        for (String address : List.of("http://example.com/x", "file:///tmp/x", "https://user:pass@example.com/x", "https://example.com/x#secret", "bad"))
            rejects("MEDIA_HTTPS_URL_REQUIRED", () -> MediaDownload.url(address));
        for (String blocked : List.of("https://localhost/x", "https://sub.localhost/x", "https://printer.local/x"))
            rejects("MEDIA_HOST_NOT_ALLOWED", () -> MediaDownload.url(blocked));
        check(MediaDownload.url("https://example.com/x?token=private").getProtocol().equals("https"), "signed HTTPS accepted");
        check(MediaDownload.url("https://1.1.1.1/video.mp4").getProtocol().equals("https"), "public IP HTTPS accepted");
        rejects("MEDIA_ID_INVALID", () -> MediaDownload.filename(" "));
        rejects("MEDIA_SIZE_LIMIT_INVALID", () -> MediaDownload.limit(15));
        rejects("MEDIA_SIZE_LIMIT_INVALID", () -> MediaDownload.limit(MediaDownload.MAX_BYTES+1));
        check(MediaDownload.filename("../../job").matches("Taku-[a-f0-9]{64}\\.mp4"), "id cannot traverse path");
        check(!MediaDownload.filename("job1").equals(MediaDownload.filename("job2")), "stable IDs distinct");

        Response good = response(200);
        Target target = fetch((u, ips) -> good, millis -> {});
        check(target.verified && target.output.size()==24, "verified transfer");
        AtomicInteger calls = new AtomicInteger(), pauses = new AtomicInteger();
        for (int status : new int[]{408,429,500,502,503,599}) {
            calls.set(0); pauses.set(0); Response retry=response(status);
            fetch((u, ips) -> calls.incrementAndGet()<3?retry:good, millis -> pauses.incrementAndGet());
            check(calls.get()==3 && pauses.get()==2, "transient HTTP retries bounded: " + status);
        }
        for (int status : new int[]{400,401,403,404,410,422}) {
            calls.set(0); Response bad=response(status);
            rejects("MEDIA_HTTP_"+status, () -> fetch((u, ips) -> {calls.incrementAndGet();return bad;},
                    millis -> {throw new AssertionError("permanent retry");}));
            check(calls.get()==1, "fail fast: " + status);
        }
        calls.set(0);
        fetch((u, ips) -> {if(calls.incrementAndGet()<3)throw new SocketTimeoutException("secret URL");return good;}, millis -> {});
        check(calls.get()==3, "network recovers third attempt");
        calls.set(0);
        rejects("MEDIA_TRANSFER_FAILED", () -> fetch((u, ips) -> {
            calls.incrementAndGet();
            throw new IOException("signed secret");
        }, millis -> {}));
        check(calls.get()==3, "network exhausted sanitized after three attempts");
        Response shortBody = new Response(200,MP4,100,null); calls.set(0);
        fetch((u, ips) -> calls.incrementAndGet()<3?shortBody:good, millis -> {});
        check(calls.get()==3, "truncation retries");
        Response large = new Response(200,MP4,2000,null);
        rejects("MEDIA_TOO_LARGE", () -> fetch((u, ips) -> large, millis -> {}));
        Response streamed = new Response(200,new byte[1025],-1,null);
        rejects("MEDIA_TOO_LARGE", () -> fetch((u, ips) -> streamed, millis -> {}));
        Response invalid = new Response(200,new byte[24],24,null);
        rejects("MEDIA_INVALID_MP4", () -> fetch((u, ips) -> invalid, millis -> {}));
        Response downgrade = new Response(302,MP4,24,"http://example.com/x");
        rejects("MEDIA_HTTPS_URL_REQUIRED", () -> fetch((u, ips) -> downgrade, millis -> {}));
        Response redirect = new Response(302,MP4,24,"/next"); calls.set(0);
        fetch((u, ips) -> calls.incrementAndGet()==1?redirect:good, millis -> {});
        check(calls.get()==2, "relative HTTPS redirect");
        rejects("MEDIA_TOO_MANY_REDIRECTS", () -> fetch((u, ips) -> redirect, millis -> {}));
        check(!MediaDownload.header(new ByteArrayInputStream(new byte[]{1,2}),2), "short header refused");
        byte[] wrongBox = MP4.clone(); wrongBox[3]=100;
        check(!MediaDownload.header(new ByteArrayInputStream(wrongBox),24), "ftyp size beyond file refused");

        resolvedRoutes(good);
        jobAdmission();
        System.out.println("MediaDownloadTest: " + checks + " checks passed");
    }

    private static void resolvedRoutes(Response good) throws Exception {
        URL origin = MediaDownload.url("https://example.com/signed?a=1");
        InetAddress publicAddress = InetAddress.getByName("1.1.1.1");
        for (String literal : List.of("127.0.0.1", "10.0.0.1", "169.254.1.2", "192.168.1.1", "172.16.0.1",
                "100.64.0.1", "0.0.0.0", "224.0.0.1", "::1", "fe80::1", "fc00::1", "::ffff:127.0.0.1", "64:ff9b::1")) {
            InetAddress local = InetAddress.getByName(literal);
            rejects("MEDIA_HOST_NOT_ALLOWED", () -> MediaDownload.fetch(origin, 1024, new Target(),
                    host -> new InetAddress[]{publicAddress, local},
                    (url, ips) -> {throw new AssertionError("non-public resolution reached transport");},
                    millis -> {throw new AssertionError("non-public resolution retried");}));
        }
        InetAddress otherAddress = InetAddress.getByName("8.8.8.8");
        Response crossHost = new Response(302, MP4, 24, "https://cdn.example.com/next");
        AtomicInteger resolutions = new AtomicInteger();
        AtomicInteger connections = new AtomicInteger();
        MediaDownload.fetch(origin, 1024, new Target(), host -> {
            resolutions.incrementAndGet();
            return new InetAddress[]{"example.com".equals(host) ? publicAddress : otherAddress};
        }, (url, ips) -> {
            int hop = connections.incrementAndGet();
            if (hop == 1) {
                check(url == origin, "origin authority preserved");
                check(ips.equals(List.of(publicAddress)), "transport receives exact validated origin address");
                return crossHost;
            }
            check("cdn.example.com".equals(url.getHost()), "redirect authority preserved");
            check(ips.equals(List.of(otherAddress)), "transport receives exact validated redirect address");
            return good;
        }, millis -> {});
        check(resolutions.get() == 2 && connections.get() == 2, "every hop resolved before opening transport");

        connections.set(0);
        rejects("MEDIA_HOST_NOT_ALLOWED", () -> MediaDownload.fetch(origin, 1024, new Target(), host ->
                new InetAddress[]{"example.com".equals(host) ? publicAddress : InetAddress.getLoopbackAddress()},
                (url, ips) -> {connections.incrementAndGet(); return crossHost;}, millis -> {}));
        check(connections.get() == 1, "redirect to a non-public address blocked before transport");
    }

    private static void jobAdmission() throws Exception {
        MediaDeliveryJobs<String> jobs = new MediaDeliveryJobs<>();
        CountDownLatch release = new CountDownLatch(1);
        String first = jobs.start(10, () -> {release.await(); return "receipt";});
        String secondCaller;
        try {
            check(jobs.status(10, first) == null, "submit returns before work finishes");
            rejects("MEDIA_JOB_NOT_FOUND", () -> jobs.status(11, first));
            rejects("MEDIA_CALLER_BUSY", () -> jobs.start(10, () -> "duplicate"));
            CountDownLatch otherStarted = new CountDownLatch(1);
            secondCaller = jobs.start(11, () -> {otherStarted.countDown(); release.await(); return "another receipt";});
            check(otherStarted.await(5, TimeUnit.SECONDS), "a separate caller runs concurrently");
            jobs.start(12, () -> {release.await(); return "another receipt";});
            jobs.start(13, () -> {release.await(); return "another receipt";});
            rejects("MEDIA_DELIVERY_BUSY", () -> jobs.start(14, () -> "excess"));
        } finally {
            release.countDown();
        }
        MediaDeliveryJobs.Outcome<String> outcome = await(jobs, 10, first);
        check(outcome != null && "receipt".equals(outcome.result()) && outcome.failure() == null, "completion releases caller and exposes receipt");
        for (int i = 0; i < 8; i++) {
            String id = jobs.start(10, () -> "another receipt");
            check(await(jobs, 10, id) != null, "receipt history does not prevent new work");
        }
        rejects("MEDIA_JOB_NOT_FOUND", () -> jobs.status(10, first));
        check(await(jobs, 11, secondCaller) != null, "one caller's receipt history does not evict another caller's receipt");
    }

    private static MediaDeliveryJobs.Outcome<String> await(MediaDeliveryJobs<String> jobs, int uid, String id) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        MediaDeliveryJobs.Outcome<String> outcome;
        while ((outcome = jobs.status(uid, id)) == null && System.nanoTime() < deadline) Thread.sleep(10);
        return outcome;
    }
}
