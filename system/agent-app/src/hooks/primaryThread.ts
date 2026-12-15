import AsyncStorage from '@react-native-async-storage/async-storage';

/** Where this device records TAKU's own thread (the one persistent main conversation of Single Chat). */
export const PRIMARY_THREAD = 'taku.agent.primaryThread.v1';
/**
 * Stored under PRIMARY_THREAD while TAKU has no thread of its own. A word, because AsyncStorage
 * reads an empty string back as null, which would say no main conversation was ever recorded.
 */
export const NO_PRIMARY_THREAD = 'none';

/**
 * TAKU's own thread, for a page outside the chat (Proactivity binds what it switches on to it).
 * '' when none was recorded, TAKU was started afresh and has no thread yet, or storage cannot be
 * read: the caller then has no conversation to name, and says so.
 */
export async function readPrimaryThread(): Promise<string> {
  try {
    const recorded = await AsyncStorage.getItem(PRIMARY_THREAD);
    return recorded && recorded !== NO_PRIMARY_THREAD ? recorded : '';
  } catch {
    return '';
  }
}
