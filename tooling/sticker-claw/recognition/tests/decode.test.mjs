import {test} from 'node:test';
import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {existsSync} from 'node:fs';
import path from 'node:path';
import {chromium} from 'playwright-core';
import {archive, geometry,pack} from './fixture.mjs';
import {readWas,parseAnimation} from '../media/webview/decode.mjs';
import {bundle} from '../media/webview/bundle.mjs';

test('Reject path traversal, invalid checksums and unsafe animation payloads', async () => {
  const target='animation/animation.json', payload=JSON.stringify(geometry());
  await assert.rejects(readWas(archive([[target,payload],['../file','test']])),/WAS_BAD_NAME/);
  const bytes=archive([[target,payload]]);
  bytes[bytes.readUInt32LE(bytes.length-6)+16]^=1;
  await assert.rejects(readWas(bytes),/WAS_CRC/);
  for (const bad of [{assets:[{p:'https://example.invalid'}]},{op:99999999},{layers:[{ty:3,ks:{x:'alert()'}}]}])
    assert.throws(()=>parseAnimation(Buffer.from(JSON.stringify({...geometry(),...bad}))),/LOTTIE_/);
});

test('Decode actual animated WebP, GIF and vector sticker formats offline',async()=>{
  const chrome=[process.env.CHROME_PATH,chromium.executablePath(),'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',
    '/usr/bin/chromium','/usr/bin/google-chrome'].find(x=>x && existsSync(x));
  assert.ok(chrome,'Set CHROME_PATH to a Chromium installation');
  const target=path.resolve('assets');
  await bundle(target);
  const browser=await chromium.launch({headless:true,executablePath:chrome,chromiumSandbox:true});
  const external=[];
  try {
    const ctx=await browser.newContext({offline:true,serviceWorkers:'block',acceptDownloads:false});
    await ctx.route('**/*',async route=>{
      const u=new URL(route.request().url());
      if(u.host!=='appassets.androidplatform.net' || !/^\/assets\/[A-Za-z0-9_.-]+$/.test(u.pathname)){
        external.push(u.host); return route.abort();
      }
      return route.fulfill({contentType:u.pathname.endsWith('.html')?'text/html':'application/javascript',
        body:await readFile(path.join(target,path.basename(u.pathname)))});
    });
    const page=await ctx.newPage();
    await page.goto('https://appassets.androidplatform.net/assets/index.html');
    // Animated raster fixtures use a fully transparent first frame.
    for(const [data,count,frame] of [
        ['R0lGODlhAQABAIAAAO95Rg+GdCH5BAkKAAAALAAAAAABAAEAAAICRAEAIfkECQoAAAAsAAAAAAEAAQAAAgJMAQA7',2,1],
        ['UklGRoQAAABXRUJQVlA4WAoAAAASAAAAAAAAAAAAQU5JTQYAAAAAAAAAAQBBTk1GJgAAAAAAAAAAAAAAAAAAAGQAAAJWUDhMDQAAAC8AAAAQBxAREYiI/gcAQU5NRioAAAAAAAAAAAAAAAAAAABkAAAAVlA4TBEAAAAvAAAAAAdQwz6Urv+BiOh/AAA=',2,1],
        [pack().toString('base64'),31,15]
    ]) {
      const result=await page.evaluate(async b=>{
        const first=await TakuSticker.renderBase64(b);
        const second=await TakuSticker.renderBase64(b);
        const still=await TakuSticker.renderBase64(first.pngBase64);
        return [first.frameCount,first.frame,first.outputWidth,still.frameCount,
          first.sha256===second.sha256 && first.sha256===still.sourceSha256];
      },data);
      assert.deepEqual(result,[count,frame,512,1,true]);
    }
    assert.deepEqual(external,[]);
  } finally {await browser.close();}
});
