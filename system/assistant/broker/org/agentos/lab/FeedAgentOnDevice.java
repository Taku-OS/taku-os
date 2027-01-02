package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/**
 * {@link FeedAgent} on the phone: the Home Feed's provider reached via
 * {@code content call}, the NSH project compiler and its library ({@link PhoneGenUi#build}, {@link PhoneGenUi#library}), a new conversation on the
 * selected runtime, the system language and the device's time zone. Kept apart so that the agent's
 * rules and the cards are tested off the device.
 */
final class FeedAgentOnDevice {
    private static final String FEED = "content://org.agentos.agent.home-feed";
    private static final File DIRECTORY = new File("/data/local/agentos/connectors");

    private FeedAgentOnDevice() {}

    static FeedAgent create(Connectors connectors) {
        ConnectorFeed.Projects projects = new ConnectorFeed.Projects() {
            @Override public JSONObject build(String presentationRef, JSONObject project) throws Exception {
                return PhoneGenUi.build(presentationRef, project);
            }

            @Override public JSONObject files(JSONObject project) throws Exception {
                return PhoneGenUi.projectFiles(project);
            }

            @Override public JSONObject library() throws Exception {
                return PhoneGenUi.library();
            }
        };
        ConnectorFeed cards = new ConnectorFeed(DIRECTORY, FeedAgentOnDevice::call, projects, System::currentTimeMillis, DeviceZone::current);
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
                        RuntimeManager.requireAvailableAcpThread(thread);
                        RuntimeManager.readAcpThread(thread);
                        return true;
                    } catch (Exception gone) {
                        // Both throw IOException("THREAD_UNAVAILABLE").
                        if ("THREAD_UNAVAILABLE".equals(gone.getMessage())) return false;
                        throw gone;
                    }
                }
                return FeedAgent.codexUsable(thread, resume -> {
                    NativeBridge.Call call = resume
                            ? new NativeBridge.Call("thread/resume", CodexAppServer.options(HarnessContext.background(thread))
                                    .put("threadId", thread).put("excludeTurns", true))
                            : new NativeBridge.Call("thread/read", new JSONObject().put("threadId", thread).put("includeTurns", false));
                    if (!NativeBridge.enqueue(call)) throw new IOException("Agent is busy");
                    call.result.get(35, TimeUnit.SECONDS);
                });
            }
        }, () -> {
            try {
                return ProactiveEvents.shared().bus;
            } catch (IOException unavailable) {
                throw new IllegalStateException("EVENT_BUS_UNAVAILABLE");
            }
        }, connectors::signedInAccount, FeedAgentOnDevice::language, System::currentTimeMillis, DeviceZone::current);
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
