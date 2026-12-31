// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.json.*;

/**
 * The Skydive handshake against a temporary account file, a scripted service or a proxy on this host,
 * and the shared Codex double. Every token is a fixture made here; nothing leaves the host.
 */
public final class SkydiveHandshakeTest {
  static final String OFFER = "v=0\r\no=- 1 1 IN IP4 0.0.0.0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n", ANSWER = OFFER.replace("- 1 1", "- 2 2");
  static final long NOW = Instant.parse("2026-12-31T00:00:00Z").toEpochMilli();
  static final int AUDIO_UID = 10123;
  static Path account;
  static int owner;

  static void check(boolean value, String label) { if (!value) throw new AssertionError(label); }

  static String token(String name, long minutesLeft) {
    String payload = new JSONObject().put("exp", NOW / 1000 + minutesLeft * 60).put("sub", "user-1").put("jti", name).toString();
    return "e30." + Base64.getUrlEncoder().withoutPadding().encodeToString(payload.getBytes(StandardCharsets.UTF_8)) + ".fixture-signature";
  }
  static void signIn(String mode, String token, String accountId) throws Exception { signIn(mode, token, accountId, "fixture-id-token"); }
  static void signIn(String mode, String token, String accountId, String idToken) throws Exception {
    JSONObject tokens = new JSONObject().put("access_token", token).put("id_token", idToken).put("refresh_token", "fixture-refresh-token");
    if (accountId != null) tokens.put("account_id", accountId);
    Files.deleteIfExists(account);
    Files.writeString(account, new JSONObject().put("auth_mode", mode).put("tokens", tokens).put("last_refresh", "2026-12-30T00:00:00Z").toString());
    Files.setPosixFilePermissions(account, PosixFilePermissions.fromString("rw-------"));
  }

  /** Records what would be sent, and answers from a script (the last answer repeats). */
  static final class Service implements SkydiveHandshake.Service {
    final List<Map<String, String>> headers = Collections.synchronizedList(new ArrayList<>());
    final List<String> bodies = Collections.synchronizedList(new ArrayList<>());
    final Deque<SkydiveHandshake.Reply> replies = new ArrayDeque<>();
    boolean unreachable;
    /** What happens on the phone while the service is still answering. */
    Callable<?> meanwhile = () -> null;
    Service(SkydiveHandshake.Reply... replies) { this.replies.addAll(List.of(replies)); }
    @Override public synchronized SkydiveHandshake.Reply post(Map<String, String> sent, byte[] body, long deadlineMs) throws IOException {
      headers.add(sent); bodies.add(new String(body, StandardCharsets.UTF_8));
      if (unreachable) throw new IOException("upstream detail that must not be reported");
      try { meanwhile.call(); } catch (Exception broken) { throw new AssertionError(broken); }
      return replies.size() > 1 ? replies.poll() : replies.peek();
    }
  }
  static SkydiveHandshake.Reply ok() {
    return new SkydiveHandshake.Reply(200, new JSONObject().put("transport", new JSONObject().put("sdp", ANSWER)).toString().getBytes(StandardCharsets.UTF_8));
  }
  static SkydiveHandshake.Reply status(int code) { return new SkydiveHandshake.Reply(code, "upstream detail that must not be reported".getBytes(StandardCharsets.UTF_8)); }
  static SkydiveHandshake handshake(Service service) {
    return new SkydiveHandshake(account, owner, () -> NativeBridge.askCodex("account/read", new JSONObject().put("refreshToken", true)), service, () -> NOW);
  }
  static JSONObject request() { return new JSONObject().put("op", "exchangeSkydiveOffer").put("offerSdp", OFFER).put("goal", "").put("effort", "medium")
    .put("display", new JSONObject()).put("abilities", new JSONObject().put("speech", true)).put("replies", "none"); }
  /** As a call that opens now would ask. */
  static JSONObject exchange(SkydiveHandshake handshake, JSONObject request) throws Exception {
    if (!request.has("authorization")) request.put("authorization", Objects.requireNonNullElse(handshake.authorization(), "none"));
    return handshake.exchange(request);
  }
  static String code(SkydiveHandshake handshake, JSONObject request) throws Exception {
    try { exchange(handshake, request); } catch (AudioConfigFailure failure) {
      check(!failure.getMessage().contains("upstream detail"), "upstream text is never reported");
      return failure.code;
    }
    return "ok";
  }
  static AtomicInteger codexRotates(String next, String accountId) {
    AtomicInteger calls = new AtomicInteger();
    NativeBridge.codex = (method, params) -> {
      check(method.equals("account/read") && params.length() == 1 && params.getBoolean("refreshToken"), "refresh is Codex's own account/read: " + method + params);
      calls.incrementAndGet();
      Thread.sleep(60);
      if (next != null) signIn("chatgpt", next, accountId);
      return new JSONObject();
    };
    return calls;
  }
  static void codexUnused() { NativeBridge.codex = (method, params) -> { throw new AssertionError("no refresh expected"); }; }

  static void requestShape() throws Exception {
    codexUnused();
    signIn("chatgpt", token("a", 60), "account-1");
    Service service = new Service(ok());
    check(exchange(handshake(service), request().put("goal", "Say hello")).getString("answerSdp").equals(ANSWER), "the answer is returned");
    Map<String, String> headers = service.headers.get(0);
    check(headers.keySet().equals(Set.of("Authorization", "originator", "chatgpt-account-id", "User-Agent", "OAI-Client-Version", "Content-Type")), "headers: " + headers.keySet());
    check(headers.get("Authorization").equals("Bearer " + token("a", 60)) && headers.get("chatgpt-account-id").equals("account-1"), "the system account is used");
    String sent = service.bodies.get(0);
    check(!sent.contains("fixture-id-token") && !sent.contains("fixture-refresh-token") && !sent.contains(token("a", 60)), "no token in the body");
    JSONObject body = new JSONObject(sent), session = body.getJSONObject("session"), transport = body.getJSONObject("transport");
    check(session.getString("type").equals("skydive") && transport.getString("type").equals("webrtc") && transport.getInt("dcid") == 0
      && transport.getString("sdp").equals(OFFER), "body: " + body);
    check(session.getJSONArray("input").getJSONObject(0).getJSONArray("content").getJSONObject(0).getString("text").equals("Say hello"), "the goal is a user turn");
    check(!session.getJSONObject("computer").has("drawing") && session.getString("context").contains("not shared"), "no screen, no drawing");
    signIn("chatgpt", token("a", 60), null);
    check(exchange(handshake(service), request()).has("answerSdp") && !service.headers.get(1).containsKey("chatgpt-account-id"), "an account without an id sends none");
    exchange(handshake(service), request().put("display", new JSONObject().put("width", 336).put("height", 720)).put("replies", "overlay")
      .put("abilities", new JSONObject().put("act", true).put("annotate", true).put("delegate", true).put("speech", true)));
    String context = new JSONObject(service.bodies.get(2)).getJSONObject("session").getString("context");
    check(context.contains("336 by 720") && context.contains("@taku task") && context.contains("@taku look") && context.contains("computer.ink"), "granted abilities are described");
  }

  static void refusedInput() throws Exception {
    codexUnused();
    signIn("chatgpt", token("a", 60), "account-1");
    Service service = new Service(ok());
    for (Object sdp : new Object[] {"", "hello", "v=0\r\n", 7, OFFER + "\u0000", OFFER + "a=" + "x".repeat(SkydiveHandshake.MAX_SDP_CHARS)})
      check(code(handshake(service), request().put("offerSdp", sdp)).equals("INVALID_SDP"), "offer refused");
    for (String field : new String[] {"url", "headers", "endpoint", "context"})
      check(code(handshake(service), request().put(field, "https://example.com")).equals("INVALID_ARGUMENT"), "caller-chosen " + field);
    check(code(handshake(service), request().put("effort", "xhigh")).equals("INVALID_ARGUMENT"), "effort");
    check(code(handshake(service), request().put("replies", "anything")).equals("INVALID_ARGUMENT"), "replies");
    check(code(handshake(service), request().put("abilities", new JSONObject().put("root", true))).equals("INVALID_ARGUMENT"), "abilities");
    check(code(handshake(service), request().put("display", new JSONObject().put("width", 1))).equals("INVALID_ARGUMENT"), "display");
    check(service.headers.isEmpty(), "nothing refused here reaches the service");
  }

  static void accountFile() throws Exception {
    codexUnused();
    Service service = new Service(ok());
    signIn("chatgpt", token("a", 60), "account-1");
    check(handshake(service).signedIn(), "a private ChatGPT account file is a sign-in");
    check(!new SkydiveHandshake(account, owner + 1, () -> { }, service, () -> NOW).signedIn(), "another owner");
    for (String mode : new String[] {"rw-r-----", "rw----r--", "rw--w----", "rwx------"}) {
      Files.setPosixFilePermissions(account, PosixFilePermissions.fromString(mode));
      check(!handshake(service).signedIn() && code(handshake(service), request()).equals("LOGIN_REQUIRED"), "permissions " + mode);
    }
    signIn("chatgpt", token("a", 60), "account-1");
    Path real = account.resolveSibling("real.json");
    Files.move(account, real); Files.createSymbolicLink(account, real);
    check(!handshake(service).signedIn() && code(handshake(service), request()).equals("LOGIN_REQUIRED"), "a symbolic link");
    Files.delete(account); Files.delete(real);
    check(code(handshake(service), request()).equals("LOGIN_REQUIRED"), "no file");
    signIn("apikey", token("a", 60), "account-1");
    check(!handshake(service).signedIn(), "an API key is not a ChatGPT sign-in");
    signIn("chatgpt", "two\r\nlines", "account-1");
    check(!handshake(service).signedIn(), "a token that is not one header value");
    signIn("chatgpt", token("a", 60), "account\r\n-1");
    check(!handshake(service).signedIn(), "an account id that is not one header value");
    check(service.headers.isEmpty(), "none of these reach the service");
  }

  static void refresh() throws Exception {
    // Less than five minutes left: refreshed first, then sent once with the new token.
    signIn("chatgpt", token("old", 4), "account-1");
    AtomicInteger calls = codexRotates(token("new", 60), "account-1");
    Service service = new Service(ok());
    check(code(handshake(service), request()).equals("ok") && calls.get() == 1 && service.headers.size() == 1, "one refresh, one request");
    check(service.headers.get(0).get("Authorization").equals("Bearer " + token("new", 60)), "the rotated token is sent");

    // A 401 is retried exactly once.
    signIn("chatgpt", token("old", 60), "account-1");
    calls = codexRotates(token("new", 60), "account-1");
    service = new Service(status(401), ok());
    check(code(handshake(service), request()).equals("ok") && calls.get() == 1 && service.headers.size() == 2, "one retry after a 401");
    signIn("chatgpt", token("old", 60), "account-1");
    calls = codexRotates(token("new", 60), "account-1");
    service = new Service(status(401));
    check(code(handshake(service), request()).equals("LOGIN_REQUIRED") && calls.get() == 1 && service.headers.size() == 2, "a second 401 ends it");

    // Codex answering without rotating, failing, or switching accounts is never taken for a refresh.
    signIn("chatgpt", token("old", 60), "account-1");
    codexRotates(null, null);
    service = new Service(status(401));
    check(code(handshake(service), request()).equals("REFRESH_FAILED") && service.headers.size() == 1, "an unchanged token");
    NativeBridge.codex = (method, params) -> { throw new IOException("runtime detail"); };
    check(code(handshake(service), request()).equals("REFRESH_FAILED"), "a failed refresh");
    codexRotates(token("other", 60), "account-2");
    check(code(handshake(service), request()).equals("ACCOUNT_CHANGED") && service.headers.size() == 3, "another account is not used in this session");

    // A token that does not say when it ends goes by the last refresh.
    signIn("chatgpt", "opaque-token", "account-1");
    codexUnused();
    service = new Service(ok());
    check(code(handshake(service), request()).equals("ok"), "refreshed yesterday");
    JSONObject old = new JSONObject(Files.readString(account)).put("last_refresh", "2026-12-20T00:00:00Z");
    Files.writeString(account, old.toString());
    calls = codexRotates("opaque-token-2", "account-1");
    check(code(handshake(service), request()).equals("ok") && calls.get() == 1, "refreshed eleven days ago");
  }

  static void concurrentRefresh() throws Exception {
    signIn("chatgpt", token("old", 1), "account-1");
    AtomicInteger calls = codexRotates(token("new", 60), "account-1");
    Service service = new Service(ok());
    SkydiveHandshake shared = handshake(service);
    ExecutorService pool = Executors.newFixedThreadPool(8);
    List<Future<String>> results = new ArrayList<>();
    CountDownLatch start = new CountDownLatch(1);
    for (int i = 0; i < 8; i++) results.add(pool.submit(() -> { start.await(); return code(shared, request()); }));
    start.countDown();
    for (Future<String> result : results) check(result.get(10, TimeUnit.SECONDS).equals("ok"), "every caller connects");
    pool.shutdown();
    check(calls.get() == 1, "one refresh for all: " + calls.get());
    check(service.headers.stream().allMatch(sent -> sent.get("Authorization").equals("Bearer " + token("new", 60))), "all with the new token");
  }

  static void upstream() throws Exception {
    codexUnused();
    signIn("chatgpt", token("a", 60), "account-1");
    Object[][] outcomes = {{403, "FORBIDDEN"}, {429, "RATE_LIMITED"}, {500, "NETWORK_ERROR"}, {302, "INVALID_SDP"}, {400, "INVALID_SDP"}, {200, "INVALID_SDP"}};
    for (Object[] outcome : outcomes) {
      Service service = new Service(status((Integer) outcome[0]));
      check(code(handshake(service), request()).equals(outcome[1]) && service.headers.size() == 1, "HTTP " + outcome[0] + " is not retried");
    }
    Service offline = new Service(ok()); offline.unreachable = true;
    check(code(handshake(offline), request()).equals("NETWORK_ERROR") && offline.headers.size() == 1, "no network is not retried");
  }

  /** A call belongs to the sign-in it was opened with, reconnects included, until that changes. */
  static void oneSignInPerCall() throws Exception {
    codexUnused();
    signIn("chatgpt", token("a", 60), "account-1");
    Service service = new Service(ok());
    SkydiveHandshake skydive = handshake(service);
    String call = skydive.authorization();
    check(call != null && !call.contains("account-1") && !call.contains("user-1") && call.equals(skydive.authorization()), "names the sign-in, not the person: " + call);
    check(!call.equals(handshake(service).authorization()), "good for this broker only");
    JSONObject bound = request().put("authorization", call);
    check(code(skydive, bound).equals("ok") && code(skydive, bound).equals("ok"), "connects and reconnects");
    signIn("chatgpt", token("rotated", 60), "account-1");
    check(call.equals(skydive.authorization()) && code(skydive, bound).equals("ok"), "rotated tokens are the same sign-in");
    check(code(skydive, request().put("authorization", 7)).equals("INVALID_ARGUMENT"), "a call without one");
    int sent = service.headers.size();

    String other = new JSONObject().put("exp", NOW / 1000 + 3600).put("sub", "user-2").toString();
    signIn("chatgpt", "e30." + Base64.getUrlEncoder().withoutPadding().encodeToString(other.getBytes(StandardCharsets.UTF_8)) + ".s", "account-1");
    check(code(skydive, bound).equals("ACCOUNT_CHANGED"), "another person in the same workspace");
    signIn("chatgpt", token("b", 60), "account-2");
    check(code(skydive, bound).equals("ACCOUNT_CHANGED"), "another account");
    signIn("chatgpt", token("a", 60), "account-1");
    check(code(skydive, bound).equals("ACCOUNT_CHANGED") && service.headers.size() == sent, "nor does the first one come back, and nothing was sent");

    // Changes while the service is still answering.
    for (Callable<?> change : List.<Callable<?>>of(() -> { signIn("chatgpt", token("b", 60), "account-2"); return null; }, () -> Files.deleteIfExists(account),
        () -> { Files.delete(account); check(skydive.authorization() == null, "signed out"); signIn("chatgpt", token("a", 60), "account-1"); return null; })) {
      signIn("chatgpt", token("a", 60), "account-1");
      service.meanwhile = change;
      check(code(skydive, request().put("authorization", skydive.authorization())).equals("ACCOUNT_CHANGED"), "the answer belongs to a sign-in that is gone");
      service.meanwhile = () -> null;
    }
  }

  /** Signed out and in again as the same person while a token was being renewed: those credentials are not for this call. */
  static void sameAccountSignedInAgain() throws Exception {
    String earlier = "e30." + Base64.getUrlEncoder().withoutPadding().encodeToString("{\"auth_time\":100}".getBytes(StandardCharsets.UTF_8)) + ".s";
    String later = "e30." + Base64.getUrlEncoder().withoutPadding().encodeToString("{\"auth_time\":200}".getBytes(StandardCharsets.UTF_8)) + ".s";
    // Renewed ahead of time, and after a 401.
    for (int minutesLeft : new int[] {4, 60}) for (String how : new String[] {"read while signed out", "reported by Codex", "told by the token"}) {
      Service service = new Service(status(401), ok());
      SkydiveHandshake skydive = handshake(service);
      signIn("chatgpt", token("old", minutesLeft), "account-1", earlier);
      NativeBridge.codex = (method, params) -> {
        Files.delete(account);
        if (how.startsWith("read")) check(!skydive.signedIn(), "signed out");
        signIn("chatgpt", token("new", 60), "account-1", how.startsWith("told") ? later : earlier);
        if (how.startsWith("reported")) skydive.signedInAgain();
        return new JSONObject();
      };
      check(code(skydive, request()).equals("ACCOUNT_CHANGED"), how);
      check(service.headers.stream().noneMatch(sent -> sent.get("Authorization").contains(token("new", 60))) && service.headers.size() == (minutesLeft == 60 ? 1 : 0), "nothing of the new sign-in is sent: " + how);
      codexUnused();
      Service next = new Service(ok());
      check(code(handshake(next), request()).equals("ok"), "a new call uses it");
    }
    // A sign-in that Codex renews keeps its time; a file it is still writing is no sign-out.
    SkydiveHandshake skydive = handshake(new Service(ok()));
    signIn("chatgpt", token("a", 60), "account-1", earlier);
    String call = skydive.authorization(), whole = Files.readString(account);
    Files.writeString(account, whole.substring(0, 40)); check(skydive.authorization() == null, "unreadable for now");
    signIn("chatgpt", token("b", 60), "account-1", earlier); check(call.equals(skydive.authorization()), "still the same sign-in");
  }

  /** The real service through the phone's proxy setting: the broker's own traffic reaches the internet no other way. */
  static void phoneNetwork() throws Exception {
    codexUnused();
    signIn("chatgpt", token("a", 60), "account-1");
    // The proxy sees the request without TLS; one that goes past it is counted and never leaves the host.
    AtomicInteger direct = new AtomicInteger();
    URL.setURLStreamHandlerFactory(protocol -> !protocol.equals("https") ? null : new URLStreamHandler() {
      @Override protected URLConnection openConnection(URL url) throws IOException { direct.incrementAndGet(); throw new ConnectException("direct"); }
      @Override protected URLConnection openConnection(URL url, Proxy proxy) throws IOException { return new URL("http", url.getHost(), url.getFile()).openConnection(proxy); }
    });
    List<String> requests = Collections.synchronizedList(new ArrayList<>());
    BlockingQueue<SkydiveHandshake.Reply> replies = new LinkedBlockingQueue<>();
    HttpServer proxy = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    proxy.createContext("/", exchange -> {
      String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
      requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI() + " " + exchange.getRequestHeaders().getFirst("Authorization") + " " + body.contains("\"skydive\""));
      SkydiveHandshake.Reply reply = replies.remove();
      exchange.getResponseHeaders().set("Location", "http://chatgpt.com/elsewhere");
      exchange.sendResponseHeaders(reply.status(), reply.body().length);
      try (OutputStream out = exchange.getResponseBody()) { out.write(reply.body()); }
    });
    proxy.start();
    Path setting = Files.createTempFile("network-proxy-", "");
    try {
      int port = proxy.getAddress().getPort();
      SkydiveHandshake skydive = new SkydiveHandshake(account, owner, () -> { }, new SkydiveHandshake.ChatGptService(new PhoneNetwork(setting.toFile(), port)), () -> NOW);
      Files.writeString(setting, "http://127.0.0.1:" + port + "\n");
      replies.add(ok());
      String sent = "POST http://chatgpt.com/realtime/sd Bearer " + token("a", 60) + " true";
      check(exchange(skydive, request()).getString("answerSdp").equals(ANSWER) && requests.equals(List.of(sent)), "the offer goes through the proxy: " + requests.size());
      replies.add(status(302));
      check(code(skydive, request()).equals("INVALID_SDP") && requests.equals(List.of(sent, sent)), "a redirect is not followed through the proxy");
      check(direct.get() == 0, "nothing goes past the proxy");
      Files.writeString(setting, "http://proxy.example.com:7890");
      check(code(skydive, request()).equals("NETWORK_ERROR") && direct.get() == 0, "an unusable proxy setting is no reason to go direct");
      Files.delete(setting);
      check(code(skydive, request()).equals("NETWORK_ERROR") && direct.get() == 1 && requests.size() == 2, "without a proxy setting the phone's own route is used");
    } finally { proxy.stop(0); Files.deleteIfExists(setting); }
  }

  /** The bridge in front: who may ask, when, and that the assistant's own route plays no part. */
  static void bridge() throws Exception {
    codexUnused();
    signIn("chatgpt", token("a", 60), "account-1");
    Service service = new Service(ok());
    SkydiveHandshake skydive = handshake(service);
    // The assistant runs on Magpie: its route file exists, and neither it nor the account file is written.
    Path connection = SystemAi.ROOT.toPath().resolve("connection.json");
    Files.writeString(connection, "{\"provider\":\"magpie\",\"requires_openai_auth\":false}");
    String route = Files.readString(connection), signIn = Files.readString(account);
    check(new JSONObject(AudioConfigBridge.handshake("org.agentos.audio", request().put("authorization", skydive.authorization()), skydive)).getString("code").equals("FORBIDDEN"), "Skydive is not selected yet");
    AudioConfigBridge.settings(new JSONObject().put("op", "settings").put("action", "selectLiveProvider").put("profileId", "skydive"));
    JSONObject connected = new JSONObject(AudioConfigBridge.handshake("org.agentos.audio", request().put("authorization", skydive.authorization()), skydive));
    check(connected.getBoolean("ok") && connected.getJSONObject("result").getString("answerSdp").equals(ANSWER) && connected.getJSONObject("result").length() == 1, "the engine connects");
    check(Files.readString(connection).equals(route) && Files.readString(account).equals(signIn), "the Magpie route and the account stay as they were");
    int sent = service.headers.size();
    for (String caller : new String[] {AudioConfigBridge.AGENT_UI_PACKAGE, null, "com.example.app"})
      check(new JSONObject(AudioConfigBridge.handshake(caller, request().put("authorization", skydive.authorization()), skydive)).getString("code").equals("FORBIDDEN"), "caller " + caller);
    check(AudioConfigBridge.verifiedClient(AUDIO_UID, new String[] {"org.agentos.audio"}, false) == null, "a package of that name without the platform signature");
    check(AudioConfigBridge.verifiedClient(AUDIO_UID, new String[] {"org.agentos.audio", "other"}, true) == null, "a shared uid");
    SystemAi.audioEnabled = false;
    check(new JSONObject(AudioConfigBridge.handshake("org.agentos.audio", request().put("authorization", skydive.authorization()), skydive)).getString("code").equals("FORBIDDEN"), "voice is paused");
    SystemAi.audioEnabled = true;
    check(service.headers.size() == sent, "no refused caller reaches the service");

    // The user pauses voice while ChatGPT is answering: the answer is thrown away.
    service.meanwhile = () -> { SystemAi.audioEnabled = false; return null; };
    check(new JSONObject(AudioConfigBridge.handshake("org.agentos.audio", request().put("authorization", skydive.authorization()), skydive)).getString("code").equals("FORBIDDEN"), "paused meanwhile");
    SystemAi.audioEnabled = true;
    // The account changes meanwhile: the engine is told at once, so that it ends the calls of the old one.
    BlockingQueue<String> engine = new LinkedBlockingQueue<>();
    Closeable socket = () -> { };
    AudioConfigBridge.attach(socket, engine);
    check(new JSONObject(engine.poll()).getJSONObject("live").isNull("skydiveAuthorization"), "the engine learns the sign-in a call is bound to, absent on this host");
    service.meanwhile = () -> { signIn("chatgpt", token("b", 60), "account-2"); return null; };
    JSONObject refused = new JSONObject(AudioConfigBridge.handshake("org.agentos.audio", request().put("authorization", skydive.authorization()), skydive));
    check(refused.getString("code").equals("ACCOUNT_CHANGED") && !refused.has("result") && engine.size() == 1, "refused and reported: " + refused);
    service.meanwhile = () -> null;
    try { AudioConfigBridge.settings(new JSONObject().put("op", "settings").put("action", "exchangeSkydiveOffer")); throw new AssertionError("settings must not exchange"); }
    catch (AudioConfigFailure unsupported) { check(unsupported.code.equals("UNSUPPORTED_OPERATION"), "the settings API has no handshake"); }
    JSONObject live = AudioConfigBridge.settings(new JSONObject().put("op", "settings").put("action", "read")).getJSONObject("live");
    check(live.get("chatgptLiveSignedIn").equals(false) && live.get("configured").equals(false), "settings report the system account, absent on this host");
    check(!live.has("skydiveAuthorization"), "only the engine is told which sign-in it is");
  }

  public static void main(String[] args) throws Exception {
    Path directory = Files.createTempDirectory("skydive-handshake-");
    account = directory.resolve("auth.json");
    owner = (Integer) Files.getAttribute(directory, "unix:uid");
    PrintStream out = System.out, err = System.err;
    ByteArrayOutputStream logged = new ByteArrayOutputStream();
    System.setOut(new PrintStream(logged, true)); System.setErr(new PrintStream(logged, true));
    try { requestShape(); refusedInput(); accountFile(); refresh(); concurrentRefresh(); upstream(); oneSignInPerCall(); sameAccountSignedInAgain(); phoneNetwork(); bridge(); }
    finally { System.setOut(out); System.setErr(err); Files.deleteIfExists(account); Files.deleteIfExists(directory); }
    check(logged.size() == 0, "the handshake logs nothing");
    out.println("PASS SkydiveHandshakeTest: fixed request, account file checks, one shared Codex refresh, single 401 retry, one sign-in per call also across a renewal, the phone's proxy setting, engine-only access, Magpie untouched, nothing logged");
  }
}
