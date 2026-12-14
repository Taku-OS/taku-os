package org.agentos.assistant;

import org.json.JSONObject;

public final class RuntimeAccountStatusTest {
    public static void main(String[] args) throws Exception {
        for (String kind : new String[]{"agy_acp", "claude_acp", "sample_acp"}) {
            JSONObject view = new JSONObject().put("kind",kind).put("connected",true).put("url","hidden").put("code","hidden");
            JSONObject legacy = AccountStatus.status(view);
            if (legacy.getBoolean("aiAvailable") == kind.equals("sample_acp")) throw new AssertionError("legacy kind");
            for (boolean direct : new boolean[]{true,false}) {
                JSONObject status = AccountStatus.status(view.put("directRuntime",direct));
                if (status.getBoolean("aiAvailable") != direct || status.getBoolean("chatgptConnected")
                        || status.has("code") || status.has("url")) throw new AssertionError("direct account flag");
            }
            if (AccountStatus.status(view.put("directRuntime",true).put("connected",false)).getBoolean("aiAvailable"))
                throw new AssertionError("disconnected");
        }
        System.out.println("RuntimeAccountStatusTest passed");
    }
}
