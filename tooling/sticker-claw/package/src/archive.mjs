import fs from 'node:fs';
import path from 'node:path';
import {createHash} from 'node:crypto';

export const MiB = 1048576;
export const check = (ok, reason) => { if (!ok) throw Error(reason) };
export const sha = data => createHash('sha256').update(data).digest('hex');
export const save = (file,data) => fs.writeFileSync(file,data,{flag:'wx',mode:0o600});
// A legacy Chinese page keeps its original URL and exact bytes. A second
// presentation of that same verified export receives a separate stable path.
export const englishId = source => sha('claw-en-v1/'+source);
export const workPath = id => '/works/'+id+'/';
export const binPath = hash => '/bundles/'+hash+'.bin';
export const modelPath = hash => '/models/'+hash+'.glb';
export const imagePath = hash => '/media/'+hash+'.png';
const digest=/^[a-f0-9]{64}$/;

// Only the previous *confirmed* release's index is trusted, anchored outside its directory.
// The archive is append-only. Running out of room stops a new build, never evicts a work.
export class Archive {
  constructor(assets,worker) {
    this.assets=assets;
    this.works=Object.create(null);
    this.files=new Map();
    this.codeBytes=Buffer.byteLength(worker);
    this.previous=null;
    this.materialBytes=0;
    this.materials=[];
    this.objects=[];
  }
  add(logicalPath,data) {
    const size=Buffer.byteLength(data),sha256=sha(data);
    const prior=this.files.get(logicalPath);
    if(prior) {
      check(prior.sha256===sha256&&prior.size===size,'IMMUTABLE_PATH_CONFLICT');
      return;
    }
    const file={logicalPath,sha256,size};
    check(size>0&&size<=25*MiB,'OBJECT_TOO_LARGE');
    if(logicalPath===imagePath(sha256)){
      check(this.materials.length<1000,'MATERIAL_LIMIT');
      this.materials.push({...file,sourcePath:'dist/assets'+logicalPath,contentType:'image/png',
        retention:'permanent',visibility:'public'});
      this.materialBytes+=size;
    }else{
      check(logicalPath===modelPath(sha256)||logicalPath===binPath(sha256)||logicalPath==='/index.html'||
        /^\/works\/[a-f0-9]{64}\/index\.html$/.test(logicalPath),'INVALID_ARCHIVE_PATH');
      check(this.codeBytes+size<=64*MiB&&this.objects.length<1000,'ARTIFACT_TOO_LARGE');
      this.codeBytes+=size;
      this.objects.push(file);
    }
    const dst=this.assets+logicalPath;
    fs.mkdirSync(path.dirname(dst),{recursive:true});
    save(dst,data);
    this.files.set(logicalPath,file);
  }
  load(previous,expectedHash) {
    if(previous===undefined&&expectedHash===undefined)return;
    check(previous&&digest.test(expectedHash),'PREVIOUS_HASH_REQUIRED');
    const folder=path.resolve(previous);
    // Each input is separately checked before copying. Never recurse through an old app directory.
    const read=(name,hash,limit)=>{
      const src=folder+'/'+name;
      let dir=path.dirname(src);
      while(true) {
        check(fs.lstatSync(dir).isDirectory(),'UNSAFE_HISTORY_DIRECTORY');
        if(dir===folder)break;
        dir=path.dirname(dir);
      }
      const st=fs.lstatSync(src);
      check(st.isFile()&&st.size>0&&st.size<=limit,'INVALID_HISTORY_FILE');
      const fd=fs.openSync(src,fs.constants.O_RDONLY|fs.constants.O_NOFOLLOW);
      try{
        const data=fs.readFileSync(fd);
        check(sha(data)===hash,'HISTORY_DIGEST_MISMATCH');
        return data;
      }finally{fs.closeSync(fd)}
    };
    const report=JSON.parse(read('report.json',expectedHash,2*MiB));
    check(report.schema==='claw-archive-v1'&&Array.isArray(report.files)&&report.files.length<=2000&&
      report.works&&Object.hasOwn(report.works,report.inputSha256),'INVALID_HISTORY');
    for(const [id,p] of Object.entries(report.works)){
      check(digest.test(id)&&p===workPath(id),'INVALID_WORK_PATH');
      this.works[id]=p;
    }
    for(const {logicalPath,sha256,size} of report.files){
      check(digest.test(sha256)&&Number.isSafeInteger(size)&&!this.files.has(logicalPath)&&
        (logicalPath===imagePath(sha256)||logicalPath===modelPath(sha256)||logicalPath===binPath(sha256)||logicalPath==='/index.html'||
          Object.values(this.works).some(p=>logicalPath===p+'index.html')),'INVALID_ARCHIVE_PATH');
      const bytes=read('sites/dist/assets'+logicalPath,sha256,25*MiB);
      check(bytes.length===size,'INVALID_HISTORY_FILE');
      this.add(logicalPath,bytes);
    }
    this.previous=report;
    const page=report.workPath===workPath(report.inputSha256)
      ? report.inputSha256 : englishId(report.inputSha256);
    check(this.works[page]===report.workPath,'INVALID_WORK_PATH');
    check(this.files.has('/index.html')&&Object.values(this.works).every(p=>this.files.has(p+'index.html'))&&
      report.htmlSha256===this.files.get(this.works[page]+'index.html').sha256,'INCOMPLETE_HISTORY');
  }
}
