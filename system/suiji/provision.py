"""Load the local OpenRouter credential into a verified Suiji release over adb stdin."""
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys

if len(sys.argv) != 2:
    raise SystemExit("Usage: python3 system/suiji/provision.py SERIAL")
adb = [os.getenv("ADB", str(Path.home()/"Library/Android/sdk/platform-tools/adb")), "-s", sys.argv[1]]
uri = "content://org.agentos.suiji"
apk = Path(__file__).parent/"out/Suiji.apk"
installed = subprocess.check_output(adb+["shell","pm","path","org.agentos.suiji"]).decode().strip()
if not re.fullmatch(r"package:/data/app/[A-Za-z0-9_~=/+.-]+/base\.apk", installed):
    raise SystemExit("Expected a single installed APK.")
digest = subprocess.check_output(adb+["shell","sha256sum",installed[8:]]).decode().split()[0]
if digest != hashlib.sha256(apk.read_bytes()).hexdigest():
    raise SystemExit("Installed APK does not match the local release.")
matches = re.findall(r"sk-or-[A-Za-z0-9_-]+",(Path.home()/".config/taku/openrouter-key").read_text())
if len(matches) != 1:
    raise SystemExit("Expected one OpenRouter credential.")
subprocess.run(adb+["shell","-T","content","write","--uri",uri+"/key/save"],
               input=matches[0].encode(),stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL,check=True)
reply = subprocess.check_output(adb+["shell","content","call","--uri",uri,"--method","key/status"]).decode()
result = json.loads(reply.split("result=",1)[1].rsplit("}]",1)[0])
if not result.get("result",{}).get("configured"):
    raise SystemExit("Not configured. Check device unlock and caller trust.")
print("Configured. Cloud generation setting unchanged.")
