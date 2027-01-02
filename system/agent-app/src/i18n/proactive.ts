import type {Language} from './index';
import {
  clip, dayOffset, eventDigest, localClock, schedulePattern,
  type EventBinding, type EventErrorCode, type EventRecord, type ProposalView, type RelativeTime, type WakeFrame,
} from '../model/proactiveEvents.ts';

/** Copy for the Proactivity page (settings) and the proposal cards and wake markers in the chat. */
const en = {
  title: 'Proactivity', back: 'Back', close: 'Close', cancel: 'Cancel', retry: 'Try again', done: 'Done',
  lead: 'Events that can wake Taku without a message from you.',
  entrySubtitle: 'Events that can wake Taku on their own', entryOff: 'Off',
  entrySourceOne: '1 source on', entrySources: '{n} sources on', entryWaitingOne: '1 waiting for you', entryWaiting: '{n} waiting for you',
  loading: 'Reading proactivity…', readFailed: 'Couldn’t read proactivity', refreshFailed: 'Couldn’t refresh. Showing the last read.', updateFailed: 'Couldn’t update',
  errorUnavailable: 'The task service isn’t connected.', errorUnsupported: 'Update Taku to manage proactivity.',
  errorLocked: 'Unlock the phone to manage proactivity.', errorInvalid: 'The task service returned an unreadable state.',
  errorNotFound: 'That subscription is gone. Showing the latest.', errorStale: 'It changed elsewhere. Showing the latest.',
  errorClosed: 'That proposal is no longer open.', errorCapacity: 'This conversation has no room for another subscription.',
  errorSchedule: 'That schedule isn’t valid.', errorQuiet: 'Quiet hours need two different times.',
  errorNoConversation: 'Send TAKU a message first. A subscription needs a conversation to wake.',
  errorDenied: 'This change isn’t allowed from here.', errorGeneric: 'Try again in a moment.',

  waitingSection: 'Waiting for you', privateSection: 'Private sources', privateNote: 'Only you can switch these on.',
  workSection: 'Tasks and schedules', otherSection: 'Other subscriptions',

  quietTitle: 'Quiet hours', quietOff: 'Off', quietEmpty: 'Turn on a source first.',
  quietOn: 'Wakes that fall inside wait until {end}.', quietActive: 'Quiet now', range: '{start} to {end}',
  quietMixed: 'Set for {n} of {total} subscriptions.', quietUnify: 'Use one for all', quietClear: 'Turn off',
  quietFrom: 'From', quietTo: 'To', quietEarlier: 'Earlier', quietLater: 'Later', quietZone: 'Time zone {zone}.',

  'source.notification': 'Notifications', 'source.location_arrival': 'Arrivals', 'source.calendar': 'Calendar',
  'source.live_tryon': 'LIVE try-on',
  'body.live_tryon': 'Show outfit invitations while you watch TikTok LIVE. Quiet hours apply; at most one invitation per minute.',
  'receives.live_tryon': 'The event bus receives only an invitation ID and page revision, never screenshots, video or room text.',
  'needs.live_tryon': 'Needs Live Try-On Suggestions enabled with accessibility access and notifications allowed.',
  'grant.live_tryon': 'Allow LIVE try-on invitations?',
  'match.live_tryon': 'LIVE outfit invitations',
  liveChoiceFact: 'Always asks on the invitation',
  liveGrantTail: 'Each invitation lasts 60 seconds. Only tapping Try on starts preparation and opens the billed cloud camera session. Image recognition has its own separate consent.',
  liveChoiceHint: 'Try on / Not now · 60-second expiry · Swipe to cancel. At most one invitation per minute. Quiet-hour invitations are skipped. This grant never starts a model task or authorizes a purchase.',
  'source.subagent': 'Finished tasks', 'source.memory_nudge': 'Memory nudges', 'source.cron': 'Schedules', 'source.thread': 'Conversation events',
  'source.timer': 'Timed waits', 'source.connector': 'Connected apps',
  'body.notification': 'Other apps’ notifications as they arrive.', 'body.location_arrival': 'Arrival at a place Taku watches for you.',
  'body.calendar': 'Meetings, 15 minutes before they start.', 'body.subagent': 'A task in another conversation ends.',
  'body.memory_nudge': 'Due reminders from Taku Memory and hints you accepted.', 'body.cron': 'Wake Taku at times you set.',
  'body.thread': 'Events another conversation sends.', 'body.other': 'Events from a system producer.',
  'receives.notification': 'Taku receives the app, title and text of notifications from other apps. Its own are left out.',
  'receives.location_arrival': 'Taku receives the place, the arrival time and an approximate position.',
  'receives.calendar': 'Taku receives each meeting’s title, time, location and attendees.',
  'receives.subagent': 'Taku receives the task’s outcome and a short summary of its result.',
  'receives.memory_nudge': 'Taku receives the reminder’s title and summary.',
  'receives.cron': 'Taku receives the time it was scheduled for, and the note you wrote.',
  'receives.connector': 'Taku receives what the connected app reports with each event, such as who wrote and the subject. Taku tries to leave out one-time codes and other sensitive content, but this is best effort.',
  'receives.other': 'Taku receives what the producer sends with each event.',
  'needs.notification': 'Needs notification access for Taku Memory.', 'needs.location_arrival': 'Only places the Agent set a watch for.',
  'needs.memory_nudge': 'Needs Taku Memory switched on.',
  'grant.notification': 'Let Taku read your notifications?', 'grant.location_arrival': 'Let Taku know when you arrive?',
  'grant.calendar': 'Let Taku see upcoming meetings?', 'grant.memory_nudge': 'Let Taku hear Memory nudges?',
  grantTail: 'It asks before each wake, and only reads.', grantAction: 'Allow',
  privateSource: 'Private source', openSource: 'Open to Taku',

  stateOn: 'On', statePaused: 'Paused', stateOff: 'Off',
  factAsk: 'Asks first', factAuto: 'Runs by itself', factDigest: 'Digest', factSilent: 'Silent',
  factHeldOne: '1 held', factHeld: '{n} held', factPendingOne: '1 on its way', factPending: '{n} on their way',
  lastEvent: 'Last {time}', noEvents: 'No events yet', recentOne: '1 in the last day', recent: '{n} in the last day', nextRun: 'Next {time}',
  subscriptionOne: '1 subscription', subscriptions: '{n} subscriptions', scheduleOne: '1 schedule', schedules: '{n} schedules',
  justNow: 'just now', minutesAgo: '{n} min ago', hoursAgo: '{n} hr ago', today: 'today {time}', tomorrow: 'tomorrow {time}',

  turnOn: 'Turn on', notOn: 'Not on yet',
  mainConversation: 'TAKU', taskConversation: 'Task', otherConversation: 'Another conversation',
  byYou: 'Added by you', byAgent: 'Added by Taku', oneTimeWait: 'One-time wait',
  'match.notification': 'All apps', 'match.location_arrival': 'All watched places', 'match.calendar': 'All calendars',
  'match.subagent': 'Any outcome', 'match.memory_nudge': 'All nudges', 'match.any': 'Everything',
  'outcome.completed': 'Completed', 'outcome.failed': 'Failed', 'outcome.needs_user': 'Needs you', 'outcome.cancelled': 'Cancelled',
  wakeLabel: 'Before a wake', wakeAsk: 'Ask me', wakeAuto: 'Run by itself',
  deliveryLabel: 'Delivery', deliveryNow: 'Right away', deliveryDigest: 'Digest', deliverySilent: 'Silent',
  deliveryNowHint: 'Wakes within 30 seconds.', deliveryDigestHint: 'One wake for events that arrive together.',
  deliverySilentHint: 'Never wakes. Held for your next message.',
  permissionLabel: 'In a wake, Taku may', permissionRead: 'Only read', permissionAsk: 'Act after asking',
  permissionReadHint: 'Nothing on the phone is changed.', permissionAskHint: 'Each change asks you first.',
  showOptions: 'Show options', hideOptions: 'Hide options',
  deleteSubscription: 'Delete subscription', deleteTitle: 'Delete this subscription?', deleteBody: 'Events still on their way to it are dropped.', deleteAction: 'Delete',

  newSchedule: 'New schedule', noSchedules: 'No schedules yet', scheduleWhen: 'When', scheduleDaily: 'Every day', scheduleWeekdays: 'Weekdays', scheduleWeekly: 'Weekly',
  scheduleWhat: 'What should Taku do?', scheduleWhatHint: 'Plan my day from the calendar.', scheduleName: 'Name', scheduleNameHint: 'Morning plan',
  scheduleAdd: 'Add schedule', scheduleDefault: 'Schedule', scheduleTime: 'Time', hour: 'Hour', minute: 'Minute', scheduleDays: 'Days',
  until: 'Until {time}', quietRange: 'Quiet {start} to {end}',
  'day.0': 'Sun', 'day.1': 'Mon', 'day.2': 'Tue', 'day.3': 'Wed', 'day.4': 'Thu', 'day.5': 'Fri', 'day.6': 'Sat',

  confirm: 'Confirm', dismiss: 'Dismiss', later: 'Later', showNow: 'Show now', manage: 'Manage proactivity',
  laterAt: 'Later · {time}', closesAt: 'Closes {time}.',
  grantAsk: 'Allow this schedule?', allowAlways: 'Allow this schedule', allowOnce: 'Just this once', notNow: 'Not now', gotIt: 'Got it',
  blockedTitle: 'Didn’t finish', pendingItems: '{n} of {total}',
  scopeRead: 'Read only', scopeAsk: 'Asks you before each action', scopeApps: 'Opens and looks at {apps} in the background', scopeLookup: 'Checks the weather online',
  cardReadOnly: 'Taku will take a look. Read only.', cardAsk: 'Taku will take a look and ask before any change.',
  cardQueued: 'Taku is on it.', cardFailed: 'Couldn’t run', cardRefused: 'That didn’t go through. Try again.',
  inConversation: 'In {name}',
  notificationsOne: '1 notification', notifications: '{n} notifications', eventsOne: '1 event', events: '{n} events', more: 'and {n} more',
  meeting: 'Meeting', startsIn: 'Starts in {n} min', startsNow: 'Starts now', started: 'Started {n} min ago',
  arrivedAt: 'Arrived at {place}', memoryNudge: 'Memory nudge', acceptedHint: 'Accepted hint', scheduledRun: 'Scheduled run', scheduledFor: 'Scheduled for {time}',
  timedWait: 'Timed wait', waitTimedOut: 'The wait timed out', waitReceived: 'The wait got its event',
  'task.completed': 'A task finished', 'task.failed': 'A task didn’t finish', 'task.needs_user': 'A task needs you', 'task.cancelled': 'A task was cancelled', 'task.other': 'A task ended',
  wokenBy: 'Woken by {source}',
} as const;

export type ProactiveTextKey = keyof typeof en;

const zh: Record<ProactiveTextKey, string> = {
  title: '主动性', back: '返回', close: '关闭', cancel: '取消', retry: '重试', done: '完成',
  lead: '无需你发消息，也能唤醒 Taku 的事件。',
  entrySubtitle: '可以主动唤醒 Taku 的事件', entryOff: '未开启',
  entrySourceOne: '1 个事件源已开启', entrySources: '{n} 个事件源已开启', entryWaitingOne: '1 条等你确认', entryWaiting: '{n} 条等你确认',
  loading: '正在读取…', readFailed: '无法读取主动性设置', refreshFailed: '刷新失败，当前显示上次读取的状态。', updateFailed: '未能更新',
  errorUnavailable: '任务服务尚未连接。', errorUnsupported: '请更新 Taku 系统后再管理主动性。',
  errorLocked: '解锁手机后才能管理主动性。', errorInvalid: '任务服务返回的状态无法识别。',
  errorNotFound: '该订阅已不存在，当前显示最新状态。', errorStale: '已在别处更改，当前显示最新状态。',
  errorClosed: '这条提议已关闭。', errorCapacity: '这个对话的订阅数量已达上限。',
  errorSchedule: '这个时间设置无效。', errorQuiet: '免打扰需要两个不同的时间。',
  errorNoConversation: '请先给 TAKU 发一条消息，订阅需要一个可以唤醒的对话。',
  errorDenied: '这项修改不允许在此处进行。', errorGeneric: '请稍后重试。',

  waitingSection: '等你确认', privateSection: '隐私事件源', privateNote: '只有你能开启。',
  workSection: '任务与定时', otherSection: '其他订阅',

  quietTitle: '免打扰时段', quietOff: '未开启', quietEmpty: '请先开启一个事件源。',
  quietOn: '落在时段内的唤醒会顺延到 {end} 之后。', quietActive: '免打扰中', range: '{start} 至 {end}',
  quietMixed: '{total} 个订阅中有 {n} 个单独设置。', quietUnify: '统一设置', quietClear: '全部关闭',
  quietFrom: '开始', quietTo: '结束', quietEarlier: '提前', quietLater: '延后', quietZone: '时区 {zone}。',

  'source.notification': '通知', 'source.location_arrival': '位置到达', 'source.calendar': '日程',
  'source.live_tryon': '直播试穿',
  'body.live_tryon': '观看 TikTok 直播时显示穿搭邀请。遵守静默时段，每分钟最多一次。',
  'receives.live_tryon': '事件总线仅接收邀请编号和页面版本，不接收截图、视频或直播间文字。',
  'needs.live_tryon': '需要开启直播试穿建议、无障碍访问和通知权限。',
  'grant.live_tryon': '允许直播试穿邀请？',
  'match.live_tryon': '直播穿搭邀请',
  liveChoiceFact: '每次邀请均需确认',
  liveGrantTail: '每次邀请有效期 60 秒。只有点击「试穿」才会开始准备并打开按用量计费的云端摄像头会话。图像识别需要另行授权。',
  liveChoiceHint: '试穿 / 暂不 · 60 秒后失效 · 滑动取消。每分钟最多一次，静默时段的邀请直接跳过。此授权不会启动模型任务或授权购买。',
  'source.subagent': '任务完成', 'source.memory_nudge': 'Memory 轻推', 'source.cron': '定时任务', 'source.thread': '对话事件',
  'source.timer': '定时等待', 'source.connector': '已连接的应用',
  'body.notification': '其他应用发来的通知。', 'body.location_arrival': '到达 Taku 为你关注的地点。',
  'body.calendar': '会议开始前 15 分钟。', 'body.subagent': '其他对话里的任务结束时。',
  'body.memory_nudge': 'Taku Memory 的到期提醒和你接受的提示。', 'body.cron': '在你设定的时间唤醒 Taku。',
  'body.thread': '其他对话发出的事件。', 'body.other': '系统组件发出的事件。',
  'receives.notification': 'Taku 会收到其他应用通知的应用名、标题与正文，不含它自己的通知。',
  'receives.location_arrival': 'Taku 会收到地点、到达时间与大致位置。',
  'receives.calendar': 'Taku 会收到每场会议的标题、时间、地点与参会人。',
  'receives.subagent': 'Taku 会收到任务的结果状态与结果摘要。',
  'receives.memory_nudge': 'Taku 会收到提醒的标题与摘要。',
  'receives.cron': 'Taku 会收到计划的触发时间，以及你写下的说明。',
  'receives.connector': 'Taku 会收到已连接应用随每个事件报告的内容，例如发件人与主题。Taku 会尽量排除一次性验证码等敏感内容，但无法保证完全准确。',
  'receives.other': 'Taku 会收到发送方随每个事件附带的内容。',
  'needs.notification': '需要先为 Taku Memory 开启通知使用权。', 'needs.location_arrival': '仅限 Agent 设置了关注的地点。',
  'needs.memory_nudge': '需要先开启 Taku Memory。',
  'grant.notification': '允许 Taku 读取你的通知？', 'grant.location_arrival': '允许 Taku 知道你到达了哪里？',
  'grant.calendar': '允许 Taku 查看即将开始的会议？', 'grant.memory_nudge': '允许 Taku 接收 Memory 轻推？',
  grantTail: '每次唤醒前都会先问你，并且只读不改动。', grantAction: '允许',
  privateSource: '隐私事件源', openSource: '对 Taku 开放',

  stateOn: '已开启', statePaused: '已暂停', stateOff: '未开启',
  factAsk: '先询问', factAuto: '自动运行', factDigest: '汇总', factSilent: '静音',
  factHeldOne: '已收集 1 条', factHeld: '已收集 {n} 条', factPendingOne: '1 条待送达', factPending: '{n} 条待送达',
  lastEvent: '最近 {time}', noEvents: '还没有事件', recentOne: '近一天 1 条', recent: '近一天 {n} 条', nextRun: '下次 {time}',
  subscriptionOne: '1 个订阅', subscriptions: '{n} 个订阅', scheduleOne: '1 个定时', schedules: '{n} 个定时',
  justNow: '刚刚', minutesAgo: '{n} 分钟前', hoursAgo: '{n} 小时前', today: '今天 {time}', tomorrow: '明天 {time}',

  turnOn: '开启', notOn: '尚未开启',
  mainConversation: 'TAKU', taskConversation: '任务', otherConversation: '其他对话',
  byYou: '由你添加', byAgent: '由 Taku 添加', oneTimeWait: '一次性等待',
  'match.notification': '所有应用', 'match.location_arrival': '所有关注的地点', 'match.calendar': '所有日历',
  'match.subagent': '任何结果', 'match.memory_nudge': '所有轻推', 'match.any': '全部',
  'outcome.completed': '已完成', 'outcome.failed': '失败', 'outcome.needs_user': '待你处理', 'outcome.cancelled': '已取消',
  wakeLabel: '唤醒前', wakeAsk: '先问我', wakeAuto: '自动运行',
  deliveryLabel: '送达方式', deliveryNow: '立即', deliveryDigest: '汇总', deliverySilent: '静音',
  deliveryNowHint: '30 秒内唤醒。', deliveryDigestHint: '相近的事件合并为一次唤醒。',
  deliverySilentHint: '不唤醒，留到你下次发消息时一并参考。',
  permissionLabel: '被唤醒后，Taku 可以', permissionRead: '只读', permissionAsk: '询问后操作',
  permissionReadHint: '不会改动手机上的任何内容。', permissionAskHint: '每次改动前都会先问你。',
  showOptions: '展开选项', hideOptions: '收起选项',
  deleteSubscription: '删除订阅', deleteTitle: '删除这个订阅？', deleteBody: '尚未送达的事件会被丢弃。', deleteAction: '删除',

  newSchedule: '新建定时', noSchedules: '还没有定时任务', scheduleWhen: '时间', scheduleDaily: '每天', scheduleWeekdays: '工作日', scheduleWeekly: '每周',
  scheduleWhat: '要 Taku 做什么？', scheduleWhatHint: '根据日历帮我安排今天。', scheduleName: '名称', scheduleNameHint: '早间计划',
  scheduleAdd: '添加定时', scheduleDefault: '定时任务', scheduleTime: '时刻', hour: '小时', minute: '分钟', scheduleDays: '星期',
  until: '到 {time}', quietRange: '免打扰 {start} 至 {end}',
  'day.0': '周日', 'day.1': '周一', 'day.2': '周二', 'day.3': '周三', 'day.4': '周四', 'day.5': '周五', 'day.6': '周六',

  confirm: '确认执行', dismiss: '忽略', later: '稍后提醒', showNow: '立即查看', manage: '管理主动性',
  laterAt: '稍后 · {time}', closesAt: '{time} 关闭。',
  grantAsk: '允许此定时任务？', allowAlways: '允许此定时任务', allowOnce: '仅执行本次', notNow: '暂不', gotIt: '知道了',
  blockedTitle: '未能完成', pendingItems: '{n}/{total}',
  scopeRead: '只读', scopeAsk: '每次操作前都会先问你', scopeApps: '在后台打开并查看 {apps}', scopeLookup: '联网查询天气',
  cardReadOnly: 'Taku 会去看一眼，只读不改动。', cardAsk: 'Taku 会去处理，任何改动都会先问你。',
  cardQueued: 'Taku 正在处理。', cardFailed: '未能执行', cardRefused: '未能送达，请重试。',
  inConversation: '来自 {name}',
  notificationsOne: '1 条通知', notifications: '{n} 条通知', eventsOne: '1 个事件', events: '{n} 个事件', more: '另有 {n} 条',
  meeting: '会议', startsIn: '{n} 分钟后开始', startsNow: '即将开始', started: '已开始 {n} 分钟',
  arrivedAt: '已到达 {place}', memoryNudge: 'Memory 轻推', acceptedHint: '已接受的提示', scheduledRun: '定时运行', scheduledFor: '计划于 {time}',
  timedWait: '定时等待', waitTimedOut: '等待已超时', waitReceived: '等待的事件到了',
  'task.completed': '有任务完成了', 'task.failed': '有任务未完成', 'task.needs_user': '有任务在等你', 'task.cancelled': '有任务已取消', 'task.other': '有任务结束了',
  wokenBy: '由{source}唤醒',
};

const months = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'];

/** What a proposal card or a waiting row says: built from the events' own fields, as plain text. */
export interface ProposalContent {
  title: string;
  /** What a schedule will do each time, whole and as written: the user allows it by this text. '' for any other source. */
  instructions: string;
  /** Up to three lines of the events' text. */
  lines: string[];
  /** Short facts, shown joined by a middle dot. */
  facts: string[];
}

export type ProactiveText = ((key: ProactiveTextKey, values?: Record<string, string | number>) => string) & {
  language: Language;
  /** The name of a source; an unknown one keeps its own identifier. */
  source: (source: string) => string;
  sourceBody: (source: string) => string;
  receives: (source: string) => string;
  /** What the source depends on outside this page, or '' when nothing. */
  needs: (source: string) => string;
  error: (code: EventErrorCode) => string;
  plural: (one: ProactiveTextKey, many: ProactiveTextKey, n: number) => string;
  elapsed: (time: RelativeTime) => string;
  /** A coming or past moment: its clock today, "tomorrow 08:00", or the date and clock. */
  moment: (at: number, now: number) => string;
  /** What a binding listens to within its source. */
  match: (binding: Pick<EventBinding, 'source' | 'matchKey'>) => string;
  schedule: (expr: string) => string;
  /** What allowing a schedule means: when it runs, in which time zone, and what its runs may do in the mode the grant keeps. */
  terms: (binding: Pick<EventBinding, 'cron' | 'permissionMode' | 'requestedScope'>) => string[];
  content: (view: Pick<ProposalView, 'binding' | 'events' | 'missing'>, now: number) => ProposalContent;
  wake: (frame: WakeFrame) => string;
};

const has = (table: Record<string, string>, key: string): key is ProactiveTextKey => Object.hasOwn(table, key);

export function proactiveTextFor(language: Language): ProactiveText {
  const table = language === 'zh' ? zh : en;
  const t = ((key: ProactiveTextKey, values: Record<string, string | number> = {}) =>
    table[key].replace(/\{(\w+)\}/g, (match, name: string) => name in values ? String(values[name]) : match)) as ProactiveText;
  const join = (parts: string[]) => parts.filter(Boolean).join(language === 'zh' ? '、' : ', ');
  t.language = language;
  t.source = source => has(table, `source.${source}`) ? t(`source.${source}` as ProactiveTextKey) : source;
  t.sourceBody = source => has(table, `body.${source}`) ? t(`body.${source}` as ProactiveTextKey) : t('body.other');
  t.receives = source => has(table, `receives.${source}`) ? t(`receives.${source}` as ProactiveTextKey) : t('receives.other');
  t.needs = source => has(table, `needs.${source}`) ? t(`needs.${source}` as ProactiveTextKey) : '';
  t.error = code => t(code === 'UNSUPPORTED' ? 'errorUnsupported' : code === 'UNAVAILABLE' ? 'errorUnavailable' : code === 'LOCKED' ? 'errorLocked'
    : code === 'INVALID_RESPONSE' ? 'errorInvalid' : code === 'NOT_FOUND' ? 'errorNotFound' : code === 'STALE' ? 'errorStale' : code === 'CLOSED' ? 'errorClosed'
    : code === 'CAPACITY' ? 'errorCapacity' : code === 'INVALID_SCHEDULE' ? 'errorSchedule' : code === 'INVALID_QUIET_HOURS' ? 'errorQuiet'
    : code === 'NO_CONVERSATION' ? 'errorNoConversation' : code === 'PERMISSION_DENIED' ? 'errorDenied' : 'errorGeneric');
  t.plural = (one, many, n) => n === 1 ? t(one) : t(many, {n});
  const date = (at: number) => { const value = new Date(at); return language === 'zh' ? `${value.getMonth() + 1}月${value.getDate()}日` : `${months[value.getMonth()]} ${value.getDate()}`; };
  t.elapsed = time => time.kind === 'now' ? t('justNow') : time.kind === 'minutes' ? t('minutesAgo', {n: time.value}) : time.kind === 'hours' ? t('hoursAgo', {n: time.value})
    : language === 'zh' ? `${time.month}月${time.day}日` : `${months[time.month - 1]} ${time.day}`;
  t.moment = (at, now) => {
    const clock = localClock(at), day = dayOffset(at, now);
    return day === 'today' ? clock : day === 'tomorrow' ? t('tomorrow', {time: clock}) : `${date(at)} ${clock}`;
  };
  t.match = binding => {
    if (binding.matchKey === '*') return has(table, `match.${binding.source}`) ? t(`match.${binding.source}` as ProactiveTextKey) : t('match.any');
    if (binding.source === 'subagent' && has(table, `outcome.${binding.matchKey}`)) return t(`outcome.${binding.matchKey}` as ProactiveTextKey);
    return binding.matchKey;
  };
  t.schedule = expr => {
    const pattern = schedulePattern(expr);
    if (pattern.kind === 'custom') return expr;
    const clock = `${String(pattern.hour).padStart(2, '0')}:${String(pattern.minute).padStart(2, '0')}`;
    const days = pattern.kind === 'daily' ? t('scheduleDaily') : pattern.kind === 'weekdays' ? t('scheduleWeekdays')
      : join(pattern.days.map(day => t(`day.${day}` as ProactiveTextKey)));
    return `${days} · ${clock}`;
  };

  // An `ask` grant ignores the scope (the bus's EventReach): nothing in it runs without its own question.
  t.terms = ({cron, permissionMode, requestedScope: {capabilities, packages}}) => cron ? [t.schedule(cron.expr), cron.timeZone,
    permissionMode === 'ask' ? t('scopeAsk') : capabilities.length ? [capabilities.includes('background_apps') ? t('scopeApps', {apps: join(packages)}) : '', capabilities.includes('web_lookup') ? t('scopeLookup') : '']
      .filter(Boolean).join(' · ') : t('scopeRead')].filter(Boolean) : [];

  /** One event as one line, for a proposal that carries several. */
  const headline = (event: EventRecord): string => {
    const digest = eventDigest(event);
    switch (digest.kind) {
      case 'notification': return [digest.app, digest.title || digest.text].filter(Boolean).join(' · ');
      case 'calendar': return [digest.title || t('meeting'), digest.begin ? localClock(digest.begin) : ''].filter(Boolean).join(' · ');
      case 'arrival': return t('arrivedAt', {place: digest.place});
      case 'task': return digest.summary || taskTitle(digest.status);
      case 'memory': return digest.title || digest.summary || t('memoryNudge');
      case 'hint': return [t('acceptedHint'), digest.app].filter(Boolean).join(' · ');
      case 'connector': return [digest.app, digest.title || digest.text].filter(Boolean).join(' · ');
      case 'schedule': return t('scheduledRun');
      case 'wait': return t('waitTimedOut');
      case 'thread': return [digest.topic, ...digest.facts].join(' · ');
      default: return digest.matchKey;
    }
  };
  const taskTitle = (status: string) => has(table, `task.${status}`) ? t(`task.${status}` as ProactiveTextKey) : t('task.other');

  /** What woke it, in short. Never what the user is asked to allow: that is the instructions. */
  const summary = ({binding, events, missing}: Parameters<ProactiveText['content']>[0], now: number): Omit<ProposalContent, 'instructions'> => {
    const total = events.length + missing;
    const fallback = binding.label || t.source(binding.source);
    // A schedule is named by itself, before its first run and when that run's event has left the log.
    if (binding.cron && !events.length) return {title: binding.label || t('scheduleDefault'), lines: [], facts: []};
    // Nothing of the events can be read any more: say what woke, and how much.
    if (!events.length) return {title: fallback, lines: [], facts: total > 0 ? [t.plural('eventsOne', 'events', total)] : []};
    if (total > 1) {
      const shown = events.slice(-3).reverse().map(headline).filter(Boolean).map(line => clip(line, 120));
      const title = binding.source === 'notification' ? t.plural('notificationsOne', 'notifications', total) : t.plural('eventsOne', 'events', total);
      return {title, lines: shown, facts: total > shown.length ? [t('more', {n: total - shown.length})] : []};
    }
    const event = events[0], digest = eventDigest(event);
    switch (digest.kind) {
      case 'notification':
        return {title: digest.title || digest.app, lines: digest.text ? [digest.text] : [],
          facts: [digest.title ? digest.app : '', digest.conversation && digest.conversation !== digest.title ? digest.conversation : ''].filter(Boolean)};
      case 'calendar': {
        const minutes = digest.begin ? Math.round((digest.begin - now) / 60_000) : 0;
        const starts = !digest.begin ? '' : minutes > 0 ? t('startsIn', {n: minutes}) : minutes === 0 ? t('startsNow') : t('started', {n: -minutes});
        const range = digest.begin ? digest.end > digest.begin ? t('range', {start: localClock(digest.begin), end: localClock(digest.end)}) : localClock(digest.begin) : '';
        return {title: digest.title || t('meeting'), lines: [], facts: [starts, range, digest.location].filter(Boolean)};
      }
      case 'arrival':
        return {title: t('arrivedAt', {place: digest.place}), lines: [], facts: [localClock(digest.arrivedAt)]};
      case 'task':
        return {title: taskTitle(digest.status), lines: digest.summary ? [digest.summary] : [], facts: []};
      case 'memory':
        return {title: digest.title || t('memoryNudge'), lines: digest.summary ? [digest.summary] : [], facts: []};
      case 'hint':
        return {title: t('acceptedHint'), lines: [], facts: [digest.app].filter(Boolean)};
      case 'connector':
        return {title: digest.title || digest.app, lines: digest.text ? [digest.text] : [], facts: [digest.title ? digest.app : '', digest.from].filter(Boolean)};
      case 'schedule': {
        const at = Date.parse(digest.scheduledFor);
        return {title: binding.label || t('scheduledRun'), lines: [], facts: Number.isFinite(at) ? [t('scheduledFor', {time: localClock(at)})] : []};
      }
      case 'wait':
        return {title: binding.label || t('timedWait'), lines: [], facts: [t('waitTimedOut')]};
      case 'thread':
        return {title: binding.label || digest.topic, lines: digest.facts.slice(0, 3), facts: binding.label ? [digest.topic] : []};
      default:
        return {title: fallback, lines: [], facts: [t.plural('eventsOne', 'events', 1)]};
    }
  };
  t.content = (view, now) => ({...summary(view, now), instructions: view.binding.cron ? view.binding.instructions.trim() : ''});

  t.wake = frame => frame.wait === 'timedOut' ? t('waitTimedOut') : frame.wait === 'received' ? t('waitReceived') : t('wokenBy', {source: t.source(frame.source)});
  return t;
}
