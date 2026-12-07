# Hardware broker (P0a spike)

Host-only prototype of the hardware broker described in `docs/hardware-direct-access-design.md`:
camera hub fan-out, frame records, CDC-ACM serial, leases with watchdog safe stop, emergency stop,
and the third-party access gate. Nothing here is built into the ROM yet.

- `src/` broker logic in plain Java, Android types replaced by small interfaces
- `tests/HardwareSpikeTest.java` host checks
- `contract/open-access.schema.json` draft provider contract
- `sepolicy/taku_hardware.te.draft` SELinux draft (not built), checked by `tests/hardware-sepolicy-draft.test.py`

Run: `system/hardware/test.sh` (JDK 17+ on `PATH` or `JAVA_HOME`).
