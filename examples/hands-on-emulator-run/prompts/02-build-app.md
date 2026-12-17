# 02: Build an app on the phone (Token Tally)

**Prompt (Taku Home):**

```
Build me a simple app called "Token Tally": I enter an AI model name, input tokens and output tokens, and it shows the cost using prices I can edit. Keep a history list. Then open it.
```

Environment: TakuOS 1.4.0 ARM64 emulator on a rented M6 Mac mini, ChatGPT sign-in (Codex). Prompts were typed over adb.

**Result:** no nudge. It built a local web app served on the phone (`http://127.0.0.1:8765`) and opened it in the browser. About 3 to 8 minutes, 80+ activity steps.

**Scope:** a local web app was the outcome in this test environment (Taku OS 1.4.0 ARM64 emulator, ChatGPT sign-in). It does not mean that Taku OS always builds web apps.

**Limit, stated by the agent itself:** native installation was not available, and the local server may need restarting after a reboot.

**Checked:** 1,000,000 input at $1/M + 200,000 output at $5/M = $2.00, saved to history.
