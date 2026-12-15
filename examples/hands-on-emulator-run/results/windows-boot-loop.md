# Windows x86_64 preview: boot loop (Dec 9, 2026)

- Image: `TakuOS-Emulator-x86_64-Windows-20261203.zip`, SHA-256 `bcc3c493dd125da3c6e475f52e473abd97ee1305c0149ea9edef713953f0ef5c` (matches the release page)
- Host: Windows 11, 16 GB RAM, WHPX usable, Android Emulator 37.4.3
- Reports `TakuOS 1.4.4`, API 37, but `sys.boot_completed` never becomes 1.
- logcat:

```
FATAL EXCEPTION IN SYSTEM PROCESS: main
java.lang.IllegalStateException: Signature|privileged permissions not in privileged permission allowlist:
{org.agentos.assistant (/system_ext/priv-app/TakuAssistant): android.permission.MODIFY_AUDIO_ROUTING}
```

- Same with `-gpu host` and `-gpu swiftshader_indirect`.
- Cause: the assistant's privapp allowlist (`system/assistant/privapp-permissions.xml`) lacked the permission until #200 (merged 2026-12-09, after this image). Not rerun on a build with the fix.
