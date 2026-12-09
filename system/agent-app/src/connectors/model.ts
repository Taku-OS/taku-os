/**
 * Connector page rules, kept free of React for tests. The broker's `connectors` list is the source
 * of truth for which apps exist and their state; this adds what only the page needs: the order of
 * the categories, their titles and each app's one-line description.
 */
export type ConnectorState = 'connected' | 'authorizing' | 'available';

/** One app as the broker lists it (`Connectors.list`). */
export type ConnectorApp = {
  id: string; name: string; category: string; state: ConnectorState;
  readOnly?: boolean; needsAttention?: boolean; accountLabel?: string;
};

/**
 * `code` is why the list is not a fresh, signed-in one: a sign-in code with `signedIn: false`, or a
 * service failure (`GATEWAY_ERROR`, `OFFLINE`, ...) with the catalog still listed. After a failure
 * the states are the service's last stored ones, or unknown when `statesKnown` is false.
 */
export type ConnectorList = {signedIn: boolean; code?: string; statesKnown?: boolean; apps: ConnectorApp[]};

type Language = 'en' | 'zh';

/** Categories in page order. An app in a category missing here lands under Other. */
const categories: {key: string; en: string; zh: string}[] = [
  {key: 'communication', en: 'Communication', zh: '沟通'},
  {key: 'productivity', en: 'Productivity', zh: '效率'},
  {key: 'social', en: 'Social', zh: '社交'},
  {key: 'creative', en: 'Creative', zh: '创作'},
  {key: 'work', en: 'Work', zh: '工作'},
];
const other = {key: 'other', en: 'Other', zh: '其他'};

/** What Taku can do with each app, in a few words (Figma 4-1 row caption). */
export const connectorDescriptions: Record<string, {en: string; zh: string}> = {
  'gmail': {en: 'Read, draft and send email', zh: '阅读、起草和发送邮件'},
  'slack': {en: 'Read and send messages', zh: '阅读和发送消息'},
  'discord': {en: 'Read your servers and profile', zh: '查看服务器和个人资料'},
  'zoom': {en: 'Schedule and manage meetings', zh: '安排和管理会议'},
  'google-meet': {en: 'Manage your meetings', zh: '管理会议'},
  'notion': {en: 'Read and edit docs', zh: '阅读和编辑文档'},
  'google-calendar': {en: 'Check and schedule events', zh: '查看和安排日程'},
  'google-docs': {en: 'Read and write documents', zh: '阅读和撰写文档'},
  'google-sheets': {en: 'Read and edit spreadsheets', zh: '阅读和编辑表格'},
  'google-slides': {en: 'Create and edit slides', zh: '创建和编辑幻灯片'},
  'google-drive': {en: 'Find and organize files', zh: '查找和整理文件'},
  'google-tasks': {en: 'Track your to-dos', zh: '管理待办事项'},
  'instagram': {en: 'Posts, comments and insights', zh: '帖子、评论和数据'},
  'reddit': {en: 'Browse and post to communities', zh: '浏览社区和发帖'},
  'youtube': {en: 'Videos, playlists and channels', zh: '视频、播放列表和频道'},
  'figma': {en: 'Read designs and comments', zh: '查看设计和评论'},
  'google-photos': {en: 'Albums and photos', zh: '相册和照片'},
  'github': {en: 'Repos, issues and pull requests', zh: '仓库、议题和拉取请求'},
  'google-ads': {en: 'View campaigns and results', zh: '查看广告系列和效果'},
};

/**
 * The tile behind an app's logo is the logo's own ground: white for most, and the colour the
 * artwork itself is drawn on where it brings one (Figma's black square).
 */
const tileColors: Record<string, string> = {figma: '#000000'};
export const connectorTileColor = (app: Pick<ConnectorApp, 'id'>): string => tileColors[app.id] ?? '#FFFFFF';

/**
 * What the button at the end of a row says and does (Mobile Button, 32 dp):
 * `connect` (Secondary) for an app that is not connected; `authorize` (Attention) when a sign-in
 * was started and not finished or must be done again; `authorizing` (Attention with a spinner)
 * while that sign-in is being opened; `connected` (Disabled style) once it is.
 */
export type ConnectorButton = 'connect' | 'authorize' | 'authorizing' | 'connected';
export function connectorButton(app: Pick<ConnectorApp, 'state'>, busy: boolean): ConnectorButton {
  if (app.state === 'connected') return 'connected';
  if (busy) return 'authorizing';
  return app.state === 'authorizing' ? 'authorize' : 'connect';
}

export function connectorDescription(app: Pick<ConnectorApp, 'id'>, language: Language): string {
  return connectorDescriptions[app.id]?.[language] ?? '';
}

export type ConnectorSection = {key: string; title: string; items: ConnectorApp[]};

const matches = (app: ConnectorApp, needle: string, language: Language) => !needle ||
  [app.name, app.id, connectorDescription(app, 'en'), connectorDescription(app, language)].some(value => value.toLocaleLowerCase().includes(needle));

/** Connected apps, in the broker's order; a query filters them by name and description. */
export function connectedApps(apps: readonly ConnectorApp[], query: string, language: Language): ConnectorApp[] {
  const needle = query.trim().toLocaleLowerCase();
  return apps.filter(app => app.state === 'connected' && matches(app, needle, language));
}

/**
 * The apps that are not connected, one section per category in page order, each in the broker's
 * order. Apps being authorized stay in their category. A query filters by name and description.
 */
export function connectorSections(apps: readonly ConnectorApp[], query: string, language: Language): ConnectorSection[] {
  const needle = query.trim().toLocaleLowerCase();
  const rest = apps.filter(app => app.state !== 'connected' && matches(app, needle, language));
  const known = new Set(categories.map(category => category.key));
  return [...categories, other].map(category => ({
    key: category.key, title: category[language],
    items: rest.filter(app => category.key === other.key ? !known.has(app.category) : app.category === category.key),
  })).filter(section => section.items.length > 0);
}

/** Reads the broker's list; anything malformed is dropped so one bad entry does not blank the page. */
export function parseConnectorList(value: unknown): ConnectorList {
  const record = value && typeof value === 'object' ? value as Record<string, unknown> : {};
  const apps = (Array.isArray(record.apps) ? record.apps : []).flatMap((entry): ConnectorApp[] => {
    const item = entry && typeof entry === 'object' ? entry as Record<string, unknown> : {};
    const {id, name, category, state} = item;
    if (typeof id !== 'string' || !id || typeof name !== 'string' || !name) return [];
    if (state !== 'connected' && state !== 'authorizing' && state !== 'available') return [];
    return [{
      id, name, category: typeof category === 'string' ? category : '', state,
      ...(item.readOnly === true ? {readOnly: true} : {}),
      ...(item.needsAttention === true ? {needsAttention: true} : {}),
      ...(typeof item.accountLabel === 'string' && item.accountLabel ? {accountLabel: item.accountLabel} : {}),
    }];
  });
  return {signedIn: record.signedIn === true, ...(typeof record.code === 'string' ? {code: record.code} : {}),
    ...(record.statesKnown === false ? {statesKnown: false} : {}), apps};
}

/**
 * The banner over the catalog when the list came back with a service failure: what is wrong and,
 * when the states could not be read at all, that the buttons may not show what is connected.
 */
export function connectorServiceKey(code: string, statesKnown: boolean): 'connectorOffline' | 'connectorBusy' | 'connectorUnavailable' | 'connectorOutOfDate' {
  if (code === 'OFFLINE') return 'connectorOffline';
  if (code === 'RATE_LIMITED') return 'connectorBusy';
  return statesKnown ? 'connectorOutOfDate' : 'connectorUnavailable';
}

/** The message key for a failed connect, disconnect or load. */
export function connectorErrorKey(code: string): 'connectorSignIn' | 'connectorAccountSetup' | 'connectorOffline' | 'connectorBusy' | 'connectorFailed' {
  if (code === 'SIGN_IN_REQUIRED') return 'connectorSignIn';
  if (code === 'ACCOUNT_SETUP_REQUIRED') return 'connectorAccountSetup';
  if (code === 'OFFLINE') return 'connectorOffline';
  if (code === 'RATE_LIMITED') return 'connectorBusy';
  return 'connectorFailed';
}
