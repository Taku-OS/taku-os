import { createStage } from './stage.js';
import { compact, t } from './strings.js';

const $ = (selector) => document.querySelector(selector);
const native = window.FigurineApp;
const reduceMotion = matchMedia('(prefers-reduced-motion: reduce)');

const ICONS = {
  reset: '<path d="M3 10a9 9 0 1 1 1 7M3 4v6h6"/>',
  full: '<path d="M8 4H4v4m12-4h4v4M8 20H4v-4m12 4h4v-4"/>',
  exit: '<path d="M9 3v6H3m18 0h-6V3M3 15h6v6m6 0v-6h6"/>',
  rotate: '<path d="M7 17C-1 15-1 7 12 7c12 0 14 10 1 10m3-3-3.5 3 3.5 3M8 9.5V5m4 4V4m4 5.5V5"/>',
  printer: '<path d="M6 9V3h12v6M6 17H3V9h18v8h-3M6 14h12v7H6zM17 11.5h1"/>',
  download: '<path d="M12 3v12m-5-5 5 5 5-5M4 15v5h16v-5"/>',
  close: '<path d="m6 6 12 12M18 6 6 18"/>',
  arrow: '<path d="M4 12h16m-7-7 7 7-7 7"/>',
  time: '<circle cx="12" cy="12" r="9.5"/><path d="M12 6.5v6l4 2.5"/>',
  layers: '<path d="m12 2 10 5.5L12 13 2 7.5zM2 12l10 5.5L22 12M2 16.5 12 22l10-5.5"/>',
  spool: '<circle cx="12" cy="12" r="9.3"/><circle cx="12" cy="12" r="3"/><path d="M12 2.7v6.3M12 15v6.3"/>',
  sparkle: '<path d="M10 4Q9 12 2 13q7 1 8 9 1-8 8-9-7-1-8-9ZM18 2v6m-3-3h6"/>',
  pause: '<path d="M8 5v14M16 5v14"/>',
  play: '<path d="M8 5v14l11-7z"/>',
  turn: '<path d="M12 3v18"/><path d="M18.5 9.3c2.2.7 3.5 1.6 3.5 2.7 0 2.2-4.5 4-10 4S2 14.2 2 12s4.5-4 10-4c.9 0 1.8 0 2.6.1"/><path d="m12.6 5.6 2.4 2.5-2.4 2.5"/>',
};
// Icons are the only markup the page writes; everything with words in it is built from text nodes.
function icon(name, size = 20) {
  const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
  for (const [key, value] of Object.entries({ class: 'icon', width: size, height: size, viewBox: '0 0 24 24', fill: 'none',
    stroke: 'currentColor', 'stroke-width': 1.85, 'stroke-linecap': 'round', 'stroke-linejoin': 'round', 'aria-hidden': 'true' })) {
    svg.setAttribute(key, value);
  }
  svg.innerHTML = ICONS[name];
  return svg;
}
function h(tag, props, ...children) {
  const node = document.createElement(tag);
  for (const [key, value] of Object.entries(props || {})) {
    if (key === 'text') node.textContent = value;
    else if (key === 'class') node.className = value;
    else if (key === 'data') Object.assign(node.dataset, value);
    else if (value === true) node.setAttribute(key, '');
    else if (value !== false && value != null) node.setAttribute(key, value);
  }
  node.append(...children.filter((child) => child != null && child !== false));
  return node;
}
// The shell names its words by key; they are filled in once, in the page's language.
document.documentElement.lang = t.htmlLang;
for (const node of document.querySelectorAll('[data-text]')) node.append(t[node.dataset.text]);
for (const node of document.querySelectorAll('[data-label]')) node.setAttribute('aria-label', t[node.dataset.label]);
for (const node of document.querySelectorAll('[data-tip]')) {
  node.setAttribute('aria-label', t[node.dataset.tip]);
  node.title = t[node.dataset.tip];
}
for (const node of document.querySelectorAll('[data-finish]')) node.append(t.finishes[node.dataset.finish]);
for (const node of document.querySelectorAll('[data-icon]')) {
  node.prepend(icon(node.dataset.icon, Number(node.dataset.size) || 20));
}

// The host keeps the one copy of the settings, shared with the Agent: height, base, finish, facing,
// their revision and the print estimate. The page shows them and asks the host to change them.
let settings = { revision: -1 };

const app = $('#app');
const stage = createStage($('#stage'));
// The build packages exactly one figurine next to the viewer.
const FIGURINE = '/figurine/';
let figurine = { title: '', reference: false };

let toastTimer = 0;
function toast(text, ms = 2600) {
  const node = $('#toast');
  node.textContent = text;
  node.classList.add('on');
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => node.classList.remove('on'), ms);
}

// ---------- Sheets: exactly one bottom surface is up at a time ----------
const sheets = { tray: $('#tray'), print: $('#printSheet') };
let current = 'tray';
let immersive = false;

function frameStage(snap = false) {
  const sheet = immersive ? 0 : sheets[current].offsetHeight;
  app.style.setProperty('--sheet', sheet + 'px');
  const top = immersive ? 0 : $('.appbar').getBoundingClientRect().bottom;
  stage.setFrame(top, immersive ? 0 : sheet + (current === 'tray' ? 58 : 14), snap);
}

function showSheet(name) {
  if (name === current) return;
  const out = sheets[current], into = sheets[name];
  current = name;
  out.classList.remove('up');
  out.inert = true;
  into.hidden = false;
  into.inert = false;
  // The outgoing sheet is out of the way before the next one starts to rise.
  requestAnimationFrame(() => {
    into.classList.add('up');
    frameStage();
  });
  app.dataset.sheet = name;
}

new ResizeObserver(() => frameStage()).observe(sheets.tray);
new ResizeObserver(() => frameStage()).observe(sheets.print);

function setImmersive(on) {
  immersive = on;
  native.setImmersive(on);
  app.classList.toggle('immersive', on);
  for (const sheet of Object.values(sheets)) sheet.inert = on || sheet !== sheets[current];
  closeCompare();
  frameStage();
}

// ---------- Customisation tray ----------
const heightInput = $('#height');
function renderSettings() {
  const e = settings.estimate;
  heightInput.value = settings.height;
  heightInput.style.setProperty('--fill', (settings.height - 60) / 90 * 100 + '%');
  heightInput.setAttribute('aria-valuetext', t.heightValue(settings.height));
  $('#mm').textContent = settings.height + ' mm';
  $('#dish').setAttribute('aria-checked', settings.dish);
  $('#dishState').textContent = settings.dish ? t.dishOn : t.dishOff;
  for (const button of document.querySelectorAll('.finish button')) {
    button.setAttribute('aria-checked', button.dataset.finish === settings.finish);
  }
  $('#grams').textContent = t.grams(e.grams);
  $('#minutes').textContent = t.duration(e.minutes);
  $('#layers').textContent = t.layers(e.layers);
}

// Shows settings the host saved. A change the page already shows can come back late from the host;
// an older revision never replaces a newer one.
function showSettings(next) {
  if (next.revision < settings.revision) return;
  settings = next;
  renderSettings();
  paintPrintSettings();
  stage.setHeight(settings.height);
  stage.setDish(settings.dish);
  stage.setFinish(settings.finish);
  stage.setFacing(settings.facing);
}

// The host validates and saves the change; the page then shows whatever it saved.
function change(fields) {
  const reply = JSON.parse(native.updateSettings(JSON.stringify(fields)));
  showSettings(reply.ok ? reply.result : reply.settings);
}

$('#dish').addEventListener('click', () => change({ dish: !settings.dish }));

let rulerUntil = 0;
heightInput.addEventListener('input', () => {
  rulerUntil = performance.now() + 1100;
  change({ height: Number(heightInput.value) });
});

for (const button of document.querySelectorAll('.finish button')) {
  button.addEventListener('click', () => change({ finish: button.dataset.finish }));
}

// A dimension line follows the figure while the height is being tuned.
const ruler = $('#ruler');
let rulerOn = false;
stage.setOnFrame((now) => {
  const show = now < rulerUntil;
  if (show !== rulerOn) {
    rulerOn = show;
    ruler.classList.toggle('on', show);
  }
  if (show) {
    const m = stage.measure();
    if (m) {
      const x = m.right + 88 < innerWidth ? m.right + 6 : Math.max(8, m.left - 84);
      ruler.style.transform = 'translate(' + x + 'px,' + m.top + 'px)';
      ruler.style.setProperty('--length', Math.max(10, m.bottom - m.top) + 'px');
      $('#rulerLabel').textContent = settings.height + ' mm';
    }
  }
  return false;
});

// ---------- Stage controls ----------
$('#resetView').addEventListener('click', () => stage.reset());
$('#stage').addEventListener('doubletap', () => stage.reset());
$('#fullscreen').addEventListener('click', () => setImmersive(true));
$('#exitFull').addEventListener('click', () => setImmersive(false));

const compare = $('#compare'), refCard = $('#refCard');
function closeCompare() {
  app.classList.remove('comparing', 'focusRef');
  compare.setAttribute('aria-pressed', 'false');
}
compare.addEventListener('click', () => {
  const on = !app.classList.contains('comparing');
  if (!on) return closeCompare();
  app.classList.add('comparing');
  compare.setAttribute('aria-pressed', 'true');
});
// The reference photo grows from its corner into the stage strip, then shrinks back on the same path.
refCard.addEventListener('click', () => {
  if (!app.classList.contains('focusRef')) {
    const top = $('.appbar').getBoundingClientRect().bottom, bottom = innerHeight - sheets[current].offsetHeight - 58;
    const scale = Math.min(innerWidth * 0.84, 380, (bottom - top - 16) * refCard.offsetWidth / refCard.offsetHeight)
      / refCard.offsetWidth;
    refCard.style.setProperty('--focus-s', scale);
    // The card scales from its top-right corner, so its left edge moves by the width it gains.
    const width = refCard.offsetWidth;
    refCard.style.setProperty('--focus-x', (innerWidth - width * scale) / 2 - (refCard.offsetLeft + width - width * scale) + 'px');
    refCard.style.setProperty('--focus-y', top + (bottom - top - refCard.offsetHeight * scale) / 2 - refCard.offsetTop + 'px');
  }
  app.classList.toggle('focusRef');
});

// ---------- STL export ----------
const exporting = new Set();

function busy(button, label) {
  if (!button) return () => {};
  const content = [...button.childNodes];
  button.disabled = true;
  button.classList.add('working');
  button.replaceChildren(h('span', { class: 'spinner', 'aria-hidden': 'true' }), label);
  return () => {
    button.disabled = false;
    button.classList.remove('working');
    button.replaceChildren(...content);
  };
}

// The host reports why a save failed by code; the page words it.
function stlError({ error, limit, message }) {
  if (error === 'too_large') return t.stlTooLarge(compact(limit));
  if (error === 'incomplete') return t.stlIncomplete;
  if (error === 'build') return t.stlFailed(message);
  if (error === 'busy') return t.stlBusy;
  return t.stlSaveFailed;
}

let releaseExport = null;
function exportStl(button) {
  if (releaseExport) return;
  releaseExport = busy(button, t.exporting);
  native.exportStl();
}
$('#export').addEventListener('click', (event) => exportStl(event.currentTarget));

// The host asks the page to triangulate locally, from the settings the export started with, and
// streams the bytes into Downloads/Taku3D.
function streamStl({ token, triangleLimit, height, dish }) {
  if (exporting.has(token)) return;
  exporting.add(token);
  setTimeout(() => {
    try {
      const view = stage.exportStl({ height, dish }, triangleLimit);
      const bytes = new Uint8Array(view.buffer, view.byteOffset, view.byteLength);
      const step = 3 * 1024 * 256;
      for (let at = 0; at < bytes.length; at += step) {
        const part = bytes.subarray(at, Math.min(bytes.length, at + step));
        let binary = '';
        for (let i = 0; i < part.length; i += 0x8000) {
          binary += String.fromCharCode.apply(null, part.subarray(i, i + 0x8000));
        }
        if (!native.stlChunk(token, btoa(binary))) throw new Error(t.saveInterrupted);
      }
      native.stlEnd(token, bytes.length);
    } catch (error) {
      native.stlFailed(token, error.code || 'build', String(error.message || error));
    } finally {
      exporting.delete(token);
    }
  }, 30);
}

// ---------- Print sheet ----------
const print = { phase: 'idle', progress: 0, paused: false, last: 0, raf: 0, ms: 13000 };
const printBody = $('#printBody');
const base = () => (settings.dish ? t.withBase : t.noBase);
const summary = () => figurine.title + ' · ' + settings.height + ' mm · ' + base();
const printingTitle = () => (print.paused ? t.paused : t.printing);
const pauseLabel = () => [icon(print.paused ? 'play' : 'pause', 18), h('span', { text: print.paused ? t.resume : t.pause })];
const buttonRow = (...children) => h('div', { class: 'buttons' }, ...children);
const act = (name, kind, ...children) => h('button', { class: kind, data: { act: name } }, ...children);

// Builds the print sheet for the phase it enters. The words that depend on the settings are left
// empty and filled in by paintPrintSettings, which runs again whenever the settings change.
function renderPrint() {
  printBody.dataset.phase = print.phase;
  if (print.phase === 'confirm') {
    const row = (term, id, text) => h('div', null, h('dt', { text: term }), h('dd', { id, text }));
    printBody.replaceChildren(
      h('h2', { text: t.print }),
      h('dl', { class: 'bill' },
        row(t.piece, null, figurine.title),
        row(t.size, 'billSize'),
        row(t.finish, 'billFinish'),
        row(t.filament, 'billFilament'),
        row(t.time, 'billTime')),
      buttonRow(act('back', 'quiet', t.back), act('start', 'primary', icon('printer'), t.startPrint)));
  } else if (print.phase === 'printing') {
    printBody.replaceChildren(
      h('div', null, h('h2', { id: 'printTitle', text: printingTitle() }), h('p', { class: 'sub', id: 'printSummary' })),
      h('div', { class: 'meter' }, h('strong', { id: 'percent', text: '0%' }), h('span', { id: 'layer' })),
      h('div', { class: 'track' }, h('i', { id: 'trackFill' })),
      h('p', { class: 'remain', id: 'remain' }),
      buttonRow(act('pause', 'quiet', ...pauseLabel()), act('finish', 'primary', t.skipToEnd, icon('arrow'))));
  } else if (print.phase === 'done') {
    printBody.replaceChildren(
      h('div', { class: 'reward' },
        h('span', { class: 'badge' }, icon('sparkle', 22)),
        h('h2', { text: t.printDone }),
        h('p', { class: 'sub', id: 'doneSummary' })),
      buttonRow(act('again', 'quiet', t.keepEditing), act('download', 'primary', icon('download'), t.downloadStl)));
  }
  paintPrintSettings();
}

// The settings can change under any phase, the Agent's changes included: this rewrites only the
// words that depend on them, so progress, pause and a running download keep their state.
function paintPrintSettings() {
  const e = settings.estimate;
  if (print.phase === 'confirm') {
    $('#billSize').textContent = settings.height + ' mm · ' + base();
    $('#billFinish').textContent = t.finishes[settings.finish];
    $('#billFilament').textContent = e.grams + ' g';
    $('#billTime').textContent = t.duration(e.minutes);
  } else if (print.phase === 'printing') {
    $('#printSummary').textContent = summary();
    paintPrint();
  } else if (print.phase === 'done') {
    $('#doneSummary').textContent = settings.height + ' mm · ' + t.finishes[settings.finish] + ' · '
      + base() + ' · ' + e.grams + ' g';
  }
}

function paintPrint() {
  const e = settings.estimate, p = print.progress;
  const percent = $('#percent');
  if (!percent) return;
  percent.textContent = Math.floor(p * 100) + '%';
  $('#layer').textContent = t.layer(Math.max(1, Math.ceil(e.layers * p)), e.layers);
  $('#trackFill').style.transform = 'scaleX(' + p + ')';
  $('#remain').textContent = t.remaining(t.duration(Math.max(1, Math.round(e.minutes * (1 - p)))));
}

function tick(now) {
  if (print.phase !== 'printing' || print.paused) return;
  print.progress = Math.min(1, print.progress + Math.max(0, now - print.last) / print.ms);
  print.last = now;
  stage.setPrint(print.progress);
  paintPrint();
  if (print.progress >= 1) return finishPrint(true);
  print.raf = requestAnimationFrame(tick);
}

function openPrint() {
  print.phase = 'confirm';
  renderPrint();
  showSheet('print');
}

function startPrint() {
  Object.assign(print, { phase: 'printing', progress: 0, paused: false, last: performance.now() });
  closeCompare();
  stage.reset();
  stage.setPrint(0);
  renderPrint();
  cancelAnimationFrame(print.raf);
  print.raf = requestAnimationFrame(tick);
}

function finishPrint(celebrate) {
  cancelAnimationFrame(print.raf);
  print.phase = 'done';
  print.progress = 1;
  stage.setPrint(-1);
  renderPrint();
  if (celebrate) confetti();
}

function stopPrint() {
  cancelAnimationFrame(print.raf);
  print.phase = 'idle';
  stage.setPrint(-1);
  showSheet('tray');
}

printBody.addEventListener('click', (event) => {
  const button = event.target.closest('button[data-act]');
  if (!button) return;
  switch (button.dataset.act) {
    case 'back': case 'again': stopPrint(); break;
    case 'start': startPrint(); break;
    case 'finish': finishPrint(true); break;
    case 'download': exportStl(button); break;
    case 'pause':
      print.paused = !print.paused;
      button.replaceChildren(...pauseLabel());
      $('#printTitle').textContent = printingTitle();
      if (!print.paused) {
        print.last = performance.now();
        print.raf = requestAnimationFrame(tick);
      }
      paintPrint();
      break;
  }
});
$('#print').addEventListener('click', openPrint);

function confetti() {
  if (reduceMotion.matches) return;
  const box = $('#confetti'), w = box.clientWidth, h = box.clientHeight;
  const colors = ['#ff7c44', '#ffca36', '#ee7386', '#98c388', '#b691fd', '#fffaf3'];
  for (let i = 0; i < 44; i++) {
    const piece = document.createElement('i');
    piece.style.background = colors[i % colors.length];
    box.append(piece);
    const life = 1300 + Math.random() * 1000, x = w * 0.5, y = h * 0.5;
    const dx = w * (Math.random() - 0.5) * 1.35, up = h * (0.17 + 0.46 * Math.random());
    piece.animate([
      { transform: 'translate(' + x + 'px,' + y + 'px)' },
      { transform: 'translate(' + (x + dx * 0.6) + 'px,' + (y - up) + 'px) rotate(290deg)', offset: 0.34, opacity: 1 },
      { transform: 'translate(' + (x + dx) + 'px,' + h + 'px) rotate(800deg)', opacity: 0 },
    ], { duration: life, easing: 'ease-out' }).onfinish = () => piece.remove();
  }
}

// ---------- Facing ----------
// Generated models face different ways; a quarter turn sets the front, and the host keeps it.
$('#turn').addEventListener('click', () => change({ facing: (settings.facing + 1) % 4 }));

// ---------- Loading the packaged figurine ----------
function present() {
  document.title = figurine.title;
  $('#title').textContent = figurine.title;
  app.classList.toggle('noReference', !figurine.reference);
  if (!figurine.reference) return;
  const reference = FIGURINE + 'reference.jpg';
  $('#refImage').src = reference;
  $('#refImage').alt = t.referenceAlt(figurine.title);
  $('#compareThumb').src = reference;
}

async function load() {
  try {
    const response = await fetch(FIGURINE + 'figurine.json');
    if (!response.ok) throw new Error('HTTP ' + response.status);
    figurine = await response.json();
    present();
    await stage.load(FIGURINE + 'model.glb', settings.facing);
  } catch {
    $('#loadText').textContent = t.loadFailed;
    native.ready(false);
    return;
  }
  // The settings may have changed while the model loaded.
  showSettings(JSON.parse(native.settings()));
  stage.reveal();
  app.classList.remove('loading');
  native.ready(true);
}

// ---------- Host bridge (called by MainActivity) ----------
window.TakuFigurineHost = {
  insets(top, right, bottom, left) {
    const r = devicePixelRatio || 1, style = document.documentElement.style;
    style.setProperty('--safe-top', top / r + 'px');
    style.setProperty('--safe-right', right / r + 'px');
    style.setProperty('--safe-bottom', bottom / r + 'px');
    style.setProperty('--safe-left', left / r + 'px');
    frameStage(true);
  },
  setForeground(on) { stage.setRunning(!!on); },
  settings(next) { showSettings(next); },
  buildStl(request) { streamStl(request); },
  stlSaved(result) {
    if (releaseExport) {
      releaseExport();
      releaseExport = null;
    }
    if (result.ok) toast(t.stlSaved(result.name), 3600);
    else toast(stlError(result), 3200);
  },
  back() {
    if (app.classList.contains('focusRef')) { app.classList.remove('focusRef'); return true; }
    if (app.classList.contains('comparing')) { closeCompare(); return true; }
    if (immersive) { setImmersive(false); return true; }
    if (current === 'print') { stopPrint(); return true; }
    return false;
  },
};

document.addEventListener('keydown', (event) => {
  if (event.key === 'Escape') window.TakuFigurineHost.back();
});

showSettings(JSON.parse(native.settings()));
sheets.tray.classList.add('up');
app.dataset.sheet = 'tray';
frameStage(true);
load();
