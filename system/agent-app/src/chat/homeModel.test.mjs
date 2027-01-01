import test from 'node:test';
import assert from 'node:assert/strict';
import {latestRequest, listTime, matchingChats, recentTime, shortDate, taskAtWork, taskOrder} from './homeModel.ts';

const threads = [
  {id: 'a', title: 'Weekend ideas', preview: 'Outdoor', updatedAt: 1793975562},
  {id: 'b', title: 'Kyoto', preview: 'Trip plan', updatedAt: 1793968446},
];

test('search matches titles and previews', () => {
  assert.deepEqual(matchingChats(threads, 'trip').map(t => t.id), ['b']);
  assert.deepEqual(matchingChats(threads, '  ').map(t => t.id), ['a', 'b']);
});

test('dates read like 2-5 in both languages; seconds and milliseconds', () => {
  const day = new Date(2026, 10, 6, 12).getTime();
  assert.equal(shortDate(day, 'en'), '6 Nov');
  assert.equal(shortDate(day / 1000, 'zh'), '11月6日');
});

test('sidebar search times read minutes, then hours, then the short date', () => {
  const now = Date.UTC(2026, 10, 25, 12, 0, 0);
  assert.equal(recentTime(now - 2 * 60_000, now, 'en'), '2 mins');
  assert.equal(recentTime(now - 30_000, now, 'en'), '1 min');
  assert.equal(recentTime(now + 60_000, now, 'en'), '1 min');
  assert.equal(recentTime((now - 3 * 3_600_000) / 1000, now, 'en'), '3 hrs');
  assert.equal(recentTime(now - 2 * 60_000, now, 'zh'), '2 分钟');
  assert.equal(recentTime(now - 26 * 3_600_000, now, 'en'), shortDate(now - 26 * 3_600_000, 'en'));
});

test('Task rows read the clock today, the weekday this week, then the date (Figma 0-0)', () => {
  const now = new Date(2026, 11, 3, 15, 0).getTime(); // Thursday
  assert.equal(listTime(new Date(2026, 11, 3, 12, 56).getTime(), now, 'en'), '12:56 PM');
  assert.equal(listTime(new Date(2026, 11, 3, 9, 30).getTime() / 1000, now, 'en'), '9:30 AM');
  assert.equal(listTime(new Date(2026, 11, 3, 0, 5).getTime(), now, 'en'), '12:05 AM');
  assert.equal(listTime(new Date(2026, 11, 3, 13, 4).getTime(), now, 'zh'), '13:04');
  assert.equal(listTime(new Date(2026, 10, 27, 18).getTime(), now, 'en'), 'Friday');
  assert.equal(listTime(new Date(2026, 10, 27, 18).getTime(), now, 'zh'), '星期五');
  assert.equal(listTime(new Date(2026, 10, 26, 18).getTime(), now, 'en'), shortDate(new Date(2026, 10, 26, 18).getTime(), 'en'));
  assert.equal(listTime(0, now, 'en'), '');
});

test('a Task row shows the latest request, else the first, and search reads both', () => {
  const row = {id: 'c', title: 'Kyoto travel plan', preview: 'Plan Kyoto', updatedAt: 1, lastUserText: 'Check the flight on Nov 2'};
  assert.equal(latestRequest(row), 'Check the flight on Nov 2');
  assert.equal(latestRequest({...row, lastUserText: ''}), 'Plan Kyoto');
  assert.deepEqual(matchingChats([...threads, row], 'flight').map(t => t.id), ['c']);
});

test('a Task is at work by what is known of its work, or by the list when nothing is', () => {
  const row = {id: 'c', title: '', preview: '', updatedAt: 1};
  assert.equal(taskAtWork(row, 'busy'), true);
  assert.equal(taskAtWork({...row, working: true}, 'idle'), false);
  assert.equal(taskAtWork({...row, working: true}, 'unknown'), true);
  assert.equal(taskAtWork(row, 'unknown'), false);
});

test('pinned Tasks come first by their latest activity; the rest keep the order of the list', () => {
  const row = (id, activityAt, pinnedToTop) => ({id, activityAt, pinnedToTop});
  const rows = [row('new', 9, false), row('old-pin', 1, true), row('older', 5, false), row('new-pin', 7, true)];
  assert.deepEqual(taskOrder(rows).map(({id}) => id), ['new-pin', 'old-pin', 'new', 'older']);
});
