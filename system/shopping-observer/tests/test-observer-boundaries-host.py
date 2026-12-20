#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Check both Observer variants and exercise their shared control and redemption boundaries offline."""
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET

MODULE = Path(__file__).resolve().parents[1]
ROOT = MODULE.parents[1]
SRC = MODULE / 'src/org/agentos/shopping'
ANDROID = '{http://schemas.android.com/apk/res/android}'


def check_variants(root):
    # Generate the actual Pixel overlay in a private tree, without an SDK, signer or APK build.
    generator = MODULE / 'pixel-compat/generate.py'
    for file in (generator, MODULE / 'AndroidManifest.xml', SRC / 'ReminderConnection.java',
                 ROOT / 'system/proactivity/client/org/agentos/proactivity/api/ProactivityClient.java'):
        dest = root / file.relative_to(ROOT)
        dest.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(file, dest)
    subprocess.run([sys.executable, root / generator.relative_to(ROOT)], check=True,
                   env={k: v for k, v in os.environ.items() if k != 'TAKU_OBSERVER_VERSION_CODE'})
    pixel = root / 'out/shopping-observer-pixel-compat'
    for folder, name in [(MODULE, '0.13.10-live-layout4824'), (pixel, '0.13.10-pixel-live-layout4824')]:
        manifest = ET.parse(folder / 'AndroidManifest.xml').getroot()
        assert manifest.get(ANDROID + 'versionCode') == '41'
        assert manifest.get(ANDROID + 'versionName') == name
        providers = {p.get(ANDROID + 'authorities'): p for p in manifest.findall('application/provider')}
        api = providers['org.agentos.shopping.api']
        assert api.get(ANDROID + 'name') == '.ObserverProvider' and api.get(ANDROID + 'exported') == 'true'
        ref = providers['org.agentos.shopping.reference']
        assert ref.get(ANDROID + 'name') == '.ReferenceProvider' and ref.get(ANDROID + 'exported') == 'false'
        assert ref.get(ANDROID + 'grantUriPermissions') == 'true'

    # Neither the static Pixel adapter nor generated overlays may replace a security boundary.
    shared = {'ObserverProvider', 'ShoppingObserverService', 'WindowSnapshot', 'LiveTryOnHandoff',
              'AdmissionPolicy', 'LiveAdmissionStore', 'ReferenceStore', 'ReferenceProvider'}
    for overlay in (MODULE / 'pixel-compat/src', pixel / 'src'):
        assert shared.isdisjoint(f.stem for f in overlay.rglob('*.java'))
    for folder in (MODULE, MODULE / 'pixel-compat'):
        build = (folder / 'build.sh').read_text()
        assert ('find core src ' if folder == MODULE else 'find "$APP/core" "$APP/src" ') in build
        exclusions = [line for line in build.splitlines() if '! -path' in line]
        assert not any(name + '.java' in line for name in shared for line in exclusions), 'Excluded shared source'


def method(file, signature):
    source = (SRC / (file + '.java')).read_text()
    start = source.index(signature)
    end = source.index('{', start) + 1
    depth = 1
    while depth:
        depth += (source[end] == '{') - (source[end] == '}')
        end += 1
    return source[start:end]


# Launch carries a ticket, never an Android read grant. ReferenceProvider requires both
# the Android grant and the exact redeemed UID even if the URI is otherwise known.
handoff = (SRC / 'LiveTryOnHandoff.java').read_text()
assert 'FLAG_GRANT_' not in handoff and 'grantUriPermission(' not in handoff and 'ReferenceStore.grant(' not in handoff
grant = method('ReferenceStore', 'static synchronized Entry grant(')
assert 'grantUriPermission(' not in (SRC / 'ReferenceStore.java').read_text().replace(grant, '')
assert 'ReferenceStore.grant(' not in method('LiveAdmissionStore', 'static AdmissionPolicy.Entry issue(')
reference = method('ReferenceProvider', 'private File referenceFile(')
assert 'checkUriPermission(' in reference and 'entry.readerUid() != caller' in reference

# Use the actual public dispatch, strong-read service method, admission policy and grant
# implementation. Substitute the OS, target identity lookup and the private image cache.
fixture = r'''package org.agentos.shopping;
import java.util.*;
import java.util.concurrent.*;
import org.taku.tryon.contract.LiveTryOnContract;
import static org.taku.tryon.contract.LiveTryOnContract.*;

class Bundle extends HashMap<String,Object> {
    static final Bundle EMPTY = new Bundle();
    void putString(String k,String v){put(k,v);}
    void putBoolean(String k,boolean v){put(k,v);}
    void putLong(String k,long v){put(k,v);}
    void putStringArray(String k,String[] v){put(k,v);}
    String getString(String k){return (String)get(k);}
}
class Binder {
    static int uid;
    static int getCallingUid(){return uid;}
    static long clearCallingIdentity(){int old=uid;uid=10000;return old;}
    static void restoreCallingIdentity(long id){uid=(int)id;}
}
class PackageManager {
    static final int SIGNATURE_MATCH=0, GET_SIGNING_CERTIFICATES=1;
    int checkSignatures(int system,int caller){
        if(caller==10003)throw new IllegalStateException();
        return system==1000 && caller==10001 ? SIGNATURE_MATCH : -1;
    }
    PackageInfo getPackageInfo(String target,int flags){return new PackageInfo();}
}
class PackageInfo {
    Context applicationInfo=new Context();
    PackageInfo(){applicationInfo.uid=10100;}
}
class Intent {static final int FLAG_GRANT_READ_URI_PERMISSION=1;}
class Context {
    int uid=10000, grants;
    Context getApplicationInfo(){return this;}
    PackageManager getPackageManager(){return new PackageManager();}
    void grantUriPermission(String pkg,String uri,int flags){
        if(!TARGET_PACKAGE.equals(pkg)||!"image".equals(uri)||flags!=1)throw new AssertionError("wrong grant");
        grants++;
    }
}
class Preferences {
    static boolean enabled=true;
    static boolean enabled(Context c){return enabled;}
    static Bundle read(Context c){return new Bundle();}
    static boolean configure(Context c,Bundle args){return true;}
}
class WindowSnapshot {
    record Read(LivePage page){}
    static LivePage current;
    static Read readForAdmission(ShoppingObserverService service,String activity){
        if(!service.cleared)throw new AssertionError("stale accessibility cache");
        service.cleared=false;
        return new Read(current);
    }
}
class SystemClock {static long elapsedRealtime(){return 1000;}}
class ShoppingObserverService extends Context {
    static final ShoppingObserverService instance=new ShoppingObserverService();
    boolean destroyed, cleared;
    String activityName="LIVE";
    void clearCache(){cleared=true;}
    static boolean connected(){return true;}
    static Bundle command(String method,Bundle args){return reply(true,method);}
    static Bundle reply(boolean ok,String code){Bundle b=new Bundle();b.putBoolean("ok",ok);b.putString("code",code);return b;}
    Bundle runOnMain(Callable<Bundle> action)throws TimeoutException,ExecutionException{
        try{return action.call();}catch(Exception e){throw new ExecutionException(e);}
    }
''' + method('ShoppingObserverService', 'static Bundle redeem(') + r'''
}
class ReferenceStore {
    record Entry(String file,String portraitFile,long expiresAt,int readerUid){}
    static final Map<String,Entry> entries=new HashMap<>();
    static Entry get(Context c,String key){return entries.get(key);}
    static String uri(String key){return key;}
    static String portraitUri(String key){return key+"/portrait";}
    static void discard(Context c,String key){entries.remove(key);}
''' + grant + r'''
}
class LiveAdmissionStore {
    static final AdmissionPolicy POLICY=new AdmissionPolicy();
    static String signer(PackageInfo app){return "target";}
''' + '\n'.join(method('LiveAdmissionStore', sig) for sig in (
    'static Bundle redeem(', 'static Bundle redeemVerified(', 'private static Bundle denied(')) + r'''
}
public class Boundaries {
    Context getContext(){return ShoppingObserverService.instance;}
''' + method('ObserverProvider', 'public Bundle call(') + method('ObserverProvider', 'private void enforceTrusted(') + r'''
    static int checks;
    static void check(boolean ok,String label){checks++;if(!ok)throw new AssertionError(label);}
    public static void main(String[] args){
        var api=new Boundaries();
        for(int uid:new int[]{0,1000,2000,10000,10001,10002,10003,10100}){
            Binder.uid=uid;
            for(String cmd:List.of("status","configure","tryOn","cancel","retry","select")){
                boolean allowed;
                try{api.call(cmd,null,null);allowed=true;}
                catch(SecurityException e){allowed=false;}
                check(allowed==(uid<=10001) && Binder.uid==uid,"global control "+cmd+" uid "+uid);
            }
        }
        var room=LivePage.of("com.zhiliaoapp.musically",7,"A","");
        String token="a".repeat(43),id=UUID.randomUUID().toString();
        var request=new Bundle();request.putString(ADMISSION_TOKEN,token);request.putString(REQUEST_ID,id);
        var ticket=new AdmissionPolicy.Entry(token,id,"image",room.packageName(),7,room.hostKey(),
            10100,"target","upper_body","top",1000,1000+ADMISSION_TTL_MS);
        ReferenceStore.entries.put("image",new ReferenceStore.Entry("image",null,2000,-1));
        LiveAdmissionStore.POLICY.issue(ticket,1000);
        WindowSnapshot.current=room;
        Binder.uid=2000;api.denied(request);
        Binder.uid=10100;Preferences.enabled=false;api.denied(request);
        Preferences.enabled=true;WindowSnapshot.current=LivePage.of(room.packageName(),7,"B","");
        api.denied(request);
        WindowSnapshot.current=room;api.denied(request); // Returning cannot revive a stale admission.
        LiveAdmissionStore.POLICY.issue(ticket,1000);
        Bundle result=api.call(REDEEM,null,request);
        check("redeemed".equals(result.get("code")) && "image".equals(result.get(REFERENCE_URI)),"receipt");
        check(api.getContext().grants==1 && ReferenceStore.entries.get("image").readerUid()==10100,"bound reader");
        check("invalid_admission".equals(api.call(REDEEM,null,request).get("code")) && api.getContext().grants==1,"replay");
        System.out.println("Observer and Pixel shared boundary checks: "+checks);
    }
    void denied(Bundle request){
        Bundle result=call(REDEEM,null,request);
        check("invalid_admission".equals(result.get("code")) && result.size()==2,"opaque denial");
        check(getContext().grants==0 && ReferenceStore.entries.get("image").readerUid()==-1,"premature grant");
    }
}
'''

with tempfile.TemporaryDirectory(prefix='observer-boundaries-') as tmp:
    root = Path(tmp)
    check_variants(root)
    source = root / 'Boundaries.java'
    source.write_text(fixture)
    core = MODULE / 'core/org/agentos/shopping'
    contract = ROOT / 'system/tryon/contract/org/taku/tryon/contract/LiveTryOnContract.java'
    jdk = Path(os.environ['JAVA_HOME']) / 'bin' if os.getenv('JAVA_HOME') else Path()
    subprocess.run([jdk / 'javac', '--release', '17', '-d', root, source, contract,
                    core / 'AdmissionPolicy.java', core / 'LivePage.java'], check=True)
    subprocess.run([jdk / 'java', '-cp', root, 'org.agentos.shopping.Boundaries'], check=True, timeout=15)
