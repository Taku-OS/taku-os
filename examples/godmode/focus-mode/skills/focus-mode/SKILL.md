---
name: focus-mode
description: Use when the user asks to turn Do Not Disturb or Focus Mode on or off, or asks whether it is on.
---

Use `set_focus_mode` to switch Do Not Disturb and `get_focus_mode` to check it. Report the state the tool reads back from the system. If the result has `isError`, or `doNotDisturb` differs from `requested`, tell the user the change did not happen. Do not claim a change the tool did not confirm.
