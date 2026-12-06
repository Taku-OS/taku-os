#!/usr/bin/env python3
# SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
"""Reproduce original film assets and embedded trusted catalog; no APK input or network."""
import argparse
import base64
import hashlib
import json
import math
import re
from pathlib import Path
import zlib

HERE = Path(__file__).resolve().parent
JAVA = HERE.parent / 'java/org/taku/camera/lut'
SIZE = 128
VERSION = 1


def digest(data):
    return hashlib.sha256(data).hexdigest()


def noise(x, y, seed=0):
    n = (x * 374761393 + y * 668265263 + seed * 1274126177) & 0xffffffff
    n = ((n ^ (n >> 13)) * 1274126177) & 0xffffffff
    return (n ^ (n >> 16)) / 4294967295


def pixels(kind):
    result = bytearray()
    for y in range(SIZE):
        for x in range(SIZE):
            u, v = x / (SIZE-1), y / (SIZE-1)
            if kind == 'dust':
                a = noise(x, y, 11)
                c = int(160 + 95*noise(x,y,14)) if a > .992 else 0
                rgb = (c,c,c)
            elif kind == 'scratch':
                c = 0
                for start, drift, top, end in [(18,.045,.12,.82),(81,-.025,.3,.96),(111,.02,.02,.42)]:
                    if top < v < end and abs(x-start-drift*y) < .65 and noise(x,y,7) > .16:
                        c = int(100 + 110*noise(x,y,9))
                rgb = (c,c,c)
            elif kind == 'leak':
                a = max(0,1-math.sqrt(((u+.08)/.72)**2+((v-.42)/.85)**2))**1.5
                b = max(0,1-math.sqrt(((u-.98)/.32)**2+((v-.94)/.7)**2))**2
                rgb = (int(255*min(1,a+b)),int(108*a+40*b),int(23*a+70*b))
            elif kind == 'bokeh':
                a = 0
                for cx,cy,r in [(0.12,.18,.14),(.74,.12,.10),(.91,.67,.18),(.27,.86,.1),(.65,.91,.08)]:
                    d=math.hypot(u-cx,v-cy)/r
                    if d < 1: a += .23*(1-d*d)+.35*math.exp(-((d-.85)/.11)**2)
                a=min(1,a)
                rgb=(int(255*a),int(198*a),int(116*a))
            elif kind == 'paper':
                c=round(231+24*noise(x,y,25))
                rgb=(c,min(255,c+1),min(255,c+3))
            else:
                raise ValueError(kind)
            result.extend((255,*rgb))  # big-endian ARGB words; opaque straight alpha
    return bytes(result)


def recipe(filt, intensity, exposure, saturation, curve, shadow, highlight):
    return dict(recipeVersion=1,inputColorSpace='srgb',
                basic=dict(filter=filt,intensity=intensity,exposure=exposure,saturation=saturation),
                toneCurve=dict(points=curve),
                splitToning=dict(shadows=dict(hueDegrees=shadow[0],amount=shadow[1]),
                                 highlights=dict(hueDegrees=highlight[0],amount=highlight[1])))


def records(hashes):
    specs=[
      ('warm-film','暖调胶片','film','warm',.95,-.08,.88,[[0,0],[.18,.12],[.45,.43],[.75,.81],[1,1]],(212,.035),(38,.06),.055,.44,'dust',.45,'screen','none',False,.0015,.08),
      ('cool-film','冷影胶片','film','cool',1,0,.78,[[0,0],[.2,.16],[.5,.52],[.8,.84],[1,1]],(215,.065),(42,.03),.045,.38,'scratch',.5,'screen','none',False,.002,0),
      ('faded-vintage','褪色旧片','vintage','warm',.5,-.02,.5,[[0,0],[.12,.19],[.4,.44],[.75,.72],[1,1]],(170,.035),(48,.055),.06,.28,'paper',.7,'multiply','none',False,0,.2),
      ('mono-grain','银盐黑白','mono','mono',1,-.05,0,[[0,0],[.2,.11],[.5,.51],[.8,.9],[1,1]],(0,0),(0,0),.085,.5,'dust',.55,'screen','film',False,0,0),
      ('lomo-contrast','浓郁 Lomo','lomo','cool',.55,-.1,1.35,[[0,0],[.2,.09],[.5,.46],[.8,.9],[1,1]],(245,.05),(28,.04),.045,.7,'leak',.65,'screen','none',False,.005,.05),
      ('disposable','一次性相机','film','warm',.85,.1,.85,[[0,0],[.2,.16],[.5,.54],[.8,.86],[1,1]],(195,.04),(35,.055),.075,.5,'leak',.5,'screen','none',True,.004,.15),
      ('instant-color','即时彩色','instant','warm',.65,.04,.75,[[0,0],[.18,.23],[.5,.53],[.8,.8],[1,1]],(185,.04),(40,.045),.045,.2,'paper',.4,'multiply','polaroid',False,0,.2),
      ('night-flash','夜闪光斑','night','cool',.7,.1,1.08,[[0,0],[.18,.12],[.5,.49],[.8,.9],[1,1]],(225,.045),(30,.05),.065,.6,'bokeh',.65,'screen','none',True,.003,.1),
      ('dusty-film','尘封胶卷','vintage','warm',.6,-.12,.62,[[0,0],[.18,.14],[.5,.49],[.8,.83],[1,1]],(195,.03),(45,.06),.08,.52,'scratch',.75,'screen','ripped',False,.001,.05),
      ('date-film','日付胶片','film','warm',.8,.02,.95,[[0,0],[.18,.14],[.5,.5],[.8,.87],[1,1]],(210,.04),(35,.05),.055,.38,'dust',.5,'screen','white',True,.002,.04)
    ]
    result=[]
    for ident,title,cat,filt,intensity,exp,sat,curve,shadow,highlight,grain,vignette,texture,opacity,blend,frame,date,chrom,soft in specs:
        layers=[dict(assetId='builtin.'+texture+'.01',sha256=hashes[texture],opacity=opacity,blend=blend,seedPolicy='fixed')]
        if ident in ('disposable','dusty-film'):
            layers.append(dict(assetId='builtin.dust.01',sha256=hashes['dust'],opacity=.4,blend='screen',seedPolicy='fixed'))
        result.append(dict(presetVersion=1,id=ident,title=title,category=cat,
            recipe=recipe(filt,intensity,exp,sat,curve,shadow,highlight),
            spatial=dict(grainAmount=grain,grainSize=2,vignette=vignette,chromaticAberration=chrom,softFocus=soft,sharpen=0),
            layers=layers,frame=dict(style=frame),
            dateStamp=dict(enabled=date,format='yy.mm.dd',utcOffsetMinutes=480)))
    return result


def java_string(value):
    return json.dumps(value,ensure_ascii=True)


def outputs():
    assets=[]; files={}; hashes={}
    for kind in ('dust','scratch','leak','bokeh','paper'):
        raw=pixels(kind); hashes[kind]=digest(raw)
        rel='assets/'+kind+'-01.argb'
        files[HERE/rel]=raw
        assets.append(dict(assetId='builtin.'+kind+'.01',kind=kind,file=rel,format='argb32-be',width=SIZE,height=SIZE,
            bytes=len(raw),maxBytes=262144,maxWidth=256,maxHeight=256,colorSpace='encoded-srgb',
            alpha='straight-opaque',sha256=digest(raw),source='Taku original procedural generator v1',
            license='LicenseRef-Taku-OS-Internal',generator='generate.py',generatorVersion=VERSION))
    manifest=dict(assetVersion=1,generatorVersion=VERSION,assets=assets)
    files[HERE/'assets/manifest.json']=(json.dumps(manifest,ensure_ascii=False,indent=2)+'\n').encode()
    header='// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal\n// Generated by lut/presets/generate.py; edit generator, then regenerate.\npackage org.taku.camera.lut;\n'
    source=header+'''import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Base64;
import java.util.zip.InflaterInputStream;

/** Trusted, hash-checked original assets. Runtime never accepts or resolves a file path. */
public final class FilmAssets {
    private FilmAssets() { }
    public static final class Asset {
        public final String id, kind, sha256;
        public final int width, height;
        final int[] pixels;
        private Asset(String id, String kind, String hash, String encoded) {
            this.id=id; this.kind=kind; sha256=hash; width=128; height=128;
            byte[] bytes;
            try (InflaterInputStream input = new InflaterInputStream(new ByteArrayInputStream(Base64.getDecoder().decode(encoded)))) {
                bytes=input.readNBytes(65537);
            } catch (IOException error) { throw new IllegalArgumentException("invalid builtin texture",error); }
            if(bytes.length!=65536 || !RecipeLut.sha256(bytes).equals(hash))
                throw new IllegalArgumentException("builtin texture integrity failure");
            pixels=new int[width*height];
            for(int i=0;i<pixels.length;i++) {
                int at=i*4;
                if((bytes[at]&255)!=255) throw new IllegalArgumentException("builtin alpha must be opaque");
                pixels[i]=0xff000000 | (bytes[at+1]&255)<<16 | (bytes[at+2]&255)<<8 | bytes[at+3]&255;
            }
        }
        public int[] pixels() { return pixels.clone(); }
    }
    public static Asset get(String id) {
        if(id==null) throw new IllegalArgumentException("assetId required");
        switch(id) {
'''
    for kind in hashes:
        source+='            case "builtin.'+kind+'.01": return Builtins.'+kind.upper()+';\n'
    source+='            default: throw new IllegalArgumentException("unknown builtin assetId");\n        }\n    }\n    private static final class Builtins {\n'
    for kind,hash_value in hashes.items():
        encoded=base64.b64encode(zlib.compress(pixels(kind),9)).decode()
        source+='        static final Asset '+kind.upper()+' = new Asset("builtin.'+kind+'.01", "'+kind+'", "'+hash_value+'",\n'
        source+='            '+(' +\n            '.join(java_string(encoded[i:i+8000]) for i in range(0,len(encoded),8000)))+');\n'
    source+='    }\n}\n'
    files[JAVA/'FilmAssets.java']=source.encode()
    presets=records(hashes)
    # The runtime embeds metadata only. Keep the checked-in catalogue reproducible
    # without importing research portrait thumbnails into the system source bundle.
    pins_path=HERE/'thumbnail-pins.json'
    pins=json.loads(pins_path.read_text())
    if pins.get('schema')!='taku.film-catalog-thumbnail-pins.v1' or set(pins.get('thumbnails',{}))!={p['id'] for p in presets}:
        raise ValueError('invalid thumbnail metadata pin inventory')
    pins=pins['thumbnails']
    for ident,pin in pins.items():
        if set(pin)!={'file','sha256'} or pin['file']!='thumbnails/'+ident+'.png' or not re.fullmatch('[a-f0-9]{64}',str(pin['sha256'])):
            raise ValueError('invalid thumbnail metadata pin')
    catalog=dict(catalogVersion=1,generatorVersion=VERSION,presets=[])
    cat_source=header+'/** Versioned builtin catalog; unknown IDs fail closed. */\npublic final class FilmCatalog {\n    private FilmCatalog() { }\n    public static String json(String id) {\n        if(id==null) throw new IllegalArgumentException("presetId required");\n        switch(id) {\n'
    for p in presets:
        data=(json.dumps(p,ensure_ascii=False,indent=2)+'\n').encode()
        files[HERE/(p['id']+'.json')]=data
        item=dict(id=p['id'],title=p['title'],category=p['category'],file=p['id']+'.json',sourceSha256=digest(data))
        thumb=HERE/'thumbnails'/(p['id']+'.png')
        pin=pins[p['id']]
        if thumb.is_file() and digest(thumb.read_bytes())!=pin['sha256']:
            raise ValueError('thumbnail differs from pinned metadata: '+p['id'])
        item['thumbnail']=pin
        catalog['presets'].append(item)
        cat_source+='            case '+java_string(p['id'])+': return '+java_string(json.dumps(p,ensure_ascii=False,separators=(',',':')))+';\n'
    cat_source+='            default: throw new IllegalArgumentException("unknown presetId");\n        }\n    }\n    public static String catalogJson() { return '+java_string(json.dumps(catalog,ensure_ascii=False,separators=(',',':')))+'; }\n}\n'
    files[JAVA/'FilmCatalog.java']=cat_source.encode()
    files[HERE/'catalog.json']=(json.dumps(catalog,ensure_ascii=False,indent=2)+'\n').encode()
    return files


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--check',action='store_true')
    args=parser.parse_args()
    files=outputs()
    for path,data in files.items():
        # No generated output may redirect writes/validation through a symlink.
        if any(p.is_symlink() for p in (path,*path.parents)):
            raise SystemExit('symlink rejected: '+str(path))
        if args.check:
            if not path.is_file() or path.read_bytes()!=data:
                raise SystemExit('stale/missing generated film asset: '+str(path))
        else:
            path.parent.mkdir(parents=True,exist_ok=True)
            path.write_bytes(data)
    print(('Verified' if args.check else 'Generated')+f' {len(files)} original film preset/asset files')

if __name__=='__main__': main()
