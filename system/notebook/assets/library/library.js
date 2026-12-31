'use strict';

const root = document.documentElement;
const screen = document.querySelector('#screen');
const sheet = document.querySelector('#sheet');
const status = document.querySelector('#status');
const pageSize = 20;
const batchLimit = 50;
const homePage = () => ({name: 'home', value: '', scroll: 0});
const folderIcons = new Map([
  ['restaurants', 'restaurant'],
  ['open-source', 'code'],
  ['wishlist', 'shopping-cart'],
  ['watch-later', 'video'],
  ['places-to-go', 'locate'],
  ['photo-studies', 'photos'],
  ['weekend-recipes', 'restaurant'],
  ['design-notes', 'edit'],
]);
let entries = [];
let entriesById = new Map();
let groups = new Map();
let page = homePage();
let history = [];
let loaded = false;
let error = '';
let queryTimer;
let queryRequest = 0;
let matching = null;
let searchError = '';
let selected = null;
let pendingMutation = '';
let poseRequest = 0;
let sheetReturn;
let scrollTimer;
let statusTimer;
let settingsModel = null;
let libraryLanguage = globalThis.navigator?.language || 'en';
const local = (en, zh) => libraryLanguage.startsWith('zh') ? zh : en;
const listLabel = list => {
  const defaults = {
    'inbox': ['Temporary', '待整理'], 'places-to-go': ['Places to Go', '想去的地方'],
    restaurants: ['Restaurant', '餐厅'], 'open-source': ['Open Source', '开源项目'],
    wishlist: ['Wish List', '心愿清单'], 'watch-later': ['Watch Later', '稍后观看'],
    'photo-studies': ['Photo Studies', '摄影参考'], 'weekend-recipes': ['Weekend Recipes', '周末食谱'],
    'design-notes': ['Design Notes', '设计灵感'],
  };
  const pair = defaults[list.id];
  return pair && pair[0] === list.name ? local(...pair) : list.name;
};

const esc = value => String(value ?? '').replace(/[&<>"']/g, c =>
  ({'&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'}[c]));
const icon = (name, size = 18) =>
  `<svg class="icon" aria-hidden="true" focusable="false" width="${size}" height="${size}"><use href="#icon-${name}"></use></svg>`;
const button = (label, action, value = '', css = '') =>
  `<button type="button" class="${css}" data-action="${action}" data-value="${esc(value)}">${label}</button>`;
const iconButton = (action, value, glyph, label) =>
  `<button type="button" class="control" data-action="${action}" data-value="${esc(value)}" aria-label="${esc(label)}" title="${esc(label)}">${icon(glyph)}</button>`;
const asset = (entry, size) => `image/${size}/${entry.id}`;
const image = (entry, size, alt = '') => entry.hasImage === false ? icon('saved-line') :
  `<img src="${asset(entry, size)}" alt="${esc(alt)}" ${size === 'thumb' ? 'loading="lazy"' : ''}>`;
const count = (n, unit) => `${n} ${unit}${n === 1 ? '' : 's'}`;
const date = time => new Date(time).toLocaleDateString(local('en-US', 'zh-CN'), {month: 'short', day: 'numeric'});
const kind = 'Screenshot';
const sourceByline = entry => entry.sourceHandle ? `${entry.source} · @${entry.sourceHandle}` : entry.source;
const sourceLine = entry => {
  const type = entry.hasImage === false ? local('Note', '文字笔记') : local(kind, '截图');
  const source = sourceByline(entry);
  return !source || source === type || (entry.hasImage === false && source === 'Note') ? type : `${source} · ${type}`;
};
const flow = (title, markup, action = '', footer = '') => {
  const heading = title ? `<h1>${esc(title)}</h1>` : '<span></span>';
  const bar = selected
    ? `<header class="bar"><span></span><span id="selection-count" role="status">${selected.size} selected</span>
      ${button('Done', 'cancel-select', '', 'button')}</header>`
    : `<header class="bar">${iconButton('back', '', 'arrow-left', 'Back')}${heading}${action || '<span></span>'}</header>`;
  return bar + `<main id="flow" tabindex="-1">${markup}</main>`
    + (footer ? `<div class="footer">${footer}</div>` : '');
};
// The design system has no empty state; this composes its type, icon and button.
const empty = (label, description = '', action = '') =>
  `<div class="empty">${icon('saved-line', 24)}<h2>${esc(label)}</h2>${description ? `<p>${esc(description)}</p>` : ''}${action}</div>`;
function groupSavedItems(lists) {
  groups = new Map(lists.map(list => [list.id, {...list, entries: []}]));
  for (const entry of entries) {
    if (!entry.filingPending) groups.get(entry.listId)?.entries.push(entry);
  }
}

const paper = (entry, css) => `<span class="paper ${css}">${entry.hasImage === false
  ? `<span>${esc(entry.title)}</span>` : image(entry, 'cover')}</span>`;

function folder(list) {
  const [front, rear] = list.entries;
  const papers = (rear ? paper(rear, 'rear') : '') + (front ? paper(front, 'front') : '');
  return button(`${papers}<span class="pocket"></span>
    ${icon(folderIcons.get(list.id) || 'folder')}<strong>${esc(listLabel(list))}</strong>
    <span class="folder-count" aria-label="${count(list.entries.length, 'save')}">${list.entries.length}</span>`,
  'folder', list.id, 'folder');
}

function home() {
  return `<header class="bar">${iconButton('close-library', '', 'arrow-left', local('Back', '返回'))}<h1>${local('Collections', '收藏夹')}</h1>
    ${iconButton('settings', '', 'settings', settingText('Settings', '设置'))}</header>
  <main id="flow" aria-label="${local('Collections', '收藏夹')}">
    <header class="section-header">${button(icon('search', 14) + local('Search', '搜索'), 'open-search', '', 'button compact')}${button(icon('plus', 14) + local('Add list', '新建收藏夹'), 'edit-list', '', 'button compact')}</header>
    <div class="folders">${[...groups.values()].map(folder).join('')}</div>
  </main>`;
}

const more = items => items.length > limit()
  ? button('Load more', 'load-more', '', 'button load-more') : '';
const limit = () => page.limit || pageSize;

function row(entry, withOptions = false) {
  const filing = entry.filingPending ? ' · Organizing…' : '';
  const text = `<span class="thumb">${image(entry, 'thumb')}</span><span class="row-text">
    <b>${esc(entry.title)}</b><small><span>${esc(sourceLine(entry))}</span> · ${date(entry.savedAt)}${filing}</small></span>`;
  if (selected) return `<label class="row entry">${text}<input type="checkbox" name="selected-entry"
    value="${esc(entry.id)}" aria-label="${esc('Select ' + entry.title)}" ${selected.has(entry.id) ? 'checked' : ''}>
    <span class="checkbox">${icon('check', 16)}</span></label>`;
  if (!withOptions) return button(text + icon('chevron-right'), 'detail', entry.id, 'row entry');
  return `<div class="row entry">${button(text, 'detail', entry.id, 'row-main')}
    ${iconButton('entry-options', entry.id, 'more', 'Manage ' + entry.title)}</div>`;
}
const rows = (items, withOptions) =>
  `<div class="group">${items.map(entry => row(entry, withOptions)).join('')}</div>`;

const selectionButton = (disabled = false) =>
  `<button class="button" type="button" data-action="start-select"${disabled ? ' disabled' : ''}>Select</button>`;

function folderPage() {
  const list = groups.get(page.value);
  if (!list) return missing();
  const [first] = list.entries;
  const heading = `<div class="page-title"><h1>${esc(listLabel(list))}</h1>
    ${first ? `<p>${count(list.entries.length, 'save')} · Updated ${date(first.savedAt)}</p>` : ''}
    ${list.rule ? `<p class="user-text">${esc(list.rule)}</p>` : ''}</div>`;
  const hasHero = first && first.hasImage !== false && !selected;
  const hero = hasHero ? button(`${image(first, 'cover')}<span class="photo-text"><small>${esc(sourceByline(first))}</small>
    <b>${esc(first.title)}</b></span>`, 'detail', first.id, 'photo hero') : '';
  const others = list.entries.slice(hasHero ? 1 : 0, limit());
  const body = first ? hero + (others.length ? rows(others) : '') + more(list.entries) : empty('This list is empty');
  return flow('', heading + body, iconButton('list-options', list.id, 'more', 'Manage'));
}

const item = () => entriesById.get(page.value);
const missing = () => flow(local('Saved', '收藏'), empty('Item unavailable', 'It may have been removed.', button(local('Back to collections', '返回收藏夹'), 'home', '', 'button')));

function sourceResolutionHint(entry) {
  const platform = entry.automaticSource;
  if (entry.sourceResolution === 'pending') return `Finding the original on ${platform}…`;
  if (entry.sourceResolution === 'unavailable') return `${platform} source lookup is unavailable.`;
  return `The original on ${platform} couldn’t be verified.`;
}

function sourceDetails(entry) {
  let title = local('Source link', '来源链接');
  let hint = entry.sourceUrl;
  let action = '';
  const addLink = button(local('Add link', '添加链接'), 'attach-source', entry.id, 'button compact');
  if (entry.sourceUrl) {
    action = iconButton('copy-source', entry.id, 'copy', 'Copy source link');
  } else if (entry.hasImage === false) {
    title = local('No source link', '未添加来源链接');
    action = addLink;
  } else if (entry.automaticSource) {
    hint = sourceResolutionHint(entry);
    if (entry.sourceResolution === 'not_found' || entry.sourceResolution === 'unavailable') {
      action = button('Try again', 'retry-source', entry.id, 'button compact');
    }
  } else {
    title = 'Screen capture only';
    action = addLink;
  }
  return `<div class="group"><div class="row">${icon('link')}<span class="row-text"><b>${title}</b>
    ${hint ? `<small>${esc(hint)}</small>` : ''}</span>${action}</div></div>`;
}

function detail() {
  const entry = item();
  if (!entry) return missing();
  const list = entry.filingPending ? `<p role="status">Organizing…</p>`
    : button(`${icon('folder', 14)}<span>${esc(listLabel({id: entry.listId, name: entry.category}))}</span>`, 'folder', entry.listId, 'button compact');
  const capture = entry.hasImage === false ? ''
    : `<button type="button" class="photo capture" data-action="frame" data-value="${esc(entry.id)}" aria-label="View captured frame">${image(entry, 'cover')}</button>`;
  const footer = entry.sourceUrl
    ? button(local('View source', '查看来源') + icon('arrow-top-right'), 'open-source', entry.id, 'button primary comfortable')
    : entry.hasImage === false ? '' : button('View captured frame', 'frame', entry.id, 'button primary comfortable');
  const block = (title, text) => text
    ? `<section class="block"><h2>${title}</h2><p class="user-text">${esc(text)}</p></section>` : '';
  return flow('', `<div class="page-title">${list}<h1>${esc(entry.title)}</h1>
      <p>${esc(sourceLine(entry))} · ${local("Saved", "保存于")} ${date(entry.savedAt)}</p></div>
    <div id="media">${capture}</div>
    ${block(local('Summary', entry.hasImage === false ? '笔记正文' : '摘要'), entry.summary)}${block(local('Your description', '备注'), entry.description)}${sourceDetails(entry)}`,
  iconButton('entry-options', entry.id, 'more', 'Manage'), footer);
}

function frame() {
  const entry = item();
  if (!entry) return missing();
  return flow('Captured frame', `<div class="frame">${image(entry, 'original', 'Saved screenshot of ' + entry.title)}</div>
    ${entry.summary ? `<p class="user-text">${esc(entry.summary)}</p>` : ''}`);
}

const activeFilters = () => [page.source, page.list, page.period].filter(Boolean).length;

function searchControls() {
  const filtered = activeFilters();
  return button(icon('tune', 14) + (filtered ? `Filters (${filtered})` : 'Filters'), 'filter', '',
    filtered ? 'button compact primary' : 'button compact')
    + button(page.oldest ? 'Oldest first' + icon('arrow-up', 14) : 'Newest first' + icon('arrow-down', 14), 'sort', '',
      'button compact tertiary');
}

function searchResults() {
  if (searchError) return empty(searchError, '', button('Try again', 'run-search', '', 'button'));
  if (matching === null) return '';
  const matches = matching.map(id => entriesById.get(id)).filter(Boolean);
  if (!matches.length) return empty('No results', activeFilters() ? 'Try another keyword or clear your filters.' : 'Try another keyword.',
    activeFilters() && !selected ? button('Clear filters', 'clear-filters', '', 'button') : '');
  return `<p class="result-count">${count(matches.length, 'save')}</p>${rows(matches.slice(0, limit()), true)}${more(matches)}`;
}

const canSelectResults = () => matching?.some(id => entriesById.has(id)) && !searchError;

function searchPage() {
  return flow('Search saves', `${selected ? '' : `<form id="find" class="search-field">${icon('search', 16)}
      <input type="search" name="q" aria-label="Search terms" placeholder="Title, source or description"
        value="${esc(page.query)}" autocomplete="off" enterkeyhint="search">
      <button type="button" class="clear" data-action="clear-query" aria-label="Clear search">${icon('close', 16)}</button></form>
      <div id="filters">${searchControls()}</div>`}<div id="results">${searchResults()}</div>`,
  selectionButton(!canSelectResults()));
}

// The one selection list: shared Settings Row "Select" rows over native radios, so the keyboard,
// the screen reader and FormData work as for any radio group and no system picker window opens.
const choices = (label, name, options, current, attributes = '') => `<div class="choices" role="radiogroup"
    aria-label="${esc(label)}" ${attributes}>${options.map(([value, title]) => `<label class="row choice">
    <input type="radio" name="${name}" value="${esc(value)}"${value === current ? ' checked' : ''}>
    <span class="row-text">${esc(title)}</span>${icon('check', 24)}</label>`).join('')}</div>`;

// A row that opens its choices in place; opening one closes the others.
function picker(label, name, options, current) {
  const [value, title] = options.find(([option]) => option === current) || options[0];
  return `<details class="picker" name="picker"><summary class="row"><span class="row-text">${label}</span>
    <span class="value">${esc(title)}</span>${icon('chevron-down')}</summary>${choices(label, name, options, value)}</details>`;
}

function filterSheet() {
  const sources = [...new Map(entries.filter(entry => entry.sourceKey).map(entry => [entry.sourceKey, entry.source]))]
    .sort((left, right) => left[1].localeCompare(right[1]));
  const allLists = [...groups.values()].map(list => [list.id, list.name]);
  const clear = activeFilters() ? button('Clear filters', 'clear-filters', '', 'button') : cancelButton;
  showSheet('Filter saves', `<form id="filter-form"><div class="sheet-body"><div class="group">
    ${picker('Saved time', 'period', [['', 'Any time'], ['1', 'Today'], ['7', 'Last 7 days'], ['30', 'Last 30 days']], page.period || '')}
    ${picker('Source', 'source', [['', 'All sources'], ...sources], page.source || '')}
    ${picker('List', 'list', [['', 'All lists'], ...allLists], page.list || '')}
    </div></div><div class="sheet-actions">${clear}<button class="button primary" type="submit">Apply filters</button></div>
  </form>`);
}

const cancelButton = button('Cancel', 'dismiss-sheet', '', 'button');
const menuItem = (glyph, label, action, value = '', css = '') =>
  button(icon(glyph) + `<span>${esc(label)}</span>`, action, value, `menu-item ${css}`);
const menuDivider = '<hr>';
const menuSheet = (title, items) =>
  showSheet(title, `<div class="sheet-body menu">${items.join('')}</div>${cancelButton}`);

const settingText = (english, chinese) =>
  (settingsModel?.language || libraryLanguage).startsWith('zh') ? chinese : english;
const accessStatus = allowed => allowed ? settingText('Allowed', '已允许') : settingText('Not allowed', '未允许');
const settingRow = (title, value, action, setting = '') => button(`<span class="row-text">${esc(title)}</span>`
  + `<span class="value">${esc(value)}</span>${icon('chevron-right')}`, action, setting, 'row');
const settingSwitch = (title, checked, action) =>
  `<button type="button" class="row" role="switch" aria-checked="${checked}" data-action="change-setting" data-value="${action}">
    <span class="row-text">${esc(title)}</span><span class="toggle"></span></button>`;
const settingSection = (name, content) =>
  `<section class="settings"><h2>${esc(name)}</h2><div class="group">${content}</div></section>`;

function settingsPage() {
  return flow(settingText('Settings', '设置'), `<div id="settings-content">${settingsContent()}</div>`);
}

function reminderPermissionsPage() {
  return flow(settingText('Location and notifications', '定位与通知'),
    `<div id="settings-content">${settingsContent()}</div>`);
}

function settingsContent() {
  const t = settingText;
  const state = settingsModel;
  if (!state) return `<p role="status">${esc(t('Loading settings…', '正在读取设置…'))}</p>`;
  if (page.name === 'reminder-permissions') {
    const permissions = settingRow(t('Phone location', '手机定位'), accessStatus(state.locationEnabled),
      'change-setting', 'open-location-services')
      + settingRow(t('Notifications', '通知'), accessStatus(state.notificationsEnabled),
        'change-setting', 'open-reminder-android-settings');
    const serviceIssue = /^[A-Z_]+$/.test(state.arrivalHostStatus);
    // The one explanation kept: it says what the location is used for where the user grants it.
    return `<p>${esc(t('Taku Memory uses your location to bring up relevant saves when you arrive somewhere.',
      'Taku 记忆会使用你的位置，在你到达相关地点时提醒你查看以前的收藏。'))}</p>`
      + settingSection(t('Android settings', 'Android 设置'), permissions)
      + (serviceIssue ? `<p role="status">${esc(t('Taku Arrival is unavailable. Reminders will resume when it is available.',
        'Taku 到达服务暂不可用，恢复后会继续提醒。'))}</p>` : '');
  }
  const reminders = settingSwitch(t('Remind me when I arrive', '到达时提醒我'),
    state.remindersEnabled, state.remindersEnabled ? 'disable-reminders' : 'enable-reminders')
    + settingRow(t('Location and notifications', '定位与通知'),
      accessStatus(state.locationEnabled), 'reminder-permissions');
  const appearance = choices(t('Appearance', '外观'), 'theme',
    [['system', t('Follow system', '跟随系统')], ['light', t('Light', '浅色')], ['dark', t('Dark', '深色')]], state.appearance);
  const screenshots = settingSwitch(t('Include source details', '附上截图来源信息'), state.screenshotsEnabled, 'toggle-screen-observer')
    + settingRow(t('Screenshot access', '截图读取权限'), accessStatus(state.photoAccess),
      'change-setting', state.photoAccess ? 'open-reminder-android-settings' : 'request-photos')
    + settingRow(t('Accessibility', '无障碍服务'), accessStatus(state.accessibilityConnected), 'change-setting', 'open-accessibility');
  return settingSection(t('Saved item reminders', '收藏到达提醒'), reminders)
    + settingSection(t('Appearance', '外观'), appearance)
    + settingSection(t('Screenshot sources', '截图来源'), screenshots)
    + settingSection('Taku AI', settingRow(t('Open Taku AI settings', '打开 Taku AI 设置'), '', 'change-setting', 'open-ai-settings'));
}

function readSettings() {
  if (page.name === 'settings' || page.name === 'reminder-permissions') Notebook.readSettings();
}

function entryOptions(id) {
  const entry = entriesById.get(id);
  if (!entry) return;
  menuSheet(entry.title, [menuItem('edit', 'Edit', 'edit-entry', id), menuItem('folder', 'Move to list', 'move-entry', id),
    menuDivider, menuItem('trash', 'Delete', 'delete-entry', id, 'destructive')]);
}

function listOptions(id) {
  const list = groups.get(id);
  if (!list) return;
  menuSheet(list.name, [menuItem('edit', 'Edit list name and rule', 'edit-list', list.id),
    menuItem('search', 'Search this list', 'find-in-list', list.id),
    ...(list.entries.length ? [menuItem('check', 'Select saved items', 'start-select')] : [])]);
}

// The form's own error stays outside the scrolling body, so it shows however long the content is.
function mutationForm(method, markup, verb, {destructive = false, disabled = false} = {}) {
  return `<form id="mutation-form" data-method="${method}" novalidate><div class="sheet-body">${markup}</div>
    <p id="form-error" class="error" role="alert"></p><div class="sheet-actions">${cancelButton}
      <button type="submit" class="button ${destructive ? 'destructive' : 'primary'}"${disabled ? ' disabled' : ''}>${verb}</button>
    </div></form>`;
}

const hidden = (name, value) => `<input type="hidden" name="${name}" value="${esc(value)}">`;
// `missing` is the message shown at the field when a required value is left empty.
const field = (name, markup, missing = '') => `<div class="field" data-field="${name}" data-missing="${esc(missing)}">${markup}
  <p id="${name}-error" class="error" role="alert"></p></div>`;
const input = (label, name, value, max, missing) => field(name, `<label for="${name}">${label}</label>
  <input type="text" id="${name}" name="${name}" value="${esc(value)}" maxlength="${max}" aria-describedby="${name}-error" required>`, missing);
const textarea = (label, name, value, max, placeholder = '') => field(name, `<label for="${name}">${label}</label>
  <textarea id="${name}" name="${name}" maxlength="${max}" placeholder="${placeholder}" aria-describedby="${name}-error">${esc(value)}</textarea>`);

// In a short space the whole card scrolls, so an error can be out of view when it appears.
function showError(error, message) {
  error.textContent = message;
  error.scrollIntoView({block: 'nearest'});
}

function showFieldError(form, name, message) {
  const control = form.querySelector(`[data-field="${name}"] [aria-describedby]`);
  const error = form.querySelector(`#${control.getAttribute('aria-describedby')}`);
  control.setAttribute('aria-invalid', String(Boolean(message)));
  if (!message) {
    error.textContent = '';
    return;
  }
  (control.matches('input, textarea') ? control : control.querySelector('input')).focus();
  showError(error, message);
}

function missingField(form) {
  const values = new FormData(form);
  return [...form.querySelectorAll('[data-missing]:not([data-missing=""])')].find(({dataset}) => !values.get(dataset.field)?.trim());
}

function editList(id) {
  const list = groups.get(id);
  if (id && !list) return;
  showSheet(list ? 'Edit list' : 'Add list', mutationForm(list ? 'updateList' : 'createList',
    (list ? hidden('id', id) : '') + input('List name', 'name', list?.name, 100, 'Enter a list name.')
    + textarea('List rule (optional)', 'rule', list?.rule, 4000, 'What belongs in this list'),
    list ? 'Save changes' : 'Create list'));
}

function editEntry(id, noteOnly = false) {
  const entry = entriesById.get(id);
  if (!entry) return;
  const titleField = noteOnly ? `<p class="sheet-context">${esc(entry.title)}</p>`
    : input('Title', 'title', entry.title, 300, 'Enter a title.');
  const descriptionLabel = noteOnly ? 'Note'
    : entry.description ? 'Add to description (optional)' : 'Description (optional)';
  showSheet(noteOnly ? 'Add note' : 'Edit saved item', mutationForm('editEntry', hidden('id', id)
    + titleField + textarea(descriptionLabel, 'appendDescription', '', 4000),
    noteOnly ? 'Save note' : 'Save changes', {disabled: true}));
}

function entryEdits(form) {
  const {title, appendDescription} = form.elements;
  const originalTitle = title?.defaultValue.replace(/[\r\n]/g, '');
  const titleValue = title?.value;
  return {
    title: titleValue === originalTitle ? undefined : titleValue,
    appendDescription: appendDescription.value.trim() ? appendDescription.value : undefined,
  };
}

const targetIds = id => id ? [id] : [...(selected || [])];
const batchIds = ids => ids.map(id => hidden('ids', id)).join('');

function moveEntries(id) {
  const ids = targetIds(id);
  if (!ids.length) return;
  const entry = id && entriesById.get(id);
  if (id && !entry) return;
  const options = [...groups.values()].filter(list => entry?.filingPending || list.id !== entry?.listId)
    .map(list => [list.id, list.name]);
  if (!options.length) return;
  showSheet('Move to list', mutationForm(id ? 'editEntry' : 'batchEntries',
    (id ? hidden('id', id) : hidden('operation', 'move') + batchIds(ids))
    + `<p class="sheet-context">${entry ? esc(entry.title) : count(ids.length, 'saved item')}</p>`
    + `<div class="field" data-field="listId" data-missing="Choose a list."><div class="group">${choices('Destination', 'listId',
      options, null, 'aria-required="true" aria-describedby="form-error"')}</div></div>`, 'Move'));
}

function deleteEntries(id) {
  const ids = targetIds(id);
  if (!ids.length) return;
  const text = id ? `“${esc(entriesById.get(id)?.title)}” will be removed from Saved.`
    : `${count(ids.length, 'saved item')} will be removed from Saved.`;
  showSheet(ids.length === 1 ? 'Delete saved item?' : 'Delete saved items?', mutationForm('batchEntries', hidden('operation', 'delete')
    + batchIds(ids) + `<p>${text}</p>`, 'Delete', {destructive: true}), 'dialog');
}

function selectionBar() {
  return `<div class="footer">${button(icon('folder') + 'Move to list', 'move-entry', '', 'button primary comfortable selection-action')}
    ${button(icon('trash') + 'Delete', 'delete-entry', '', 'button destructive-label comfortable selection-action')}</div>`;
}

function updateSelectionBar() {
  if (!selected) return;
  screen.querySelector('#selection-count').textContent = `${selected.size} selected`;
  screen.querySelectorAll('.selection-action').forEach(button => button.disabled = !selected.size);
}

// `kind` is the shared overlay to draw: a sheet at the bottom edge or a centered dialog.
function showSheet(title, markup, kind = 'sheet') {
  if (sheet.hidden) sheetReturn = document.activeElement;
  clearTimeout(statusTimer);
  status.textContent = '';
  sheet.dataset.kind = kind;
  sheet.innerHTML = `<button type="button" class="scrim" data-action="dismiss-sheet" aria-label="Close dialog" tabindex="-1"></button>
    <section class="overlay-card" role="dialog" aria-modal="true" aria-labelledby="sheet-title" tabindex="-1">
    <h2 id="sheet-title">${esc(title)}</h2>${markup}</section>`;
  sheet.hidden = false;
  screen.inert = true;
  sheet.querySelector('.overlay-card').focus({preventScroll: true});
}

// The markup stays until the next sheet replaces it, so the closing transition has something to show.
function dismissSheet() {
  if (pendingMutation) return;
  sheet.hidden = true;
  screen.inert = false;
  sheetReturn?.focus({preventScroll: true});
  sheetReturn = null;
}

const pages = {home, folder: folderPage, detail, frame, search: searchPage,
  settings: settingsPage, 'reminder-permissions': reminderPermissionsPage};
const isSearchPage = () => page.name === 'search';

function persistView() {
  page.scroll = screen.querySelector('#flow')?.scrollTop || 0;
  Notebook.saveView(JSON.stringify({page, history}));
}

function requestSearch(delay = 0, preserveResults = false) {
  clearTimeout(queryTimer);
  const request = ++queryRequest;
  if (!isSearchPage()) return;
  if (!preserveResults) matching = null;
  searchError = '';
  renderResults();
  const query = {
    query: page.query?.trim() || undefined, source: page.source || undefined, listId: page.list || undefined,
    sort: page.oldest ? 'oldest' : 'newest',
  };
  if (page.period) {
    const start = new Date();
    start.setHours(0, 0, 0, 0);
    const end = new Date(start);
    end.setDate(end.getDate() + 1);
    start.setDate(start.getDate() - Number(page.period) + 1);
    query.from = start.getTime();
    query.to = end.getTime();
  }
  queryTimer = setTimeout(() => Notebook.search(JSON.stringify(query), request), delay);
}

function renderResults() {
  const results = screen.querySelector('#results');
  if (results) results.innerHTML = searchResults();
  const select = screen.querySelector('.bar [data-action="start-select"]');
  if (select && isSearchPage()) select.disabled = !canSelectResults();
}

function applyFilters({source = '', list = '', period = ''}) {
  Object.assign(page, {source, list, period, limit: pageSize});
  dismissSheet();
  renderSearchControls('filter');
  requestSearch();
  persistView();
}

function renderSearchControls(focusAction) {
  const controls = screen.querySelector('#filters');
  controls.innerHTML = searchControls();
  controls.querySelector(`[data-action="${focusAction}"]`).focus({preventScroll: true});
}

function render() {
  if (!loaded) return;
  const request = ++poseRequest;
  const position = page.scroll || 0;
  const body = error ? flow(local('Saved', '收藏'), empty(error)) : pages[page.name]();
  screen.innerHTML = body + (selected ? selectionBar() : '');
  updateSelectionBar();
  const main = screen.querySelector('#flow');
  main.scrollTop = position;
  main.addEventListener('scroll', () => {
    clearTimeout(scrollTimer);
    scrollTimer = setTimeout(persistView, 150);
  }, {passive: true});
  if (!error && page.name === 'detail' && item()) Notebook.loadPoseAction(page.value, request);
}

function navigate(name, value = '', options = {}) {
  persistView();
  if (name === 'home') history = [];
  else history.push(page);
  page = {name, value, scroll: 0, ...options};
  matching = null;
  selected = null;
  render();
  readSettings();
  requestSearch();
  persistView();
}

function toggleSelection(enabled) {
  persistView();
  selected = enabled ? new Set() : null;
  render();
  screen.querySelector(`[data-action="${enabled ? 'cancel-select' : 'start-select'}"], .bar [data-action="list-options"]`)
    ?.focus({preventScroll: true});
}

function back() {
  if (!sheet.hidden) {
    dismissSheet();
    return true;
  }
  if (selected) {
    toggleSelection(false);
    return true;
  }
  if (page.name === 'home') return false;
  page = history.pop() || homePage();
  matching = null;
  render();
  requestSearch();
  persistView();
  return true;
}

function theme(value) {
  root.dataset.takuTheme = value;
}

window.notebook = {
  update(model, serializedView, entryId, showSettings, savedAction) {
    const searchHadFocus = !entryId && !showSettings && document.activeElement?.matches('#find input');
    if (loaded) persistView();
    else if (serializedView) {
      const saved = JSON.parse(serializedView);
      if (Object.hasOwn(pages, saved.page?.name)) {
        page = saved.page;
        history = saved.history.filter(visit => Object.hasOwn(pages, visit.name));
      }
    }
    libraryLanguage = model.language || libraryLanguage;
    error = model.error || '';
    entries = model.entries.sort((a, b) => b.savedAt - a.savedAt || a.id.localeCompare(b.id));
    entriesById = new Map(entries.map(entry => [entry.id, entry]));
    groupSavedItems(model.lists);
    if (entryId) {
      pendingMutation = '';
      dismissSheet();
      selected = null;
      history = [];
      const entry = entriesById.get(entryId);
      if (savedAction === 'go_to_notebook' && entry && !entry.filingPending && groups.has(entry.listId)) {
        page = {name: 'folder', value: entry.listId, scroll: 0};
      } else page = {name: 'detail', value: entryId, scroll: 0};
    } else if (showSettings && page.name !== 'settings') {
      dismissSheet();
      selected = null;
      history.push(page);
      page = {name: 'settings', value: '', scroll: 0};
    }
    if (selected) selected = new Set([...selected].filter(id => entriesById.has(id)));
    loaded = true;
    render();
    if (savedAction === 'change_list') moveEntries(entryId);
    else if (savedAction === 'add_note') editEntry(entryId, true);
    if (showSettings || !settingsModel) readSettings();
    if (searchHadFocus) screen.querySelector('#find input')?.focus({preventScroll: true});
    requestSearch(0, true);
    persistView();
  },
  settings(model) {
    settingsModel = model;
    const target = screen.querySelector('#settings-content');
    if (!target) return;
    // By position: a switch changes its action with its state, so the action can't find it again.
    const controls = () => [...target.querySelectorAll('button, input')];
    const focused = controls().indexOf(document.activeElement);
    target.innerHTML = settingsContent();
    controls()[focused]?.focus({preventScroll: true});
  },
  searchResult(request, ids, failed) {
    if (request !== queryRequest || !isSearchPage()) return;
    matching = ids;
    searchError = failed ? 'Couldn’t load these saves.' : '';
    renderResults();
  },
  detailActions(request, id, available, placeStatus) {
    if (request !== poseRequest || page.name !== 'detail' || id !== page.value) return;
    const t = settingText;
    if (available) {
      screen.querySelector('#media')?.insertAdjacentHTML('beforeend',
        button(t('Shoot with this pose', '用这个姿势拍'), 'open-pose', id, 'button'));
    }
    const placeMessages = {
      offline: t('Place lookup will retry when online.', '联网后会重试查找地点。'),
      geocoder_unavailable: t('Place lookup is temporarily unavailable.', '暂时无法查找地点。'),
      not_found: t('Couldn’t verify a location for an arrival reminder.', '暂时无法确认用于到达提醒的地点。'),
      ambiguous: t('More than one place matched this save.', '这条收藏匹配到多个地点。')
    };
    const message = placeMessages[placeStatus];
    if (message) screen.querySelector('#media')?.insertAdjacentHTML('beforeend', `<p role="status">${esc(message)}</p>`);
  },
  mutationResult(error) {
    const action = pendingMutation;
    pendingMutation = '';
    if (!action) return;
    const form = sheet.querySelector('#mutation-form');
    if (action === 'retrySource') {
      if (error) announce(mutationErrors[error] || 'Couldn’t start the source lookup.', 'error');
      else announce('Looking for the original post.', 'info');
      return;
    }
    if (error && form) {
      form.removeAttribute('aria-busy');
      form.querySelector('[type="submit"]').disabled = false;
      const message = mutationErrors[error] || 'Couldn’t save this change. Try again.';
      const name = mutationErrorFields[error];
      if (form.querySelector(`[data-field="${name}"]`)) showFieldError(form, name, message);
      else showError(form.querySelector('#form-error'), message);
      return;
    }
    dismissSheet();
    if (selected) toggleSelection(false);
    if (action === 'delete' && page.name === 'detail') back();
    announce(mutationMessages[action]);
  },
  insets({top, bottom, left, right, keyboard}) {
    root.style.setProperty('--status-inset', top + 'px');
    root.style.setProperty('--bottom-inset', bottom + 'px');
    root.style.setProperty('--left-inset', left + 'px');
    root.style.setProperty('--right-inset', right + 'px');
    root.style.setProperty('--keyboard-inset', keyboard + 'px');
    // The keyboard opens after the tap that focused the field and may leave the card too short to show it.
    document.activeElement?.closest('#sheet .field')?.scrollIntoView({block: 'nearest'});
  },
  notice: message => announce(message, 'error'),
  theme,
  back,
};

const mutationMessages = {
  editEntry: 'Saved item updated.', move: 'Items moved.',
  delete: 'Saved items deleted.', createList: 'List created.', updateList: 'List updated.',
};
const mutationErrors = {
  INVALID_TITLE: 'Enter a title up to 300 characters.',
  INVALID_LIST_NAME: 'Enter a list name up to 100 characters.',
  INVALID_LIST_RULE: 'Enter a rule up to 4,000 characters.',
  INVALID_DESCRIPTION: 'Enter a description up to 4,000 characters.',
  DESCRIPTION_TOO_LONG: 'The full description can have up to 4,000 characters.',
  LIST_NAME_EXISTS: 'A list already has that name. Choose a different name.',
  LIST_NOT_FOUND: 'This list is no longer available.',
  ENTRY_NOT_FOUND: 'A selected item is no longer available.',
  SOURCE_ALREADY_SET: 'The source link is already available.',
  SOURCE_RETRY_UNAVAILABLE: 'This saved item cannot be searched for again.',
};
const mutationErrorFields = {
  INVALID_TITLE: 'title', INVALID_LIST_NAME: 'name', LIST_NAME_EXISTS: 'name', INVALID_LIST_RULE: 'rule',
  INVALID_DESCRIPTION: 'appendDescription', DESCRIPTION_TOO_LONG: 'appendDescription', LIST_NOT_FOUND: 'listId',
};

function announce(message, tone = 'success') {
  clearTimeout(statusTimer);
  status.dataset.tone = tone;
  status.textContent = message;
  statusTimer = setTimeout(() => status.textContent = '', 3200);
}

document.addEventListener('click', event => {
  const control = event.target.closest('[data-action]');
  if (!control || !loaded) return;
  const {action, value = ''} = control.dataset;
  if (Object.hasOwn(pages, action)) {
    navigate(action, value);
    return;
  }
  switch (action) {
    case 'close-library': Notebook.closeLibrary(); break;
    case 'back': if (!back()) Notebook.closeLibrary(); break;
    case 'open-search':
      navigate('search');
      document.querySelector('#find input').focus();
      break;
    case 'change-setting': Notebook.changeSetting(value); break;
    case 'retry-source':
      if (!pendingMutation) {
        pendingMutation = 'retrySource';
        Notebook.mutate('retrySource', JSON.stringify({id: value}));
      }
      break;
    case 'list-options': listOptions(value); break;
    case 'edit-list': editList(value); break;
    case 'entry-options': entryOptions(value); break;
    case 'edit-entry': editEntry(value); break;
    case 'move-entry': moveEntries(value); break;
    case 'delete-entry': deleteEntries(value); break;
    case 'start-select': dismissSheet(); toggleSelection(true); break;
    case 'cancel-select': toggleSelection(false); break;
    case 'find-in-list': dismissSheet(); navigate('search', '', {list: value}); break;
    case 'filter': filterSheet(); break;
    case 'dismiss-sheet': dismissSheet(); break;
    case 'run-search': requestSearch(); break;
    case 'clear-query':
      control.form.q.value = '';
      control.form.q.focus();
      setQuery('');
      break;
    case 'sort':
      page.oldest = !page.oldest;
      renderSearchControls('sort');
      requestSearch();
      persistView();
      break;
    case 'clear-filters': applyFilters({}); break;
    case 'load-more':
      persistView();
      page.limit = limit() + pageSize;
      render();
      persistView();
      break;
    case 'open-pose': Notebook.openPose(value); break;
    case 'open-source': Notebook.openSource(value); break;
    case 'copy-source': Notebook.copySource(value); break;
    case 'attach-source': Notebook.attachSource(value); break;
  }
});

document.addEventListener('submit', event => {
  event.preventDefault();
  if (event.target.matches('#find')) {
    event.target.q.blur();
  } else if (event.target.matches('#filter-form')) {
    applyFilters(Object.fromEntries(new FormData(event.target)));
  } else if (event.target.matches('#mutation-form') && !pendingMutation) {
    const form = event.target;
    const missing = missingField(form);
    if (missing) {
      showFieldError(form, missing.dataset.field, missing.dataset.missing);
      return;
    }
    const method = form.dataset.method;
    const fields = new FormData(form);
    const data = Object.fromEntries(fields);
    if (method === 'batchEntries') data.ids = fields.getAll('ids');
    if (method === 'editEntry' && form.elements.appendDescription) {
      const edits = entryEdits(form);
      if (edits.title === undefined && edits.appendDescription === undefined) return;
      Object.assign(data, edits);
    }
    pendingMutation = data.operation || (data.listId ? 'move' : method);
    form.setAttribute('aria-busy', 'true');
    form.querySelector('[type="submit"]').disabled = true;
    form.querySelector('#form-error').textContent = '';
    Notebook.mutate(method, JSON.stringify(data));
  }
});

function selectEntry(checkbox) {
  if (!checkbox.checked) selected.delete(checkbox.value);
  else if (selected.size < batchLimit) selected.add(checkbox.value);
  else {
    checkbox.checked = false;
    announce(`You can select up to ${batchLimit} items at a time.`, 'error');
  }
  updateSelectionBar();
}

document.addEventListener('change', ({target}) => {
  if (selected && target.name === 'selected-entry') selectEntry(target);
  else if (target.name === 'theme') Notebook.setTheme(target.value);
  const picker = target.closest('.picker');
  if (!picker) return;
  picker.querySelector('.value').textContent = target.closest('.choice').textContent.trim();
  // A tap picks and closes. Arrow keys change the value at every step, so the list stays open for them.
  if (target.matches(':focus-visible')) return;
  picker.open = false;
  picker.querySelector('summary').focus({preventScroll: true});
});

function setQuery(value) {
  page.query = value;
  page.limit = pageSize;
  requestSearch(120);
  persistView();
}

document.addEventListener('input', event => {
  if (event.target.closest('#find')) {
    setQuery(event.target.value);
    return;
  }
  const form = event.target.closest('#mutation-form');
  const edited = event.target.closest('.field');
  if (edited?.querySelector('[aria-invalid="true"]')) showFieldError(form, edited.dataset.field, '');
  if (form?.dataset.method === 'editEntry' && form.elements.appendDescription && !pendingMutation) {
    const {title, appendDescription} = entryEdits(form);
    form.querySelector('[type="submit"]').disabled = title === undefined && appendDescription === undefined;
  }
});

Notebook.ready();
