#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Prepare a standalone Seedvault Gradle project in a new directory."""

import argparse
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import tempfile


HERE = Path(__file__).resolve().parent
DESIGN = HERE.parent / 'design-system'
SKY = HERE.parent / 'setup-wizard/res/drawable-nodpi/setup_sky.png'
JAVA = Path('app/src/main/java')
PACKAGE = JAVA / 'com/stevesoltys/seedvault'
RES = Path('app/src/main/res')
REVISION = 'f47750d208dc69bdd65744e49ceb287b43aa5c00'
# Covers the source archive, including the upstream Gradle and test signing inputs.
# Exclude build/ even for the Soong-only generated proto in the upstream tree.
SOURCE_DIGEST = '863844effb052e9b93d6051a01883dea14227111717226f002d8a7c81670a87d'
IGNORE = {'.git', '.gradle', '.kotlin', '.idea', 'build', 'out', '.cxx', '.DS_Store',
          '__pycache__', 'local.properties', 'keystore.properties'}


def files(root):
    """Walk ordinary inputs only, in stable order for verification across checkouts."""
    entries = sorted(p for p in root.iterdir() if p.name not in IGNORE)
    for path in entries:
        if path.is_symlink() or not (path.is_file() or path.is_dir()):
            raise ValueError(f'Unexpected input type: {path}')
    # Keep files before child directories when calculating the archive digest.
    yield from (p for p in entries if p.is_file())
    for directory in entries:
        if directory.is_dir():
            yield from files(directory)


def copy_tree(source, destination):
    digest = hashlib.sha256()
    for path in files(source):
        relative = path.relative_to(source)
        target = destination / relative
        if target.exists() or target.is_symlink():
            raise ValueError(f'Unexpected source collision: {relative}')
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy(path, target)
        digest.update(relative.as_posix().encode('utf-8') + b'\0')
        digest.update(hashlib.sha256(target.read_bytes()).digest())
    return digest.hexdigest()


def apply_patch(project):
    # Do not let a parent checkout or a caller's Git environment redirect git apply.
    env = {k: v for k, v in os.environ.items() if not k.startswith('GIT_')}
    env['GIT_CEILING_DIRECTORIES'] = str(project.parent)
    patch = (HERE / 'seedvault.patch').read_bytes()
    args = ['git', 'apply', '-p1']
    stats = subprocess.check_output(args + ['--numstat', '-z'], input=patch, cwd=project, env=env)
    for entry in stats.decode('utf-8').rstrip('\0').split('\0'):
        path = Path(entry.split('\t', 2)[-1])
        if (not path.is_relative_to(PACKAGE) or '..' in path.parts or path.suffix != '.kt'
                or not (project / path).is_file()):
            raise ValueError(f'Expected a patch to existing Seedvault Kotlin sources: {path}')
    subprocess.run(args + ['--whitespace=error-all'], input=patch, cwd=project, env=env, check=True)


def prepare(source, output):
    source = source.resolve(strict=True)
    if output.is_symlink() or output.exists():
        raise FileExistsError(f'Choose a new output directory: {output}')
    output = output.resolve()
    for root in (source, HERE, DESIGN, SKY.parent):
        if output.is_relative_to(root):
            raise ValueError(f'Output cannot be inside an input tree: {root}')
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix='.seedvault-', dir=output.parent) as temp:
        project = Path(temp) / 'project'
        project.mkdir(mode=0o700)
        if copy_tree(source, project) != SOURCE_DIGEST:
            raise ValueError(f'Expected a clean Seedvault source tree at {REVISION}')
        apply_patch(project)
        for folder in ('android/src', 'android/glass', 'generated/android/src'):
            copy_tree(DESIGN / folder, project / JAVA)
        for folder in ('res', 'generated/android/res'):
            copy_tree(DESIGN / folder, project / RES)
        copy_tree(HERE / 'src', project / PACKAGE)
        copy_tree(HERE / 'res', project / RES)
        sky = project / RES / 'drawable-nodpi/taku_setup_sky.png'
        sky.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy(SKY, sky)
        gradle = project / 'app/build.gradle.kts'
        text = gradle.read_text(encoding='utf-8')
        suffix = 'versionNameSuffix = "-$gitDescribe"'
        if text.count(suffix) != 1:
            raise ValueError('Unexpected Seedvault version declaration')
        gradle.write_text(text.replace(suffix, f'versionNameSuffix = "-{REVISION[:7]}-taku"'),
                          encoding='utf-8')
        # Reserve the destination exclusively, including when another build raced us.
        output.mkdir(mode=0o700)
        project.replace(output)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('source', type=Path, help='Unmodified upstream archive or checkout')
    parser.add_argument('output', type=Path, help='New project directory outside the source')
    args = parser.parse_args()
    try:
        prepare(args.source, args.output)
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        raise SystemExit(str(error)) from error
    print(f'Standalone project ready: {args.output.resolve()}')
