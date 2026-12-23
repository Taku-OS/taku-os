#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
from pathlib import Path
import xml.etree.ElementTree as ET

import os
SOURCE=Path(__file__).resolve().parent
ROOT=SOURCE.parents[2]
HERE=ROOT/"out/shopping-observer-pixel-compat"
HERE.mkdir(parents=True,exist_ok=True)
ns='{http://schemas.android.com/apk/res/android}'
ET.register_namespace('android',ns[1:-1])
tree=ET.parse(ROOT/'system/shopping-observer/AndroidManifest.xml')
tree.getroot().set(ns+'versionCode',os.environ.get('TAKU_OBSERVER_VERSION_CODE',tree.getroot().get(ns+'versionCode')))
tree.getroot().set(ns+'versionName','0.13.10-pixel-live-layout4824')
tree.write(HERE/'AndroidManifest.xml',encoding='utf-8',xml_declaration=True)
