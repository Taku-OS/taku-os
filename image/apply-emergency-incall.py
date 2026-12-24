#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Apply the setup-only presentation to Dialer's in-call screen for setup emergency calls."""
from pathlib import Path
import re
import runpy

PACKAGE = 'java/com/android/incallui/'
SOURCE = PACKAGE + 'TakuEmergencyInCall.java'
MATCH = PACKAGE + 'TakuSetupCallMatch.java'
RECEIVER = PACKAGE + 'TakuSetupEmergencyReceiver.java'
COLORS = PACKAGE + 'TakuLayerColors.java'
RES = PACKAGE + 'res/'
adapter = runpy.run_path(str(Path(__file__).with_name('settings-layer.py')), init_globals={
    'PROFILE': {
        'layer': 'emergency-incall',
        'module': 'dialer',
        'repository': 'packages/apps/Dialer',
        'revision': '2ef6b575d85f33217522b6eac1c71ce9c6bba126',
        'hook': re.compile(r'AndroidManifest\.xml|java/com/android/incallui/InCallActivity\.java'),
        'addition': re.compile('|'.join(re.escape(name) for name in (SOURCE, MATCH, RECEIVER, COLORS))),
        'required': {SOURCE, MATCH, RECEIVER, COLORS},
        'assets': {
            RES + 'drawable-nodpi/taku_incall_sky.png': 'system/setup-wizard/res/drawable-nodpi/setup_sky.png',
            RES + 'font/taku_incall_space.ttf': 'system/design-system/res/font/space_grotesk_regular.ttf',
            RES + 'font/taku_incall_regular.ttf': 'system/design-system/res/font/hanken_grotesk_regular.ttf',
            RES + 'font/taku_incall_medium.ttf': 'system/design-system/res/font/hanken_grotesk_medium.ttf',
        },
    },
}, run_name=__name__)
apply = adapter['apply']
load_contract = adapter['load_contract']
