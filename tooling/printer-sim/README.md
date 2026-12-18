# Printer simulator

`printer_sim.py` stands in for a 3D printer on the local network. It speaks the parts of the
[Moonraker](https://moonraker.readthedocs.io/) (Klipper) and [OctoPrint](https://docs.octoprint.org/en/master/api/)
HTTP APIs that Taku's `lan_printer` tools use, keeps uploaded files in memory and runs prints in real
time. It needs only Python 3.12 or newer and its standard library.

```sh
python3 tooling/printer-sim/printer_sim.py --mode moonraker --host 0.0.0.0 --port 7125
python3 tooling/printer-sim/printer_sim.py --mode octoprint --host 0.0.0.0 --port 5000
```

It prints `LISTENING <port>` once it accepts connections; `--port 0` picks a free port.

| Option | Effect |
| --- | --- |
| `--api-key KEY` | Require `X-Api-Key`: Moonraker answers 401, OctoPrint 403 without it. Taku sends no key, so it reports `PRINTER_AUTH_REQUIRED`. |
| `--no-slicer` | OctoPrint refuses STL uploads with 415 (`PRINTER_SLICER_UNAVAILABLE`). |
| `--redirect-once` | Answer the first API request with a 302 to another host (`PRINTER_REDIRECT_REFUSED`). |
| `--corrupt-upload` | Store every upload with its first byte flipped: Moonraker's checksum check answers 422, OctoPrint's file hash differs. |
| `--start-delay SECONDS` | Wait before answering a print start or cancel, after applying it (`PRINT_OUTCOME_UNKNOWN`). |
| `--print-seconds SECONDS` | How long a print runs before it completes (default 600). |
| `--verbose` | Log each request to stderr. |

`GET /_sim/state` returns the printer's state, files with their SHA-256 and SHA-1, and how many starts,
cancels and uploads arrived through the API. `POST /_sim/control` changes the printer as someone
standing at it would: `{"action":"start","file":"name.gcode"}` (with `"printed":SECONDS` the print
has already run that long), `{"action":"finish"}`,
`{"action":"klippy","state":"shutdown"}`, `{"action":"connected","value":false}`,
`{"action":"drop_write_reply"}` (the next print start or cancel is applied, then the connection closes
without an HTTP answer) or, for OctoPrint, `{"action":"job_origin","hidden":true}` (the running job is
reported without its origin and path) and `{"action":"slow_job_reply","seconds":5}` (the next
`GET /api/job` reports the job as it was when the request arrived, that many seconds later).

## Trying it with a phone

Run the simulator with `--host 0.0.0.0` on a computer or VM in the phone's Wi-Fi network and give Taku
that computer's private IPv4 address and port, for example "print benchy.gcode on 192.168.1.20:7125".
Taku refuses loopback, the phone's own addresses, host names and anything outside 10/8, 172.16/12 and
192.168/16. On an Android emulator the host computer is `10.0.2.2`.

## Tests

- `system/assistant/test-lan-printer-host.sh` drives the production `LanPrinter` and `LanPrinterTools`
  against both modes.
- `tests/lan-printer.test.mjs` checks the simulator's own protocol behaviour.
