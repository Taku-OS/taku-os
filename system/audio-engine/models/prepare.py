#!/usr/bin/env python3
"""Prepare pinned SDK and separate model pack, reusing the old development cache when present."""
from pathlib import Path
import argparse
import hashlib,json,os,shutil,tarfile,urllib.request,zipfile
root=Path(__file__).resolve().parents[1]
repo=root.parents[1]
args=argparse.ArgumentParser();args.add_argument('--with-tts',action='store_true');options=args.parse_args()
pinned=json.loads((root/'models/dependencies.lock.json').read_text())
lock={role:entry for role,entry in pinned.items() if options.with_tts or role!='tts'}
cache=root/'out/downloads';cache.mkdir(parents=True,exist_ok=True)
# Extraction cache: keeps every prepared model, including an unrequested TTS pack.
models=root/'out/model-cache';models.mkdir(parents=True,exist_ok=True)
# Install payload: exactly manifest.json and the files it lists, rebuilt on every run.
pack=root/'out/model-pack'
# The Matcha voice goes into the APK's assets, never into the model cache or the payload.
speech={role for role in pinned if role not in ('sdk','recording','speaker','segmentation') and not role.startswith('matcha')}
for role in speech:
    # Older checkouts extracted straight into the payload; keep that work, TTS included, as cache.
    if not (models/role/'tokens.txt').exists() and (pack/role/'tokens.txt').is_file():
        shutil.rmtree(models/role,ignore_errors=True);shutil.move(pack/role,models/role)
for role,entry in lock.items():
    path=cache/entry['file']
    old=repo/'system/call-translation/downloads/local-speech'/entry['file']
    if not path.exists():
        if old.is_file(): shutil.copyfile(old,path)
        else:
            temp=path.with_suffix('.partial')
            with urllib.request.urlopen(entry['url'],timeout=60) as source,temp.open('wb') as output:
                shutil.copyfileobj(source,output)
            temp.replace(path)
    with path.open('rb') as data: actual=hashlib.file_digest(data,'sha256').hexdigest()
    if actual!=entry['sha256']: raise SystemExit('Dependency hash mismatch: '+role)
    if role=='sdk':
        with zipfile.ZipFile(path) as archive:
            sdk=root/'out/sdk';sdk.mkdir(exist_ok=True)
            (sdk/'classes.jar').write_bytes(archive.read('classes.jar'))
            for name in archive.namelist():
                if name.startswith('jni/arm64-v8a/') and name.endswith('.so'):
                    target=sdk/'lib/arm64-v8a'/Path(name).name;target.parent.mkdir(parents=True,exist_ok=True);target.write_bytes(archive.read(name))
    elif role=='segmentation':
        directory=root/'out/assets/speaker'
        directory.mkdir(parents=True,exist_ok=True)
        with tarfile.open(path) as package:
            for name,target in [('model.onnx','seg.onnx'),('LICENSE','CNRS-LICENSE')]:
                member=package.getmember('sherpa-onnx-pyannote-segmentation-3-0/'+name)
                assert member.isfile()
                (directory/target).write_bytes(package.extractfile(member).read())
    elif role=='speaker':
        directory=root/'out/assets/speaker'
        directory.mkdir(parents=True,exist_ok=True)
        shutil.copyfile(path,directory/'cam.onnx')
    elif role=='recording':
        # Ship with the APK so an update also works over a read-only v5 ROM pack.
        directory=root/'out/assets/recording'
        if directory.exists(): shutil.rmtree(directory)
        directory.mkdir()
        names={'encoder-epoch-99-avg-1.int8.onnx':'encoder.onnx',
               'decoder-epoch-99-avg-1.onnx':'decoder.onnx',
               'joiner-epoch-99-avg-1.int8.onnx':'joiner.onnx','tokens.txt':'tokens.txt'}
        with tarfile.open(path,'r:bz2') as archive:
            for member in archive:
                parts=Path(member.name).parts
                if member.isfile() and len(parts)==2 and parts[1] in names:
                    with (directory/names.pop(parts[1])).open('wb') as dest:
                        shutil.copyfileobj(archive.extractfile(member),dest)
        if names: raise SystemExit('Missing X-ASR inputs: '+str(names))
    elif role.startswith('matcha'):
        # The quick bilingual voice ships inside the APK; its espeak-ng-data is identical to Kokoro's.
        voice=root/'out/assets/matcha';voice.mkdir(parents=True,exist_ok=True)
        if role=='matcha-vocoder':shutil.copyfile(path,voice/entry['file'])
        else:
            with tarfile.open(path,'r:bz2') as archive:
                for member in archive:
                    parts=Path(member.name).parts[1:]
                    if member.isfile() and len(parts)==1:(voice/parts[0]).write_bytes(archive.extractfile(member).read())
    elif entry['file'].endswith('.onnx'):
        # A single-file model (Silero VAD) is copied as-is; its hash was verified above.
        directory=models/role;directory.mkdir(exist_ok=True)
        target=directory/entry['file']
        if not target.exists() or target.read_bytes()!=path.read_bytes():shutil.copyfile(path,target)
    else:
        directory=models/role
        if not (directory/'tokens.txt').exists() or role=='kws' and not all((directory/name).is_file() for name in ('encoder.onnx','decoder.onnx','joiner.onnx')):
            directory.mkdir(exist_ok=True)
            with tarfile.open(path,'r:bz2') as archive:
                for member in archive:
                    parts=Path(member.name).parts[1:]
                    if not member.isfile() or not parts or '..' in parts:continue
                    if role=='kws':
                        names={'encoder-epoch-13-avg-2-chunk-16-left-64.int8.onnx':'encoder.onnx','decoder-epoch-13-avg-2-chunk-16-left-64.onnx':'decoder.onnx','joiner-epoch-13-avg-2-chunk-16-left-64.int8.onnx':'joiner.onnx','tokens.txt':'tokens.txt'}
                        if len(parts)!=1 or parts[0] not in names:continue
                        parts=[names[parts[0]]]
                    elif role!='tts' and not (len(parts)==1 and (parts[0].endswith('.int8.onnx') or parts[0] in ('tokens.txt','LICENSE','README.md','bpe.vocab'))):continue
                    target=directory.joinpath(*parts)
                    target.parent.mkdir(parents=True,exist_ok=True)
                    target.write_bytes(archive.extractfile(member).read())
def link(source,target):
    try: os.link(source,target)
    except OSError: shutil.copy2(source,target)
# Retired models and an unrequested TTS pack stay in the cache, never in the payload.
if pack.exists(): shutil.rmtree(pack)
pack.mkdir(parents=True)
for role in sorted(speech&set(lock)):
    shutil.copytree(models/role,pack/role,copy_function=link)
files=[]
for path in sorted(pack.rglob('*')):
    if path.is_file():
        with path.open('rb') as data: digest=hashlib.file_digest(data,'sha256').hexdigest()
        files.append({'path':str(path.relative_to(pack)),'size':path.stat().st_size,'sha256':digest})
(pack/'manifest.json').write_text(json.dumps({'version':1,'files':files},indent=2)+'\n')
print('Verified SDK and separate speech pack:',sum(x['size'] for x in files),'bytes')

notices=root/'out/assets/licenses'
notices.mkdir(parents=True,exist_ok=True)
entries=json.loads((root/'models/notices.lock.json').read_text())
# Only the top-level files are generated here. Kotlin and network own subdirectories.
notice_names={entry['file'] for entry in entries}
# The keyword spotter's licence evidence ships with it (models/KWS-NOTICE.md).
if 'kws' in lock: notice_names.add('KWS-NOTICE.md')
if 'speaker' in lock:
    notice_names.update(['SPEAKER-NOTICE.md','speaker-APACHE-2.0'])
    shutil.copyfile(root/'models/SPEAKER-NOTICE.md',notices/'SPEAKER-NOTICE.md')
for path in notices.iterdir():
    if path.is_file() and path.name not in notice_names:
        path.unlink()
if 'kws' in lock: shutil.copyfile(root/'models/KWS-NOTICE.md',notices/'KWS-NOTICE.md')
for entry in entries:
    path=notices/entry['file']
    old=repo/'system/call-translation/downloads/assets/licenses/local-speech'/entry['file']
    if not path.exists():
        if old.is_file(): shutil.copyfile(old,path)
        else: path.write_bytes(urllib.request.urlopen(entry['url'],timeout=30).read())
    if hashlib.sha256(path.read_bytes()).hexdigest()!=entry['sha256']:raise SystemExit('Notice hash mismatch')
if 'speaker' in lock: shutil.copyfile(notices/'kws-zipformer-APACHE-2.0',notices/'speaker-APACHE-2.0')
