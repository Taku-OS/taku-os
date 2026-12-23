import {copyFile,mkdir} from 'node:fs/promises';
import {constants} from 'node:fs';
import path from 'node:path';
import {pathToFileURL} from 'node:url';

export async function bundle(target) {
  await mkdir(target,{mode:0o700});
  for(const [src,dest] of [
    ['webview.html','index.html'],['render.mjs','render.mjs'],['decode.mjs','decode.mjs'],['bridge.mjs','bridge.mjs'],
    ['node_modules/lottie-web/build/player/lottie_light_canvas.min.js','lottie_light_canvas.min.js'],
    ['node_modules/lottie-web/LICENSE.md','lottie-web-LICENSE.md']
  ])await copyFile(new URL(src,import.meta.url),path.join(target,dest),constants.COPYFILE_EXCL);
}
if(process.argv[1] && import.meta.url===pathToFileURL(process.argv[1]).href){
  if(process.argv.length!==3)throw new Error('Usage: node bundle.mjs NEW_DIRECTORY');
  process.umask(0o077);
  await bundle(process.argv[2]);
}
