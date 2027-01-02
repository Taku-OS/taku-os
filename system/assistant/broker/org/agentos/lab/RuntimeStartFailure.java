package org.agentos.lab;

/**
 * Why a task's agent runtime could not start. These end a task before its prompt is sent, so unlike
 * a failure during execution there are no results to check. Constant names are the runtime error codes.
 */
enum RuntimeStartFailure {
    AGY_SIGN_IN_REQUIRED("Sign in to agy with Google in Settings, then try again."),
    AGY_MODEL_UNAVAILABLE("The selected agy model is no longer available. Refresh your models and choose another one."),
    AGY_MODEL_LIST_UNAVAILABLE("agy did not return usable models. Refresh the account in Settings."),
    AGY_MODEL_FORBIDDEN("Your Google account cannot use this agy model. Choose a model you have access to."),
    AGY_QUOTA_EXCEEDED("The agy quota has been reached. Check usage or try again later."),
    AGY_SESSION_UNSUPPORTED("This agy version cannot restore conversations. Check for an update."),
    AGY_MCP_UNSUPPORTED("This agy version cannot connect to phone tools. Check for an update."),
    AGY_UNAVAILABLE("agy is unavailable. Check your connection and review any actions before retrying."),
    RUNTIME_NOT_INSTALLED("This conversation's agent runtime is not installed. Install it in Settings, or start a new task with an installed default runtime."),
    RUNTIME_NOT_FOUND("This conversation's agent runtime was removed. Start a new task with the default runtime."),
    RUNTIME_UNAVAILABLE("This conversation's agent runtime is unavailable. The task did not run. Please retry later.");

    final String message;

    RuntimeStartFailure(String message) {
        this.message = message;
    }

    static RuntimeStartFailure fromCode(String code) {
        for (RuntimeStartFailure value : values()) if (value.name().equals(code)) return value;
        return null;
    }

    static RuntimeStartFailure fromMessage(String message) {
        for (RuntimeStartFailure value : values()) if (value.message.equals(message)) return value;
        return null;
    }
}
