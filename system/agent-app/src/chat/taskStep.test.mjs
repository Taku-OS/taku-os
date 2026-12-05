import test from 'node:test';
import assert from 'node:assert/strict';
import {stepIcon, stepText} from './taskStep.ts';
import {textFor} from '../i18n/index.ts';

const t = textFor('en');
const step = (fields) => ({type: 'dynamicToolCall', tool: '', server: '', namespace: '', title: '', ...fields});

test('a capsule names the step by the turn’s own heading, else the tool, else Working', () => {
  assert.equal(stepText(step({type: 'webSearch', title: 'Searching a hotel'}), t), 'Searching a hotel');
  assert.equal(stepText(step({type: 'webSearch'}), t), t('webSearch').replace(/[….]+$/, ''));
  assert.equal(stepText(step({type: 'reasoning'}), t), 'Thinking');
  assert.equal(stepText(undefined, t), 'Working');
});

test('the glyph is the web for searching, Panels for panels and cards, the pencil otherwise', () => {
  assert.equal(stepIcon(step({type: 'webSearch'})), 'stepWeb');
  assert.equal(stepIcon(step({tool: 'surf', namespace: 'taku_phone'})), 'stepWeb');
  assert.equal(stepIcon(step({tool: 'panels_create'})), 'stepPanel');
  assert.equal(stepIcon(step({type: 'fileChange'})), 'stepEdit');
  assert.equal(stepIcon(undefined), 'stepEdit');
});
