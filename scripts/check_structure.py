#!/usr/bin/env python3
"""Offline repository structure/link/source-only gates; no device or network access."""
import json, pathlib, re, subprocess, unicodedata, urllib.parse
ROOT=pathlib.Path(__file__).resolve().parents[1]
REQUIRED=['README.md','ARCHITECTURE.md','PHILOSOPHY.md','LICENSE','NOTICE','CONTRIBUTING.md','CODE_OF_CONDUCT.md','SECURITY.md','SUPPORT.md','GOVERNANCE.md','CHANGELOG.md','.github/CODEOWNERS','docs/README.md','docs/project-structure.md','docs/getting-started.md','docs/development.md','docs/standards.md','evidence/README.md','spec/protocol.schema.json','scripts/build-android.sh','tooling/diagnostics/build.sh']
ALLOWED_ROOT_MD={'README.md','README.zh-CN.md','README.ja.md','ARCHITECTURE.md','PHILOSOPHY.md','CONTRIBUTING.md','CODE_OF_CONDUCT.md','SECURITY.md','SUPPORT.md','GOVERNANCE.md','CHANGELOG.md','AGENTS.md'}
FORBIDDEN_DOC_PATTERNS=(
 ('larksuite.com','Internal Lark/Feishu URL'),
 ('QuantVela/taku-os-goose','Private legacy repo URL'),
 ('Taku-OS/taku-workers/pull/','Private workers PR URL'),
 ('docs.taku.build','Legacy docs.taku.build URL'),
 ('github.com/Taku-OS/taku-os-mobile-design-system','Private design-system repo URL'),
 ('taku-os-mobile-design-system','Private design-system repo name'),
 ('internal development terms','Stale pre-open-source licensing phrase'),
 ('../../../2026-10-09/','Outside-repo pre-migration path'),
 ('taku-ai-proxy-go/','Private server repo path'),
 ('taku-workers/src/','Private workers repo path'),
 ('ai-proxy.taku.ai','Internal upstream hostname'),
)
README_IMAGE_MAX_BYTES=1536*1024
errors=[];links=0
anchor_cache={}
def md_anchors(md_path):
 key=md_path.resolve()
 if key in anchor_cache:return anchor_cache[key]
 raw=re.sub(r'```.*?```','',md_path.read_text(encoding='utf-8'),flags=re.S)
 seen={};anchors=set()
 for line in raw.splitlines():
  m=re.match(r'^#{1,6}\s+(.+?)\s*#*\s*$',line)
  if not m:continue
  heading=re.sub(r'\[([^\]]+)\]\([^)]+\)',r'\1',m.group(1))
  heading=re.sub(r'<[^>]+>','',heading).replace('`','').strip().lower()
  slug=''.join('-' if c==' ' else c for c in heading if c==' ' or c in ('-','_') or unicodedata.category(c)[0] in ('L','N'))
  n=seen.get(slug,0);seen[slug]=n+1
  anchors.add(slug if n==0 else f'{slug}-{n}')
 for aid in re.findall(r'\bid=["\']([^"\']+)["\']',raw):anchors.add(aid.lower())
 anchor_cache[key]=anchors
 return anchors
for name in REQUIRED:
 if not (ROOT/name).is_file():errors.append('Missing entry: '+name)
paths=set(subprocess.check_output(['git','ls-files','--cached','--others','--exclude-standard','-z'],cwd=ROOT).decode().split('\0'))-{''}
for name in sorted(paths):
 p=ROOT/name
 if not p.exists():continue # removed files still in index until commit
 rel_parts=p.relative_to(ROOT).parts
 if p.is_symlink():errors.append('Source symlink: '+name)
 if any(x in rel_parts for x in ('out','node_modules','.codex')):errors.append('Generated/private directory tracked: '+name)
 if p.suffix.lower() in ('.apk','.dex','.jar','.img','.qcow2','.pk8','.pem','.key','.jks','.keystore','.zip','.tgz'):errors.append('Forbidden generated/signing artifact: '+name)
 if p.name in ('auth.json','.env'):errors.append('Authentication artifact: '+name)
 if len(rel_parts)==1 and p.suffix=='.md' and p.name not in ALLOWED_ROOT_MD:
  errors.append('Unapproved root markdown file: '+name)
 if p.suffix=='.md':
  text=re.sub(r'```.*?```','',p.read_text(),flags=re.S)
  targets=list(re.findall(r'!?\[[^\]]*\]\(([^\s)]+)(?:\s+"[^"]*")?\)',text))
  targets.extend(re.findall(r'<(?:a|img)\b[^>]*\b(?:href|src)=["\']([^"\']+)["\']',text))
  for target in targets:
   target=target.strip('<>');url=urllib.parse.urlsplit(target)
   if url.scheme:continue
   if target.startswith('#'):
    frag=urllib.parse.unquote(url.fragment).lower()
    if frag and frag not in md_anchors(p):errors.append(f'Broken local anchor: {name} -> {target}')
    continue
   dest=(p.parent/urllib.parse.unquote(url.path)).resolve()
   try:dest.relative_to(ROOT)
   except ValueError:errors.append(f'Outside-repo link: {name} -> {target}');continue
   links+=1
   if not dest.exists():errors.append(f'Broken local link: {name} -> {target}')
   else:
    if url.fragment and dest.is_file() and dest.suffix=='.md':
     frag=urllib.parse.unquote(url.fragment).lower()
     if not re.match(r'^l\d+(-l\d+)?$',frag) and frag not in md_anchors(dest):
      errors.append(f'Broken local anchor: {name} -> {target}')
    if len(rel_parts)==1 and p.name.startswith('README') and dest.is_file() and dest.suffix.lower() in ('.gif','.png','.jpg','.jpeg','.webp','.svg') and dest.stat().st_size>README_IMAGE_MAX_BYTES:
     errors.append(f'Oversized README image (>1.5 MiB): {name} -> {target} ({dest.stat().st_size} bytes)')
  if 'docs/evidence/' in text:errors.append('Stale evidence location: '+name)
  for pat,label in FORBIDDEN_DOC_PATTERNS:
   if pat in text:errors.append(f'{label} in {name}: {pat}')
# Top-level docs/*.md must be indexed in docs/README.md
docs_index=(ROOT/'docs/README.md').read_text()
for doc_file in sorted((ROOT/'docs').glob('*.md')):
 if doc_file.name=='README.md':continue
 if f'({doc_file.name})' not in docs_index and f'({doc_file.name}#' not in docs_index:
  errors.append('Unindexed top-level doc in docs/README.md: docs/'+doc_file.name)
# SDK method parity: every method in core/methods.json must be documented in docs/protocol.md
protocol_text=(ROOT/'docs/protocol.md').read_text()
for method in json.loads((ROOT/'core/methods.json').read_text()):
 mid=method.get('id','')
 if mid and mid not in protocol_text:
  errors.append('Undocumented SDK method in docs/protocol.md: '+mid)
# Release manifest parity: docs/releases/latest.json vs image/product-branding.json
branding=json.loads((ROOT/'image/product-branding.json').read_text())
latest_manifest=json.loads((ROOT/'docs/releases/latest.json').read_text())
if latest_manifest.get('version')!=branding.get('productVersion'):
 errors.append(f"Release manifest version drift: docs/releases/latest.json ({latest_manifest.get('version')}) != image/product-branding.json ({branding.get('productVersion')})")
if '/zh/' in str(latest_manifest.get('documentationUrl','')):
 errors.append('Chinese documentationUrl in docs/releases/latest.json: '+str(latest_manifest.get('documentationUrl')))
# README trilingual heading-count parity
readme_counts={f:len(re.findall(r'^#{1,6}\s+',re.sub(r'```.*?```','',(ROOT/f).read_text(encoding='utf-8'),flags=re.S),flags=re.M)) for f in ('README.md','README.zh-CN.md','README.ja.md')}
if len(set(readme_counts.values()))>1:
 errors.append(f'README heading-count drift across locales: {readme_counts}')
package=json.loads((ROOT/'package.json').read_text())
if package.get('private') is not True or package.get('license')!='Apache-2.0':errors.append('Unpublished package and Apache-2.0 metadata required')
for k in ('verify','check:inventory','check:structure','build:android'):
 if k not in package.get('scripts',{}):errors.append('Missing npm script: '+k)
ci=(ROOT/'.github/workflows/ci.yml').read_text()
for action in re.findall(r'uses:\s*(\S+)',ci):
 if not re.search(r'@[0-9a-f]{40}$',action):errors.append('Unpinned Action: '+action)
if 'contents: read' not in ci or 'timeout-minutes:' not in ci:errors.append('CI minimal permission/timeout missing')
if any((ROOT/'system/display/src/org/agentos/lab'/x).exists() for x in ('CodecListProbe.java','DecodeProbe.java','TextureDecodeProbe.java')):errors.append('Diagnostics mixed into display runtime')
for name in ['scripts/build-android.sh','scripts/aosp-test-keys.py','examples/scenarios/run-phone-generation.sh']:
 if '/Users/' in (ROOT/name).read_text():errors.append('Host-specific portable entry: '+name)
report={'ok':not errors,'localMarkdownLinks':links,'sourcePaths':len(paths),'errors':errors,'boundary':'Offline structure gate; not licensing certification, device test or ROM acceptance'}
out=ROOT/'out/checks/structure.json';out.parent.mkdir(parents=True,exist_ok=True);out.write_text(json.dumps(report,indent=2,ensure_ascii=False)+'\n')
print(json.dumps(report,indent=2,ensure_ascii=False));raise SystemExit(1 if errors else 0)
