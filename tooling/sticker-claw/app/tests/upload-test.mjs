// Test the bundled transport with a local fake. No browser, account or network.
import assert from 'node:assert/strict';
import {readFile, writeFile} from 'node:fs/promises';
import {setTimeout as delay} from 'node:timers/promises';
import {pathToFileURL} from 'node:url';

const base = pathToFileURL(process.argv[2] + '/');
const cli = await readFile(new URL('publish.js', base), 'utf8');
function excerpt(start, end) {
    const i = cli.indexOf(start);
    const j = cli.indexOf(end, i);
    assert.ok(i >= 0 && j > i);
    return cli.slice(i, j);
}
// Isolate the exact post-confirmation portion of the pinned command. Keep
// authentication, paid resources, file system checkpoints and sockets out.
const fixture = new URL('transfer-test.mjs', base);
await writeFile(fixture, [
    excerpt('import { progress, serial', 'import { createHash'),
    'export async function send({client, core, artifact, upload, checkpoint, saveCheckpoint, PublisherError}) {',
    "    const uploadPath = '/test', checkpointPath = 'test';",
    excerpt("    if (upload.status !== 'ready')", '    const waitSeconds ='),
    excerpt('async function uploadMaterials', 'async function resolveTarget'),
    excerpt('async function issueUploadCredential', 'async function loadCheckpoint'),
    excerpt('function requiredString', 'function optional('),
    '}',
].join('\n'), {flag: 'wx'});
const {send} = await import(fixture);
class PublisherError extends Error {
    constructor(message, code, details = {}) {
        super(message);
        Object.assign(this, {code, details});
    }
}
async function exercise(mode) {
    const objects = [0,1,2,3,4,5,6];
    const materials = objects.map(i => ({
        size: 5, contentType: 'image/png', sha256: String(i).repeat(64),
        retention: 'permanent', visibility: 'public',
    }));
    const missing = objects.slice(1);
    const checkpoint = {uploadId: 'test', uploadedOrdinals: [0]};
    let credentials = 0, active = 0, peak = 0, saving = false, finalizes = 0;
    const saved = [], parts = [], events = [];
    async function transfer(i) {
        peak = Math.max(peak, ++active);
        await delay(5 - i % 3);
        active--;
    }
    const args = {
        artifact: {objects: objects.map(i => ({i})), materials},
        checkpoint, PublisherError,
        upload: {status: mode === 'done' ? 'ready' : 'uploading',
            missingOrdinals: mode === 'duplicate' ? [1, 1] : missing},
        async saveCheckpoint(_, current) {
            assert.equal(saving, false);
            saving = true;
            const snapshot = current.uploadedOrdinals.slice();
            await delay(1);
            assert.deepEqual(current.uploadedOrdinals, snapshot);
            saved.push(snapshot);
            saving = false;
        },
        core: {
            async readArtifactObject({i}) { return i; },
            async readMaterialPart(file, part) {
                assert.equal(part, 1);
                return materials.indexOf(file);
            },
        },
        client: {
            async post(path) {
                if (path.endsWith('/upload-credential')) {
                    await delay(1);
                    return {token: 'taku_su_' + (++credentials)};
                }
                assert.equal(path, '/test/test/finalize');
                assert.equal(active, 0);
                assert.equal(saving, false);
                finalizes++;
            },
            async putObject(path, i, token) {
                assert.equal(path, '/test/test/objects/' + i);
                if (mode === 'interrupt' && i === 1) throw new Error('connection lost');
                if (mode === 'renew' && token === 'taku_su_1')
                    throw new PublisherError('renew', 'sites_api_error', {http_status: 401});
                await transfer(i);
            },
            async get() { return {missingOrdinals: mode === 'missing' ? [4] : []}; },
            async postEmpty(path) {
                const i = Number(path.split('/')[4]);
                const file = materials[i];
                return {...file, partBytes: 8388608, expiresAt: null, byteLength: file.size, partCount: 1,
                    assetId: 'ast_' + String(i).repeat(32),
                    state: i === 2 || path.endsWith('/complete') ? 'ready' : 'uploading'};
            },
            async putMaterialPart(path, i) {
                assert.equal(path, '/test/test/assets/' + i + '/parts/1');
                parts.push(i);
                await transfer(i);
                return {assetId: 'ast_' + String(i).repeat(32), partNumber: mode === 'bad' ? 0 : 1, status: 'uploaded'};
            },
        },
    };
    const write = process.stderr.write;
    process.stderr.write = text => { events.push(JSON.parse(text)); return true; };
    try {
        if (mode === 'serial') process.env.CLAW_SERIAL_UPLOAD = '1';
        else delete process.env.CLAW_SERIAL_UPLOAD;
        const failure = {duplicate: /Duplicate/, interrupt: /connection lost/, missing: /still missing/, bad: /receipt/}[mode];
        if (failure) await assert.rejects(send(args), failure);
        else await send(args);
        assert.equal(active, 0);
        assert.equal(saving, false);
        if (failure || mode === 'done') {
            assert.equal(finalizes, 0);
            if (mode === 'interrupt') assert.deepEqual(saved.at(-1).sort(), [0,2,3]);
            if (mode === 'done') assert.equal(events.length, 0);
            return;
        }
        assert.equal(finalizes, 1);
        assert.equal(credentials, mode === 'renew' ? 2 : 1);
        assert.equal(peak, mode === 'serial' ? 1 : 3);
        assert.equal(saved.length, missing.length);
        assert.deepEqual(saved.at(-1).sort(), objects);
        assert.deepEqual(parts.sort(), objects.filter(i => i !== 2));
        for (const stage of ['objects','materials']) {
            const counts = events.filter(e => e.stage === stage).map(e => e.completed);
            assert.deepEqual(counts, stage === 'objects' ? [1,2,3,4,5,6,7] : [0,1,2,3,4,5,6,7]);
        }
        assert.equal(events.at(-1).stage, 'finalize');
    } finally {
        process.stderr.write = write;
    }
}
for (const mode of ['parallel','renew','serial','interrupt','duplicate','missing','bad','done'])
    await exercise(mode);
console.log('PASS bundled transfer parallelism, checkpoint ordering, renewal, interruption, serial retry, progress, receipt and finalization guards');

// Optional end-to-end fixture. Route the real pinned reader/transport bytes
// into a local receiver, then let the isolated browser use its files.
if (process.argv[3]) {
    const {createHash} = await import('node:crypto');
    const {mkdir} = await import('node:fs/promises');
    const {dirname} = await import('node:path');
    const core = await import(new URL('../../sites-core/index.mjs', base));
    const [project, receiver] = process.argv.slice(3);
    const artifact = await core.buildArtifact(project, {
        projectId:'prj_local_fixture', builtAt:'2026-01-01T00:00:00.000Z',
    });
    await core.validateArtifact(project,artifact);
    const received = new Set(), chunks = new Map();
    let finalizes = 0;
    async function accept(key,file,data) {
        assert.equal(createHash('sha256').update(data).digest('hex'),file.sha256);
        assert.equal(file.size,data.length);
        assert(!received.has(key));
        received.add(key);
        if (file.kind==='asset'||file.logicalPath) {
            const name = file.logicalPath || file.logicalName;
            assert(name.startsWith('/')&&!name.includes('..'));
            const dst = receiver+'/sites/dist/assets'+name;
            await mkdir(dirname(dst),{recursive:true});
            await writeFile(dst,data,{flag:'wx'});
        }
    }
    const missing = ()=>artifact.objects.map((_,i)=>i).filter(i=>!received.has('o'+i));
    const args = {
        core,artifact,PublisherError, checkpoint:{uploadId:'mock',uploadedOrdinals:[]},
        upload:{status:'uploading',missingOrdinals:missing()}, async saveCheckpoint(){},
        client:{
            async post(path) {
                if (path.endsWith('/upload-credential'))return {token:'taku_su_local'};
                assert.equal(path,'/test/mock/finalize');
                assert.equal(received.size,artifact.objects.length+artifact.materials.length);
                finalizes++;
            },
            async putObject(path,bytes) {
                const i=Number(path.split('/').at(-1));
                await accept('o'+i,artifact.objects[i],bytes);
            },
            async get(){return {missingOrdinals:missing()};},
            async postEmpty(path) {
                const i=Number(path.split('/')[4]),file=artifact.materials[i];
                const done=path.endsWith('/complete');
                if(done)await accept('m'+i,file,Buffer.concat(chunks.get(i)));
                return {...file,partBytes:8388608,expiresAt:null,byteLength:file.size,partCount:1,
                    assetId:'ast_'+String(i).padStart(32,'0'),state:done?'ready':'uploading'};
            },
            async putMaterialPart(path,bytes) {
                const i=Number(path.split('/')[4]);
                if(!chunks.has(i))chunks.set(i,[]);
                chunks.get(i).push(bytes);
                return {assetId:'ast_'+String(i).padStart(32,'0'),partNumber:1,status:'uploaded'};
            }
        }
    };
    await send(args);
    assert.equal(finalizes,1);
    console.log('PASS local transfer: objects',artifact.objects.length,'materials',artifact.materials.length,
        'finalizes',finalizes,'release',artifact.releaseId);
}
