// SPDX-License-Identifier: Apache-2.0
// Runs Surf's passkey-hiding script (SURF_NO_WEBAUTHN_SCRIPT) in a fake page that has WebAuthn,
// as a WebView without a credential provider shows it: the page no longer sees WebAuthn, a passkey
// request fails at once with NotSupportedError, and other credential requests still go through.
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import vm from 'node:vm';

const source = readFileSync(process.argv[2], 'utf8');

function page() {
  const calls = [];
  class PublicKeyCredential {
    static isUserVerifyingPlatformAuthenticatorAvailable() { return Promise.resolve(true); }
  }
  class CredentialsContainer {
    get(options) { calls.push(['get', options]); return Promise.resolve({type: 'password'}); }
    create(options) { calls.push(['create', options]); return Promise.resolve({type: 'password'}); }
  }
  const context = vm.createContext({DOMException, Promise, Object, navigator: {credentials: new CredentialsContainer()}});
  // An interface object on the global, as in a browser: writable, configurable, not enumerable.
  Object.defineProperty(context, 'PublicKeyCredential', {value: PublicKeyCredential, writable: true, configurable: true, enumerable: false});
  return {context, calls};
}

const {context, calls} = page();
assert.equal(vm.runInContext("typeof PublicKeyCredential", context), 'function', 'the fake page has WebAuthn before the script');
vm.runInContext(source, context);

assert.equal(vm.runInContext("'PublicKeyCredential' in globalThis", context), false, 'feature detection finds no WebAuthn');
assert.equal(vm.runInContext("typeof window === 'undefined' ? typeof globalThis.PublicKeyCredential : ''", context), 'undefined');

for (const name of ['get', 'create']) {
  await assert.rejects(vm.runInContext(`navigator.credentials.${name}({publicKey: {challenge: new Uint8Array(32)}})`, context),
    error => error.name === 'NotSupportedError', `${name} with publicKey fails at once`);
  const result = await vm.runInContext(`navigator.credentials.${name}({password: true})`, context);
  assert.equal(result.type, 'password', `${name} without publicKey reaches the browser`);
}
assert.deepEqual(calls.map(([name]) => name), ['get', 'create'], 'only the non-passkey requests reached the browser');

// Running it twice (a frame that loads the same document again) changes nothing further.
vm.runInContext(source, context);
await assert.rejects(vm.runInContext('navigator.credentials.get({publicKey: {}})', context), error => error.name === 'NotSupportedError');

// A page without navigator.credentials (an insecure context) is left as it is.
const bare = vm.createContext({DOMException, Promise, Object, navigator: {}});
vm.runInContext(source, bare);
assert.equal(vm.runInContext("'credentials' in navigator", bare), false);

console.log('no-webauthn harness: passkeys hidden, other credentials untouched');
