#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Pinned native Settings hooks for the setup-only face screens D.8 to D.11."""
from pathlib import Path
import re
import runpy

PACKAGE = 'src/com/android/settings/biometrics/face/'
HOOK = re.compile(PACKAGE + r'FaceEnroll(?:Introduction|Education|Enrolling|Finish)\.java')
ADDITION = re.compile(
    PACKAGE + r'TakuFace\w*\.java'
    r'|res/values(?:-[a-z]{2}(?:-r[A-Z]{2})?)?/taku_face\.xml')
# Uses the fonts, sky, colors and caller gate of the preceding fingerprint layer.
ASSETS = {}

adapter = runpy.run_path(str(Path(__file__).with_name('settings-layer.py')), init_globals={
    'PROFILE': {
        'layer': 'face-enrollment',
        'hook': HOOK, 'addition': ADDITION, 'assets': ASSETS,
        'required': {'res/values/taku_face.xml'},
    },
}, run_name=__name__)
apply = adapter['apply']
load_contract = adapter['load_contract']
