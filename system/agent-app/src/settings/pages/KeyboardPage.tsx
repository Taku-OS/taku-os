import React, {useCallback, useEffect, useRef, useState} from 'react';
import {AppState, View} from 'react-native';
import {EmptyState, ListGroup, ListRow, SearchField, SkeletonRow, space} from '../../design-system';
import {switchReplies, toggleApp} from '../keyboardWrites';
import {NotedGroup, Page, SelectSheet, useOperation, useSettings} from '../kit';

/** The Taku keyboard's reply-suggestion settings (`content://org.agentos.inputmethod.ai-replies` `settings`). */
export type KeyboardState = {
  enabled: boolean;
  /** An image model id, or "" for the Agent › Feature models › Keyboard replies group. */
  model: string;
  apps: string[];
  candidates: {package: string; label: string}[];
  models: {id: string; name: string}[];
  sceneGroup: {id: string; name: string} | null;
};

/**
 * Settings › Keyboard: AI reply suggestions in the Taku keyboard, its image model (the Models
 * group by default) and the apps it may run in (none until you allow them).
 */
export function KeyboardPage() {
  const {t, device, call, system, refreshSystem} = useSettings();
  const [state, setState] = useState<KeyboardState | null>(null);
  const [failed, setFailed] = useState(false);
  const [query, setQuery] = useState('');
  const [sheet, setSheet] = useState(false);
  const {busy, run} = useOperation();
  const mounted = useRef(true);
  const read = useCallback(() => {
    void device.keyboard<KeyboardState>({action: 'read'}).then(next => { if (mounted.current) { setState(next); setFailed(false); } },
      () => { if (mounted.current) setFailed(true); });
  }, [device]);
  useEffect(() => {
    mounted.current = true;
    // Reads the keyboard's settings owner (an external system) on open and on return.
    read();
    const subscription = AppState.addEventListener('change', next => { if (next === 'active') read(); });
    return () => { mounted.current = false; subscription.remove(); };
  }, [read]);
  // A keyboard without the settings provider (released before it) still has its own reply-suggestion page.
  if (!state) return <Page title={t('keyboard')}>
    <ListGroup>{failed ? <ListRow type="info" label={t('keyboardUnavailable')} /> : <SkeletonRow note />}</ListGroup>
    <ListGroup>
      {failed ? <ListRow type="external" label={t('aiReplies')} onPress={() => void call('manageSystemAi', {operation: 'openFeature', feature: 'ime'}).catch(() => undefined)} /> : null}
      <ListRow type="external" label={t('inputMethods')} onPress={() => void device.openPage('inputMethods')} />
    </ListGroup>
  </Page>;
  const owners = {
    keyboard: (request: Record<string, unknown>) => device.keyboard<KeyboardState>(request),
    setImeAccess: (enabled: boolean) => call('manageSystemAi', {operation: 'setApp', app: 'ime', enabled}),
  };
  /**
   * A keyboard write. After a refusal the keyboard is read again, and AI access too when the write
   * involved it ([touchesAccess]), so after a partial failure the page shows what each owner now holds.
   */
  const write = (operation: () => Promise<KeyboardState>, touchesAccess = false) => void run(async () => {
    try {
      const next = await operation();
      if (mounted.current) setState(next);
    } catch (problem) {
      read();
      throw problem;
    } finally {
      if (touchesAccess) refreshSystem();
    }
  });
  const configure = (fields: Partial<Pick<KeyboardState, 'model'>>) => write(() => owners.keyboard({action: 'configure', ...fields}));
  // One switch: turning suggestions on also lets the keyboard use AI (Agent › AI access › Keyboard).
  const imeBlocked = system?.apps.some(app => app.id === 'ime' && !app.enabled) ?? false;
  const allowed = new Set(state.apps);
  const search = query.trim().toLowerCase();
  // Allowed apps first, so a long list still shows what is on.
  const apps = state.candidates.filter(app => !search || app.label.toLowerCase().includes(search) || app.package.includes(search))
    .sort((a, b) => Number(allowed.has(b.package)) - Number(allowed.has(a.package)) || a.label.localeCompare(b.label));
  const modelName = state.model ? state.models.find(model => model.id === state.model)?.name ?? state.model : t('repliesModelFollow');
  return <Page title={t('keyboard')}>
    <ListGroup title={t('groupReplySuggestions')}>
      <ListRow type="toggle" label={t('aiReplies')} note={t('aiRepliesNote')} selected={state.enabled} disabled={busy}
        onValueChange={enabled => write(() => switchReplies(owners, enabled, imeBlocked), true)} />
      <ListRow label={t('repliesModel')} value={modelName} disabled={busy || !state.enabled} onPress={() => setSheet(true)} />
    </ListGroup>
    <NotedGroup title={t('groupAllowedApps')} note={t('allowedCount', {n: allowed.size})}>
      <View style={{paddingVertical: space.regular}}>
        <SearchField value={query} onChangeText={setQuery} placeholder={t('searchApps')} onClear={() => setQuery('')} />
      </View>
      {apps.length ? apps.map(app => <ListRow key={app.package} type="toggle" label={app.label} selected={allowed.has(app.package)}
        disabled={busy || !state.enabled} onValueChange={on => write(() => toggleApp(owners, app.package, on))} />)
        : <EmptyState message={t('noApps')} />}
    </NotedGroup>
    <ListGroup>
      <ListRow type="external" label={t('keyboardSettings')} onPress={() => void device.openPage('keyboardApp')} />
      <ListRow type="external" label={t('inputMethods')} onPress={() => void device.openPage('inputMethods')} />
    </ListGroup>
    <SelectSheet visible={sheet} title={t('repliesModel')} empty={t('repliesNoModels')} onClose={() => setSheet(false)} options={[
      {key: '-follow', label: t('repliesModelFollow'), note: t('repliesModelFollowNote', {name: state.sceneGroup?.name ?? t('notSet')}),
        selected: !state.model, onSelect: () => configure({model: ''})},
      ...state.models.map(model => ({key: model.id, label: model.name, selected: model.id === state.model, onSelect: () => configure({model: model.id})})),
    ]} />
  </Page>;
}
