package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * One compiled, trusted driver. Only describe() crosses IPC. The broker owns the
 * executable, invocation, environment and private identity of an ACP process.
 */
abstract class RuntimeAdapter {
    enum Setup { CODEX, GOOGLE, PROVISIONED }

    final String id, name, approvalName, subtitle;
    final Setup setup;
    final List<String> connections;
    // Adapter contracts, not claims about a user's account or model availability.
    final List<String> capabilities;
    final String systemBinary, devBinary, home, sessionField, modelField;
    final String errorPrefix;

    private RuntimeAdapter(String id, String name, String approvalName, String subtitle, Setup setup,
                           List<String> connections, String executable, String home, String sessionField,
                           String modelField, String errorPrefix) {
        this.id = id;
        this.name = name;
        this.approvalName = approvalName;
        this.subtitle = subtitle;
        this.setup = setup;
        this.connections = List.copyOf(connections);
        this.capabilities = setup == Setup.CODEX
                ? List.of("chat", "default", "stream", "phoneTools", "approvals", "interrupt", "queue", "goals")
                : List.of("chat", "default", "stream", "phoneTools", "approvals", "interrupt");
        this.systemBinary = executable.isEmpty() ? "" : "/system_ext/bin/" + executable;
        this.devBinary = executable.isEmpty() ? "" : "/data/local/agentos/acp/bin/" + executable;
        this.home = home;
        this.sessionField = sessionField;
        this.modelField = modelField;
        this.errorPrefix = errorPrefix;
    }

    final boolean acp() { return setup != Setup.CODEX; }
    final boolean needsAuthStatus() { return setup == Setup.PROVISIONED; }
    final boolean usesCatalog() { return !modelField.isEmpty(); }
    final String binary() {
        if (!acp()) throw new IllegalStateException("NATIVE_RUNTIME");
        return new File(systemBinary).canExecute() ? systemBinary : devBinary;
    }

    // Non-interactive ACP bridges are started directly. No shell, flags or account import.
    List<String> arguments(String binary, boolean login, boolean version) throws IOException {
        if (!acp() || login || version) throw new IOException(errorPrefix + "_OPERATION_FORBIDDEN");
        return List.of(binary);
    }
    void configure(Map<String, String> env, String binary, boolean login) {
        env.put("HOME", home);
        env.put("TMPDIR", home + "/.tmp");
    }
    String companion() { return ""; }

    JSONObject describe(String state) throws Exception {
        return new JSONObject().put("id", id).put("name", name).put("subtitle", subtitle)
                .put("transport", acp() ? "acp" : "app-server")
                .put("setup", setup.name().toLowerCase(java.util.Locale.ROOT))
                .put("connections", new JSONArray(connections)).put("capabilities", new JSONArray(capabilities))
                .put("modelSelection", !acp() ? "connection" : usesCatalog() ? "catalog" : "native")
                .put("state", state);
    }

    static RuntimeAdapter codex() {
        return new RuntimeAdapter("codex", "Codex", "Codex", "ChatGPT", Setup.CODEX,
                List.of("chatgpt", "openai_api", "custom_api"), "", "", "", "", "CODEX") {};
    }

    static RuntimeAdapter antigravity() {
        return new RuntimeAdapter(AgyAcpPolicy.DIRECT_MODE, "Antigravity", "Gemini", "Gemini", Setup.GOOGLE,
                List.of("google"), AgyAcpPolicy.EXECUTABLE, AgyAcpPolicy.DIRECT_HOME, "acpSessionId", "agyModel", "AGY") {
            @Override List<String> arguments(String binary, boolean login, boolean version) {
                if (version) return List.of(binary, "--version");
                return login ? List.of(binary, "acp", "--login") : List.of(binary, "acp");
            }
            @Override void configure(Map<String, String> env, String binary, boolean login) {
                super.configure(env, binary, login);
                env.put("AGY_CLI_DISABLE_AUTO_UPDATE", "1");
                if (login) env.put("BROWSER", "/system/bin/echo");
            }
        };
    }

    static RuntimeAdapter claude() {
        return new RuntimeAdapter("claude_acp", "Claude Code", "Claude Code", "Claude", Setup.PROVISIONED,
                List.of("provisioned"), "claude-agent-acp", "/data/local/agentos/acp/claude-home", "claudeSessionId", "", "CLAUDE") {
            @Override String companion() { return "claude"; }
            @Override void configure(Map<String, String> env, String binary, boolean login) {
                super.configure(env, binary, login);
                env.put("CLAUDE_CONFIG_DIR", home + "/.claude");
                env.put("CLAUDE_AGENT_ACP_PROTOCOL", "v1");
                env.put("CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC", "1");
                env.put("CLAUDE_CODE_EXECUTABLE", new File(binary).getParent() + "/" + companion());
            }
        };
    }

    /** For a pre-provisioned, argument-free ACP v1 bridge with auth/status and native model defaults. */
    static RuntimeAdapter provisioned(String id, String name, String executable) {
        if (!id.matches("[a-z][a-z0-9_]{0,41}_acp") || !executable.matches("[a-z0-9][a-z0-9_-]{0,62}"))
            throw new IllegalArgumentException("INVALID_ACP_ADAPTER");
        return new RuntimeAdapter(id, name, name, name, Setup.PROVISIONED, List.of("provisioned"), executable,
                "/data/local/agentos/acp/" + id + "-home", "session_" + id, "", "ACP") {};
    }
}
