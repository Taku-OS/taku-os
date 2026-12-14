package org.agentos.lab;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONArray;
import org.json.JSONObject;

/** Pure provider policy checks. All endpoints and credentials are non-routable fixtures. */
public final class CodexServicesTest {
    interface Run { void run() throws Exception; }
    private static int checks;
    private static void check(boolean value, String reason) {
        if (!value) throw new AssertionError(reason);
        checks++;
    }
    private static void fails(String code, Run op) throws Exception {
        try { op.run(); throw new AssertionError("accepted " + code); }
        catch (CodexServices.Failure e) { check(code.equals(e.getMessage()) && e.getCause() == null, "safe error"); }
    }
    public static void main(String[] args) throws Exception {
        var openai = new JSONObject().put("kind","openai");
        var provider = CodexServices.provider(openai);
        check(provider.getString("responses").equals("https://api.openai.com/v1"),"official destination");
        check(provider.getString("chat").equals(provider.getString("responses")), "same origin");
        fails("INVALID_ARGUMENT", () -> CodexServices.provider(new JSONObject().put("kind","openai").put("baseUrl","https://other.example")));
        fails("INVALID_ARGUMENT", () -> CodexServices.provider(new JSONObject().put("kind","openai").put("model","skip")));
        var custom = new JSONObject().put("kind","custom").put("baseUrl","https://my.example:8443/api/v1/");
        for (String protocol : new String[]{"chat","responses"}) {
            JSONObject p = CodexServices.provider(custom.put("protocol",protocol));
            check(p.getString(protocol).equals("https://my.example:8443/api/v1") && p.getString("baseAPI").equals(protocol),"protocol");
            check(!p.has("preset") && !p.has(protocol.equals("chat") ? "responses" : "chat"),"one transport");
        }
        fails("INVALID_ARGUMENT", () -> CodexServices.provider(custom.put("protocol","untrusted")));
        for (String value : new String[]{"http://api.example/v1","https://me:pwd@api.example/v1","https://host.example/v1?a=b",
                "https://host.example/v1#secret","https://host.example:65536","https://host.example/v1/../admin",
                "https://host.example/v1/chat/completions","https://host.example/v1/responses/",
                "https://host.example/v1/models","https://host.example/%2e%2e","https://host.example/v1\nnext","//relay.example"}) {
            fails("INVALID_BASE_URL", () -> CodexServices.endpoint(value));
        }
        String fixture = "local-sample-credential";
        AtomicInteger requests = new AtomicInteger();
        CodexServices.Discovery catalog = request -> {
            requests.incrementAndGet();
            check(fixture.equals(request.getString("key")), "discovery gets credential");
            JSONArray items = new JSONArray();
            for (String id : new String[]{"a","org/model","org/model","bad\nname",fixture,"prefix-"+fixture})
                items.put(new JSONObject().put("id",id).put("name",fixture));
            return new JSONObject().put("models",items);
        };
        JSONArray ids=CodexServices.discover(provider, fixture,"",catalog);
        check(ids.length()==2 && ids.getString(1).equals("org/model"),"deduplicated allowlist");
        check(!ids.toString().contains(fixture) && !provider.has("key"),"no private data in public model metadata");
        check(CodexServices.discover(provider,fixture,"org/other",catalog).length()==1 && requests.get()==1,"manual skips discovery");
        fails("INVALID_MODEL_ID", () -> CodexServices.discover(provider,fixture,fixture,catalog));
        fails("MODEL_DISCOVERY_FAILED", () -> CodexServices.discover(provider,fixture,"",body -> { throw new IOException(fixture); }));
        fails("NO_MODELS_FOUND", () -> CodexServices.discover(provider,fixture,"",body -> new JSONObject().put("models",new JSONArray())));
        System.out.println("CodexServicesTest: "+checks+" checks passed");
    }
}
