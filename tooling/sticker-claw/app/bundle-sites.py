"""Build a pinned CLI distribution without modifying the source skill directory."""
import hashlib
import json
import sys
import zipfile
from pathlib import Path

SITES = 'node_modules/@taku/publisher-runtime/dist/sites/'
EXPECTED = {
    'publish.js': 'ab1417360d182f2b16a5c2ba879f108f32336d2464bb0c3aa871933a198a7ed9',
    'http.js': 'e3b498e223b0e4d3b6d78156349088956719b09c5d204f84fa69a5c0b2209ea8',
}


def mobile(text):
    """Only adapt transfer scheduling in the APK copy, keeping all CLI checks."""
    def replace(old, new):
        nonlocal text
        if text.count(old) != 1:
            raise ValueError('Unsupported publisher transport')
        text = text.replace(old, new)

    # Surface the already-returned quota in the native approval dialog. The
    # request sent upstream still uses the CLI's original kind + slug only.
    replace("return { kind: 'new', slug: requiredString(availability, 'slug'), hostname: requiredString(availability, 'hostname') };",
            """return { kind: 'new', slug: requiredString(availability, 'slug'), hostname: requiredString(availability, 'hostname'),
        ...(eligibility.quotaConfigured === true && Number.isSafeInteger(eligibility.max) &&
          Number.isSafeInteger(eligibility.occupied) ? {max: eligibility.max, occupied: eligibility.occupied} : {}) };""")
    replace('            for (const ordinal of missing) {', '''            if (new Set(missing).size !== missing.length)
                throw new PublisherError('Duplicate upload ordinal.', 'sites_invalid_response');
            const commit = serial();
            const refresh = singleFlight(() => issueUploadCredential(client, uploadPath, checkpoint.uploadId));
            await uploadQueue('objects', missing, artifact.objects.length, async ordinal => {''')
    replace('''                try {
                    await client.putObject(objectPath, bytes, credential);''', '''                const sent = credential;
                try {
                    await client.putObject(objectPath, bytes, sent);''')
    replace('                    credential = await issueUploadCredential(client, uploadPath, checkpoint.uploadId);',
            '                    if (credential === sent) credential = await refresh();')
    replace('''                checkpoint.uploadedOrdinals = [...new Set([...(checkpoint.uploadedOrdinals ?? []), ordinal])];
                await saveCheckpoint(checkpointPath, checkpoint);
            }''', '''                await commit(async () => {
                    checkpoint.uploadedOrdinals = [...new Set([...(checkpoint.uploadedOrdinals ?? []), ordinal])];
                    await saveCheckpoint(checkpointPath, checkpoint);
                });
            });''')
    replace('    for (const [ordinal, file] of artifact.materials.entries()) {', '''    if (client.renew) client.renew = singleFlight(client.renew.bind(client));
    await uploadQueue('materials', Array.from(artifact.materials.entries()), artifact.materials.length, async ([ordinal, file]) => {''')
    replace("        if (started.state === 'ready')\n            continue;",
            "        if (started.state === 'ready')\n            return;")
    replace('    }\n}\nfunction verifyMaterialReceipt(value, file) {',
            '    });\n}\nfunction verifyMaterialReceipt(value, file) {')
    replace('        await client.post(`${uploadPath}/${checkpoint.uploadId}/finalize`, {});',
            "        progress('finalize');\n        await client.post(`${uploadPath}/${checkpoint.uploadId}/finalize`, {});")
    replace('    const deadline = Date.now() + waitSeconds * 1000;',
            "    progress('deploy');\n    const deadline = Date.now() + waitSeconds * 1000;")
    return """// Taku Publisher, Copyright 2026 Taku, Apache-2.0.
// Modified for ClawLab: bounded object/material queues and local progress events.
import { progress, serial, singleFlight, uploadQueue } from './upload-pool.mjs';
""" + text


def bundle(source, target):
    info = json.loads((source / 'publisher-version.json').read_text())
    if info != dict(name="taku-sites", version="0.4.2", channel="standard"):
        raise SystemExit('Need official taku-sites 0.4.2')
    pinned = {}
    for name, digest in EXPECTED.items():
        data = (source / SITES / name).read_bytes()
        if hashlib.sha256(data).hexdigest() != digest:
            raise SystemExit(f'Unexpected publisher-runtime {name} version, review adapter before building')
        pinned[SITES + name] = data
    adapted = mobile(pinned[SITES + 'publish.js'].decode())
    with zipfile.ZipFile(target, 'x', compression=zipfile.ZIP_DEFLATED) as z:
        for base in ('publisher-version.json', 'scripts', 'node_modules', 'LICENSE', 'NOTICE',
                     'THIRD_PARTY_NOTICES.md', 'TRADEMARKS.md'):
            top = source / base
            for f in sorted(top.rglob('*')) if top.is_dir() else [top]:
                if not f.is_file():
                    continue
                if not f.resolve().is_relative_to(source.resolve()):
                    raise SystemExit('Unexpected external file in skill distribution')
                if f.name.startswith('.env') or f.name in ('auth.json', 'session.json', 'credentials.json'):
                    raise SystemExit('Unexpected credentials in skill distribution')
                path = f.relative_to(source).as_posix()
                if path in pinned:
                    z.writestr(zipfile.ZipInfo(path), adapted if path.endswith('/publish.js') else pinned[path],
                               compress_type=zipfile.ZIP_DEFLATED)
                else:
                    z.write(f, path)
        z.write(Path(__file__).with_name('upload-pool.mjs'), SITES + 'upload-pool.mjs')


if __name__ == '__main__':
    bundle(Path(sys.argv[1]), Path(sys.argv[2]))
