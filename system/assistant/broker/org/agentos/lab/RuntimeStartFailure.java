package org.agentos.lab;

/**
 * Why a task's agent runtime could not start. These end a task before its prompt is sent, so unlike
 * a failure during execution there are no results to check. Constant names are the runtime error codes.
 */
enum RuntimeStartFailure {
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
