#!/usr/bin/env python3
"""Replay A → B → A on a named, disposable Android 16 AVD with an empty visit database."""
import argparse
import json
import os
import re
import shlex
import subprocess
import time

HOST = 'org.agentos.environment.arrival'
TIMELINE = 'org.agentos.assistant.activity-history'
KEY = 'location_background_throttle_package_whitelist'


def verify(adb, serial, name, source):
    def device(*args):
        return subprocess.check_output([adb, '-s', serial, *args], text=True, timeout=40).strip()

    def shell(*args):
        return device('shell', shlex.join(args))

    def request(method, data, authority=HOST):
        raw = shell('content', 'call', '--uri', 'content://' + authority,
                    '--method', method, '--arg', json.dumps(data, separators=(',', ':')))
        return json.JSONDecoder().raw_decode(raw.split('result=', 1)[1])[0]

    def visits(action, **data):
        answer = request('visits/' + action, data)
        assert answer.get('ok'), answer.get('code')
        return answer['result']

    def timeline():
        method, data = 'list', {'types': ['visit'], 'preset': 'last_7_days'}
        for _ in range(100):
            reply = request(method, data, TIMELINE)
            assert reply.get('ok'), reply.get('code')
            page = reply['result']
            if not page.get('pending'):
                return page
            method, data = 'operation/status', {'operationId': page['operationId']}
            time.sleep(0.2)
        raise TimeoutError('timeline')

    if (not re.fullmatch('emulator-[0-9]+', serial) or shell('getprop', 'ro.kernel.qemu') != '1'
            or not name or shell('getprop', 'ro.boot.qemu.avd_name') != name):
        raise SystemExit('Use the exact isolated emulator serial and AVD name')
    status = visits('status')
    if status['enabled'] or status['lookup'] or not status['available'] or status['days'] != 30:
        raise SystemExit('Requires a fresh disabled host with precise background permission')
    assert request('visits/list', {})['code'] == 'HISTORY_DISABLED'
    previous = shell('settings', 'get', 'global', KEY)
    ids = set()
    mocks = []
    restore_mock = False
    try:
        if source != 'gps':
            mode = shell('cmd', 'appops', 'get', 'com.android.shell', 'android:mock_location')
            if not (mode.startswith('No operations.') or mode.startswith('MOCK_LOCATION: default')):
                raise SystemExit('Use a clean disposable AVD with no shell mock-location override')
            shell('cmd', 'appops', 'set', 'com.android.shell', 'android:mock_location', 'allow')
            restore_mock = True
            for provider in ('gps', 'fused', 'network'):
                shell('cmd', 'location', 'providers', 'add-test-provider', provider)
                mocks.append(provider)
                shell('cmd', 'location', 'providers', 'set-test-provider-enabled', provider, 'true')
        shell('settings', 'put', 'global', KEY, HOST)
        visits('configure', enabled=True)
        assert visits('list')['total'] == 0, 'Existing visits, aborting'
        if source != 'gps':
            def inject(provider, accuracy):
                shell('cmd', 'location', 'providers', 'set-test-provider-location', provider,
                      '--location', '37.7955,-122.3935', '--accuracy', str(accuracy))

            assert visits('list')['partial'] and timeline()['partial']
            inject(source, 180)
            time.sleep(2)
            assert visits('status')['signal'] == 'waiting'
            weak = source == 'fused'
            deadline = time.monotonic() + (790 if weak else 580)
            while time.monotonic() < deadline:
                inject(source, 100 if weak else 32)
                time.sleep(10)
                result = visits('list')
                assert result['signal'] in ('waiting', source)
                if result['items']:
                    break
            else:
                raise TimeoutError('fallback ' + source)
            stop, = result['items']
            ids.add(stop['id'])
            assert stop['durationMs'] >= (480000 if weak else 300000)
            assert stop['approximate'] == weak and result['partial'] == weak
            page = timeline()
            row, = page['items']
            assert row['resourceId'] == stop['id'] and row.get('approximate', False) == weak
            assert page['partial'] == weak
            print('PASS', source, 'visit, duration ms', stop['durationMs'], 'partial', weak, flush=True)
            inject('gps', 8)
            time.sleep(3)
            assert visits('status')['signal'] == 'gps' and visits('list')['total'] == 1
            print('PASS GPS resumed without duplicating the stop')
            return
        for index, (lon, lat) in enumerate([('-122.3932', '37.7931'), ('-122.4132', '37.8131'),
                                            ('-122.3932', '37.7931')], 1):
            deadline = time.monotonic() + 650
            while time.monotonic() < deadline:
                device('emu', 'geo', 'fix', lon, lat)
                time.sleep(10)
                stops = visits('list')['items']
                if len(stops) == index and stops[0]['state'] == 'active':
                    break
            else:
                raise TimeoutError('stop ' + str(index))
            assert stops[0]['durationMs'] >= 300000
            assert not {'lat', 'lon', 'latitude', 'longitude'}.intersection(stops[0])
            ids.add(stops[0]['id'])
            print('Confirmed stop', index, flush=True)
            # Allow at least one more stationary sample before moving.
            for _ in range(13):
                device('emu', 'geo', 'fix', lon, lat)
                time.sleep(10)
        assert len(ids) == 3
        assert stops[0]['placeId'] == stops[2]['placeId'] != stops[1]['placeId']
        assert stops[0]['endMs'] is None and all(s['state'] == 'complete' for s in stops[1:])
        visits('rename', placeId=stops[0]['placeId'], label='Pier')
        assert visits('list', query='pier', limit=1)['nextOffset'] == 1
        events = visits('events')['items']
        assert len({e['eventId'] for e in events}) == 5
        assert sorted(e['kind'] for e in events) == ['arrived'] * 3 + ['left'] * 2
        assert {row['resourceId'] for row in timeline()['items']} == ids
        assert request('visits/delete', {'all': True})['code'] == 'INVALID_ARGUMENT'
        visits('delete', id=stops[1]['id'], confirm=True)
        assert stops[1]['id'] not in {row['resourceId'] for row in timeline()['items']}
        visits('configure', enabled=False)
        assert timeline()['partial']
        print('PASS revisits, event boundaries, naming, timeline, deletion, pause')
    finally:
        try:
            visits('configure', enabled=False)
            for visit_id in ids:
                visits('delete', id=visit_id, confirm=True)
        finally:
            for provider in mocks:
                shell('cmd', 'location', 'providers', 'remove-test-provider', provider)
            if restore_mock:
                shell('cmd', 'appops', 'set', 'com.android.shell', 'android:mock_location', 'default')
            if previous == 'null':
                shell('settings', 'delete', 'global', KEY)
            else:
                shell('settings', 'put', 'global', KEY, previous)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('serial')
    parser.add_argument('avd')
    parser.add_argument('--adb', default=os.environ.get('ADB', 'adb'))
    parser.add_argument('--source', choices=('gps', 'network', 'fused'), default='gps')
    args = parser.parse_args()
    verify(args.adb, args.serial, args.avd, args.source)
