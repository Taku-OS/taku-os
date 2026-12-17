"""Actual Assistant and Sticker Media on an empty API 36 SDK AVD. No WhatsApp or account."""
import argparse
import hashlib
import io
import os
from pathlib import Path
import re
import shlex
import subprocess
import time
from urllib.parse import quote
from xml.etree import ElementTree

from PIL import Image, ImageDraw


parser = argparse.ArgumentParser()
parser.add_argument('--serial', required=True)
parser.add_argument('--port', type=int, required=True)
parser.add_argument('--avd', required=True)
parser.add_argument('--pair', required=True, type=Path)
parser.add_argument('--out', required=True, type=Path)
args = parser.parse_args()
if not re.fullmatch(r'emulator-[0-9]+', args.serial) or args.port == 5037:
    raise SystemExit('Use a disposable emulator and a dedicated adb server')
adb_cmd = ['adb', '-P', str(args.port), '-s', args.serial]
helper = 'ai.taku.lab.stickermedia'
assistant = 'org.agentos.assistant.stickers'
media = '/sdcard/Android/media/com.whatsapp'
folder = media + '/WhatsApp/Media/WhatsApp Stickers'
recent = '/media?kind=stickers&recent=32'
names = ['blue.webp', 'red.png']
out = args.out


def adb(*cmd):
    return subprocess.check_output(adb_cmd + list(cmd), timeout=45)


def shell(command):
    return adb('shell', command).decode().strip()


def require(ok, reason):
    if not ok:
        raise RuntimeError(reason)


def fixtures():
    for n, name in enumerate(names):
        image = Image.new('RGBA', (512, 512))
        draw = ImageDraw.Draw(image)
        if n:
            draw.ellipse((40, 40, 472, 472), fill='#ef3333')
            # Force multiple 32 KiB parts without relying on the PNG encoder's compression level.
            pixels = hashlib.shake_256(b'sticker-test').digest(128 * 128 * 3)
            image.paste(Image.frombytes('RGB', (128, 128), pixels), (192, 192))
        else:
            draw.polygon([(256, 32), (480, 480), (32, 480)], fill='#2357ef')
        path = out / name
        image.save(path, lossless=True)
        stamp = 1740000000 - n * 86400
        os.utime(path, (stamp, stamp))
        adb('push', '-a', path, folder + '/' + name)


def ui(package, label, stage):
    for _ in range(5):
        xml = shell('d=$(mktemp /data/local/tmp/tree.XXXXXX) || exit 1; '
                    'uiautomator dump "$d" >/dev/null && cat "$d"; rm "$d"')
        if not xml.startswith('<?xml'):
            continue
        (out / (stage + '.xml')).write_text(xml)
        nodes = {node.get('text').casefold(): node for node in ElementTree.fromstring(xml).iter('node')
                 if node.get('package') == package and node.get('text')}
        target = nodes.get(label.casefold())
        if target is not None and target.get('enabled') == 'true':
            (out / (stage + '.png')).write_bytes(adb('exec-out', 'screencap', '-p'))
            return nodes
    raise RuntimeError(f'{stage}: no active {package} {label}')


def tap(nodes, label):
    node = nodes[label.casefold()]
    focus = shell('dumpsys window | grep -F mCurrentFocus')
    require(node.get('package') + '/' in focus, 'Unexpected foreground window')
    x1, y1, x2, y2 = map(int, re.findall(r'\d+', node.get('bounds')))
    shell(f'input tap {(x1 + x2) // 2} {(y1 + y2) // 2}')


def content(authority, method, path):
    cmd = ['content', method, '--user', '0', '--uri', 'content://' + authority + path]
    proc = subprocess.run(adb_cmd + ['shell', shlex.join(cmd)], timeout=45,
                          stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    return proc.stdout


def query(authority, path):
    return content(authority, 'query', path).decode().strip()


def start_job():
    text = query(helper, recent)
    job = re.fullmatch(r'Row: 0 job=([0-9a-f-]{36})', text)
    require(job, text)
    return job[1]


def listing(authority):
    if authority == assistant:
        return query(assistant, recent)
    job = start_job()
    path = '/jobs/' + job
    until = time.monotonic() + 30
    while time.monotonic() < until:
        reply = query(helper, path)
        if reply != 'Row: 0 job=' + job:
            if 'handle=' in reply:
                require('MEDIA_JOB_EXPIRED' in query(helper, path), 'Replayed helper result')
            return reply
        time.sleep(.1)
    raise TimeoutError('Media scan')


def state(granted, stage):
    label = '撤销贴纸授权' if granted else '选择贴纸目录'
    nodes = ui(helper, label, stage)
    require(('只读授权' if granted else '未授权') in nodes and 'whatsapp stickers' in nodes, stage)
    grants = query(helper, '/grant')
    require(grants == f'Row: 0 kind=stickers, read_only={int(granted)}\nRow: 1 kind=images, read_only=0', grants)
    permissions = shell('dumpsys activity permissions')
    tree = 'content://com.android.externalstorage.documents/tree/' + quote('primary:' + folder.removeprefix('/sdcard/'), safe='')
    held = re.findall(r'UriPermission\{\S+ (\S+).*\n.*targetPkg=ai\.taku\.lab\.stickermedia\n.*? persisted=(0x\w+)', permissions)
    require(held == ([(tree, '0x1')] if granted else []), 'Unexpected persisted grant ' + str(held))
    if not granted:
        for authority in (helper, assistant):
            error = listing(authority)
            require('STICKER_GRANT_REQUIRED' in error and 'handle=' not in error, error)
    print('PASS', stage, 'UI and Agent agree, image grant absent')
    return nodes


def check(authority):
    text = listing(authority)
    rows = text.splitlines()
    require(len(rows) == len(names), text)
    handles = []
    for n, (name, row) in enumerate(zip(names, rows)):
        src = out / name
        digest = hashlib.sha256(src.read_bytes()).hexdigest()
        size = src.stat().st_size
        stamp = int(src.stat().st_mtime) * 1000
        pattern = (f'Row: {n} handle=([0-9a-f-]{{36}}), modified_ms={stamp}, source_bytes={size}, '
                   f'source_sha256={digest}, extension={src.suffix[1:]}')
        match = re.fullmatch(pattern, row)
        require(match, row)
        handle = '/png/' + match[1]
        handles.append(handle)
        data = content(authority, 'read', handle)
        require(data.startswith(b'\x89PNG\r\n\x1a\n'), data[:500])
        if n:
            require(len(data) > 32768, 'Expected multi-part PNG')
        with Image.open(io.BytesIO(data)) as png, Image.open(src) as original:
            require(png.size == (512, 512) and png.convert('RGBA').tobytes() == original.convert('RGBA').tobytes(),
                    f'{name} pixel mismatch')
        print('PASS', authority, name, digest, len(data), 'PNG bytes, 512x512 decoded pixels')
    return handles


require(shell('getprop ro.kernel.qemu') == '1' and shell('getprop ro.boot.qemu.avd_name') == args.avd
        and shell('getprop ro.build.version.sdk') == '36' and shell('getprop ro.build.type') == 'userdebug'
        and shell('getenforce') == 'Enforcing' and shell('id -u') == '2000', 'Wrong SDK AVD or adb identity')
require(re.findall(r'Accounts: (\d+)', shell('dumpsys account')) == ['0']
        and not shell('pm list packages com.whatsapp'), 'Fresh, account-free AVD required')
require('package:org.agentos.assistant uid:1000' in shell('pm list packages -U org.agentos.assistant').splitlines()
        and re.fullmatch(r'package:ai\.taku\.lab\.stickermedia uid:1\d{4}', shell('pm list packages -U ' + helper)),
        'Install both matching components first')
for package, name in (('org.agentos.assistant', 'AgentOSAssistant.apk'), (helper, 'StickerLab.apk')):
    path = shell('pm path ' + package).removeprefix('package:')
    digest = hashlib.sha256((args.pair / name).read_bytes()).hexdigest()
    require(shell('sha256sum ' + shlex.quote(path)).split()[0] == digest, 'Installed APK mismatch')
    print('PASS', name, digest)
out.mkdir(mode=0o700)
shell('mkdir ' + media + ' && mkdir -p ' + shlex.quote(folder))
fixtures()
shell('am start -W -n ' + helper + '/.GrantActivity')
tap(state(False, 'initial'), '选择贴纸目录')
picker = 'com.android.documentsui'
docs = ui(picker, 'Use this folder', 'picker')
require('whatsapp stickers' in docs and all(name in docs for name in names), 'Unexpected picker contents')
with Image.open(out / 'picker.png') as screen:
    for name, color in zip(names, [(35, 87, 239), (239, 51, 51)]):
        # The thumbnail is above its filename in the stock API 36 grid.
        x1, top, x2, _ = map(int, re.findall(r'\d+', docs[name].get('bounds')))
        area = screen.crop((x1, top - screen.width // 3, x2, top)).convert('RGB')
        require(any(rgb == color and count > 1000 for count, rgb in area.getcolors(area.width * area.height)),
                f'{name} thumbnail missing')
print('PASS both filenames and thumbnails visible in DocumentsUI')
tap(docs, 'Use this folder')
confirm = ui(picker, 'Allow', 'allow')
require(any('whatsapp stickers' in text for text in confirm), 'Unexpected grant target')
tap(confirm, 'Allow')
state(True, 'granted')
shell('am force-stop ' + helper)
shell('am start -W -n ' + helper + '/.GrantActivity')
state(True, 'persisted')
job = start_job()
require('cancelled=true' in shell(f'content call --uri content://{helper} --method cancel --arg {job}')
        and 'MEDIA_JOB_EXPIRED' in query(helper, '/jobs/' + job), 'Cancelled job was available')
print('PASS cancelled job discarded')
handles = {authority: check(authority) for authority in (assistant, helper)}
nodes = state(True, 'before-revoke')
started = time.monotonic()
job = start_job()
tap(nodes, '撤销贴纸授权')
require('MEDIA_JOB_EXPIRED' in query(helper, '/jobs/' + job), 'Old job survived revoke')
require(time.monotonic() - started < 30, 'Job could have expired independently of revocation')
print('PASS uncollected job invalidated before expiry')
state(False, 'revoked')
for authority, tokens in handles.items():
    for token in tokens:
        error = content(authority, 'read', token)
        require(b'HANDLE_EXPIRED' in error or b'STICKER_GRANT_REQUIRED' in error, error[:500])
    print('PASS', authority, 'revoked handles denied')
for name in names:
    require(adb('exec-out', 'cat ' + shlex.quote(folder + '/' + name)) == (out / name).read_bytes(), name)
print('PASS original bytes unchanged')
