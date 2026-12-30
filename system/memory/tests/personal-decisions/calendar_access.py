"""On a disposable offline AVD, pass its serial and a synthetic upcoming calendar event ID.
Requires an existing read grant and no selected events. Does not create a calendar account.
"""
import sys
from replay import assistant, call, memory, serial, shell


def run(event_id):
    assert serial.startswith("emulator-") and shell("getprop", "ro.hardware") == "ranchu"
    assert shell("settings", "get", "global", "airplane_mode_on") == "1"
    package = "org.agentos.assistant"
    permission = "android.permission.READ_CALENDAR"
    assert permission + ": granted=true" in shell("dumpsys", "package", package)
    before = call(memory, "decisions/sources")
    assert not any(x["kind"] == "calendar" for x in before["items"])
    page = call(assistant, "decisions/calendar")
    event = next(x for x in page["items"] if x["eventId"] == event_id)
    selection = {k: event[k] for k in ("calendarId", "eventId", "begin", "end")}
    selected = call(memory, "decisions/sourcePolicy", dict(selection, action="select",
                    revision=before["revision"], notify=False))
    try:
        assert any(x.get("eventId") == event_id for x in call(assistant, "decisions/sources")["items"])
        # No provider reads between revocation and re-grant. A read would
        # perform cleanup itself and mask a missed permission change.
        shell("pm", "revoke", package, permission)
        shell("pm", "grant", package, permission)
        page = call(memory, "decisions/sources")
        assert not any(x["kind"] == "calendar" for x in page["items"]), page
        selected = call(memory, "decisions/sourcePolicy", dict(selection, action="select",
                        revision=page["revision"], notify=False))
        shell("pm", "revoke", package, permission)
        assert permission + ": granted=false" in shell("dumpsys", "package", package)
        # System UID alone must not authorize a previously selected instance.
        for provider in (assistant, memory):
            page = call(provider, "decisions/calendar")
            assert page["state"] == "permission" and not page.get("items")
            assert not any(x["kind"] == "calendar" for x in call(provider, "decisions/sources")["items"])
    finally:
        shell("pm", "grant", package, permission)
        after = call(memory, "decisions/sources")
        for item in after["items"]:
            if item.get("eventId") == event_id and item["version"] == selected["revision"]:
                call(memory, "decisions/sourcePolicy", dict(action="remove", revision=after["revision"],
                                                           occurrenceId=item["occurrenceId"]))
    assert not any(x["kind"] == "calendar" for x in after["items"])
    assert call(assistant, "decisions/calendar")["state"] == "ready"
    print("PASS calendar selection, provider parity, system-UID revocation and no replay after regrant")


if __name__ == "__main__":
    run(int(sys.argv[2]))
