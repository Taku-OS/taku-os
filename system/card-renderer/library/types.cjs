const lib=process.argv[2], path=require('path'), fs=require('fs')
const ts=require(path.join(lib,'node_modules/typescript'))
const cfg=ts.getParsedCommandLineOfConfigFile(path.join(lib,'tsconfig.app.json'),{noEmit:true},{...ts.sys,onUnRecoverableConfigFileDiagnostic:d=>{throw Error(d.messageText)}})
const prog=ts.createProgram(cfg.fileNames,cfg.options), ck=prog.getTypeChecker()
const out={}
function shape(t,node,d=0){
  t=ck.getNonNullableType(t)
  if(t.isUnion()&&!(t.flags&ts.TypeFlags.Boolean)) return t.types.map(x=>shape(x,node,d+1)).filter((v,i,a)=>a.findIndex(w=>JSON.stringify(w)===JSON.stringify(v))===i)
  if(t.isStringLiteral()||t.isNumberLiteral()) return '='+t.value
  if(t.flags&(ts.TypeFlags.StringLike|ts.TypeFlags.NumberLike|ts.TypeFlags.BooleanLike)) return ck.typeToString(t)
  if(d>6) return '…'
  if(ck.isArrayType(t)||ck.isTupleType(t)) return {array:ck.getTypeArguments(t).map(x=>shape(x,node,d+1))}
  if(t.getCallSignatures().length) return 'FUNCTION'
  const n=t.symbol?.name||t.aliasSymbol?.name
  if(/^(ReactNode|ReactElement|Element)/.test(ck.typeToString(t))) return 'REACTNODE'
  const o={}
  for(const p of t.getProperties()) o[p.name+(p.flags&ts.SymbolFlags.Optional?'?':'')]=shape(ck.getTypeOfSymbolAtLocation(p,node),node,d+1)
  return Object.keys(o).length?o:ck.typeToString(t)
}
for(const f of prog.getSourceFiles()){
  const m=f.fileName.match(/src\/cards\/([^/]+)\/index\.tsx$/)||(f.fileName.endsWith('catalog/extras.tsx')?['','extras']:null)
  if(!m) continue
  ts.forEachChild(f,function v(n){
    if(ts.isCallExpression(n)&&n.expression.getText(f)==='defineComponent'){
      const sig=ck.getResolvedSignature(n), dt=ck.getTypeOfSymbolAtLocation(sig.parameters[0],n)
      let p=n.parent; const key=ts.isPropertyAssignment(p)?p.name.getText(f).replace(/'/g,''):p.getText(f).slice(0,40)
      out[m[1]+'/'+key]=shape(dt,n)
    }
    ts.forEachChild(n,v)
  })
}
fs.writeFileSync(process.argv[3],JSON.stringify(out,null,1)); console.log(Object.keys(out).length)
