package org.agentos.live.panel

/**
 * The two pages a live panel is drawn in.
 *
 * [PAGE] shows a draft. The model's fragment never runs there: the page admits a short list of elements and
 * attributes, loads nothing from anywhere, and only its own script may execute. It only reports readiness.
 *
 * [built] shows a panel that was made to work. There the model's script does run, so that page is given no way to
 * speak to the phone at all, and still loads nothing.
 */
internal object DraftShell {
    /**
     * Light roles from system/design-system/generated/tokens.css, inlined for the offline CSP.
     * Only this compact part goes to the model. Both pages add the same control details below.
     */
    const val STYLE = """:root{--bg:#f1f1f3;--card:#ffffffeb;--fg:#000000eb;--muted:#000000a3;--line:#00000014;--brand:#ff5a1f;--green:#64ce74;--r:24px}
*{box-sizing:border-box}body{margin:0;padding:0 16px 16px;font:14px/1.4 "Hanken Grotesk","Noto Sans SC",system-ui;color:var(--fg)}
.card,.col,.row,.item{display:flex;gap:8px}.card,.col{flex-direction:column}.card{background:var(--card);border-radius:var(--r);padding:12px;gap:12px}
.row,.item{flex-direction:row;align-items:center}.item{gap:12px;padding:16px 0;font-size:16px;line-height:24px}.grow{flex:1;min-width:0}
.muted{color:var(--muted)}.title{font-size:20px;font-weight:600;line-height:1.2}.big{font:48px/1.2 "Space Grotesk",system-ui;letter-spacing:-2px;font-variant-numeric:tabular-nums}
.inset{background:#0000000f;border-radius:16px;padding:12px}.divider{height:1px;background:var(--line)}
p,h1,h2,h3,h4{margin:0}small,.tag{font-size:12px;line-height:1.3}.tag{background:#0000000a;border-radius:4px;padding:2px 4px;color:var(--muted)}
button,input{font:inherit;font-size:16px;line-height:24px;border:0;color:inherit;background:var(--line);border-radius:99px;padding:12px 16px;min-width:0}
button{font-weight:500;padding:8px 12px}button.primary{background:#1b1b1b;color:white}
input:is([type=checkbox],[type=radio]){padding:0;vertical-align:middle;width:24px;height:24px}input.switch{width:40px}
.inset:not(.row,.col)>.bar{margin:8px 0}.bar{height:8px;overflow:hidden;border-radius:99px;background:var(--line)}.bar>i{display:block;height:100%;border-radius:inherit;background:var(--green)}"""

    /** The name the page calls the phone by. */
    const val HOST = "TakuDraftHost"

    private const val SCRIPT = """
const TAGS = new Set(['DIV','SPAN','P','B','STRONG','I','EM','U','S','SMALL','BR','HR','H1','H2','H3','H4','UL','OL','LI','LABEL','INPUT','BUTTON','TABLE','THEAD','TBODY','TR','TD','TH']);
const ATTRS = new Set(['id','class','style','data-reply','data-title','type','checked','value','placeholder','min','max','step','disabled','colspan','rowspan']);
const INPUTS = new Set(['checkbox','radio','text','number','range']);
// Reject CSS escapes and comments too, so they cannot disguise resource functions.
const unsafeStyle = /\\|\/\*|(?:url|image-set)\s*\(|expression|@import|position\s*:\s*(fixed|absolute|sticky)|-webkit-|behavior/i;
const stage = document.getElementById('stage');
function admit(node) {
  for (const el of Array.from(node.children)) {
    if (!TAGS.has(el.tagName) || el.tagName === 'INPUT' && !INPUTS.has((el.getAttribute('type') || 'text').toLowerCase())) { el.remove(); continue; }
    for (const a of Array.from(el.attributes)) {
      const name = a.name.toLowerCase();
      if (!ATTRS.has(name) || name === 'style' && unsafeStyle.test(a.value) ||
          name === 'class' && /\btaku-/.test(a.value)) el.removeAttribute(a.name);
    }
    admit(el);
  }
}
const reduced = matchMedia('(prefers-reduced-motion: reduce)');
const spring = 'cubic-bezier(.2,.85,.3,1.08)';
function rise(el, delay = 0) {
  if (!reduced.matches && document.visibilityState === 'visible') {
    el.animate([{opacity: .85, translate: '0 4px'}, {translate: '0 0'}],
      {duration: 300, easing: spring, delay, fill: 'backwards'});
  }
}

// Keys belong to the whole fragment. A rewrite can wrap an existing row in a new section.
function morph(fragment) {
  const keys = new Map(Array.from(stage.querySelectorAll('[id]'), el => [el.id, el]));
  function patch(parent, source, entering) {
    let cursor = parent.firstChild;
    for (const next of source.childNodes) {
      let node = next.id ? keys.get(next.id) : cursor;
      const fresh = !node || node.nodeName !== next.nodeName || node.id !== next.id;
      if (fresh) node = next.cloneNode(false);
      if (next.id) keys.delete(next.id);
      if (node !== cursor) parent.insertBefore(node, cursor);
      if (next.nodeType === 1) {
        if (!fresh) {
          if (node.getAttributeNames().join() !== next.getAttributeNames().join()) {
            for (const name of node.getAttributeNames()) node.removeAttribute(name);
          }
          for (const {name, value} of next.attributes) {
            if (node.getAttribute(name) !== value) node.setAttribute(name, value);
          }
        }
        if (node.tagName === 'INPUT') {
          if (node.value !== next.value) node.value = next.value;
          if (node.checked !== next.checked) node.checked = next.checked;
        }
        patch(node, next, entering || fresh);
        if (fresh && !entering) {
          rise(node);
          if (node.parentNode === stage) {
            Array.from(node.children).forEach((child, i) => rise(child, Math.min(i, 5) * 32));
          }
        }
      } else if (node.data !== next.data) node.data = next.data;
      cursor = node.nextSibling;
    }
    while (cursor) { const rest = cursor.nextSibling; cursor.remove(); cursor = rest; }
  }
  patch(stage, fragment, false);
}

// Keep the card in natural flow even when an offscreen WebView stops advancing animations.
let previous = '';
const Draft = {
  render(html, writing, building) {
    const changed = html !== previous;
    if (changed) {
      const sheet = document.createElement('template');
      sheet.innerHTML = html;
      admit(sheet.content);
      morph(sheet.content);
      previous = html;
    }
    document.body.classList.toggle('writing', !!writing);
    document.body.classList.toggle('building', !!building);
  },
};
window.Draft = Draft;
try { window.$HOST.post('ready'); } catch (e) {}
"""

    /** The panel stands on the wallpaper of its page, like every other panel. */
    private const val ON_PAGE = """
html,body{background:transparent}
.card,body.writing .taku-frame>#stage:empty{backdrop-filter:blur(4px)}
.card{overflow-wrap:anywhere}
.tag{align-self:flex-start}
.item,button,input{letter-spacing:-.01em}
.item+.item,.col>label:has(>input[type=checkbox])+label:has(>input[type=checkbox]){box-shadow:0 -1px var(--line)}
.col:has(>.item),.col:has(>label>input[type=checkbox]){gap:0}
:where(label:has(>input[type=checkbox]):not(.row,.item)){
  display:flex;align-items:center;gap:12px;padding:16px 0;font-size:16px;line-height:24px;letter-spacing:-.01em
}
button{position:relative;touch-action:manipulation;-webkit-tap-highlight-color:transparent}
button::after{content:"";position:absolute;inset:-4px 0}
button:enabled:active{opacity:.8}
button:disabled{background:#0000000a;color:#0000005c}
input{max-width:100%;margin:0;accent-color:#1b1b1b}
input::placeholder{color:#0000005c}
input:disabled{opacity:.4}
input[type=range]{padding:0;height:48px}
input[type=checkbox],input[type=radio]{flex:none}
input[type=checkbox]{appearance:none;display:inline-grid;place-items:center;border:2px solid #0000007a;border-radius:6px;background:none}
input[type=checkbox]:checked{border:none;background:var(--fg)}
input[type=checkbox]:checked::before{
  content:"";width:6px;height:12px;border:solid white;border-width:0 2px 2px 0;transform:translateY(-2px) rotate(45deg)
}
input[type=checkbox]:disabled:where(:not(:checked,.switch)){border:none;background:var(--line);opacity:1}
input[type=checkbox]:disabled:where(:not(:checked,.switch))::before{content:"";width:12px;height:2px;background:#0000003d}
input[type=checkbox].switch{display:inline-flex;align-items:center;padding:4px;border:none;background:var(--line);border-radius:99px}
input[type=checkbox].switch::before{content:"";width:16px;height:16px;border:none;border-radius:50%;background:white;transform:none}
input[type=checkbox].switch:checked{background:var(--brand)}
input[type=checkbox].switch:checked::before{background:#1b1b1b;transform:translateX(16px)}
input.switch:disabled{opacity:.36}
@keyframes taku-sheen{to{background-position:0%}}
@media(prefers-reduced-motion:no-preference){
  button{transition:opacity .16s}
  input.switch::before{transition:transform .22s cubic-bezier(.2,.85,.3,1.08)}
}
"""

    private const val CHROME = ON_PAGE + """
.taku-frame{position:relative}
.taku-frame>#stage{min-height:24px;position:relative;isolation:isolate;user-select:none;-webkit-tap-highlight-color:transparent}
.taku-frame>#stage>.card:not(.row)>*{flex-shrink:0}
#stage :is(input,button){opacity:.72}
body.writing .taku-frame>#stage:empty{
  border-radius:var(--r);height:164px;background:var(--card)
}
body.writing .taku-frame>#stage:empty::before{
  content:"";position:absolute;inset:56px 12px;border-radius:16px;background:#0000000f
}
body.writing .taku-frame>#stage:empty::after{
  content:"";position:absolute;left:12px;top:20px;width:44%;height:16px;border-radius:8px;
  background:var(--line);box-shadow:0 108px var(--line)
}
@media(prefers-reduced-motion:no-preference){
  body:is(.writing,.building) .taku-frame::after{
    content:"";position:absolute;inset:0;border-radius:var(--r);pointer-events:none;
    background:linear-gradient(105deg,transparent 35%,var(--card),transparent 65%) 100%/300% 100%;
    opacity:.55;animation:taku-sheen 1.6s ease-in-out infinite
  }
}
"""

    private const val FINISHED = ON_PAGE + """
*{user-select:none;-webkit-user-select:none;-webkit-touch-callout:none}
#panel{position:relative}
body.taku-busy #panel::after{
  content:"";position:absolute;inset:0;border-radius:inherit;pointer-events:none;
  box-shadow:inset 0 0 0 2px color-mix(in srgb,var(--brand) 30%,transparent);
  background:linear-gradient(105deg,transparent 38%,var(--card),transparent 62%) 100%/300% 100%;opacity:.5
}
body>.taku-ring{
  pointer-events:none;position:fixed;z-index:2147483647;
  outline:2px solid var(--brand);outline-offset:2px
}
body>.taku-ring>span{
  position:fixed;white-space:nowrap;max-width:94vw;overflow:hidden;text-overflow:ellipsis;
  background:var(--fg);color:var(--card);border-radius:99px;padding:5px 12px;font-size:13px
}
body.taku-writing>.taku-ring{
  background:linear-gradient(105deg,transparent 30%,color-mix(in srgb,var(--brand) 28%,transparent) 45%,
    color-mix(in srgb,var(--card) 46%,transparent) 52%,transparent 70%) 100%/300% 100%
}
@media(prefers-reduced-motion:no-preference){
  body>.taku-ring{animation:taku-ring .22s cubic-bezier(.2,.85,.3,1.08)}
  body>.taku-ring>span{animation:taku-label .22s ease-out}
  body.taku-writing>.taku-ring{animation:taku-sheen 1.1s ease-in-out infinite}
  body.taku-busy #panel::after{animation:taku-sheen 1.6s ease-in-out infinite}
}
@keyframes taku-ring{from{outline-offset:8px;opacity:.3}}
@keyframes taku-label{from{translate:0 5px;opacity:0}}
"""

    val PAGE: String =
        "<!doctype html><html><head><meta charset=\"utf-8\">" +
            "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1,user-scalable=no\">" +
            "<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; style-src 'unsafe-inline'; script-src 'nonce-taku'\">" +
            "<style>$STYLE$CHROME</style></head><body>" +
            "<div class=\"taku-frame\"><div id=\"stage\" inert></div></div>" +
            "<script nonce=\"taku\">$SCRIPT</script></body></html>"

    /** The page of a panel that works. [fragment] ends with the script that runs it. */
    fun built(fragment: String): String =
        "<!doctype html><html><head><meta charset=\"utf-8\">" +
            "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1,user-scalable=no\">" +
            "<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'\">" +
            "<style>$STYLE$FINISHED</style></head><body>$fragment</body></html>"

    // Invoked only from native code. These run in the panel's realm and have no authority there.
    const val CLEAR = """(() => { try { document.querySelector('body>.taku-ring')?.remove(); } catch {} })()"""

    fun updating(writing: Boolean, whole: Boolean) = """
(() => { try {
  document.body.classList.toggle('taku-writing', $writing);
  document.body.classList.toggle('taku-busy', $whole);
} catch {} })()
"""

    // The overlay lives outside #panel. It never changes the selected HTML, even for inputs or nested selections.
    const val MAX_RESULT = DraftHtml.MAX_SELECTED * 6 + 512

    fun point(x: Float, y: Float) = """
(() => {
  try {
    const root = document.getElementById('panel'), hit = document.elementFromPoint($x, $y);
    if (!root || !hit || !root.contains(hit) || hit === root && root.childElementCount) return '';
    const keyed = hit.closest('[id]');
    const el = keyed && keyed !== root ? keyed : hit;
    const text = el.textContent.trim().replace(/\s+/g, ' ').slice(0, 10);
    const label = el.matches('button') ? (text ? '按钮「' + text + '」' : '按钮') :
      el.matches('.title,h1,h2,h3,h4') ? '标题' :
      el.matches('input[type=checkbox]') ? '复选框' :
      el.matches('input[type=range]') ? '滑块' :
      el.matches('input,textarea') ? '输入框' :
      el.matches('li,.item,label,tr') ? '列表项' :
      el.matches('.bar,.bar>i') ? '进度条' :
      /^\d+:\d+/.test(text) ? '时间' : /^\d+$/.test(text) ? '数值' :
      el.matches('.row,.col') ? '内容区' : text || '面板';
    const {left,top,width,height} = el.getBoundingClientRect();
    const result = JSON.stringify({html:el.outerHTML.slice(0, ${DraftHtml.MAX_SELECTED}),label,rect:[left,top,width,height]});
    if (typeof result !== 'string' || result.length > $MAX_RESULT) return '';

    const ring = document.createElement('div'), tag = document.createElement('span');
    ring.className = 'taku-ring';
    ring.setAttribute('aria-hidden','true');
    tag.textContent = label;
    ring.append(tag);
    document.body.append(ring);
    let last;
    function follow() {
      try {
        if (!ring.isConnected) return;
        if (!el.isConnected) { ring.remove(); return; }
        const r = el.getBoundingClientRect();
        ring.hidden = r.bottom <= 0 || r.top >= innerHeight || !r.width || !r.height;
        const bounds = [r.left,r.top,r.width,r.height,innerWidth,innerHeight].join();
        if (!ring.hidden && bounds !== last) {
          last = bounds;
          const w = tag.offsetWidth, h = tag.offsetHeight;
          Object.assign(ring.style, {left:r.left+'px',top:r.top+'px',width:r.width+'px',height:r.height+'px',
            borderRadius:getComputedStyle(el).borderRadius});
          tag.style.left = Math.max(4, Math.min(innerWidth-w-4, r.left+(r.width-w)/2))+'px';
          tag.style.top = (r.top >= h+12 ? r.top-h-9 : Math.min(innerHeight-h-4,r.bottom+9))+'px';
        }
        requestAnimationFrame(follow);
      } catch { ring.remove(); }
    }
    follow();
    return result;
  } catch { return ''; }
})()
"""

    // Both arguments are JSON-quoted fragments. Validate the entire match before touching live nodes.
    fun patch(oldJson: String, newJson: String) = """
(() => {
  try {
    function parse(html) {
      const sheet = document.createElement('template');
      sheet.innerHTML = html;
      return Array.from(sheet.content.querySelectorAll('*'));
    }
    const before = parse($oldJson), after = parse($newJson);
    if (!after.length || before.length !== after.length) return false;
    const edits = [], seen = new Set();
    for (let i = 0; i < after.length; i++) {
      const a = before[i], b = after[i];
      if (a.id !== b.id || a.tagName !== b.tagName ||
          before.indexOf(a.parentElement) !== after.indexOf(b.parentElement)) return false;
      if (!b.id) continue;
      const live = document.getElementById(b.id);
      if (!live || live.tagName !== b.tagName || seen.has(b.id)) return false;
      seen.add(b.id);
      edits.push([a,b,live]);
    }
    // Each direct text run belongs to the gap before, between or after element children.
    function gaps(el) {
      const runs = [[]];
      for (const node of el.childNodes) {
        if (node.nodeType === 1) runs.push([]);
        if (node.nodeType === 3) runs[runs.length-1].push(node);
      }
      return runs;
    }
    const value = nodes => nodes.map(n => n.data).join('');
    for (const [a,b,live] of edits) {
      let changed = false;
      for (const name of new Set([...a.getAttributeNames(), ...b.getAttributeNames()])) {
        const next = b.getAttribute(name);
        if (a.getAttribute(name) === next) continue;
        if (next === null) live.removeAttribute(name);
        else live.setAttribute(name,next);
        changed = true;
      }
      const old = gaps(a), current = gaps(live);
      gaps(b).forEach((nodes,i) => {
        const next = value(nodes);
        if (value(old[i]) === next) return;
        for (const node of current[i] || []) node.remove();
        if (next) live.insertBefore(document.createTextNode(next),live.children[i] || null);
        changed = true;
      });
      if (changed && !matchMedia('(prefers-reduced-motion: reduce)').matches)
        live.animate([{opacity:.55},{}],{duration:220,easing:'ease-out'});
    }
    return true;
  } catch { return false; }
})()
"""
}
