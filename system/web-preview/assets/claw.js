// Local Rodin Raw + ClawCompact profile. No external URIs, plugins or code from a GLB.
// The host verifies the manifest and every asset before making the snapshot visible.
import * as THREE from '/vendor/three.module.min.js';

function requireValue(ok) {
  if (!ok) throw new Error('UNSUPPORTED_CLAW_MODEL');
}

async function resource(path) {
  const reply = await fetch(path, {credentials: 'omit', cache: 'no-store'});
  if (!reply.ok) throw new Error('Missing project asset ' + path);
  return reply;
}

async function decodeModel(buffer) {
  const view = new DataView(buffer);
  const u32 = offset => view.getUint32(offset, true);
  requireValue(buffer.byteLength >= 32 && buffer.byteLength <= 15 * 1024 * 1024 &&
    u32(0) === 0x46546c67 && u32(4) === 2 && u32(8) === buffer.byteLength &&
    u32(16) === 0x4e4f534a && u32(12) <= 65536);
  const start = 28 + u32(12);
  requireValue(u32(start - 4) === 0x004e4942 && start + u32(start - 8) === buffer.byteLength);
  const doc = JSON.parse(new TextDecoder('utf-8', {fatal: true}).decode(new Uint8Array(buffer, 20, u32(12))));
  requireValue(doc.asset.version === '2.0' && doc.buffers.length === 1 && !('uri' in doc.buffers[0])
    && doc.meshes.length === 1 && doc.meshes[0].primitives.length <= 32);
  function part(index) {
    const v = doc.bufferViews[index];
    const offset = start + (v.byteOffset ?? 0);
    requireValue(v.buffer === 0 && offset >= start && v.byteLength > 0 && offset + v.byteLength <= buffer.byteLength);
    return {offset, length: v.byteLength, stride: v.byteStride};
  }
  function attribute(index, size) {
    const a = doc.accessors[index];
    const v = part(a.bufferView);
    const Type = {5120: Int8Array, 5123: Uint16Array, 5125: Uint32Array, 5126: Float32Array}[a.componentType];
    requireValue(Type && !a.byteOffset && !a.sparse && a.count > 0 && a.count <= 2100000);
    const stride = v.stride ?? size * Type.BYTES_PER_ELEMENT;
    requireValue(v.length === a.count * stride);
    const values = new Type(buffer, v.offset, v.length / Type.BYTES_PER_ELEMENT);
    if (stride === size * Type.BYTES_PER_ELEMENT) return new THREE.BufferAttribute(values, size, !!a.normalized);
    // Compact normals are 3 signed bytes with one padding byte per vertex.
    requireValue(size === 3 && stride === 4 && Type === Int8Array && a.normalized);
    return new THREE.InterleavedBufferAttribute(new THREE.InterleavedBuffer(values, 4), size, 0, true);
  }
  async function texture(index, color) {
    const image = doc.images[doc.textures[index].source];
    requireValue(!('uri' in image) && ['image/png', 'image/jpeg'].includes(image.mimeType));
    const v = part(image.bufferView);
    const bytes = new Uint8Array(buffer, v.offset, v.length);
    const bitmap = await createImageBitmap(new Blob([bytes], {type: image.mimeType}),
      {premultiplyAlpha: 'none', colorSpaceConversion: 'none'});
    const map = new THREE.Texture(bitmap);
    map.flipY = false;
    if (color) map.colorSpace = THREE.SRGBColorSpace;
    map.needsUpdate = true;
    map.addEventListener('dispose', () => bitmap.close());
    return map;
  }
  const model = new THREE.Group();
  const material = doc.materials[0], pbr = material.pbrMetallicRoughness;
  const [map, normalMap, packed] = await Promise.all([
    texture(pbr.baseColorTexture.index, true), texture(material.normalTexture.index, false),
    texture(pbr.metallicRoughnessTexture.index, false)
  ]);
  const surface = new THREE.MeshStandardMaterial({map, normalMap, roughnessMap: packed,
    metalnessMap: packed, metalness: 1, roughness: 1, side: material.doubleSided ? THREE.DoubleSide : THREE.FrontSide});
  for (const p of doc.meshes[0].primitives) {
    const geometry = new THREE.BufferGeometry();
    geometry.setAttribute('position', attribute(p.attributes.POSITION, 3));
    geometry.setAttribute('normal', attribute(p.attributes.NORMAL, 3));
    geometry.setAttribute('uv', attribute(p.attributes.TEXCOORD_0, 2));
    geometry.setIndex(attribute(p.indices, 1));
    model.add(new THREE.Mesh(geometry, surface));
  }
  const bounds = new THREE.Box3().setFromObject(model);
  const extent = Math.max(...bounds.getSize(new THREE.Vector3()).toArray());
  requireValue(Number.isFinite(extent) && extent > 0);
  model.position.copy(bounds.getCenter(new THREE.Vector3())).multiplyScalar(-1 / extent);
  model.scale.setScalar(1 / extent);
  const scene = new THREE.Group();
  scene.add(model);
  return scene;
}

// Resolve in manifest order. At most two model decodes at a time on a phone.
export async function loadToys() {
  const manifest = await (await resource('/claw/manifest.json')).json();
  requireValue(manifest.version === 1 && Array.isArray(manifest.items)
    && manifest.items.length > 0 && manifest.items.length <= 8);
  const result = [];
  let cursor = 0;
  async function next() {
    while (cursor < manifest.items.length) {
      const i = cursor++, {id} = manifest.items[i];
      requireValue(id === i + 1);
      const path = '/claw/' + id + '.png';
      const original = globalThis.clawAsset?.(path) ?? path;
      const image = new Image();
      image.src = original;
      const [, scene] = await Promise.all([image.decode(), resource('/claw/' + id + '.glb')
        .then(response => response.arrayBuffer()).then(decodeModel)]);
      result[i] = {id, scene, original};
    }
  }
  await Promise.all([next(), next()]);
  console.info('claw-assets-ready');
  return result;
}
