import type {IconName} from '../components/Icon';

/**
 * The glyph of an event source, the same on the Proactivity page, the proposal cards and the wake
 * markers. Design-system icons only (theme/icons.json); a source without one of its own is a bolt.
 */
const glyphs: Record<string, IconName> = {
  notification: 'bell', location_arrival: 'location', calendar: 'calendar', subagent: 'check_circle', memory_nudge: 'lightbulb',
  cron: 'schedule', timer: 'schedule', thread: 'chat',
};

export const sourceIcon = (source: string): IconName => glyphs[source] ?? 'bolt';
