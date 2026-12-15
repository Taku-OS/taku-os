#!/usr/bin/env python3
"""Per-product-line signing key boundary.

Development images of every product line use the public AOSP test keys.
A release image must use the product line's own key directory: Pixel 9
(tokay), Dimensity 8300 (mt6897) and the public GSI never share a platform
key, and none may use a public test key. Components declared with
certificate "platform" (core-artifacts.json platformSignedModules) and
platform-presigned components (platformPresignedModules, i.e. TakuAgent,
matching image/sign-release.py) are re-signed with that directory's platform
key by sign_target_files_apks. TakuInputMethod is imported presigned for
development and re-signed with the independent ime key for release.
TakuPersonalProxy keeps its original signature.

    signing_keys.py check
    signing_keys.py resolve --product-line tokay --variant release
"""
import argparse
import hashlib
import json
import os
import pathlib
import ssl
import sys

HERE = pathlib.Path(__file__).resolve().parent
CONFIG = HERE / 'signing-keys.json'
CORE_CONFIG = HERE / 'core-artifacts.json'
VARIANTS = ('dev', 'release')


class SigningBoundaryError(Exception):
    pass


def require(condition, message):
    if not condition:
        raise SigningBoundaryError(message)


def load(path=CONFIG):
    return json.loads(pathlib.Path(path).read_text())


def certificate_sha256(pem_path):
    try:
        der = ssl.PEM_cert_to_DER_cert(pathlib.Path(pem_path).read_text())
    except (OSError, UnicodeError, ValueError) as error:
        raise SigningBoundaryError('Unreadable certificate ' + str(pem_path) + ': ' + str(error))
    return hashlib.sha256(der).hexdigest()


def check_config(config):
    """Static boundary rules that hold without any private key present."""
    lines = config['productLines']
    require({'tokay', 'mt6897', 'gsi'} <= set(lines), 'tokay, mt6897 and gsi product lines are required')
    public = set(config['publicTestCertificateSha256'])
    require(config['development']['platformCertificateSha256'] in public,
            'Development platform certificate must be a public test certificate')
    envs = [line['releaseKeyDirEnv'] for line in lines.values() if line['releaseKeyDirEnv']]
    require(len(envs) == len(set(envs)), 'Product lines must not share a release key directory variable')
    pinned = [line['releasePlatformCertificateSha256'] for line in lines.values()
              if line['releasePlatformCertificateSha256']]
    require(len(pinned) == len(set(pinned)), 'Product lines must not share a release platform certificate')
    require(not set(pinned) & public, 'A release platform certificate is a public test certificate')
    require({'platform', 'releasekey', 'ime'} <= set(config['releaseKeyNames']),
            'Release key set must include platform, releasekey and ime')
    return True


def resolve(product_line, variant, config=None, environ=None):
    """Return the key directory and expected platform certificate for one image."""
    config = config or load()
    environ = os.environ if environ is None else environ
    check_config(config)
    require(variant in VARIANTS, 'Unknown signing variant: ' + str(variant))
    lines = config['productLines']
    require(product_line in lines, 'Unknown product line: ' + str(product_line))
    line = lines[product_line]
    if variant == 'dev':
        return {'productLine': product_line, 'variant': 'dev', 'keyDir': config['development']['keyDir'],
                'platformCertificateSha256': config['development']['platformCertificateSha256'],
                'releaseKey': False}
    variable = line['releaseKeyDirEnv']
    require(variable, product_line + ' has no release signing; it is a development-only product line')
    key_dir = environ.get(variable)
    require(key_dir, variable + ' must point at the ' + product_line + ' release key directory')
    key_dir = pathlib.Path(key_dir)
    for name in config['releaseKeyNames']:
        require((key_dir / (name + '.x509.pem')).is_file() and (key_dir / (name + '.pk8')).is_file(),
                'Release key directory lacks ' + name + '.x509.pem/.pk8: ' + str(key_dir))
    for name in config['releaseKeyNames']:
        require(certificate_sha256(key_dir / (name + '.x509.pem')) not in config['publicTestCertificateSha256'],
                product_line + ' release ' + name + ' key is a public AOSP test key')
    fingerprint = certificate_sha256(key_dir / 'platform.x509.pem')
    ime = certificate_sha256(key_dir / 'ime.x509.pem')
    require(ime not in (fingerprint, certificate_sha256(key_dir / 'releasekey.x509.pem')),
            'Release ime key must be distinct from platform and releasekey')
    pinned = line['releasePlatformCertificateSha256']
    require(pinned is None or pinned == fingerprint,
            product_line + ' release platform key differs from its pinned certificate')
    others = {name: other['releasePlatformCertificateSha256'] for name, other in lines.items() if name != product_line}
    require(fingerprint not in others.values(),
            product_line + ' release platform key is pinned to another product line')
    for name, other in lines.items():
        other_dir = other['releaseKeyDirEnv'] and environ.get(other['releaseKeyDirEnv'])
        if name == product_line or not other_dir or not (pathlib.Path(other_dir) / 'platform.x509.pem').is_file():
            continue
        require(certificate_sha256(pathlib.Path(other_dir) / 'platform.x509.pem') != fingerprint,
                product_line + ' and ' + name + ' release images share one platform key')
    boundary = module_boundary()
    overrides = []
    for module in boundary['platformPresignedModules']:
        overrides += ['-e', f'{module}.apk={key_dir / "platform"}']
    for module, key in boundary['independentPresignedModules'].items():
        overrides += ['-e', f'{module}.apk={key_dir / key}']
    return {'productLine': product_line, 'variant': 'release', 'keyDir': str(key_dir),
            'platformCertificateSha256': fingerprint, 'releaseKey': True,
            'imeCertificateSha256': ime,
            'signTargetFilesArgs': ['-d', str(key_dir), *overrides]}


def module_boundary(core_config=None):
    core_config = core_config or json.loads(CORE_CONFIG.read_text())
    platform = set(core_config['platformSignedModules'])
    platform_presigned = set(core_config.get('platformPresignedModules', ()))
    presigned = set(core_config['presignedModules'])
    independent = core_config['independentPresignedModules']
    require(independent == {'TakuInputMethod': 'ime'}, 'Missing independent IME release signing boundary')
    require(not (platform & presigned) and not (platform & platform_presigned)
            and not (platform_presigned & presigned)
            and not (set(independent) & (platform | platform_presigned | presigned)),
            'A module cannot belong to more than one signing class')
    return {'platformSignedModules': sorted(platform),
            'platformPresignedModules': sorted(platform_presigned),
            'independentPresignedModules': independent,
            'presignedModules': sorted(presigned)}


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.split('\n\n')[0])
    sub = parser.add_subparsers(dest='command', required=True)
    sub.add_parser('check')
    resolver = sub.add_parser('resolve')
    resolver.add_argument('--product-line', required=True)
    resolver.add_argument('--variant', choices=VARIANTS, default='dev')
    args = parser.parse_args(argv)
    try:
        if args.command == 'check':
            check_config(load())
            result = dict(module_boundary(), status='ok')
        else:
            result = resolve(args.product_line, args.variant)
    except SigningBoundaryError as error:
        raise SystemExit(str(error))
    print(json.dumps(result, indent=2))


if __name__ == '__main__':
    main()
