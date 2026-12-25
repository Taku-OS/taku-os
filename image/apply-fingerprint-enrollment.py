#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Pinned native Settings hooks for fingerprint-enrollment."""
from pathlib import Path
import re
import runpy

PACKAGE = 'src/com/android/settings/biometrics/'
HOOK = re.compile(PACKAGE + r'(?:Biometric\w+|fingerprint/(?:Setup)?(?:Fingerprint|Udfps)\w+)\.java')
ADDITION = re.compile(
    PACKAGE + r'fingerprint/Taku(?:Fingerprint\w*|LayerColors)\.java'
    r'|res/values(?:-[a-z]{2}(?:-r[A-Z]{2})?)?/taku_fp\w*\.xml'
    r'|res/raw/taku_fp\w*\.json')
ASSETS = {
    'res/drawable-nodpi/taku_fp_sky.png': 'system/setup-wizard/res/drawable-nodpi/setup_sky.png',
    'res/font/taku_fp_space.ttf': 'system/design-system/res/font/space_grotesk_regular.ttf',
    'res/font/taku_fp_regular.ttf': 'system/design-system/res/font/hanken_grotesk_regular.ttf',
    'res/font/taku_fp_medium.ttf': 'system/design-system/res/font/hanken_grotesk_medium.ttf',
}

adapter = runpy.run_path(str(Path(__file__).with_name('settings-layer.py')), init_globals={
    'PROFILE': {
        'layer': 'fingerprint-enrollment',
        'hook': HOOK, 'addition': ADDITION, 'assets': ASSETS,
        'required': {'res/values/taku_fp.xml', 'res/raw/taku_fp_dots.json'},
    },
}, run_name=__name__)
apply = adapter['apply']
load_contract = adapter['load_contract']
