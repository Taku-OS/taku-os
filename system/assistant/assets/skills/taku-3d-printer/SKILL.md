---
name: taku-3d-printer
description: Send sliced G-code to a 3D printer on the phone's local network (Moonraker/Klipper or OctoPrint), start or stop a print and read the printer's state with the lan_printer tools. Also use for 3D 打印机、局域网打印、开始打印、取消打印、打印机状态、Klipper、OctoPrint.
---

# Local-network 3D printer

Use the built-in `lan_printer` tools. Taku talks to the printer directly over the phone's Wi-Fi,
through Moonraker (Klipper) or OctoPrint, and only to a printer that needs no API key. If this
conversation does not have `lan_printer`, ask the user to start a new conversation.

## Find the printer

- v1 does not scan the network. Ask the user for the printer's **private IPv4 address and port**,
  for example `192.168.1.50` and `7125`. Moonraker usually listens on 7125, OctoPrint on 80 or 5000.
- Only plain addresses in 10.x, 172.16–31.x or 192.168.x are accepted. Host names (`octopi.local`),
  IPv6, URLs, this phone's own address and loopback are refused with `INVALID_TARGET`; ask for the
  numeric address instead of guessing.
- Call `lan_printer.probe` first. It names the interface (Moonraker or OctoPrint) and its version,
  and `workspace`: this conversation's own directory for printer files.

## Tools

| Tool | Arguments | What happens |
| --- | --- | --- |
| `probe` | `host`, `port` | Reads which interface answers, and returns `workspace`. Read-only. |
| `status` | `host`, `port` | Reads the state (standby, printing, paused, complete, cancelled, error, offline), the running job and `workspace`. Read-only. |
| `upload` | `host`, `port`, `path`, `display_name` | Uploads G-code (or, to OctoPrint only, an STL) without printing. In an ask-permission conversation the user confirms a card first. |
| `print` | `host`, `port`, `path`, `display_name` | Uploads G-code and starts it. **Always** shows a native confirmation card. |
| `cancel` | `host`, `port` | Stops the print running now. **Always** shows a native confirmation card naming that print. |

- `path` is one of two things:
  - a chat attachment the user sent in this conversation: pass its local path as it is (at most 20 MB);
  - a file this conversation made or copied: save it inside the `workspace` directory that `probe`
    and `status` return (create it with `mkdir -p` first) and pass that path (at most 100 MB).
  Any other path, including the shared `/data/local/agentos/work/` and `/data/local/agentos/tmp/`
  and another conversation's workspace, is refused with `PATH_NOT_ALLOWED` before the printer is
  contacted. Every conversation shares one `work/` directory with full file access, so this rule only
  keeps conversations from sending each other's files by path; what protects the printer is the
  confirmation card the user taps and the conversation's permission mode.
- `display_name` (at most 255 characters) is the attachment's original file name exactly as the
  message names it (the `User-selected attachment:` line, for example `benchy.gcode`); attachments are
  stored without their extension. Pass `""` for workspace files. `ATTACHMENT_NAME_MISMATCH` means the
  name differs from the message; `ATTACHMENT_UNKNOWN` means no message in this conversation sent that
  attachment since Taku restarted: ask the user to attach the file again here.
- The printer stores the file under a new name for every upload or print,
  `taku-<hash>-<random>.gcode` (or `.stl`). The card shows the original name, size, SHA-256 and that
  remote name. Taku uploads the local snapshot shown on the card. Immediately before starting,
  it reads the printer's stored copy back and checks its SHA-256. Neither protocol can make the
  start request conditional on that hash. Another client could still replace the remote file
  during the read or between that check and the start. If another client may be changing the file,
  ask the user to stop those changes before printing.

## Rules

- **STL is not printable.** A printer runs sliced G-code (`.gcode`, `.gco`, `.g`). `print` refuses
  STL with `PRINTER_NEEDS_GCODE`; Moonraker refuses STL uploads too. OctoPrint may accept an STL
  upload for its own slicer, or answer `PRINTER_SLICER_UNAVAILABLE`. Tell the user to slice the model
  (for example with PrusaSlicer, OrcaSlicer or Cura) and send the G-code; never claim an STL is printing.
- `print` and `cancel` wait for the user's tap on the system card. Never approve it for them and never
  repeat a refused or declined action unchanged. "Cancel" on a print card means do not print; a stop
  card's confirm button is **Stop print**, and its Cancel leaves the print running.
- A read-only conversation can probe and read status but cannot upload, print or cancel.
  `CONFIRMATION_REQUIRED` on an upload: the conversation switched to asking first while the upload
  waited, so nothing was sent; call `upload` again to show the card.
- Never ask for, accept or store an API key. `PRINTER_AUTH_REQUIRED` means the printer needs a key:
  tell the user Taku supports only printers on the local network without a key, and that they must
  not paste a key into the chat.
- `PRINT_OUTCOME_UNKNOWN`: the start or cancel was sent, but its answer never arrived or could not be
  confirmed (a timeout, a dropped connection, a server error or a garbled answer), so it may have
  happened. Taku already read the printer's state once and put it in the error, and did not retry.
  Report that to the user as it is; do not call `status` again on your own and never send the print
  or cancel again on your own.
- `STALE_TARGET` on cancel: a different print is running now than the card showed, or the printer
  cannot name the running print reliably (an OctoPrint print that is paused or reported without its
  file), so nothing was stopped. Read `status` and ask the user again, or have them stop it at the printer.
  Taku cannot stop an OctoPrint print in its first 5 seconds plus the printer's answer time: try again
  a few seconds later.
- `PRINTER_BUSY`: wait until the printer is idle; `PRINTER_STATE_UNKNOWN`: the printer is offline,
  in error or not ready.
- `PRINTER_CHECKSUM_MISMATCH` or `PRINTER_FILE_CHANGED` means the printer's copy differed.
  `PRINTER_UPLOAD_UNVERIFIED` means Taku could not verify the copy. In all three cases Taku
  stopped before sending the start request.
- `PRINTER_CALLS_BUSY`: too many printer calls are running (two per conversation, six in all); wait
  for one to finish. `STORAGE_FULL`: files waiting on cards fill the staging space (128 MiB per
  conversation, 256 MiB in all); answer or cancel those cards first.
- Report the printer's state in plain words. Keep remote paths, hashes and job ids out of the reply
  unless the user asks.
