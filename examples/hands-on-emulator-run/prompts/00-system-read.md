# 00: Read-only system check

**Prompt (Taku Home):**

```
Read this device's Android version and SELinux state, and report their actual values. Read only; do not change settings.
```

Environment: TakuOS 1.4.0 ARM64 emulator on a rented M6 Mac mini, ChatGPT sign-in (Codex). Prompts were typed over adb.

**Result:** Android 17 (API 37), SELinux Enforcing. Checked independently with `getprop` and `getenforce`: match.

**Seen in the activity log:** the first tool call failed (`APPS_NOT_REQUESTED: call request_apps first`); the agent fell back to shell commands and finished. No nudge needed.
