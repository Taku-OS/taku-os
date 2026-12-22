import {useEffect} from 'react';
import {setWindowBackdrop} from '../native/agent';
import {holdChatBackdrop} from './chatBackdrop';

/**
 * The window blurs whatever lies under it (Feed, Home or another app) while a chat-styled screen
 * shows: the chat, its Panels pages and Settings. A change of appearance re-tints it at once
 * ([holdChatBackdrop]).
 */
export function useChatBackdrop(): void {
  useEffect(() => holdChatBackdrop(setWindowBackdrop), []);
}
