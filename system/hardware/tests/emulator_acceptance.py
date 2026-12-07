#!/usr/bin/env python3
"""Isolated-emulator acceptance for the hardware broker.

Expects one emulator serial with TakuHardware installed as a privileged system app and the probe APKs
from tests/android/build.sh installed. Runs every scenario as the ADB shell user (UID 2000) and prints
one JSON line per scenario plus a summary. It never touches other devices.
"""
import argparse
import json
import re
import struct
import subprocess
import time

URI = 'content://org.agentos.hardware.open-access'
PROBE = 'org.agentos.hardware.probe'
THIRD = 'org.agentos.hardware.probe.thirdparty'


class Device:
    def __init__(self, adb, serial):
        self.base = [adb, '-s', serial]

    def sh(self, command, timeout=60, binary=False):
        out = subprocess.run(self.base + ['shell', command], capture_output=True, timeout=timeout)
        return out.stdout if binary else out.stdout.decode(errors='replace')

    def call(self, method, arg=None):
        quoted = json.dumps(arg or {}).replace("'", "'\\''")
        text = self.sh(f"content call --uri {URI} --method {method} --arg '{quoted}'")
        match = re.search(r'result=(\{.*\})\}\]', text, re.S)
        if not match:
            return {'ok': False, 'code': 'NO_RESULT', 'raw': text.strip()}
        return json.loads(match.group(1).replace('\\/', '/'))

    def read(self, uri, seconds):
        return self.sh(f'timeout {seconds} content read --uri {uri}', timeout=seconds + 30, binary=True)

    def logcat(self, pattern):
        return [line for line in self.sh('logcat -d', timeout=60).splitlines() if re.search(pattern, line)]


def records(data):
    out, i = [], 0
    while i + 36 <= len(data):
        magic, seq, ts, w, h, fmt, n = struct.unpack('>IqqIIII', data[i:i + 36])
        if magic != 0x544B4631:
            raise ValueError('bad magic')
        out.append({'seq': seq, 'ts': ts, 'w': w, 'h': h, 'format': fmt, 'bytes': n})
        i += 36 + n
    return out


def frames_summary(frames):
    if len(frames) < 2:
        return {'frames': len(frames)}
    ts = [f['ts'] for f in frames]
    gaps = [(b - a) / 1e6 for a, b in zip(ts, ts[1:])]
    span = (ts[-1] - ts[0]) / 1e9
    return {'frames': len(frames), 'spanS': round(span, 1), 'fps': round((len(ts) - 1) / span, 2),
            'maxGapMs': round(max(gaps)), 'size': f"{frames[0]['w']}x{frames[0]['h']}"}


def unlock(dev):
    """Screen on, keyguard dismissed (no PIN is set outside the lock scenario)."""
    dev.sh('input keyevent KEYCODE_WAKEUP')
    dev.sh('wm dismiss-keyguard')
    time.sleep(1)


def wait_idle(dev, seconds=15):
    deadline = time.time() + seconds
    while time.time() < deadline:
        s = dev.call('status')
        if s.get('ok') and not s['leases'] and not s['camera']['open']:
            return True
        time.sleep(0.5)
    return False


def scenario_status(dev):
    status = dev.call('status')
    info = dev.call('camera/info')
    return {'pass': status.get('ok') is True and info.get('ok') is True, 'status': status, 'info': info}


def scenario_snapshot(dev):
    dev.sh('input keyevent KEYCODE_HOME')
    started = time.time()
    shot = dev.call('camera/snapshot', {})
    elapsed = round(time.time() - started, 1)
    if not shot.get('ok'):
        return {'pass': False, 'snapshot': shot}
    data = dev.read(shot['uri'], 20)
    frames = records(data)
    again = dev.sh(f"content read --uri {shot['uri']} 2>&1 | head -2")
    return {'pass': len(frames) == 1 and frames[0]['format'] == 0x100 and 'LEASE_NOT_FOUND' in again,
            'callSeconds': elapsed, 'frame': frames[0] if frames else None, 'secondReadRefused': 'LEASE_NOT_FOUND' in again,
            'idleAfter': wait_idle(dev)}


def scenario_stream(dev):
    opened = dev.call('camera/stream/open', {'fps': 10, 'ttlMs': 10000})
    if not opened.get('ok'):
        return {'pass': False, 'open': opened}
    summary = frames_summary(records(dev.read(opened['uri'], 15)))
    idle = wait_idle(dev)
    return {'pass': summary['frames'] > 5 and idle, 'stream': summary, 'readerCloseEndsLeaseAndCamera': idle}


def scenario_watchdog(dev):
    opened = dev.call('camera/stream/open', {'fps': 5, 'ttlMs': 1000})
    # Nobody opens the URI: it lapses after the open window (10 s), not the 1 s heartbeat TTL.
    time.sleep(5)
    early = any(l['leaseId'] == opened.get('leaseId') for l in dev.call('status').get('leases', []))
    time.sleep(7)
    status = dev.call('status')
    gone = not any(l['leaseId'] == opened.get('leaseId') for l in status.get('leases', []))
    expired = dev.logcat(r'lease expired ' + re.escape(opened.get('leaseId', '?')))
    return {'pass': opened.get('ok') is True and early and gone and bool(expired), 'aliveWithinOpenWindow': early,
            'expiredLog': expired[-1:] if expired else [],
            'idleAfter': wait_idle(dev)}


def start_consumer(dev):
    dev.sh(f'am force-stop {PROBE}')
    dev.sh('logcat -c')
    dev.sh(f'am start -n {PROBE}/.ProbeActivity --es action attach')
    for _ in range(40):
        lines = dev.logcat(r'TakuHardwareProbe: attach')
        if lines:
            return lines[-1]
        time.sleep(0.5)
    return ''


def scenario_consumer_death(dev):
    attach = start_consumer(dev)
    opened = dev.call('camera/stream/open', {'fps': 5, 'ttlMs': 10000})
    proc = subprocess.Popen(dev.base + ['shell', f"timeout 30 content read --uri {opened.get('uri')}"], stdout=subprocess.PIPE)
    time.sleep(6)
    killed_at = dev.sh('cat /proc/uptime').split()[0]
    dev.sh(f'am force-stop {PROBE}')
    data, _ = proc.communicate(timeout=90)
    frames = records(data)
    after = [f for f in frames if f['ts'] / 1e9 > float(killed_at)]
    died = dev.logcat(r'consumer C\d+ died')
    return {'pass': '"ok":true' in attach and bool(died) and len(after) > 3, 'attach': attach.split('->')[-1].strip(),
            'consumerDiedLog': died[-1:] if died else [], 'stream': frames_summary(frames), 'framesAfterKill': len(after),
            'idleAfter': wait_idle(dev)}


def scenario_consumer_stall(dev):
    attach = start_consumer(dev)
    # The documented defaults (ttlMs 2000): the agent reader must outlive the frozen consumer.
    opened = dev.call('camera/stream/open', {'fps': 10, 'queue': 2})
    data = dev.read(opened.get('uri'), 45)
    frames = records(data)
    dropped = dev.logcat(r'dropping (it|them)')
    frozen = dev.logcat(r'freezing \d+ ' + re.escape(PROBE))
    lost = dev.logcat(r'event lost reason=')
    broker = [l.split(': ', 1)[-1] for l in dev.logcat(r'TakuHardware: |CameraService: .*agentos.hardware')][-12:]
    summary = frames_summary(frames)
    return {'pass': bool(dropped) and summary.get('frames', 0) > 5 and summary.get('spanS', 0) > 30, 'brokerLog': broker, 'attach': attach.split('->')[-1].strip(),
            'probeFrozenLog': frozen[-1:] if frozen else [], 'dropLog': dropped[-1:] if dropped else [],
            'consumerToldLog': lost[-1:] if lost else [], 'stream': frames_summary(frames), 'idleAfter': wait_idle(dev)}


def scenario_estop(dev):
    unlock(dev)
    attach = start_consumer(dev)
    leases = [dev.call('camera/stream/open', {'fps': 5, 'ttlMs': 10000}) for _ in range(3)]
    stop = dev.call('estop', {'reason': 'acceptance'})
    time.sleep(2)
    status = dev.call('status')
    refused = dev.call('camera/snapshot', {})
    told = dev.logcat(r'event lost reason=ESTOP')
    clear = dev.call('estop/clear')
    tapped = False
    button = None
    for _ in range(10):
        time.sleep(1.5)
        ui = dev.sh('uiautomator dump /sdcard/ui.xml >/dev/null && cat /sdcard/ui.xml')
        # A loaded emulator sometimes shows "System UI isn't responding" over everything; wait it out.
        anr = re.search(r'text="Wait"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', ui)
        if anr:
            x1, y1, x2, y2 = map(int, anr.groups())
            dev.sh(f'input tap {(x1 + x2) // 2} {(y1 + y2) // 2}')
            continue
        button = re.search(r'text="Clear"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', ui)
        if button:
            break
    if button:
        x1, y1, x2, y2 = map(int, button.groups())
        dev.sh(f'input tap {(x1 + x2) // 2} {(y1 + y2) // 2}')
        tapped = True
        time.sleep(2)
    after = dev.call('status')
    ok = (stop.get('ok') and stop['elapsedMs'] < 100 and len(stop['revoked']) == 3 and not status['leases']
          and status['estop'] and refused.get('code') == 'ESTOP_ACTIVE' and bool(told)
          and clear.get('pending') is True and tapped and after.get('estop') is None)
    dev.sh(f'am force-stop {PROBE}')
    return {'pass': bool(ok), 'attach': attach.split('->')[-1].strip(), 'opened': [l.get('leaseId') for l in leases],
            'estop': stop, 'lastStop': status.get('lastStop'), 'consumerToldLog': told[-1:] if told else [],
            'snapshotDuringEstop': refused.get('code'), 'clearRequest': clear, 'userTappedClear': tapped,
            'estopAfterClear': after.get('estop'), 'idleAfter': wait_idle(dev)}


def scenario_lock(dev):
    unlock(dev)
    attach = start_consumer(dev)
    dev.sh('locksettings set-pin 1234')
    dev.sh('input keyevent KEYCODE_WAKEUP')
    opened = dev.call('camera/stream/open', {'fps': 2, 'ttlMs': 10000})
    dev.sh('input keyevent KEYCODE_SLEEP')
    time.sleep(3)
    status = dev.call('status')
    told = dev.logcat(r'event lost reason=DEVICE_LOCKED')
    refused = dev.call('camera/stream/open', {'fps': 2, 'ttlMs': 10000})
    dev.sh('input keyevent KEYCODE_WAKEUP')
    dev.sh('wm dismiss-keyguard')
    time.sleep(1)
    dev.sh('input text 1234 && input keyevent KEYCODE_ENTER')
    time.sleep(3)
    dev.sh('locksettings clear --old 1234')
    unlock(dev)
    unlocked = dev.call('status')
    ok = (opened.get('ok') and '"ok":true' in attach and status.get('locked') is True and not status['leases']
          and status['camera']['consumers'] == 0 and not status['camera']['open'] and bool(told)
          and refused.get('code') == 'DEVICE_LOCKED' and unlocked.get('locked') is False)
    dev.sh(f'am force-stop {PROBE}')
    return {'pass': bool(ok), 'lockedStatus': {k: status.get(k) for k in ('locked', 'leases', 'camera')},
            'consumerToldLog': told[-1:] if told else [],
            'newLeaseWhileLocked': refused.get('code'), 'unlockedAfter': unlocked.get('locked') is False, 'idleAfter': wait_idle(dev)}


def scenario_third_party(dev):
    dev.sh('logcat -c')
    for method in ('status', 'camera/snapshot', 'camera/stream/open', 'camera/consumer/attach'):
        dev.sh(f"am start -S -n {THIRD}/{PROBE}.ProbeActivity --es action call --es method {method}")
        time.sleep(2)
    third = dev.logcat(r'TakuHardwareProbe: call ')
    dev.sh(f"am start -S -n {PROBE}/.ProbeActivity --es action call --es method status")
    time.sleep(2)
    trusted = [l for l in dev.logcat(r'TakuHardwareProbe: call status') if l not in third]
    denied = [l for l in third if 'PERMISSION_DENIED' in l]
    return {'pass': len(third) == 4 and len(denied) == 4 and any('"ok":true' in l for l in trusted),
            'thirdParty': [l.split('TakuHardwareProbe: ')[-1][:140] for l in third],
            'sameCertificateProbe': [l.split('TakuHardwareProbe: ')[-1][:80] for l in trusted]}


def broker_resources(dev):
    pid = dev.sh('pidof org.agentos.hardware').strip()
    counts = dev.sh(f"su 0 sh -c 'ls /proc/{pid}/task | wc -l; ls /proc/{pid}/fd | wc -l'").split()
    return {'pid': pid, 'threads': int(counts[0]), 'fds': int(counts[1])} if len(counts) == 2 else {'pid': pid}


def scenario_stalled_reader(dev):
    """Readers that hold the pipe but stop reading: the lease must end and the writer and its FD must go."""
    wait_idle(dev)
    before = broker_resources(dev)
    revoked = []
    for _ in range(5):
        opened = dev.call('camera/stream/open', {'fps': 10, 'queue': 2, 'format': 'yuv'})
        lease = opened.get('leaseId')
        # `sleep` never reads, so `content read` blocks and our pipe fills.
        proc = subprocess.Popen(dev.base + ['shell', f"content read --uri {opened.get('uri')} | sleep 20"],
                                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        ended = False
        for _ in range(40):
            time.sleep(0.25)
            if not any(l['leaseId'] == lease for l in dev.call('status').get('leases', [])):
                ended = True
                break
        revoked.append(ended)
        proc.kill()
        dev.sh("pkill -f commands.content ; pkill -f 'content read' ; pkill sleep")
    idle = wait_idle(dev)
    time.sleep(1)
    after = broker_resources(dev)
    stable = 'fds' in before and after.get('pid') == before['pid'] and after['fds'] <= before['fds'] + 1 and after['threads'] <= before['threads'] + 1
    return {'pass': all(revoked) and idle and stable, 'revoked': revoked, 'before': before, 'after': after, 'idleAfter': idle}


SCENARIOS = {
    'status': scenario_status, 'snapshot': scenario_snapshot, 'stream': scenario_stream, 'watchdog': scenario_watchdog,
    'consumer_death': scenario_consumer_death, 'consumer_stall': scenario_consumer_stall, 'estop': scenario_estop,
    'lock': scenario_lock, 'stalled_reader': scenario_stalled_reader, 'third_party': scenario_third_party,
}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--adb', default='adb')
    parser.add_argument('--serial', required=True)
    parser.add_argument('scenarios', nargs='*', default=list(SCENARIOS))
    args = parser.parse_args()
    dev = Device(args.adb, args.serial)
    if dev.sh('id -u').strip() != '2000':
        raise SystemExit('run as the shell user (adb unroot) so calls use UID 2000')
    results = {}
    for name in args.scenarios:
        try:
            results[name] = SCENARIOS[name](dev)
        except Exception as error:  # report and continue with the next scenario
            results[name] = {'pass': False, 'error': repr(error)}
        print(json.dumps({name: results[name]}, ensure_ascii=False), flush=True)
    print(json.dumps({'summary': {k: v.get('pass') for k, v in results.items()}}))


if __name__ == '__main__':
    main()
