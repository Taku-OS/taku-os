import {BridgeError} from './client.ts';
import {relayErrorText} from './errors.ts';
import {accountLabel, type RelayMachine, type RelayQuota} from './relayFlow.ts';

const describeRelayError = (failure: unknown): string => failure instanceof BridgeError
  ? relayErrorText[failure.code] ?? 'Taku Relay couldn’t complete the request. Try again.'
  : 'Taku Relay didn’t answer. Try again.';

interface Snapshot {
  revision: number;
  signedIn: boolean | null;
  account: ReturnType<typeof accountLabel>;
  machines: RelayMachine[] | null;
  quota: RelayQuota | null;
  error: string;
  retryUntil: number;
}

const empty = {signedIn: null, account: null, machines: null, quota: null, error: '', retryUntil: 0};

export class RelayAccountState {
  private snapshot: Snapshot = {...empty, revision: 0};
  private flight: Promise<RelayMachine[] | null> | null = null;
  private listeners = new Set<() => void>();
  private readonly source: {
    status(): Promise<{signedIn: boolean}>;
    machines(): Promise<{machines: RelayMachine[]; quota: RelayQuota}>;
    email(): Promise<string | null | undefined>;
  };

  constructor(source: RelayAccountState['source']) { this.source = source; }
  get = () => this.snapshot;
  subscribe = (listener: () => void) => {
    this.listeners.add(listener);
    return () => { this.listeners.delete(listener); };
  };
  private update(patch: Partial<Snapshot>) {
    this.snapshot = {...this.snapshot, ...patch};
    this.listeners.forEach(listener => listener());
  }

  reset = () => {
    this.flight = null;
    this.update({...empty, revision: this.snapshot.revision + 1});
  };
  clearRetry = () => this.update({retryUntil: 0});
  fail = (failure: unknown) => {
    const error = describeRelayError(failure);
    if (failure instanceof BridgeError && ['ERR_NOT_SIGNED_IN', 'ERR_RELAY_SIGN_IN'].includes(failure.code)) {
      this.reset();
      this.update({signedIn: false, error});
    } else if (failure instanceof BridgeError && ['SLOW_DOWN', 'RATE_LIMITED'].includes(failure.code)) {
      const retry = Number(failure.details?.retryAfter);
      this.update({error, retryUntil: Date.now() + Math.min(3600, retry > 0 ? retry : 60) * 1000});
    } else this.update({error});
    return error;
  };

  refresh = (): Promise<RelayMachine[] | null> => {
    if (this.flight) return this.flight;
    const result = this.read(this.snapshot.revision).finally(() => {
      if (this.flight === result) this.flight = null;
    });
    this.flight = result;
    return result;
  };

  private async read(revision: number) {
    const current = () => revision === this.snapshot.revision;
    try {
      const status = await this.source.status();
      if (!current()) return null;
      if (!status.signedIn) {
        if (this.snapshot.signedIn === true) this.reset();
        this.update({...empty, signedIn: false});
        return null;
      }
      const [result, email] = await Promise.all([this.source.machines(), this.source.email().catch(() => null)]);
      if (!current()) return null;
      this.update({...result, signedIn: true, account: accountLabel(email), error: ''});
      return result.machines;
    } catch (failure) {
      if (current()) this.fail(failure);
      return null;
    }
  }
}
