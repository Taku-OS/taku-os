import {callAgent} from './agent';
import {retryWhileBusy} from './gatewayLoad';
import {createNativeEventsRepository} from '../model/proactiveEventsRepository';
import type {ProactiveEventsRepository} from '../model/proactiveEvents';

/**
 * The event bus through the Assistant gateway's `events` action. Its reads may simply be asked
 * again when the gateway has no room, and its changes answer in a few bytes, so for them too BUSY
 * is decided before anything ran (see gatewayLoad) and a second ask never does a thing twice.
 */
export function createEventsRepository(): ProactiveEventsRepository {
  return createNativeEventsRepository((operation, args) => retryWhileBusy(() => callAgent('events', {operation, args})));
}
