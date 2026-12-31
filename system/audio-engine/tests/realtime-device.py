#!/usr/bin/env python3
"""Isolated-emulator proof of the :live_rtc peer: injected PCM is heard at the far end, and killing the
process leaves the engine and Taku Agent running. Needs the engine and tests/build.sh APKs installed."""
import argparse
import json
from pathlib import Path
import re
import subprocess
import time

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('--serial', required=True)
parser.add_argument('--adb', default=str(Path.home() / 'Library/Android/sdk/platform-tools/adb'))
args = parser.parse_args()
if not re.fullmatch(r'emulator-\d+', args.serial):
    parser.error('Only an explicit emulator serial is supported')

ENGINE = 'org.agentos.audio'
WORKER = 'org.agentos.audio:live_rtc'
AGENT = 'org.agentos.agent'


def shell(command, check=True):
    return subprocess.run([args.adb, '-s', args.serial, 'shell', command], check=check, capture_output=True, text=True).stdout.strip()


def pid(process):
    return next((line.split()[0] for line in shell('ps -A -o PID,NAME').splitlines() if line.split()[1:] == [process]), None)


def probe(scenario):
    return subprocess.Popen([args.adb, '-s', args.serial, 'shell', 'am', 'instrument', '-w', '-r', '-e', 'scenario', scenario,
                             'org.agentos.audio.tests/.RealtimeTransportProbe'], stdout=subprocess.PIPE, text=True)


def result(output):
    match = re.search(r'INSTRUMENTATION_RESULT: report=(\{.*\})', output)
    if not match:
        raise SystemExit('Probe did not report:\n' + output)
    report = json.loads(match[1])
    print(json.dumps(report, indent=2))
    if not report['passed']:
        raise SystemExit('Probe failed')
    return report


def main():
    if not pid(AGENT):
        raise SystemExit('Start Taku Agent first; its survival is part of this check')
    result(probe('media').communicate(timeout=120)[0])
    for signal in ('SEGV', 'KILL'):
        agent = pid(AGENT)
        run = probe('death')
        output = ''
        for line in run.stdout:
            output += line
            if 'ready=' in line:
                break
        engine, worker = pid(ENGINE), pid(WORKER)
        if not engine or not worker:
            raise SystemExit('Engine or worker is not running:\n' + output)
        shell(f'kill -{signal} {worker}')
        time.sleep(1)
        survivors = {'engine': pid(ENGINE), 'agent': pid(AGENT)}
        if survivors != {'engine': engine, 'agent': agent} or pid(WORKER) == worker:
            raise SystemExit(f'SIG{signal}: before engine={engine} agent={agent} worker={worker}, after {survivors}')
        report = result(output + run.communicate(timeout=60)[0])
        if str(report['mainPid']) != engine:
            raise SystemExit('Engine restarted during the probe')
        print(f'SIG{signal} worker {worker}: engine {engine} and agent {agent} kept running')


if __name__ == '__main__':
    main()
