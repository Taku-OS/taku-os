const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const element = {addEventListener() {}, classList:{add(){},remove(){}},dataset:{},style:{}};
const context = vm.createContext({
  document: {documentElement: element, querySelector: () => element, addEventListener() {}},
  window: {addEventListener() {}}, Notebook: {ready() {}}, console, setTimeout, clearTimeout,
});
vm.runInContext(fs.readFileSync('system/notebook/assets/library/library.js', 'utf8'), context);
const render = code => vm.runInContext(code, context);
render(`entriesById.set('note', {id:'note',title:'<script>bad()</script>',summary:'A source claim',description:'Details',
  source:'Note',sourceUrl:'',listId:'inbox',category:'Temporary',savedAt:1234,kind:'knowledge',hasImage:false});
  page={name:'detail',value:'note'};`);
let html = render('detail()');
assert(!html.includes('Note · Note'), 'The note type is shown once');
assert(!html.includes('<img'), 'Text note must not request a fake image');
assert(!html.includes('data-action="frame"'), 'Text note must not offer a captured frame');
assert(html.includes('A source claim') && html.includes('Details'), 'Text remains visible');
assert(html.includes('&lt;script&gt;') && !html.includes('<script>'), 'Source text is escaped');
assert(html.includes('No source link') && html.includes('data-action="attach-source"'),
  'Text note without a URL offers an accurate Add source link action');
assert(!html.includes('Screen capture only') && !html.includes('No link was available from the source app.'),
  'Text note does not use screenshot lookup wording');
render(`entriesById.get('note').sourceUrl='https://example.com/source';`);
assert(render('detail()').includes('data-action="open-source"'), 'Link notes retain source action');
render(`entriesById.get('note').hasImage=true;`);
render(`entriesById.get('note').sourceUrl='';`);
html = render('detail()');
assert(html.includes('<img') && html.includes('data-action="frame"'), 'Screenshot behavior retained');
assert(html.includes('Screen capture only'), 'Unlinked screenshot retains its source wording');
console.log('Notebook note UI: 10 assertions passed');
