#!/usr/bin/env python3
"""Run on a fresh, exclusive root-capable Budget36 AVD with preinstalled apps and an unlocked screen.

    python3 system/assistant/tests/app-budget-device.py --out out/checks/budget.json --secondary-user com.android.deskclock

Use apps with no reminders yet today. Checks both system budget providers and the
Android notification payload. The optional secondary-user case temporarily blocks
the test app in the owner workspace policy. GUI approvals and rendered SystemUI
need separate device verification. Nonzero exit for failed or unclean cases.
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


def active(dump, pkg, user):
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
            if f'pkg={ASSISTANT} user=UserHandle{{{user}}} id=3184 tag=app-budget:{pkg} ' in line:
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
        self.user = 0
        self.guard()

    def shell(self, command):
        return subprocess.run(self.adb + ['shell', command], capture_output=True, text=True,
                              check=True, timeout=25).stdout.strip('\r\n')

    def guard(self, user=None):
        identity = self.shell('getprop ro.kernel.qemu; getprop ro.boot.qemu.avd_name; '
                              'getprop sys.boot_completed; am get-current-user')
        expected_user = self.user if user is None else user
        require(identity.splitlines() == ['1', 'Budget36', '1', str(expected_user)],
                f'refusing anything except booted Budget36 emulator with current user {expected_user}')

    def version(self, pkg):
        output = self.shell(f'dumpsys package {shlex.quote(pkg)}')
        version = re.search(r'\bversionName=([^\n]+)', output)
        code = re.search(r'\bversionCode=(\d+)', output)
        return {'versionName': version[1] if version else None, 'versionCode': int(code[1])} if code else None

    def provider(self, method, request, *, user, legacy=False):
        provider = 'agent-gateway' if legacy else 'open-access'
        command = ['su', '1000'] if legacy else []  # The old system broker is the only legacy caller.
        command += ['content', 'call', '--user', str(user), '--uri', f'content://{ASSISTANT}.{provider}',
                    '--method', method, '--arg', json.dumps(request, separators=(',', ':'))]
        raw = self.shell(shlex.join(command))
        marker = 'Bundle[{result='
        require(marker in raw, f'{provider} {method}: missing result: {raw[:400]}')
        envelope, _ = json.JSONDecoder().raw_decode(raw.split(marker, 1)[1])
        return envelope

    def budget(self, pkg, action, *, legacy=False, confirmed=True, **args):
        self.guard()
        request = dict(packageName=pkg, action=action, **args)
        if action != 'evaluate':
            request.update(permissionMode='ask', confirmed=confirmed)
        envelope = self.provider('nativeContentWellbeing', request, user=self.user, legacy=legacy)
        if action == 'evaluate' and envelope.get('code') == 'BUDGET_NOT_FOUND':
            return None
        if confirmed:
            require(envelope.get('ok'), f"{action}: {envelope.get('code')}")
            return envelope['result']
        require(not envelope.get('ok'), 'unapproved request unexpectedly succeeded')
        return envelope.get('code')

    def home(self):
        self.guard()
        self.shell('input keyevent KEYCODE_HOME')

    def top(self):
        output = self.shell('dumpsys activity activities')
        match = re.search(rf'(?m)^\s*(?:topResumedActivity|mTopResumedActivity)[:=].*?\bu{self.user} ([\w.]+/[\w.$]+)', output)
        return match[1] if match else ''

    def notification(self, pkg):
        return active(self.shell('dumpsys notification --noredact'), pkg, self.user)

    def launch(self, pkg):
        comp = self.shell(f'cmd package resolve-activity --user {self.user} --brief {LAUNCH} {shlex.quote(pkg)}').splitlines()[-1]
        require(comp.startswith(pkg + '/'), 'no launcher for ' + pkg)
        result = self.shell(f'am start -W --user {self.user} --display 0 {LAUNCH} -n {shlex.quote(comp)}')
        require('Error:' not in result and 'Status: ok' in result, result[:400])

    def switch(self, user):
        self.guard()
        self.shell(f'am switch-user {user}')
        wait_for(lambda: self.shell('am get-current-user') == str(user), f'cannot switch to user {user}', 45)
        self.user = user
        wait_for(lambda: self.shell(f'am get-started-user-state {user}') == 'RUNNING_UNLOCKED', f'user {user} locked', 45)
        self.shell('input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard')


def wait_for(probe, message, seconds):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        result = probe()
        if result:
            return result
        time.sleep(0.5)
    raise RuntimeError(message)


def compare_budget(device, pkg):
    fields = ('packageName', 'revision', 'limitMinutes', 'remindedToday')
    open_access = device.budget(pkg, 'evaluate')
    legacy = device.budget(pkg, 'evaluate', legacy=True)
    require(open_access is not None and legacy is not None, 'budget missing from one provider')
    summary = {k: open_access[k] for k in fields}
    require(summary == {k: legacy[k] for k in fields}, 'providers returned different budget identities')
    return summary


def check_restart(device, pkg, case):
    device.home()
    pid = device.shell(f'pidof {ASSISTANT}')
    require(re.fullmatch(r'\d+', pid), 'expected one running Assistant process')
    device.shell(f'kill -9 {pid}')
    wait_for(lambda: device.shell(f'pidof {ASSISTANT} || true') != pid, 'Assistant did not stop', 10)
    case['afterRestart'] = compare_budget(device, pkg)
    require(case['afterRestart']['revision'] == case['rule']['revision'] and case['afterRestart']['remindedToday'],
            'daily reminder receipt did not survive the Assistant process restart')
    replacement_pid = device.shell(f'pidof {ASSISTANT}')
    require(replacement_pid and replacement_pid != pid, 'Assistant did not restart')
    # After restart the same notification may still exist in system_server. No fresh post is allowed.
    before = case['notification']
    device.launch(pkg)
    for _ in range(10):
        after = device.notification(pkg)
        if after:
            require(after['mCreationTimeMs'] == before['mCreationTimeMs']
                    and after['mUpdateTimeMs'] == before['mUpdateTimeMs'], 'reminder posted again after restart')
        time.sleep(1)
    case['noRepostAfterRestart'] = True


def check_secondary_user(device, pkg, case):
    device.guard()
    response = device.provider('workspaces/list', {}, user=0)
    require(response.get('ok'), f"cannot read owner workspace policy: {response.get('code')}")
    blocked = response['result']['policy']['blockedPackages']
    require(pkg not in blocked, 'test package is already blocked')
    output = device.shell('pm create-user BudgetAcceptance')
    match = re.fullmatch(r'Success: created user id (\d+)', output)
    require(match, f'could not create an isolated secondary user: {output}')
    secondary = int(match[1])
    case['user'] = secondary
    revision = None
    policy_changed = False
    cleanup_errors = []

    def configure(packages):
        response = device.provider('workspaces/configure', {'patch': {'blockedPackages': packages}}, user=0)
        require(response.get('ok'), f"cannot configure owner workspace policy: {response.get('code')}")

    try:
        device.shell(f'cmd package install-existing --user {secondary} {ASSISTANT}')
        device.shell(f'cmd package install-existing --user {secondary} {shlex.quote(pkg)}')
        device.shell(f'pm grant --user {secondary} {ASSISTANT} android.permission.POST_NOTIFICATIONS')
        device.switch(secondary)
        require(device.budget(pkg, 'evaluate') is None, 'secondary user inherited the owner budget')
        case['rule'] = device.budget(pkg, 'set_budget', dailyLimitMinutes=1)
        revision = case['rule']['revision']
        run_app(device, pkg, case)
        device.shell(f'am start --user {secondary} --display 0 -a android.settings.SETTINGS')
        case['unmonitoredActivity'] = wait_for(
            lambda: (top := device.top()) and not top.startswith(pkg + '/') and top,
            'secondary user did not switch to an unmonitored activity', 8)
        require(device.notification(pkg), 'reminder must still be visible before revocation')
        case['revokedAt'] = now()
        policy_changed = True
        configure([*blocked, pkg])
        start = time.monotonic()
        # No task switch, lock/unlock, or evaluation to trigger the observer while waiting.
        wait_for(lambda: not device.notification(pkg), 'secondary-user reminder survived policy revocation', 30)
        case['revokedInSeconds'] = round(time.monotonic() - start, 2)
        response = device.provider('nativeContentWellbeing', {'packageName': pkg, 'action': 'evaluate'}, user=secondary)
        require(not response.get('ok') and response.get('code') == 'APP_NOT_ALLOWED',
                'secondary provider ignored the owner revocation')
        configure(blocked)
        policy_changed = False
        restored = device.budget(pkg, 'evaluate')
        require(restored is not None and restored['revision'] == revision,
                'secondary user could not read the same rule after the owner restored access')
        case['revocation'] = 'PASS'
    except Exception as error:
        case.update(status='FAIL', reason=str(error))
    finally:
        try:
            if revision is not None:
                require(device.budget(pkg, 'clear_budget', expectedRevision=revision)['cleared'],
                        'secondary user budget not cleared')
        except Exception as error:
            cleanup_errors.append(f'secondary budget: {error}')
        try:
            if policy_changed:
                configure(blocked)
        except Exception as error:
            cleanup_errors.append(f'workspace policy: {error}')
        try:
            if device.user == secondary:
                device.switch(0)
            device.guard()
            device.shell(f'am stop-user -w -f {secondary}')
            # am reports the new user before UserManager finishes switching off the old one.
            wait_for(lambda: device.shell(f'pm remove-user --wait {secondary} 2>&1 || true')
                     .startswith('Success: removed user'), f'cannot remove isolated test user {secondary}', 20)
        except Exception as error:
            cleanup_errors.append(f'secondary user: {error}')
    if cleanup_errors:
        case.update(status='FAIL', cleanupErrors=cleanup_errors)


def run_app(device, pkg, case):
    """No Provider calls between launch and observing the real active notification."""
    device.guard()
    require(not device.notification(pkg), 'already notified before launch, use a fresh app/day')
    case['launchedAt'] = now()
    start = time.monotonic()
    device.launch(pkg)
    case['topChanges'] = []
    lost_since = None
    while True:
        elapsed = round(time.monotonic() - start, 2)
        top = device.top()
        if not case['topChanges'] or case['topChanges'][-1]['activity'] != top:
            case['topChanges'].append({'seconds': elapsed, 'activity': top})
        if not top.startswith(pkg + '/'):
            lost_since = elapsed if lost_since is None else lost_since
            require(elapsed - lost_since < 3, f'app not foreground, top={top or "none"}')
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
    parser.add_argument('--secondary-user', action='store_true', help='also verify revocation in a separate user')
    parser.add_argument('packages', nargs='+')
    args = parser.parse_args()
    require(len(set(args.packages)) == len(args.packages) and all(
        re.fullmatch(r'[a-zA-Z]\w*(?:\.[a-zA-Z]\w*)+', p, re.ASCII) for p in args.packages), 'invalid or repeated package')
    device = Device(args.serial, args.port)
    cases = {pkg: {'status': 'PENDING'} for pkg in args.packages}
    report = dict(startedAt=now(), serial=args.serial, avd='Budget36', user=0,
                  build=device.shell('getprop ro.build.fingerprint'), assistant=device.version(ASSISTANT),
                  apps=cases, cleanupErrors=[])
    require(report['assistant']['versionCode'] is not None, 'install the Assistant build on Budget36 first')
    require(device.shell('id -u') == '0', 'use root ADB on Budget36 for the legacy system caller and process restart')
    require(device.shell('getprop init.svc.taku_broker') == 'running', 'run the Broker on Budget36 first')
    apk = device.shell(f'pm path {ASSISTANT}').removeprefix('package:')
    report['assistantSha256'] = device.shell(f'sha256sum {shlex.quote(apk)}').split()[0]
    report['brokerSha256'] = device.shell('sha256sum /system_ext/framework/agentos-task-broker.jar').split()[0]
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.touch(exist_ok=False)

    def save():
        args.out.write_text(json.dumps(report, indent=2, ensure_ascii=False) + '\n', encoding='utf-8')

    save()
    created = {}

    def clear_owner_budget(pkg):
        cleared = device.budget(pkg, 'clear_budget', expectedRevision=created[pkg])
        require(cleared['cleared'], 'owner budget was not cleared')
        del created[pkg]
        require(device.budget(pkg, 'evaluate') is None and device.budget(pkg, 'evaluate', legacy=True) is None,
                'clear is not visible through both providers')
        cases[pkg]['cleared'] = True

    try:
        for pkg, case in cases.items():
            case['version'] = device.version(pkg)
            require(case['version']['versionCode'] is not None, f'{pkg} is not installed')
            require(device.budget(pkg, 'evaluate') is None, f'refusing existing budget for {pkg}')
            require(device.budget(pkg, 'evaluate', legacy=True) is None, f'legacy provider has budget for {pkg}')
            require(not device.notification(pkg), f'refusing existing reminder for {pkg}')
        for pkg, case in cases.items():
            print(now(), 'Starting', pkg, flush=True)
            try:
                case['unconfirmedResult'] = device.budget(pkg, 'set_budget', legacy=True, confirmed=False,
                                                          dailyLimitMinutes=1)
                require(case['unconfirmedResult'] == 'CONTENT_BUDGET_CONFIRMATION_REQUIRED',
                        'unconfirmed request was rejected for an unexpected reason')
                require(device.budget(pkg, 'evaluate') is None, 'unconfirmed request created a budget')
                rule = device.budget(pkg, 'set_budget', legacy=True, dailyLimitMinutes=1)
                created[pkg] = rule['revision']
                case['rule'] = rule
                case['crossProvider'] = compare_budget(device, pkg)
                require(case['crossProvider']['packageName'] == pkg and case['crossProvider']['revision'] == rule['revision']
                        and case['crossProvider']['limitMinutes'] == 1, 'unexpected shared budget identity')
                save()
                run_app(device, pkg, case)
                check_restart(device, pkg, case)
                clear_owner_budget(pkg)
            except Exception as error:
                case.update(status='FAIL', reason=str(error))
            print(now(), pkg, case['status'], case.get('reason', case.get('elapsedSeconds')), flush=True)
            save()
            device.home()
        if args.secondary_user:
            case = {'status': 'PENDING', 'packageName': args.packages[0]}
            report['secondaryUser'] = case
            try:
                check_secondary_user(device, args.packages[0], case)
            except Exception as error:
                case.update(status='FAIL', reason=str(error))
            print(now(), 'Secondary user', case['status'], case.get('reason', case.get('revokedInSeconds')), flush=True)
    except Exception as error:
        report['error'] = str(error)
        print(report['error'], flush=True)
    finally:
        for pkg in list(created):
            try:
                clear_owner_budget(pkg)
            except Exception as error:
                report['cleanupErrors'].append(f'{pkg}: {error}')
        if created:
            try:
                device.home()
            except Exception as error:
                report['cleanupErrors'].append(f'HOME: {error}')
        report['finishedAt'] = now()
        save()
    statuses = [c['status'] for c in cases.values()]
    if args.secondary_user:
        statuses.append(report.get('secondaryUser', {}).get('status'))
    return int('error' in report or bool(report['cleanupErrors']) or any(s != 'PASS' for s in statuses))


if __name__ == '__main__':
    raise SystemExit(main())
