import {NodeIO, Logger, VertexLayout} from '@gltf-transform/core';
import {KHRMeshQuantization} from '@gltf-transform/extensions';
import {dequantize, joinPrimitives, prune, simplify, weld} from '@gltf-transform/functions';
import {MeshoptSimplifier} from 'meshoptimizer/simplifier';

const check=(ok,reason)=>{if(!ok)throw Error(reason)};
export function inspect(blob, web=false) {
  check(blob.length>=32 && blob.readUInt32LE(0)===0x46546c67 && blob.readUInt32LE(4)===2 &&
    blob.readUInt32LE(8)===blob.length && blob.readUInt32LE(16)===0x4e4f534a, 'INVALID_GLB');
  const n=blob.readUInt32LE(12);
  check(n>0 && n%4===0 && n<=4194304 && n+28<blob.length && blob.readUInt32LE(n+24)===0x004e4942 &&
    blob.readUInt32LE(n+20)===blob.length-n-28, 'INVALID_BINARY_CHUNK');
  const doc=JSON.parse(blob.toString('utf8',20,n+20),(key,value)=>{
    check(!['uri','url','extensions','__proto__'].includes(key.toLowerCase()),'EXTERNAL_GLB_REFERENCE');
    return value;
  });
  const size=doc.buffers?.[0]?.byteLength;
  check(doc.asset?.version==='2.0' && doc.buffers.length===1 && Number.isInteger(size) &&
    size<=blob.length-n-28 && size>=blob.length-n-31 && doc.meshes?.length===1 &&
    doc.materials?.length===1 && doc.images?.length===3 && !doc.skins && !doc.animations, 'UNSUPPORTED_GLB_PROFILE');
  for(const ext of [...(doc.extensionsUsed||[]),...(doc.extensionsRequired||[])]) {
    check(ext==='KHR_mesh_quantization','UNSUPPORTED_EXTENSION');
  }
  for(const v of doc.bufferViews) {
    const off=v.byteOffset??0;
    check(v.buffer===0 && Number.isInteger(off) && off>=0 && Number.isInteger(v.byteLength)
       && v.byteLength>0 && off+v.byteLength<=size,'INVALID_VIEW');
  }
  for(const img of doc.images) check(['image/jpeg','image/png'].includes(img.mimeType)&&
      Number.isInteger(img.bufferView)&&doc.bufferViews[img.bufferView],'INVALID_TEXTURE');
  const primitives=doc.meshes[0].primitives;
  check(primitives.length>0&&primitives.length<=48,'INVALID_SHAPE');
  let triangles=0, vertices=0;
  for(const p of primitives) {
    check((p.mode??4)===4 && p.material===0 && !p.targets &&
      Object.keys(p.attributes).sort().join(',')==='NORMAL,POSITION,TEXCOORD_0','INVALID_PRIMITIVE');
    const pos=doc.accessors[p.attributes.POSITION],norm=doc.accessors[p.attributes.NORMAL],
          uv=doc.accessors[p.attributes.TEXCOORD_0], indices=doc.accessors[p.indices];
    check(pos.type==='VEC3'&&pos.componentType===5126 && norm.type==='VEC3' && uv.type==='VEC2' &&
      Number.isInteger(pos.count) && pos.count>0 && pos.count<=2000000 &&
      norm.count===pos.count && uv.count===pos.count && indices.type==='SCALAR' &&
      Number.isInteger(indices.count) && indices.count>0 && indices.count%3===0,'INVALID_ACCESSORS');
    if(web){
      // The isolated visitor decoder uses independent, tightly packed attributes.
      // Bound the combined allocation before passing accessors to the optimizer.
      vertices+=pos.count;
      for(const [a,width] of [[pos,12],[norm,norm.componentType===5126?12:norm.componentType===5120&&norm.normalized?4:0],
        [uv,uv.componentType===5126?8:uv.componentType===5123&&uv.normalized?4:0],
        [indices,indices.componentType===5125?4:indices.componentType===5123?2:0]]){
        const view=doc.bufferViews[a.bufferView];
        check(width && !a.sparse && !a.byteOffset && view && (!view.byteStride||view.byteStride===width) &&
          view.byteLength===a.count*width,'UNSUPPORTED_WEB_LAYOUT');
      }
      check(n<=65536 && vertices<=800000 && triangles*3+indices.count<=2100000,'WEB_MESH_LIMIT');
    }
    triangles+=indices.count/3;
  }
  check(triangles<=4000000,'TOO_MANY_TRIANGLES');
  return triangles;
}

// Join quantized chunks before reducing the geometry, so shared borders remain welded.
// The embedded JPEG textures don't require a native Android codec.
export async function optimize(blob, count, webMetrics, compact=false) {
  const target=webMetrics?(compact?22000:90000):45000;
  if (count<=target+2000) return blob;
  const io=new NodeIO().registerExtensions([KHRMeshQuantization]);
  if(webMetrics)io.setVertexLayout(VertexLayout.SEPARATE);
  io.setLogger(new Logger(Logger.Verbosity.SILENT));
  const model=await io.readBinary(blob);
  const root=model.getRoot(), mesh=root.listMeshes()[0], parts=mesh.listPrimitives();
  await model.transform(dequantize());
  if(parts.length>1) {
    const merged=joinPrimitives(parts);
    for(const p of parts) p.dispose();
    mesh.addPrimitive(merged);
    await model.transform(prune());
  }
  await MeshoptSimplifier.ready;
  await model.transform(weld());
  let simplifier=MeshoptSimplifier;
  if(webMetrics){
    // Keep UV seams and surface detail. All retained vertices, normals and UVs are
    // selected from the input mesh. No texture decode, resampling or recoding.
    const primitive=mesh.listPrimitives()[0];
    const normal=primitive.getAttribute('NORMAL').getArray(), uv=primitive.getAttribute('TEXCOORD_0').getArray();
    const attributes=new Float32Array(uv.length/2*5);
    for(let i=0;i<uv.length/2;i++){
      for(let j=0;j<3;j++)attributes[i*5+j]=normal[i*3+j];
      attributes[i*5+3]=uv[i*2];
      attributes[i*5+4]=uv[i*2+1];
    }
    simplifier={ready:MeshoptSimplifier.ready, simplify(indices,positions,stride,goal,limit){
      const flags=['PreserveFolds'];
      let locks=null, weights=[.002,.002,.002,.1,.1];
      if(compact){
        // A near-full archive cannot absorb another eight dense derivatives.
        // Allow collapsing normal splits, but protect every UV discontinuity.
        const remap=MeshoptSimplifier.generatePositionRemap(positions,stride);
        locks=new Uint8Array(remap.length);
        for(let i=0;i<locks.length;i++){
          const j=remap[i];
          if(uv[i*2]!==uv[j*2]||uv[i*2+1]!==uv[j*2+1])locks[i]=locks[j]=2;
        }
        flags.push('Permissive');
        weights=[.003,.003,.003,.25,.25];
      }
      const result=MeshoptSimplifier.simplifyWithAttributes(indices,positions,stride,
        attributes,5,weights,locks,goal,limit,flags);
      check(result[1]>=0 && result[1]<=limit+1e-8,'MESH_ERROR_LIMIT');
      webMetrics.meshError=result[1];
      return result;
    }};
  }
  await model.transform(simplify({simplifier,ratio:target/count,error:.0015}),prune());
  check(mesh.listPrimitives().length===1 && root.listTextures().length===3 &&
      root.listMaterials().length===1 && root.listExtensionsUsed().length===0,'INCOMPLETE_MODEL');
  const out=Buffer.from(await io.writeBinary(model));
  check(inspect(out,!!webMetrics)<=count,'SIMPLIFICATION_FAILED');
  if(out.length>=blob.length){
    if(webMetrics)delete webMetrics.meshError;
    return blob;
  }
  if(compact)webMetrics.compact=true;
  return out;
}
