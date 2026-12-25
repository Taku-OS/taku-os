#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Apply the setup-only presentation to the original TeleService dialer."""
from pathlib import Path
import re
import runpy

SOURCE = 'src/com/android/phone/TakuEmergencyStyle.java'
COLORS = 'src/com/android/phone/TakuLayerColors.java'
DELETE_ICON = 'res/drawable/taku_emergency_delete.xml'
adapter = runpy.run_path(str(Path(__file__).with_name('settings-layer.py')), init_globals={
    'PROFILE': {
        'layer': 'emergency-dialer',
        'module': 'telephony',
        'repository': 'packages/services/Telephony',
        'revision': 'ba9e999ccc7b9d710ec8e887d201688e99521684',
        'hook': re.compile(r'src/com/android/phone/EmergencyDialer\.java'),
        'addition': re.compile('|'.join(map(re.escape, (SOURCE, COLORS, DELETE_ICON)))),
        'required': {SOURCE, COLORS, DELETE_ICON},
        'assets': {
            'res/drawable-nodpi/taku_emergency_sky.png': 'system/setup-wizard/res/drawable-nodpi/setup_sky.png',
            'res/drawable/taku_emergency_back.xml': 'system/design-system/generated/android/res/drawable/taku_ic_chevron_left.xml',
            'res/font/taku_emergency_space.ttf': 'system/design-system/res/font/space_grotesk_regular.ttf',
            'res/font/taku_emergency_regular.ttf': 'system/design-system/res/font/hanken_grotesk_regular.ttf',
            'res/font/taku_emergency_medium.ttf': 'system/design-system/res/font/hanken_grotesk_medium.ttf',
        },
    },
}, run_name=__name__)
apply = adapter['apply']
load_contract = adapter['load_contract']
