#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Manifest/source boundary regression, not an Android permission/runtime acceptance test."""
from pathlib import Path
import xml.etree.ElementTree as ET
root=Path(__file__).resolve().parents[1]
manifest=ET.parse(root/'app/AndroidManifest.xml').getroot()
ns='{http://schemas.android.com/apk/res/android}'
app=manifest.find('application')
components={node.get(ns+'name'):node for node in app}
assert components['.realtime.TryOnRetryActivity'].get(ns+'exported')=='false'
assert components['.realtime.CallTryOnService'].get(ns+'exported')=='false'
assert components['.realtime.TryOnActionReceiver'].get(ns+'exported')=='false'
assert components['.realtime.TryOnResultContentService'].get(ns+'exported')=='true'
assert components['.realtime.TryOnResultContentService'].get(ns+'permission')=='org.agentos.permission.BIND_ISLAND_CONTENT'
live=components['.realtime.DirectLiveTryOnActivity']
assert live.get(ns+'exported')=='true'
assert live.get(ns+'theme')=='@android:style/Theme.Translucent.NoTitleBar'
assert live.get(ns+'excludeFromRecents')=='true'
assert components['.realtime.DirectCosplayActivity'].get(ns+'theme')=='@android:style/Theme.Translucent.NoTitleBar'
assert components['.realtime.DirectCosplayActivity'].get(ns+'excludeFromRecents')=='true'
assert components['.realtime.DirectCosplayActivity'].get(ns+'taskAffinity')=='org.taku.tryon.character'
setup_affinity=components['.realtime.TryOnActivity'].get(ns+'taskAffinity',app.get(ns+'taskAffinity',manifest.get('package')))
assert components['.realtime.DirectCosplayActivity'].get(ns+'taskAffinity')!=setup_affinity
screen=components['.realtime.DirectOutfitTryOnActivity']
assert screen.get(ns+'exported')=='true' and screen.find('intent-filter') is None
assert screen.get(ns+'theme')=='@android:style/Theme.Translucent.NoTitleBar'
assert screen.get(ns+'excludeFromRecents')=='true'
assert screen.get(ns+'taskAffinity')=='org.taku.tryon.outfit'
assert screen.get(ns+'taskAffinity')!=setup_affinity
review=components['.realtime.ScreenOutfitReviewActivity']
assert review.get(ns+'exported')=='false' and review.find('intent-filter') is None
assert review.get(ns+'excludeFromRecents')=='true'
assert review.get(ns+'taskAffinity')==screen.get(ns+'taskAffinity')
assert manifest.get(ns+'sharedUserId') is None
assert any(p.get(ns+'name')=='org.agentos.permission.POST_ISLAND' for p in manifest.findall('uses-permission'))
for source in (root/'app/src').rglob('*.java'):
    text=source.read_text()
    if 'content://org.agentos.assistant.camera-tryon' in text:
        assert source.name == 'CallTryOnBridge.java', source
    assert 'org.agentos.proactivity.api' not in text,source
    if 'LiveTryOnContract' in text:
        assert source.name in {'DirectLiveTryOnActivity.java','TryOnController.java'},source
    if 'content://org.agentos.shopping' in text:
        assert source.name=='DirectLiveTryOnActivity.java',source
    assert 'SystemIslandHost' not in text,source
activity=(root/'app/src/org/taku/tryon/realtime/TryOnActivity.java').read_text()
assert 'this instanceof TryOnRetryActivity && "retry".equals' in activity
assert 'DictationSettingsActivity' not in activity or 'SPEECH_SETTINGS_ACTIVITY' in activity
assert 'saveVoiceSetting(' not in activity and 'TikTok character requests' not in activity
home=root.parent/'agent-app/modules/taku-home'
assistant=home/'android/src/main/java/org/agentos/agent/home/assistant'
assert not (home/'scripts/register-outfit-tool.py').exists()
for name in ('AssistantSession','CharacterTryOnPolicy','SystemAssistantSession','ThreadProjection'):
    source=(assistant/(name+'.kt')).read_text()
    for legacy in ('openCharacterConfirmation','isPointingCommand','matchesCommand','isTikTokSource','MEETING_LOOK_UNAVAILABLE'):
        assert legacy not in source, (name, legacy)
broker=(root.parent/'assistant/broker/org/agentos/lab/PhoneNativeTools.java').read_text()
assert broker.count('tool("try_on",')==1 and 'assistant/try-on' in broker

gateway=(root/'app/src/org/taku/tryon/realtime/LegacyCosplayGateway.java').read_text()
assert 'putString("speechLanguage"' not in gateway
assert any(q.get(ns+'name')=='org.agentos.shopping' for q in manifest.findall('./queries/package'))
permission="org.agentos.assistant.permission.CALL_TRY_ON"
assert any(p.get(ns+"name")==permission for p in manifest.findall("uses-permission"))
assistant_root=root.parent/"assistant"
bridge_manifest=ET.parse(assistant_root/"AndroidManifest.xml").getroot()
assert any(p.get(ns+"name")==permission and p.get(ns+"protectionLevel")=="signature|knownSigner"
           for p in bridge_manifest.findall("permission"))
assert any(p.get(ns+"name")==".TryOnGatewayProvider" and p.get(ns+"permission")==permission
           for p in bridge_manifest.findall("application/provider"))
signer=ET.parse(assistant_root/"res/values/tryon.xml").getroot().findtext("string-array/item")
assert f'TRYON_CERT_SHA256 = "{signer}"' in (root/"contract/org/taku/cosplay/api/CosplayContract.java").read_text()
connection=(assistant_root/"broker/org/agentos/lab/NativeBridge.java").read_text().split('case "cameraTryOn":',1)[1].split("break;",1)[0]
assert connection.index("assistantPeer(uid,peerDomain(s))") < connection.index("CameraTryOnRelay.control(input)")
print('Try-on manifest boundaries: passed (static only; no Android/runtime/model)')
