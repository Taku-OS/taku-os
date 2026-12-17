# 01: Change two settings, then verify

**Prompt (Taku Home):**

```
Turn off dark mode and set the screen timeout to 2 minutes, then read both settings back to confirm.
```

Environment: TakuOS 1.4.0 ARM64 emulator on a rented M6 Mac mini, ChatGPT sign-in (Codex). Prompts were typed over adb.

**Result:** dark mode off, timeout 2 minutes. Verified: `cmd uimode night` = no, `screen_off_timeout` = 120000.

**Seen in the activity log:** 7 steps, one `Run command` failed and the agent recovered. No nudge needed.

(Dark mode was already on at the start, so the prompt turns it off to make the change visible.)
