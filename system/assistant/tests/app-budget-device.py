#!/usr/bin/env python3
"""Run on a fresh, exclusive Budget36 AVD with preinstalled apps, screen on and unlocked.

    python3 system/assistant/tests/app-budget-device.py --out out/checks/ig.json com.instagram.android
    python3 system/assistant/tests/app-budget-device.py --out out/checks/multi.json com.reddit.frontpage com.spotify.music

Use apps with no usage or reminders yet today. No installation, login, permission
acceptance, clock changes or interaction inside the apps. Checks the Android
notification and island payload, not the rendered Taku SystemUI. Nonzero exit
for any skipped, failed, or unclean case.
"""
import argparse
from datetime import datetime, timezone
import json
from pathlib import Path
import re
import shlex
import subprocess
import time

ASSISTANT = 'org.agentos.assistant'
LAUNCH = '-a android.intent.action.MAIN -c android.intent.category.LAUNCHER'


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def now():
    return datetime.now(timezone.utc).isoformat(timespec='milliseconds')


def active(dump, pkg):
    """Only active system notifications. History/archive entries can have identical keys."""
    heading = re.search(r'(?m)^([ \t]*)Notification List:[ \t]*$', dump)
    require(heading, 'missing active Notification List section')
    records = []
    record = None
    for line in dump[heading.end():].splitlines():
        if not line.strip():
            continue
        if len(line) - len(line.lstrip()) <= len(heading[1]):
            break
        line = line.strip()
        if line.startswith('NotificationRecord('):
            record = None
            if f'pkg={ASSISTANT} user=UserHandle{{0}} id=3184 tag=app-budget:{pkg} ' in line:
                record = {'header': line}
                records.append(record)
        elif record is not None:
            field = re.fullmatch(r'(mCreationTimeMs|mUpdateTimeMs)=(\d+)', line)
            extra = re.fullmatch(r'(android.title|android.text|taku.island.v2|taku.appBudget.day)=\S+ \((.*)\)', line)
            if field:
                record[field[1]] = int(field[2])
            if extra:
                record[extra[1]] = json.loads(extra[2]) if extra[1] == 'taku.island.v2' else extra[2]
    require(len(records) <= 1, 'multiple active notifications for the same budget')
    return records[0] if records else None


class Device:
    def __init__(self, serial, port):
        require(re.fullmatch(r'emulator-\d+', serial), 'emulators only')
        self.adb = ['adb', '-P', str(port), '-s', serial]
        self.guard()

    def shell(self, command):
        return subprocess.run(self.adb + ['shell', command], capture_output=True, text=True,
                              check=True, timeout=25).stdout.strip('\r\n')

    def guard(self):
        identity = self.shell('getprop ro.kernel.qemu; getprop ro.boot.qemu.avd_name; '
                              'getprop sys.boot_completed; am get-current-user')
        require(identity.splitlines() == ['1', 'Budget36', '1', '0'],
                'refusing anything except booted Budget36 emulator with current user 0')

    def version(self, pkg):
        output = self.shell(f'dumpsys package {shlex.quote(pkg)}')
        version = re.search(r'\bversionName=([^\n]+)', output)
        code = re.search(r'\bversionCode=(\d+)', output)
        return {'versionName': version[1] if version else None, 'versionCode': int(code[1])} if code else None

    def budget(self, pkg, action, **args):
        self.guard()
        request = dict(packageName=pkg, action=action, **args)
        if action != 'evaluate':
            request.update(permissionMode='ask', confirmed=True)
        raw = self.shell(shlex.join(['content', 'call', '--user', '0', '--uri',
                                   f'content://{ASSISTANT}.open-access', '--method', 'nativeContentWellbeing',
                                   '--arg', json.dumps(request, separators=(',', ':'))]))
        envelope, _ = json.JSONDecoder().raw_decode(raw.split('Bundle[{result=', 1)[1])
        if action == 'evaluate' and envelope.get('code') == 'BUDGET_NOT_FOUND':
            return None
        require(envelope.get('ok'), f"{action}: {envelope.get('code')}")
        return envelope['result']

    def home(self):
        self.guard()
        self.shell('input keyevent KEYCODE_HOME')

    def top(self):
        output = self.shell('dumpsys activity activities')
        match = re.search(r'(?m)^\s*(?:topResumedActivity|mTopResumedActivity)[:=].*?\bu0 ([\w.]+/[\w.$]+)', output)
        return match[1] if match else ''

    def notification(self, pkg):
        return active(self.shell('dumpsys notification --noredact'), pkg)


def run_app(device, pkg, case):
    """No Provider calls between launch and observing the real active notification."""
    device.guard()
    require(not device.notification(pkg), 'already notified before launch, use a fresh app/day')
    case['launchedAt'] = now()
    start = time.monotonic()
    comp = device.shell(f'cmd package resolve-activity --brief {LAUNCH} {shlex.quote(pkg)}').splitlines()[-1]
    require(comp.startswith(pkg + '/'), 'no launcher for ' + pkg)
    result = device.shell(f'am start -W --user 0 --display 0 {LAUNCH} -n {shlex.quote(comp)}')
    if 'Error:' in result or 'Status: ok' not in result:
        case.update(status='SKIP', reason='launcher unavailable', launch=result[:400])
        return
    case['topChanges'] = []
    lost_since = None
    while True:
        elapsed = round(time.monotonic() - start, 2)
        top = device.top()
        if not case['topChanges'] or case['topChanges'][-1]['activity'] != top:
            case['topChanges'].append({'seconds': elapsed, 'activity': top})
        if not top.startswith(pkg + '/'):
            lost_since = elapsed if lost_since is None else lost_since
            if elapsed - lost_since >= 3:
                case.update(status='SKIP', reason=f'app not foreground, top={top or "none"}')
                return
        else:
            lost_since = None
        record = device.notification(pkg)
        if record:
            case.update(notifiedAt=now(), elapsedSeconds=round(time.monotonic() - start, 2), notification=record)
            break
        require(elapsed < 82, 'no automatic notification within 82 s')
        time.sleep(1)
    observation = device.budget(pkg, 'evaluate')
    case['evaluation'] = {k: observation.get(k) for k in (
        'state', 'packageName', 'revision', 'foregroundMs', 'systemSuspended', 'remindedToday', 'limitMinutes', 'timeZone', 'to')}
    require(case['elapsedSeconds'] >= 58, 'early notification, check prior usage today')
    require(observation['packageName'] == pkg and observation['revision'] == case['rule']['revision']
            and observation['state'] == 'limit_reached' and observation['foregroundMs'] >= 60000
            and observation['remindedToday'] and observation['limitMinutes'] == 1 and observation['systemSuspended'] is False,
            'unexpected budget state or suspension')
    require('channel=app_usage_reminders' in record['header'] and record.get('taku.appBudget.day'),
            'missing reminder channel or day')
    payload = record['taku.island.v2']
    require(payload['version'] == 2 and payload['alert'] and payload['compact']['b']['text']
            and record['android.title'] == payload['expanded']['title']
            and record['android.text'] == payload['expanded']['body'], 'invalid island or notification text')
    time.sleep(5)
    case['topAfter'] = device.top()
    require(case['topAfter'].startswith(pkg + '/'), 'app no longer foreground')
    second = device.notification(pkg)
    case['checkedAt'] = now()
    require(second is not None, 'notification disappeared')
    case['recheck'] = {k: second[k] for k in ('mCreationTimeMs', 'mUpdateTimeMs')}
    require(all(record[k] == v for k, v in case['recheck'].items()), 'notification reposted within 5 s')
    case['status'] = 'PASS'


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--port', type=int, default=5169)
    parser.add_argument('--serial', default='emulator-5782')
    parser.add_argument('--out', type=Path, required=True)
    parser.add_argument('packages', nargs='+')
    args = parser.parse_args()
    require(len(set(args.packages)) == len(args.packages) and all(
        re.fullmatch(r'[a-zA-Z]\w*(?:\.[a-zA-Z]\w*)+', p, re.ASCII) for p in args.packages), 'invalid or repeated package')
    device = Device(args.serial, args.port)
    cases = {pkg: {'status': 'PENDING'} for pkg in args.packages}
    report = dict(startedAt=now(), serial=args.serial, avd='Budget36', user=0,
                  build=device.shell('getprop ro.build.fingerprint'), assistant=device.version(ASSISTANT),
                  apps=cases, cleanupErrors=[])
    require(report['assistant'], 'install the Assistant build on Budget36 first')
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.touch(exist_ok=False)

    def save():
        args.out.write_text(json.dumps(report, indent=2, ensure_ascii=False) + '\n', encoding='utf-8')

    created = {}
    try:
        for pkg, case in cases.items():
            case['version'] = device.version(pkg)
            if not case['version']:
                case.update(status='SKIP', reason='not installed')
                continue
            require(device.budget(pkg, 'evaluate') is None, f'refusing existing budget for {pkg}')
            require(not device.notification(pkg), f'refusing existing reminder for {pkg}')
        for pkg, case in cases.items():
            if case['status'] == 'PENDING':
                rule = device.budget(pkg, 'set_budget', dailyLimitMinutes=1)
                created[pkg] = rule['revision']
                case['rule'] = rule
                save()
        for pkg, revision in created.items():
            case = cases[pkg]
            print(now(), 'Starting', pkg, flush=True)
            try:
                run_app(device, pkg, case)
            except Exception as error:
                case.update(status='FAIL', reason=str(error))
            print(now(), pkg, case['status'], case.get('reason', case.get('elapsedSeconds')), flush=True)
            save()
            device.home()
    except Exception as error:
        report['error'] = str(error)
        print(report['error'], flush=True)
    finally:
        for pkg, revision in created.items():
            try:
                cleared = device.budget(pkg, 'clear_budget', expectedRevision=revision)
                require(cleared['cleared'] and device.budget(pkg, 'evaluate') is None, 'budget not cleared')
                cases[pkg]['cleared'] = True
            except Exception as error:
                report['cleanupErrors'].append(f'{pkg}: {error}')
        if created:
            try:
                device.home()
            except Exception as error:
                report['cleanupErrors'].append(f'HOME: {error}')
        report['finishedAt'] = now()
        save()
    return int('error' in report or bool(report['cleanupErrors']) or any(c['status'] != 'PASS' for c in cases.values()))


if __name__ == '__main__':
    raise SystemExit(main())
