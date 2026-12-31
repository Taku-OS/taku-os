package org.taku.surf

import org.json.JSONObject

/**
 * Hides WebAuthn from a page where Surf does not serve passkeys ([SurfWebAuthn]): every frame, in
 * the page's own world, before its scripts run. A page that sees `PublicKeyCredential` offers a
 * passkey that then fails ("Error connecting to Web Authentication service") and leaves the sign-in
 * stuck; without it, the page offers its other ways to sign in. Password and other credential
 * requests still reach the browser.
 */
internal val SURF_NO_WEBAUTHN_SCRIPT = """
    (() => {
      const unsupported = () => Promise.reject(new DOMException('Passkeys are not available in this browser', 'NotSupportedError'));
      if (!delete globalThis.PublicKeyCredential) {
        try { Object.defineProperty(globalThis, 'PublicKeyCredential', {value: undefined, configurable: true, writable: true}); } catch (_) {}
      }
      const credentials = globalThis.navigator && globalThis.navigator.credentials;
      if (!credentials) return;
      for (const name of ['get', 'create']) {
        const original = typeof credentials[name] === 'function' ? credentials[name].bind(credentials) : null;
        const guarded = function (options) {
          return options && options.publicKey ? unsupported() : original ? original(options) : unsupported();
        };
        try { Object.defineProperty(credentials, name, {value: guarded, configurable: true, writable: true}); } catch (_) {}
      }
    })();
""".trimIndent()

internal fun surfDocumentBootstrap(bridge: String, marker: String): String = """
    (() => {
      if (window !== window.top || !['http:', 'https:'].includes(location.protocol)) return;
      const channel = globalThis[${JSONObject.quote(bridge)}];
      const random = () => Array.from(crypto.getRandomValues(new Uint8Array(16)),
          byte => byte.toString(16).padStart(2, '0')).join('');
      const identity = random();
      const token = random();
      const marker = ${JSONObject.quote(marker)};
      Object.defineProperty(globalThis, marker, {value: token});
      const publish = () => {
        if (!document.documentElement) return false;
        document.documentElement.setAttribute(marker, identity);
        return true;
      };
      if (!publish()) {
        const observer = new MutationObserver(() => { if (publish()) observer.disconnect(); });
        observer.observe(document, {childList: true});
      }
      const connect = () => channel.postMessage('ready:' + identity + ':' + token);
      connect();
      window.addEventListener('pageshow', event => { if (event.persisted) connect(); });
      ${SURF_METADATA_HANDLER}
    })();
""".trimIndent()

private const val SURF_METADATA_HANDLER = """
      const fetchResource = fetch.bind(globalThis);
      const stringify = JSON.stringify;
      const parse = JSON.parse;
      const send = channel.postMessage.bind(channel);
      const encode64 = btoa.bind(globalThis);
      const origin = location.origin;
      const text = value => typeof value === 'string' ? value.trim().slice(0, 512) : '';
      const url = (value, base) => {
        if (typeof value !== 'string' || !value.trim()) return null;
        try {
          const result = new URL(value, base);
          return result.protocol === 'https:' && result.origin === origin && !result.username &&
            !result.password && result.href.length <= 4096 ? result : null;
        } catch (_) { return null; }
      };
      const read = async (target, limit, credentials, signal) => {
        if (!target) throw new Error('UNSAFE_URL');
        const response = await fetchResource(target.href, {
          mode: 'same-origin', credentials, redirect: 'follow', signal,
        });
        const finalUrl = url(response.url, target.href);
        if (!response.ok || !finalUrl || !response.body) throw new Error('UNREADABLE');
        const declared = Number(response.headers.get('content-length'));
        if (declared > limit) throw new Error('TOO_LARGE');
        const reader = response.body.getReader();
        const parts = [];
        let length = 0;
        try {
          while (true) {
            const next = await reader.read();
            if (next.done) break;
            length += next.value.length;
            if (length > limit) throw new Error('TOO_LARGE');
            parts.push(next.value);
          }
        } catch (error) {
          reader.cancel().catch(() => {});
          throw error;
        } finally { reader.releaseLock(); }
        const bytes = new Uint8Array(length);
        let offset = 0;
        for (const part of parts) { bytes.set(part, offset); offset += part.length; }
        return [finalUrl, bytes];
      };
      const base64 = bytes => {
        const parts = [];
        for (let offset = 0; offset < bytes.length; offset += 8192) {
          parts.push(String.fromCharCode(...bytes.subarray(offset, offset + 8192)));
        }
        return encode64(parts.join(''));
      };
      const inspect = async signal => {
        if (location.protocol !== 'https:') return {manifestReason: 'HTTPS_REQUIRED'};
        const documentUrl = url(document.URL, document.baseURI);
        const link = document.querySelector('link[rel~="manifest" i][href]');
        if (!link) return {manifestReason: 'MANIFEST_NOT_FOUND'};
        const target = url(link.getAttribute('href'), document.baseURI);
        if (!documentUrl || !target) return {manifestReason: 'MANIFEST_URL_UNSAFE'};
        let manifestUrl, bytes, manifest;
        try {
          [manifestUrl, bytes] = await read(target, 64 * 1024,
              link.crossOrigin === 'use-credentials' ? 'include' : 'same-origin', signal);
        } catch (error) {
          return {manifestReason: error.message === 'TOO_LARGE' ? 'MANIFEST_TOO_LARGE' : 'MANIFEST_UNREADABLE'};
        }
        try { manifest = parse(new TextDecoder('utf-8', {fatal: true}).decode(bytes)); }
        catch (_) { return {manifestReason: 'MANIFEST_INVALID'}; }
        if (!manifest || typeof manifest !== 'object' || Array.isArray(manifest)) {
          return {manifestReason: 'MANIFEST_INVALID'};
        }
        const name = text(manifest.name) || text(manifest.short_name);
        if (!name) return {manifestReason: 'MANIFEST_NAME_MISSING'};
        const start = url(manifest.start_url, manifestUrl) || documentUrl;
        const id = url(manifest.id, start.origin + '/') || new URL(start.href);
        id.hash = '';
        const scope = url(manifest.scope, manifestUrl);
        const effectiveScope = scope && start.pathname.startsWith(scope.pathname) ? scope : new URL('.', start);
        effectiveScope.search = '';
        effectiveScope.hash = '';
        const installed = {manifestUrl: manifestUrl.href, name, startUrl: start.href,
            scope: effectiveScope.href, identity: id.href, iconReason: 'ICON_NOT_FOUND'};
        const icons = Array.isArray(manifest.icons) ? manifest.icons : [];
        let attempts = 0;
        for (const icon of icons) {
          const iconUrl = url(icon && icon.src, manifestUrl);
          if (!iconUrl) continue;
          if (++attempts > 4) break;
          try {
            const [finalUrl, image] = await read(iconUrl, 512 * 1024, 'same-origin', signal);
            if (image.length === 0) continue;
            return {...installed, iconReason: null, iconUrl: finalUrl.href, icon: base64(image)};
          } catch (error) {
            installed.iconReason = error.message === 'TOO_LARGE' ? 'ICON_TOO_LARGE' : 'ICON_UNREADABLE';
          }
        }
        return installed;
      };
      let selTimer = null;
      let lastSelSent = '';
      const reportSelection = () => {
        const active = document.activeElement;
        const editable = active && (active.tagName === 'INPUT' || active.tagName === 'TEXTAREA' || active.isContentEditable);
        const raw = !editable && window.getSelection ? String(window.getSelection() || '') : '';
        const normalized = raw.replace(/\s+/g, ' ').trim();
        // An empty update ends the previous selection, including when focus enters an editor.
        const s = normalized.length >= 2 ? normalized.slice(0, 1200) : '';
        if (s === lastSelSent) return;
        try {
          send(stringify({
            type: 'selection',
            selection: s,
            title: text(document.title),
            url: location.href.slice(0, 1024),
            token,
          }));
          lastSelSent = s;
        } catch (_) {}
      };
      document.addEventListener('selectionchange', () => {
        if (selTimer) clearTimeout(selTimer);
        selTimer = setTimeout(reportSelection, 450);
      });
      channel.addEventListener('message', async event => {
        let request;
        try { request = parse(event.data); } catch (_) { return; }
        if (!request || request.token !== token || typeof request.inspect !== 'string' ||
            !/^[a-f0-9-]{36}$/.test(request.inspect)) return;
        const controller = new AbortController();
        const timer = setTimeout(() => controller.abort(), 5000);
        try {
          const payload = await inspect(controller.signal);
          send(stringify({...payload, request: request.inspect, token}));
        } catch (_) {
          send(stringify({manifestReason: 'MANIFEST_UNREADABLE', request: request.inspect, token}));
        } finally { clearTimeout(timer); }
      });
"""

internal fun surfEvaluationScript(marker: String, token: String, expression: String): String = """
    (() => {
      const marker = ${JSONObject.quote(marker)};
      if (globalThis[marker] !== ${JSONObject.quote(token)} || window !== window.top) return {status:'stale'};
      const limit = 32768;
      const encoder = new TextEncoder();
      const oversized = Symbol();
      const unsupported = Symbol();
      const bound = value => encoder.encode(value).length <= limit;
      let evaluated;
      try { evaluated = (0, eval)(${JSONObject.quote(expression)}); }
      catch (error) {
        let message;
        try { message = String(error); } catch (_) { message = 'JavaScript threw an exception'; }
        return {status:'exception', message:message.slice(0, 1024)};
      }
      const seen = new Set();
      let remaining = limit;
      const spend = count => { if ((remaining -= count) < 0) throw oversized; };
      const copy = (value, depth) => {
        switch (typeof value) {
          case 'string':
            if (value.length > limit || !bound(value)) throw oversized;
            spend(encoder.encode(value).length + 2);
            return value;
          case 'number':
            if (!Number.isFinite(value)) throw unsupported;
            spend(1);
            return value;
          case 'boolean': spend(1); return value;
          case 'object': if (value === null) { spend(1); return null; } break;
          default: throw unsupported;
        }
        if (depth >= 64 || seen.has(value)) throw unsupported;
        seen.add(value);
        try {
          if (Array.isArray(value)) {
            if (value.length > limit) throw oversized;
            const array = [];
            for (let index = 0; index < value.length; ++index) {
              const descriptor = Object.getOwnPropertyDescriptor(value, index);
              if (!descriptor || !Object.hasOwn(descriptor, 'value')) throw unsupported;
              array.push(copy(descriptor.value, depth + 1));
            }
            return array;
          }
          const proto = Object.getPrototypeOf(value);
          if (proto !== Object.prototype && proto !== null) throw unsupported;
          const object = Object.create(null);
          for (const key of Object.keys(value)) {
            if (key.length > limit) throw oversized;
            spend(encoder.encode(key).length + 2);
            const descriptor = Object.getOwnPropertyDescriptor(value, key);
            if (!descriptor || !Object.hasOwn(descriptor, 'value')) throw unsupported;
            object[key] = copy(descriptor.value, depth + 1);
          }
          return object;
        } finally { seen.delete(value); }
      };
      try {
        const result = {type:typeof evaluated};
        if (evaluated !== undefined) {
          result.value = copy(evaluated, 0);
          if (evaluated === null) result.subtype = 'null';
          if (Array.isArray(evaluated)) result.subtype = 'array';
        }
        const envelope = {status:'ok', response:{result}};
        return bound(JSON.stringify(envelope)) ? envelope : {status:'large'};
      } catch (error) {
        return {status:error === oversized ? 'large' : 'unsupported'};
      }
    })()
""".trimIndent()

internal fun surfVaultFillScript(
    marker: String,
    token: String?,
    expectedOrigin: String,
    payloadJson: String,
): String = """
    (() => {
      if (window !== window.top || location.origin !== ${JSONObject.quote(expectedOrigin)}) return {status:'stale'};
      ${if (token != null) "if (globalThis[${JSONObject.quote(marker)}] !== ${JSONObject.quote(token)}) return {status:'stale'};" else ""}
      const payload = $payloadJson;
      const isVisible = el => {
        if (!el || el.disabled || el.readOnly) return false;
        const r = el.getBoundingClientRect();
        const style = getComputedStyle(el);
        return r.width > 1 && r.height > 1 && style.visibility !== 'hidden' && style.display !== 'none';
      };
      const isEditable = el => {
        if (!el) return false;
        const tag = (el.tagName || '').toUpperCase();
        if (tag === 'INPUT') {
          const t = (el.type || 'text').toLowerCase();
          return !['hidden','submit','button','checkbox','radio','file','image','reset'].includes(t);
        }
        return tag === 'TEXTAREA' || tag === 'SELECT' || !!el.isContentEditable;
      };
      const labelText = el => {
        const parts = [
          el.getAttribute('autocomplete') || '',
          el.getAttribute('name') || '',
          el.getAttribute('id') || '',
          el.getAttribute('placeholder') || '',
          el.getAttribute('aria-label') || '',
          el.type || ''
        ];
        if (el.id) {
          const lbl = document.querySelector('label[for="' + CSS.escape(el.id) + '"]');
          if (lbl) parts.push(lbl.textContent || '');
        }
        const parentLbl = el.closest('label');
        if (parentLbl) parts.push(parentLbl.textContent || '');
        return parts.join(' ').toLowerCase();
      };
      const matchHeuristics = {
        username: ['username', 'email', 'login', 'user', 'account', 'identifier'],
        email: ['email', 'e-mail'],
        password: ['current-password', 'new-password', 'password', 'passwd', 'pass'],
        number: ['cc-number', 'cardnumber', 'card-number', 'card number', 'pan', 'ccnum'],
        exp_mmyy: ['cc-exp', 'expir', 'exp-date', 'mm/yy', 'mmyy'],
        exp_mmyyyy: ['cc-exp', 'expir', 'mm/yyyy'],
        exp_month: ['cc-exp-month', 'exp-month', 'expmonth', 'month'],
        exp_year: ['cc-exp-year', 'exp-year', 'expyear', 'year'],
        cvv: ['cc-csc', 'cvv', 'cvc', 'csc', 'security code', 'security-code'],
        holder: ['cc-name', 'cardholder', 'name on card', 'card-name'],
        billing_zip: ['postal-code', 'zip', 'postcode'],
        code: ['one-time-code', 'otp', 'totp', '2fa', 'verification', 'code', 'token'],
        phone: ['tel', 'phone', 'mobile'],
      };
      const used = new Set();
      const findElement = (field, selector) => {
        if (selector && typeof selector === 'string') {
          let el = null;
          try { el = document.querySelector(selector); } catch (_) { el = null; }
          if (el && isEditable(el) && !el.disabled && !el.readOnly) return el;
          return null;
        }
        const candidates = Array.from(document.querySelectorAll('input, textarea, select')).filter(el => !used.has(el) && isEditable(el) && isVisible(el));
        if (field === 'password') {
          const pw = candidates.find(el => (el.type || '').toLowerCase() === 'password');
          if (pw) return pw;
        }
        const hints = matchHeuristics[field] || [field];
        let best = null;
        let bestScore = 0;
        for (const el of candidates) {
          const ac = (el.getAttribute('autocomplete') || '').toLowerCase();
          const txt = labelText(el);
          let score = 0;
          for (let i = 0; i < hints.length; i++) {
            const h = hints[i];
            if (ac === h) score += 20;
            else if (ac.includes(h)) score += 10;
            if (txt.includes(h)) score += (hints.length - i);
          }
          if (field === 'username' && (el.type || '').toLowerCase() === 'password') score = 0;
          if (score > bestScore) { bestScore = score; best = el; }
        }
        return best;
      };
      const setNativeValue = (el, val) => {
        const tag = (el.tagName || '').toUpperCase();
        const proto = tag === 'TEXTAREA' ? HTMLTextAreaElement.prototype
                    : tag === 'SELECT' ? HTMLSelectElement.prototype
                    : HTMLInputElement.prototype;
        const desc = Object.getOwnPropertyDescriptor(proto, 'value');
        el.focus();
        if (desc && typeof desc.set === 'function') {
          desc.set.call(el, val);
        } else if (el.isContentEditable) {
          el.textContent = val;
        } else {
          el.value = val;
        }
        el.dispatchEvent(new Event('input', {bubbles: true, composed: true}));
        el.dispatchEvent(new Event('change', {bubbles: true, composed: true}));
        el.dispatchEvent(new Event('blur', {bubbles: true}));
      };

      const filledFields = [];
      const missingFields = [];
      const redactedRects = [];
      let lastForm = null;
      const dpr = window.devicePixelRatio || 1;
      // A GET submission puts the fields in the next URL, where the agent can read them. Judge
      // the method the browser will actually use: a submit button's formmethod overrides the
      // form's, and a form without a method submits GET (form.method is the normalized value).
      const declaredGet = node => (node.getAttribute('method') || node.getAttribute('formmethod') || '').toLowerCase() === 'get';
      const effectiveMethod = (form, submitter) => String(
        submitter && submitter.hasAttribute && submitter.hasAttribute('formmethod') ? submitter.formMethod : form.method,
      ).toLowerCase() || 'get';
      const submitters = form => Array.from(form.elements).filter(c => {
        const tag = (c.tagName || '').toUpperCase();
        const type = (c.getAttribute('type') || '').toLowerCase();
        return (tag === 'BUTTON' && (type === '' || type === 'submit')) || (tag === 'INPUT' && (type === 'submit' || type === 'image'));
      });
      const canGuard = typeof navigation !== 'undefined' && navigation && typeof navigation.addEventListener === 'function';
      const guarded = new Map(); // form -> secret elements
      const targets = [];
      for (const entry of (payload.entries || [])) {
        const el = findElement(entry.field, entry.selector || null);
        if (!el) {
          missingFields.push(entry.field);
          continue;
        }
        used.add(el);
        const form = el.form;
        if (entry.isSecret && form) {
          // Declared GET, on the form or any of its submit buttons: never safe.
          if (declaredGet(form) || submitters(form).some(declaredGet)) return {status:'unsafe_form'};
          const methods = [effectiveMethod(form, null), ...submitters(form).map(b => effectiveMethod(form, b))];
          if (methods.includes('get')) {
            // GET only by default: most such forms are submitted by the page's own script, but a
            // native submission must be stopped. Without the Navigation API that cannot be
            // guaranteed (form.submit() fires no submit event), so refuse.
            if (!canGuard) return {status:'unsafe_form'};
            if (!guarded.has(form)) guarded.set(form, []);
            guarded.get(form).push(el);
          }
        }
        targets.push([entry, el]);
      }
      if (guarded.size > 0) {
        const secretEls = Array.from(guarded.values()).flat();
        const leaks = raw => {
          let url;
          try { url = new URL(raw, location.href); } catch (_) { return false; }
          const values = secretEls.map(el => String(el.value || '')).filter(v => v.length > 0);
          const query = Array.from(url.searchParams.values());
          return values.some(v => query.includes(v) || (v.length >= 4 && (url.search + url.hash).includes(encodeURIComponent(v))));
        };
        // Bubbling on window runs after the page's own form handlers, so a page that handles
        // the submit itself (preventDefault) is left alone; a native GET submission is stopped.
        window.addEventListener('submit', e => {
          const form = e.target;
          if (!guarded.has(form) || e.defaultPrevented) return;
          if (effectiveMethod(form, e.submitter || null) === 'get') e.preventDefault();
        });
        // form.submit() and script navigations fire no submit event; stop any navigation whose
        // URL would carry a filled secret.
        navigation.addEventListener('navigate', e => {
          if (e.cancelable && e.destination && leaks(e.destination.url)) e.preventDefault();
        });
      }
      const secretFilled = [];
      for (const [entry, el] of targets) {
        setNativeValue(el, String(entry.value ?? ''));
        filledFields.push(entry.field);
        if (el.form) lastForm = el.form;
        if (entry.isSecret) {
          // Chromium saves form values with the history entry and puts them back on back,
          // forward and reload; autocomplete=off keeps a filled secret out of that saved state.
          el.setAttribute('autocomplete', 'off');
          secretFilled.push(el);
          el.setAttribute('data-taku-vault-masked', '1');
          const t = (el.type || '').toLowerCase();
          if (t !== 'password' && payload.maskVisual) {
            try { el.style.webkitTextSecurity = 'disc'; } catch (_) {}
          }
          const r = el.getBoundingClientRect();
          if (r.width > 0 && r.height > 0) {
            redactedRects.push({
              field: entry.field,
              x: Math.round(r.left * dpr),
              y: Math.round(r.top * dpr),
              width: Math.round(r.width * dpr),
              height: Math.round(r.height * dpr),
            });
          }
        }
      }
      if (secretFilled.length > 0) {
        // Leaving the page empties the filled secrets, so a copy kept by the back/forward cache
        // shows them no more than a reloaded one. A submission has already read the values by then.
        window.addEventListener('pagehide', () => {
          for (const el of secretFilled) {
            const tag = (el.tagName || '').toUpperCase();
            const proto = tag === 'TEXTAREA' ? HTMLTextAreaElement.prototype
                        : tag === 'SELECT' ? HTMLSelectElement.prototype
                        : HTMLInputElement.prototype;
            const desc = Object.getOwnPropertyDescriptor(proto, 'value');
            try {
              if (el.isContentEditable && tag !== 'INPUT' && tag !== 'TEXTAREA') el.textContent = '';
              else if (desc && typeof desc.set === 'function') desc.set.call(el, '');
              else el.value = '';
            } catch (_) {}
          }
        });
      }
      let submitted = false;
      if (payload.submit && filledFields.length > 0) {
        const scope = lastForm || document;
        const btn = scope.querySelector('button[type="submit"], input[type="submit"], button:not([type])');
        if (btn && typeof btn.click === 'function') {
          btn.click();
          submitted = true;
        } else if (lastForm) {
          try {
            if (typeof lastForm.requestSubmit === 'function') lastForm.requestSubmit();
            else lastForm.submit();
            submitted = true;
          } catch (_) {}
        }
      }
      return {status: 'ok', filledFields, missingFields, redactedRects, submitted, dpr};
    })()
""".trimIndent()
