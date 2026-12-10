package org.agentos.lab;

import java.io.IOException;

/** ThreadActivity (the conversation list record) is compiled for AgentViews; it never runs titles here. */
final class ComposerInput {
    static boolean isNote(String text) {return false;}
}

final class MemoryGen {
    static boolean owns(String thread) {return false;}
    static org.json.JSONObject run(String kind,String input,String choice) throws Exception {throw new IOException("No title model on the host");}
    static org.json.JSONObject call(String method,org.json.JSONObject params,int seconds) throws Exception {throw new IOException("No runtime on the host");}
}

final class TurnStep {
    static String clip(String text,int max) {return text.length()<=max?text:text.substring(0,max);}
}
