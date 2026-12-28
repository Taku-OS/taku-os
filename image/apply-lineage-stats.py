#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Turn off Lineage reporting at provisioning and migrate existing LineageParts users."""
import hashlib
from pathlib import Path
import re
import runpy

PACKAGE = 'src/org/lineageos/lineageparts/lineagestats/'
SOURCE = PACKAGE + 'TakuStats.java'
adapter = runpy.run_path(str(Path(__file__).with_name('settings-layer.py')), init_globals={
    'PROFILE': {
        'layer': 'lineage-stats',
        'module': 'lineageparts',
        'repository': 'packages/apps/LineageParts',
        'revision': '08f8cc8ed8794463f63ea4afa34ea6791c08e644',
        'hook': re.compile(r'AndroidManifest\.xml|res/xml/anonymous_stats\.xml|' + PACKAGE
                           + r'(?:ReportingService(?:Manager)?|StatsUploadJobService|Utilities)\.java'),
        'addition': re.compile(re.escape(SOURCE)),
        'required': {SOURCE},
        'assets': {},
    },
})
load_contract = adapter['load_contract']

# The SDK already defaults to false. The common phone overlay overrides it for
# every product, including the GSI. Change that exact input before RRO generation.
OVERLAY = 'vendor/lineage/overlay/common/lineage-sdk/packages/LineageSettingsProvider/res/values/defaults.xml'
ORIGINAL = '7b8158f28cf4a27a475647838e853c52946971e35b54b527f3d267ccea573eae'
ON = b'<bool name="def_stats_collection">true</bool>'
OFF = b'<bool name="def_stats_collection">false</bool>'


def apply(source_root, results_dir, verify_only=False):
    path = adapter['safe_path'](Path(source_root).resolve(), OVERLAY)
    data = path.read_bytes()
    original = data.replace(OFF, ON, 1)
    if hashlib.sha256(original).hexdigest() != ORIGINAL or original.count(ON) != 1:
        raise ValueError('Unexpected LineageSettingsProvider overlay')
    patched = original.replace(ON, OFF)
    if verify_only and data != patched:
        raise ValueError('Lineage statistics overlay still enabled')
    report = adapter['apply'](source_root, results_dir, verify_only=verify_only)
    if data != patched:
        path.write_bytes(patched)
    return report
