package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.time.ZoneId;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/**
 * {@link FeedAgent} on the phone: the Home Feed's provider and event stream, reached as every trusted
 * caller reaches them ({@code content call} and {@code content read}), a new conversation on the
 * selected runtime, the system language and the device's time zone. Kept apart so that the agent's
 * rules and the cards are tested off the device.
 */
final class FeedAgentOnDevice {
    private static final String FEED = "content://org.agentos.agent.home-feed";
    private static final File DIRECTORY = new File("/data/local/agentos/connectors");

    private FeedAgentOnDevice() {}

    static FeedAgent create(Connectors connectors) {
        ConnectorFeed cards = new ConnectorFeed(DIRECTORY, new ConnectorFeed.Feed() {
            @Override public JSONObject call(String method, JSONObject argument) throws Exception {
                return FeedAgentOnDevice.call(method, argument);
            }

            @Override public String events(String query) throws Exception {
                return MemoryBridge.command("/system/bin/content", "read", "--user", "0", "--uri", FEED + "/events?" + query);
            }
        }, System::currentTimeMillis, ZoneId::systemDefault);
        return new FeedAgent(DIRECTORY, cards, new FeedAgent.Host() {
            @Override public String activeRuntime() {
                return RuntimeManager.activeRuntimeId();
            }

            @Override public String startThread() throws Exception {
                NativeBridge.Call start = new NativeBridge.Call("thread/start", new JSONObject().put("cwd", "/data/local/agentos/work"));
                if (!NativeBridge.inbox.offer(start)) throw new IOException("Agent is busy");
                return start.result.get(35, TimeUnit.SECONDS).getJSONObject("thread").getString("id");
            }

            @Override public boolean usable(String thread) throws Exception {
                if (!RuntimeManager.isCodexThread(thread)) {
                    try {
                        RuntimeManager.readAcpThread(thread);
                        return true;
                    } catch (Exception gone) {
                        // RuntimeManager.readAcpThread throws IOException("THREAD_UNAVAILABLE"), undeclared to Java.
                        if ("THREAD_UNAVAILABLE".equals(gone.getMessage())) return false;
                        throw gone;
                    }
                }
                NativeBridge.Call read = new NativeBridge.Call("thread/read", new JSONObject().put("threadId", thread).put("includeTurns", false));
                if (!NativeBridge.enqueue(read)) throw new IOException("Agent is busy");
                try {
                    read.result.get(35, TimeUnit.SECONDS);
                    return true;
                } catch (java.util.concurrent.ExecutionException failed) {
                    String message = failed.getCause() == null ? "" : String.valueOf(failed.getCause().getMessage());
                    // The app server's answer for a conversation it never wrote down.
                    if (message.startsWith("no rollout found for thread id")) return false;
                    throw failed;
                }
            }
        }, () -> {
            try {
                return ProactiveEvents.shared().bus;
            } catch (IOException unavailable) {
                throw new IllegalStateException("EVENT_BUS_UNAVAILABLE");
            }
        }, connectors::signedInAccount, FeedAgentOnDevice::language, System::currentTimeMillis, ZoneId::systemDefault);
    }

    /** One Home Feed method. {@link ConnectorFeed.Refused} when the Feed answered and said no; any other failure means it was not reached. */
    private static JSONObject call(String method, JSONObject argument) throws Exception {
        String output = MemoryBridge.command("/system/bin/content", "call", "--user", "0", "--uri", FEED, "--method", method, "--arg", argument.toString());
        JSONObject answer = MemoryBridge.contentResult(output);
        if (answer == null) throw new IOException("Home Feed is unavailable");
        if (!answer.optBoolean("ok")) throw new ConnectorFeed.Refused(answer.optString("code", "FEED_ERROR"), answer.optString("message", "Home Feed refused the request"));
        return answer.optJSONObject("result") == null ? new JSONObject() : answer.getJSONObject("result");
    }

    /** The system language: the one the user picked in Settings, else the product's, else the process default. */
    private static String language() {
        for (String key : new String[] {"persist.sys.locale", "ro.product.locale"})
            try {
                String tag = TaskBroker.command("/system/bin/getprop", key).trim();
                if (!tag.isEmpty()) return Locale.forLanguageTag(tag).getLanguage();
            } catch (Exception unavailable) {
                break;
            }
        return Locale.getDefault().getLanguage();
    }
}
