/** Taku Home (2-5) list rules, kept free of React for tests. */

/**
 * One conversation in the Taku Home list; updatedAt may be seconds or milliseconds. The sidebar's
 * Task rows also read the user's latest message, the last activity (ms) and the unread mark.
 */
export type TakuHomeThread = {id: string; title: string; preview: string; updatedAt: number;
  lastUserText?: string; lastReplyText?: string; activityAt?: number; unread?: boolean; working?: boolean};

/** Figma 2-5 dates: "1 Nov" (day month), "11月1日" in Chinese; thread times may be seconds or ms. */
export function shortDate(value: number, language: 'en' | 'zh'): string {
  const date = new Date(value < 100_000_000_000 ? value * 1000 : value);
  const months = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'];
  return language === 'zh' ? `${date.getMonth() + 1}月${date.getDate()}日` : `${date.getDate()} ${months[date.getMonth()]}`;
}

/**
 * Sidebar search times (Figma 2-2): "2 mins" / "3 hrs" within a day, then the short date.
 * Chinese reads "2 分钟" / "3 小时". A time in the future counts as now.
 */
export function recentTime(value: number, now: number, language: 'en' | 'zh'): string {
  const at = value < 100_000_000_000 ? value * 1000 : value;
  const minutes = Math.max(1, Math.floor((now - at) / 60_000));
  if (minutes < 60) return language === 'zh' ? `${minutes} 分钟` : `${minutes} ${minutes === 1 ? 'min' : 'mins'}`;
  const hours = Math.floor(minutes / 60);
  if (hours < 24) return language === 'zh' ? `${hours} 小时` : `${hours} ${hours === 1 ? 'hr' : 'hrs'}`;
  return shortDate(at, language);
}

/**
 * The sidebar Task row's time (Figma 0-0 1725:3070): the clock time today ("12:56 PM", "12:56"),
 * the weekday within the past week ("Friday", "星期五"), then the short date. 0 is no time.
 */
export function listTime(value: number, now: number, language: 'en' | 'zh'): string {
  if (!(value > 0)) return '';
  const at = new Date(value < 100_000_000_000 ? value * 1000 : value), today = new Date(now);
  const midnight = new Date(today.getFullYear(), today.getMonth(), today.getDate()).getTime();
  if (at.getTime() >= midnight) {
    const hours = at.getHours(), minutes = String(at.getMinutes()).padStart(2, '0');
    return language === 'zh' ? `${hours}:${minutes}` : `${hours % 12 || 12}:${minutes} ${hours < 12 ? 'AM' : 'PM'}`;
  }
  if (at.getTime() >= midnight - 6 * 86_400_000) {
    const days = language === 'zh' ? ['星期日', '星期一', '星期二', '星期三', '星期四', '星期五', '星期六']
      : ['Sunday', 'Monday', 'Tuesday', 'Wednesday', 'Thursday', 'Friday', 'Saturday'];
    return days[at.getDay()];
  }
  return shortDate(at.getTime(), language);
}

/** The Task row's second line: the user's latest message, else the first one (Codex's preview). */
export function latestRequest(thread: TakuHomeThread): string {
  return thread.lastUserText || thread.preview;
}

/** Search matches a chat's title, first or latest message, case-insensitively. */
export function matchingChats(threads: readonly TakuHomeThread[], query: string): TakuHomeThread[] {
  const q = query.trim().toLowerCase();
  return q ? threads.filter(t => [t.title, t.preview, t.lastUserText ?? ''].some(text => text.toLowerCase().includes(q))) : [...threads];
}
