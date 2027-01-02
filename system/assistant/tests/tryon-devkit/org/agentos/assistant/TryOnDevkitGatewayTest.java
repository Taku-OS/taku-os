// SPDX-License-Identifier: Apache-2.0
package org.agentos.assistant;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import org.json.JSONObject;

/** Host contract test for TryOnDevkitGateway: auth, refresh, error mapping, session lease, image/matting proxy safety. */
public final class TryOnDevkitGatewayTest {
    private static final String LEASE_ID = "11111111-2222-4333-8444-555555555555";

    private static final class RecordedRequest {
        final String method, url, bearer, requestId, body;
        RecordedRequest(String method, String url, String bearer, String requestId, byte[] body) {
            this.method = method;
            this.url = url;
            this.bearer = bearer;
            this.requestId = requestId;
            this.body = body == null ? "" : new String(body, StandardCharsets.UTF_8);
        }
    }

    private static final class FakeTokens implements TryOnDevkitGateway.TokenSource {
        String subject = "user-123";
        String token = "jwt-v1";
        String refreshedToken = "jwt-v2";
        int refreshCount;
        @Override public String accountSubject() { return subject; }
        @Override public String accessToken(boolean forceRefresh) {
            if (forceRefresh) { refreshCount++; return refreshedToken; }
            return token;
        }
    }

    private static final class FakeHttp implements TryOnDevkitGateway.HttpTransport {
        final List<RecordedRequest> requests = new ArrayList<>();
        final Queue<Object> responses = new ArrayDeque<>();
        void enqueue(int status, String body) {
            responses.add(new TryOnDevkitGateway.HttpResponse(status, body.getBytes(StandardCharsets.UTF_8)));
        }
        void enqueueBytes(int status, byte[] body) {
            responses.add(new TryOnDevkitGateway.HttpResponse(status, body));
        }
        void enqueueError(IOException error) { responses.add(error); }
        @Override public TryOnDevkitGateway.HttpResponse send(String method, String url, String bearerToken,
                String requestId, byte[] body, int c, int r, int max) throws IOException {
            requests.add(new RecordedRequest(method, url, bearerToken, requestId, body));
            Object next = responses.poll();
            if (next instanceof IOException io) throw io;
            return (TryOnDevkitGateway.HttpResponse) next;
        }
    }

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    public static void main(String[] args) throws Exception {
        testStartAndCompleteXmax();
        testRefreshOn401Once();
        testSignedOutRejected();
        testErrorMappings();
        testGenerateGarmentStripsBearerOnMedia();
        testMatteReferencePortraitAndGarment();
        testRejectsUntrustedMediaHost();
        System.out.println("TryOnDevkitGatewayTest: all 7 contract tests passed");
    }

    private static void testStartAndCompleteXmax() throws Exception {
        FakeTokens tokens = new FakeTokens();
        FakeHttp http = new FakeHttp();
        http.enqueue(200, new JSONObject()
                .put("leaseId", LEASE_ID)
                .put("capabilityId", "xmax-realtime")
                .put("ephemeralToken", "aaaaaaaaaaaa")
                .put("authMode", "xmax_temporary_api_key")
                .put("upstreamEndpoint", "https://api.xmax.ai/open/api/v1")
                .put("pricingMode", "per_second")
                .put("maxDurationSeconds", 180).toString());
        http.enqueue(200, "{\"status\":\"completed\"}");

        TryOnDevkitGateway gw = new TryOnDevkitGateway("https://worker.taku.ai", tokens, http);
        check(gw.isSignedIn(), "expected signedIn");
        TryOnDevkitGateway.SessionLease lease = gw.startSession("xmax-realtime", "china", "req-1");
        check(LEASE_ID.equals(lease.leaseId), "leaseId mismatch");
        check("aaaaaaaaaaaa".equals(lease.ephemeralToken), "ephemeralToken mismatch");
        check(lease.maxDurationSeconds == 180, "maxDurationSeconds mismatch");
        check(http.requests.size() == 1, "expected 1 request");
        check("https://worker.taku.ai/devkit/v1/realtime/sessions".equals(http.requests.get(0).url), "url mismatch");
        check("jwt-v1".equals(http.requests.get(0).bearer), "bearer mismatch");
        JSONObject sent = new JSONObject(http.requests.get(0).body);
        check("xmax-realtime".equals(sent.getString("capabilityId")), "capabilityId mismatch");
        check("china".equals(sent.getString("region")), "region mismatch");

        check(gw.completeSession(LEASE_ID, "completed", 42), "complete should succeed");
        check(http.requests.size() == 2, "expected 2 requests");
        check(("https://worker.taku.ai/devkit/v1/realtime/sessions/" + LEASE_ID + "/complete").equals(http.requests.get(1).url), "complete url mismatch");
    }

    private static void testRefreshOn401Once() throws Exception {
        FakeTokens tokens = new FakeTokens();
        FakeHttp http = new FakeHttp();
        http.enqueue(401, "{\"error\":{\"code\":\"unauthorized\"}}");
        http.enqueue(200, new JSONObject()
                .put("leaseId", LEASE_ID)
                .put("ephemeralToken", "bbbbbbbbbbbb")
                .put("maxDurationSeconds", 180).toString());

        TryOnDevkitGateway gw = new TryOnDevkitGateway("https://worker.taku.ai", tokens, http);
        TryOnDevkitGateway.SessionLease lease = gw.startSession("fal-lucy-2-6", "global", "req-2");
        check(tokens.refreshCount == 1, "expected 1 refresh");
        check("bbbbbbbbbbbb".equals(lease.ephemeralToken), "token mismatch");
        check("jwt-v2".equals(http.requests.get(1).bearer), "second request should use refreshed token");
        check(!http.requests.get(0).body.contains("region"), "region should be omitted for lucy");
    }

    private static void testSignedOutRejected() {
        FakeTokens tokens = new FakeTokens();
        tokens.subject = null;
        FakeHttp http = new FakeHttp();
        TryOnDevkitGateway gw = new TryOnDevkitGateway("https://worker.taku.ai", tokens, http);
        check(!gw.isSignedIn(), "should be signed out");
        try {
            gw.startSession("xmax-realtime", "global", "req-3");
            throw new AssertionError("expected failure");
        } catch (TryOnDevkitGateway.Failure f) {
            check("taku_not_signed_in".equals(f.code), "wrong code: " + f.code);
            check(http.requests.isEmpty(), "must not call network when signed out");
        }
    }

    private static void testErrorMappings() {
        check("taku_not_signed_in".equals(TryOnDevkitGateway.mapHttpFailure(401, "{}".getBytes(StandardCharsets.UTF_8)).code), "401");
        check("taku_insufficient_credits".equals(TryOnDevkitGateway.mapHttpFailure(402, "{\"error\":{\"code\":\"insufficient_credits\"}}".getBytes(StandardCharsets.UTF_8)).code), "402");
        check("taku_daily_cap_exceeded".equals(TryOnDevkitGateway.mapHttpFailure(429, "{\"error\":{\"code\":\"daily_promo_cap_exceeded\"}}".getBytes(StandardCharsets.UTF_8)).code), "429 promo");
        check("taku_session_busy".equals(TryOnDevkitGateway.mapHttpFailure(429, "{\"error\":{\"code\":\"concurrency_limit_exceeded\"}}".getBytes(StandardCharsets.UTF_8)).code), "429 concurrency");
        check("taku_service_unavailable".equals(TryOnDevkitGateway.mapHttpFailure(503, "{}".getBytes(StandardCharsets.UTF_8)).code), "503");
    }

    private static void testGenerateGarmentStripsBearerOnMedia() throws Exception {
        FakeTokens tokens = new FakeTokens();
        FakeHttp http = new FakeHttp();
        byte[] fakeJpeg = new byte[32];
        fakeJpeg[0] = (byte) 0xff; fakeJpeg[1] = (byte) 0xd8; fakeJpeg[2] = (byte) 0xff;
        http.enqueue(200, "{\"images\":[{\"url\":\"https://v3.fal.media/files/out/garment.jpg\"}]}");
        http.enqueueBytes(200, fakeJpeg);

        TryOnDevkitGateway gw = new TryOnDevkitGateway("https://worker.taku.ai", tokens, http);
        byte[] got = gw.generateGarment("Navy single-breasted blazer");
        check(got.length == 32, "garment bytes mismatch");
        check(http.requests.size() == 2, "expected 2 requests");
        check("https://worker.taku.ai/service/nano_banana/text_to_image/generate".equals(http.requests.get(0).url), "worker path");
        check("jwt-v1".equals(http.requests.get(0).bearer), "worker must receive bearer");
        check("https://v3.fal.media/files/out/garment.jpg".equals(http.requests.get(1).url), "media url");
        check(http.requests.get(1).bearer == null, "CRITICAL: media CDN must NEVER receive Bearer token");
    }

    private static void testMatteReferencePortraitAndGarment() throws Exception {
        FakeTokens tokens = new FakeTokens();
        FakeHttp http = new FakeHttp();
        byte[] inputJpeg = new byte[]{(byte) 0xff, (byte) 0xd8, (byte) 0xff, (byte) 0xe0, 0, 16};
        byte[] fakePng = new byte[24];
        fakePng[0] = (byte) 0x89; fakePng[1] = 'P'; fakePng[2] = 'N'; fakePng[3] = 'G';

        http.enqueue(200, "{\"image\":{\"url\":\"https://v3.fal.media/files/out/portrait.png\",\"content_type\":\"image/png\"}}");
        http.enqueueBytes(200, fakePng);
        http.enqueue(200, "{\"masks\":[{\"url\":\"https://v3.fal.media/files/out/garment.png\",\"content_type\":\"image/png\"}]}");
        http.enqueueBytes(200, fakePng);

        TryOnDevkitGateway gw = new TryOnDevkitGateway("https://worker.taku.ai", tokens, http);
        byte[] p = gw.matteReference("portrait", inputJpeg, null);
        check(p.length == 24, "portrait png");
        check("https://worker.taku.ai/service/fal_birefnet/matting".equals(http.requests.get(0).url), "birefnet path");
        check(http.requests.get(1).bearer == null, "portrait media must not get bearer");

        byte[] g = gw.matteReference("garment", inputJpeg, "red trench coat");
        check(g.length == 24, "garment png");
        check("https://worker.taku.ai/service/fal_sam3/segment".equals(http.requests.get(2).url), "sam3 path");
        check(http.requests.get(3).bearer == null, "garment media must not get bearer");
    }

    private static void testRejectsUntrustedMediaHost() {
        FakeTokens tokens = new FakeTokens();
        FakeHttp http = new FakeHttp();
        http.enqueue(200, "{\"images\":[{\"url\":\"https://evil.example.com/steal.jpg\"}]}");
        TryOnDevkitGateway gw = new TryOnDevkitGateway("https://worker.taku.ai", tokens, http);
        try {
            gw.generateGarment("Tailored coat");
            throw new AssertionError("expected untrusted host rejection");
        } catch (TryOnDevkitGateway.Failure f) {
            check("taku_service_unavailable".equals(f.code), "wrong code: " + f.code);
            check(http.requests.size() == 1, "must not fetch untrusted media host");
        }
    }
}
