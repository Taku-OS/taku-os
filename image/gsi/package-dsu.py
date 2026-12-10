#!/usr/bin/env python3
"""Package a merged GSI system.img as a DSU (Dynamic System Update) trial set.

Outputs, all byte-reproducible for the same input image:

* ``<stem>.system.img.gz``  raw image, gzip (mtime 0) - ``DynamicSystemInstallationService``
  ``.gz`` input (single ``system`` partition);
* ``<stem>-dsu.zip``         ``system.img`` entry (fixed timestamp) - DSU zip input / DSU Sideloader;
* ``dsu-manifest.json``      sizes, SHA-256 and the install command;
* ``SHA256SUMS``             ``sha256sum -c`` compatible.

A sparse image is converted with ``simg2img`` first; DSU needs the raw filesystem.
"""
import argparse
import gzip
import hashlib
import json
import pathlib
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import zipfile

SPARSE_MAGIC = 0xED26FF3A
EXT4_MAGIC = 0xEF53
EROFS_MAGIC = 0xE0F5E1E2
BLOCK = 4096
CHUNK = 4 * 1024 * 1024
ZIP_TIME = (1980, 1, 1, 0, 0, 0)
USERDATA_BYTES = 8 * 1024 ** 3
PRODUCT = 'lineage_taku_gsi_arm64'
STEM = 'taku-gsi-arm64'


class DsuError(Exception):
    pass


def require(condition, message):
    if not condition:
        raise DsuError(message)


def sha256(path):
    digest = hashlib.sha256()
    with open(path, 'rb') as stream:
        for chunk in iter(lambda: stream.read(CHUNK), b''):
            digest.update(chunk)
    return digest.hexdigest()


def filesystem(path):
    with open(path, 'rb') as stream:
        head = stream.read(2048)
    require(len(head) == 2048, 'system image is truncated')
    if struct.unpack_from('<I', head, 0)[0] == SPARSE_MAGIC:
        return 'sparse'
    if struct.unpack_from('<H', head, 1080)[0] == EXT4_MAGIC:
        return 'ext4'
    if struct.unpack_from('<I', head, 1024)[0] == EROFS_MAGIC:
        return 'erofs'
    raise DsuError('system image is neither sparse, ext4 nor erofs')


def raw_image(system_image, simg2img, workdir):
    kind = filesystem(system_image)
    if kind != 'sparse':
        return system_image, kind, False
    require(simg2img is not None, 'Sparse system image: pass --simg2img')
    raw = pathlib.Path(workdir) / 'system.img'
    subprocess.run([str(simg2img), str(system_image), str(raw)], check=True)
    kind = filesystem(raw)
    require(kind in ('ext4', 'erofs'), 'simg2img output is not a raw ext4/erofs image')
    return raw, kind, True


def write_gzip(source, target):
    with open(source, 'rb') as stream, open(target, 'wb') as raw_out:
        with gzip.GzipFile(filename='', mode='wb', fileobj=raw_out, mtime=0, compresslevel=6) as out:
            shutil.copyfileobj(stream, out, CHUNK)


def write_zip(source, target):
    info = zipfile.ZipInfo('system.img', ZIP_TIME)
    info.compress_type = zipfile.ZIP_DEFLATED
    info.external_attr = 0o644 << 16
    with zipfile.ZipFile(target, 'w', allowZip64=True) as archive:
        with open(source, 'rb') as stream, archive.open(info, 'w', force_zip64=True) as out:
            shutil.copyfileobj(stream, out, CHUNK)


def package(system_image, output, build_number, simg2img=None, keep_raw=None):
    system_image, output = pathlib.Path(system_image), pathlib.Path(output)
    require(re.fullmatch(r'[A-Za-z0-9._-]+', build_number or ''), 'Invalid build number')
    require(system_image.is_file(), 'Missing system image: ' + str(system_image))
    output.mkdir(parents=True, exist_ok=True)
    require(not any(output.iterdir()), 'Output directory is not empty: ' + str(output))
    with tempfile.TemporaryDirectory(dir=output.parent) as workdir:
        raw, kind, converted = raw_image(system_image, simg2img, workdir)
        size = raw.stat().st_size
        require(size > 0 and size % BLOCK == 0, 'Raw system image size is not a multiple of %d' % BLOCK)
        stem = '%s-%s' % (STEM, build_number)
        gz = output / (stem + '.system.img.gz')
        zp = output / (stem + '-dsu.zip')
        write_gzip(raw, gz)
        write_zip(raw, zp)
        raw_sha = sha256(raw)
        if keep_raw:
            keep_raw = pathlib.Path(keep_raw)
            keep_raw.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(raw, keep_raw)
    files = {path.name: {'bytes': path.stat().st_size, 'sha256': sha256(path)} for path in (gz, zp)}
    with zipfile.ZipFile(zp) as archive:
        require(archive.namelist() == ['system.img'] and archive.getinfo('system.img').file_size == size,
                'DSU zip does not contain exactly the raw system.img')
    device_path = '/storage/emulated/0/Download/' + gz.name
    manifest = {
        'schema': 'taku.gsi-dsu/1', 'product': PRODUCT, 'abi': 'arm64-v8a', 'buildNumber': build_number,
        'system': {'filesystem': kind, 'convertedFromSparse': converted, 'bytes': size, 'sha256': raw_sha},
        'files': files,
        'sizeReport': {'rawBytes': size, 'gzipBytes': files[gz.name]['bytes'], 'zipBytes': files[zp.name]['bytes'],
                       'gzipRatio': round(files[gz.name]['bytes'] / size, 4)},
        'install': {
            'push': ['adb', 'push', gz.name, device_path],
            'start': ['adb', 'shell', 'am', 'start-activity',
                      '-n', 'com.android.dynsystem/com.android.dynsystem.VerificationActivity',
                      '-a', 'android.os.image.action.START_INSTALL', '-d', 'file://' + device_path,
                      '--el', 'KEY_SYSTEM_SIZE', str(size), '--el', 'KEY_USERDATA_SIZE', str(USERDATA_BYTES)],
        },
        'deviceVerified': False,
    }
    (output / 'dsu-manifest.json').write_text(json.dumps(manifest, indent=2) + '\n')
    (output / 'SHA256SUMS').write_text(''.join('%s  %s\n' % (files[name]['sha256'], name) for name in sorted(files)))
    return manifest


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.split('\n\n')[0])
    parser.add_argument('--system-image', type=pathlib.Path, required=True)
    parser.add_argument('--build-number', required=True)
    parser.add_argument('--output', type=pathlib.Path, required=True)
    parser.add_argument('--simg2img', type=pathlib.Path)
    parser.add_argument('--keep-raw', type=pathlib.Path, help='also write the raw system image here')
    args = parser.parse_args(argv)
    try:
        manifest = package(args.system_image, args.output, args.build_number, args.simg2img, args.keep_raw)
    except (DsuError, subprocess.CalledProcessError) as error:
        raise SystemExit(str(error))
    json.dump(manifest, sys.stdout, indent=2)
    sys.stdout.write('\n')


if __name__ == '__main__':
    main()
