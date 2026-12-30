"""Run on a disposable offline AVD with a writable local calendar and notification grant.
Pass the emulator serial and calendar ID. Only synthetic events are created and removed.
"""
import time
import uuid
from replay import call, memory, serial, shell

provider = "content://com.android.calendar/"
app = "org.agentos.memory"
permission = "android.permission.POST_NOTIFICATIONS"


def insert(table, **values):
    args = ["content", "insert", "--uri", provider + table]
    for name, value in values.items():
        kind = "s" if isinstance(value, str) else "l"
        args.extend(["--bind", f"{name}:{kind}:{value}"])
    output = shell(*args)
    assert not output, output


def select(row):
    params = {k: row[k] for k in ("eventId", "calendarId", "begin", "end")}
    call(memory, "decisions/sourcePolicy", dict(params, action="select", notify=True,
         revision=call(memory, "decisions/sources")["revision"]))


def run(calendar):
    assert serial.startswith("emulator-") and shell("getprop", "ro.hardware") == "ranchu"
    assert shell("settings", "get", "global", "airplane_mode_on") == "1"
    assert permission + ": granted=true" in shell("dumpsys", "package", app)
    title = "Fixture-" + uuid.uuid4().hex[:10]
    start = (int(time.time() // 60) + 12) * 60000

    def events():
        return [r for r in call(memory, "decisions/calendar")["items"] if r["title"] == title]

    try:
        for minutes in (30, 60):
            insert("events", calendar_id=calendar, title=title, dtstart=start,
                   dtend=start + minutes * 60000, eventTimezone="UTC")
        rows = events()
        assert len(rows) == 2 and rows[0]["calendarName"] and rows[0]["end"] != rows[1]["end"], rows
        email, alert = [r["eventId"] for r in rows]
        insert("reminders", event_id=email, method=2, minutes=10)
        insert("reminders", event_id=alert, method=1, minutes=10)
        rows = events()
        assert [r["hasAlarm"] for r in rows] == [False, True], rows
        print("PASS email-only vs local alert, same title/start, calendar name and distinct end")
        select(rows[1])
        shell("pm", "revoke", app, permission)
        select(rows[0])
        key = f"cal:{email}:{start}"
        blocked = next(r for r in call(memory, "decisions/sources")["items"] if r["occurrenceId"] == key)
        assert blocked["state"] == "blocked", blocked
        shell("pm", "grant", app, permission)
        # The 60-second retry is inexact. Android may batch it with other alarms.
        for _ in range(150):
            notices = shell("cmd", "notification", "list")
            if key in notices:
                break
            time.sleep(1)
        assert notices.count(key) == 1 and f"cal:{alert}:{start}" not in notices, notices
        print("PASS restored notification permission, single retry and no native-alert duplicate")
    finally:
        shell("pm", "grant", app, permission)
        shell("content", "delete", "--uri", provider + "events", "--where", f"title='{title}'")
        call(memory, "decisions/sources")


if __name__ == "__main__":
    import sys
    run(int(sys.argv[2]))
