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

Stored files can be downloaded as the real interfaces serve them: Moonraker
`GET /server/files/gcodes/<name>`, OctoPrint `GET /downloads/files/local/<name>`.

`GET /_sim/state` returns the printer's state, files with their SHA-256 and SHA-1, how many starts,
cancels and uploads the printer applied through the API (`starts`, `cancels`, `uploads`), and how many
requests arrived at all (`http_requests`, every API request; `upload_requests`, `start_requests` and
`cancel_requests`, every request to those endpoints, counted on arrival: whether applied, refused, redirected
or turned away for a missing key). `POST /_sim/control`
changes the printer as someone standing at it would: `{"action":"start","file":"name.gcode"}` (with
`"printed":SECONDS` the print has already run that long), `{"action":"finish"}`,
`{"action":"klippy","state":"shutdown"}`, `{"action":"connected","value":false}`, or, for OctoPrint,
`{"action":"job_origin","hidden":true}` (the running job is reported without its origin and path) and
`{"action":"slow_job_reply","seconds":5}` (the next `GET /api/job` reports the job as it was when the
request arrived, that many seconds later).

Other controls change how the next request of a kind is handled:

| Control | Effect |
| --- | --- |
| `{"action":"replace_on_next_state"}` | The next successful upload is stored, checked and answered normally; the first state query after it (Moonraker `/printer/info` or `/printer/objects/query`, OctoPrint `/api/printer` or `/api/job`) replaces that file's content at the printer with content of the same length (one visible byte changed), or with `"grow":true` with a longer one. |
| `{"action":"stall_next_download","phase":"headers","seconds":10}` | The next file download waits that long before its headers; with `"phase":"body"` it sends its headers, waits `"lead"` seconds (default 0), sends the first half of the file, then waits `seconds` before the rest. |
| `{"action":"drop_write_reply"}` | The next print start or cancel is applied, then the connection closes without an HTTP answer. |
| `{"action":"corrupt_write_reply"}` | The next start or cancel is applied, then answered 200 with broken JSON (in both modes). |
| `{"action":"bare_value_write_reply"}`, `{"action":"bare_key_write_reply"}`, `{"action":"invalid_utf8_write_reply"}` | The next start or cancel is applied, then answered 200 with `{"result":bad}`, `{result:ok}` or a JSON object holding the byte 0xFF: what a lenient parser or decoder would still read as an object. |
| `{"action":"oversize_write_reply"}` | The next start or cancel is applied, then answered 200 with about 300 KiB of JSON. |
| `{"action":"http_5xx_write_reply"}` | The next start or cancel is applied, then answered 502 with an HTML page. |
| `{"action":"refuse_next_write","status":409}` | The next start or cancel is not applied and is answered with that status and a plain-text body. |

## Trying it with a phone

Run the simulator with `--host 0.0.0.0` on a computer or VM in the phone's Wi-Fi network and give Taku
that computer's private IPv4 address and port, for example "print benchy.gcode on 192.168.1.20:7125".
Taku refuses loopback, the phone's own addresses, host names and anything outside 10/8, 172.16/12 and
192.168/16. On an Android emulator the host computer is `10.0.2.2`.

## Tests

- `system/assistant/test-lan-printer-host.sh` drives the production `LanPrinter` and `LanPrinterTools`
  against both modes.
- `node --test tooling/printer-sim/lan-printer.test.mjs` checks the simulator's own protocol behaviour.

CI uses `bash system/assistant/test-lan-printer-host.sh --quick` for file ownership, confirmation,
remote file replacement and write-response checks. Run `bash system/assistant/test-lan-printer-host.sh`
without arguments to include both full protocol runs, delayed responses and interrupted reads.
