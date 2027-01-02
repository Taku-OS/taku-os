# Daily runtime inspections on a release server

This systemd service runs the [upstream checks](upstream.md) independently of
ROM builds and GitHub Actions. Run it on the Taku release infrastructure.
The host needs outbound HTTPS to the public release and package sources,
a working clock and DNS. No GitHub account, cloud credentials, phone, signing
key or deployment token is required.

## Install

Use Linux with systemd 252+, Python 3.10+ at `/usr/bin/python3`, Git, CA
certificates, OpenSSL, Bash, tar, util-linux, `which`, a native C compiler and
libc development headers. The tests execute locally built fixtures in a
private temporary directory. The monitor never runs downloaded candidates.

Provision a root-owned, readable export of the entire approved Taku OS
revision at `/opt/taku-os`. Use a clean export without credentials or writable
Git metadata. A symlink to an immutable revision directory works. Keep the
old target until any active run finishes. Refresh this export when production
pins, adapter changes or tests land. The job does not pull unreviewed code.
Keep release keys and storage access on a separate signing service.

```sh
cd /opt/taku-os
python3 -B tests/runtime-monitor.test.py
sudo install -m 0644 scripts/runtime-monitor/taku-runtime-monitor.service \
  scripts/runtime-monitor/taku-runtime-monitor.timer /etc/systemd/system/
sudo systemd-analyze verify /etc/systemd/system/taku-runtime-monitor.service \
  /etc/systemd/system/taku-runtime-monitor.timer
sudo systemctl daemon-reload
sudo systemctl enable --now taku-runtime-monitor.timer
sudo systemctl start taku-runtime-monitor.service
systemctl list-timers taku-runtime-monitor.timer
```

The service starts asynchronously. The timer runs daily at 00:47 UTC
(08:47 in Shanghai) with up to five minutes of jitter. A missed calendar run
is caught up when the timer becomes active again. The first manual run above
also works before the first scheduled date. A lock prevents simultaneous
checks against the same state directory.

## Choose the deployment baseline

Before first activation, an empty ROM public key produces an explicit
`unconfigured` channel and ROM-only comparisons. A pinned release uses
`scripts/runtime_channel.py` to read the fixed public catalog, verify the
signature, expiry and serial, and download and verify **all** referenced
artifacts. Allow bandwidth for these plus upstream assets. Verification runs
once per attempt. The inspector compares the verified runtime versions and
dependencies to upstream. A rejected release contributes no versions. ROM
diagnostics continue, and the run stays blocked. A valid catalog due to expire
within seven days also requires attention.

For a detached release configuration, obtain the public-only overlay from
the approved release process. Install only its
`adapters/multi-runtime/runtime-channel.json` under
`/etc/taku-runtime-monitor/public/` with root ownership, readable by the
dynamic service user. Keep the directory structure. Use an independently
approved SHA-256 fingerprint of the DER public key and the minimum approved
catalog serial. Never derive the approval fingerprint from an untrusted
download. In `sudo systemctl edit taku-runtime-monitor.service`, replace the
two placeholders with the approved values.

```ini
[Service]
ExecStart=
ExecStart=/usr/bin/python3 -I -B scripts/runtime-monitor/monitor.py --state-dir /var/lib/taku-runtime-monitor --overlay /etc/taku-runtime-monitor/public --expected-sha256 APPROVED_SHA256 --min-serial APPROVED_SERIAL
```

The overlay must match the ROM baseline and cannot replace a pinned key.
An empty or missing expected channel is a failure. Raise the serial floor
on promotion. Reload the units and start a fresh run to verify the change.

## Operate and investigate

```sh
systemctl status taku-runtime-monitor.service
sudo journalctl -u taku-runtime-monitor.service -n 40 --no-pager
run=$(sudo readlink -f /var/lib/taku-runtime-monitor/latest)
sudo cat "$run/status.json" "$run/report.md"
sudo cat "$run/report.json"
```

Each completed attempt publishes a timestamped directory before atomically
replacing the `latest` symlink. Resolve it once when reading several files.
The last 30 attempts are retained, including failures. Abrupt termination
leaves the previous complete report intact. Check the journal if the latest
timestamp is stale. `status.json` lists each step and exit code. The self-test
log is `runtime-upstream.log`. If it fails, inspection does not run. A detected
version difference triggers the five regression suites from the Actions job
even if another probe failed. Their logs are named after the suites.

| Result | Exit | Follow-up |
| --- | --- | --- |
| `current` | 0 | No observed drift for the stated baseline. |
| `drift` | 0 | Review the version table and start [adaptation](upstream.md#respond-to-drift). |
| `retry` | 75 | Temporary network failure, rate limit or inspection timeout. Inspect missing sources. |
| Other failures | 1 | Inspect blockers, failed steps or malformed output before rerunning. |

The service retries only exit 75 after 65 minutes. A six-hour start limit
allows three starts total, including manual starts. Each service run is
limited to 35 minutes. The upstream client also bounds immediate retries per
request. Monitor the journal for `drift`, service failures and missing daily
reports. After correcting a failure, use `sudo systemctl start
taku-runtime-monitor.service`. If the start limit was reached, wait for the
window to expire. To disable scheduled and pending work, stop the service
and disable the timer with `sudo systemctl disable --now
taku-runtime-monitor.timer` and `sudo systemctl stop taku-runtime-monitor.service`.

No report authorizes a release. The service never builds a production binary,
signs a channel, uploads a package or modifies a phone. Use the
[release procedure](release.md) for reviewed, device-tested candidates.
