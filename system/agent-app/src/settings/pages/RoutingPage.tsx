import React, {useState} from 'react';
import {ListGroup, ListRow, TakuText, TextField} from '../../design-system';
import {DialogField, InlineDialog, NotedGroup, Page, SelectSheet, useOperation, useOverlay, useSettings, type DialogFailure} from '../kit';
import {boundGroup, builtInScenes, groupName, membersLine, sceneName, validSceneId, type ModelGroup} from '../model';

/**
 * Model groups and scenes: every group (tap to edit), and every scene binding, including scenes
 * this build has no feature row for. Built-in scenes always keep a binding.
 */
export function RoutingPage() {
  const {t, call, push, toast, system, refreshSystem} = useSettings();
  const overlay = useOverlay();
  const {busy, run} = useOperation();
  const [sceneSheet, setSceneSheet] = useState<string | null>(null);
  if (!system) return null;
  const scenes = Object.keys(system.bindings).sort((a, b) =>
    Number(!builtInScenes.includes(a)) - Number(!builtInScenes.includes(b)) || a.localeCompare(b));
  const bind = (scene: string, group: ModelGroup) => void run(async () => {
    await call('manageSystemAi', {operation: 'bindScene', scene, group: group.id});
    refreshSystem();
    toast(t('updated'));
  });
  const unbind = (scene: string) => void run(async () => {
    await call('manageSystemAi', {operation: 'unbindScene', scene});
    refreshSystem();
    toast(t('updated'));
  });
  const addScene = () => {
    if (!system.groups.length) { toast(t('addGroupFirst'), 'error'); return; }
    overlay.present(<SceneDialog groups={system.groups} onBind={(scene, group) => {
      overlay.dismiss();
      bind(scene, group);
    }} />);
  };

  return <Page title={t('advancedRouting')}>
    <NotedGroup title={t('groupsTitle')} note={t('groupsNote')}>
      {system.groups.map(group => <ListRow key={group.id} label={group.name?.trim() || group.id}
        note={`group/${group.id} · ${membersLine(group, system.models, t)}`} onPress={() => push({name: 'group', params: {id: group.id}})} />)}
      <ListRow type="action" label={t('addGroup')} onPress={() => push({name: 'group', params: {}})} />
    </NotedGroup>
    <NotedGroup title={t('scenesTitle')} note={t('scenesNote')}>
      {scenes.map(scene => {
        const group = boundGroup(system, scene);
        return <ListRow key={scene} label={sceneName(scene, t) ?? scene} note={sceneName(scene, t) ? scene : undefined}
          value={group ? group.name?.trim() || group.id : undefined} status={group ? undefined : {tone: 'error', label: t('groupUnavailable')}}
          disabled={busy} onPress={() => setSceneSheet(scene)} />;
      })}
      <ListRow type="action" label={t('addScene')} disabled={busy} onPress={addScene} />
    </NotedGroup>
    <SelectSheet visible={sceneSheet !== null} title={sceneSheet ? sceneName(sceneSheet, t) ?? sceneSheet : ''} onClose={() => setSceneSheet(null)}
      options={sceneSheet ? [
        ...system.groups.map(group => ({key: group.id, label: group.name?.trim() || groupName(group, t), note: `group/${group.id}`,
          selected: boundGroup(system, sceneSheet)?.id === group.id, onSelect: () => bind(sceneSheet, group)})),
        ...(builtInScenes.includes(sceneSheet) ? [] : [{key: '-remove', label: t('removeBinding'), selected: false, onSelect: () => unbind(sceneSheet)}]),
      ] : []} />
  </Page>;
}

/** A binding for any scene ID: the ID, then the group to send it to. */
function SceneDialog({groups, onBind}: {groups: ModelGroup[]; onBind: (scene: string, group: ModelGroup) => void}) {
  const {t} = useSettings();
  const overlay = useOverlay();
  const [scene, setScene] = useState('');
  const [group, setGroup] = useState<ModelGroup | null>(null);
  const [failure, setFailure] = useState<DialogFailure | null>(null);
  const submit = () => {
    const id = scene.trim();
    if (!validSceneId(id)) { setFailure({message: t('errorScene')}); return; }
    if (!group) { setFailure({message: t('addGroupFirst')}); return; }
    onBind(id, group);
  };
  return <InlineDialog title={t('addScene')} confirmLabel={t('save')} cancelLabel={t('cancel')} onCancel={overlay.dismiss} onConfirm={submit}>
    <DialogField failure={failure}>
      <TextField label={t('sceneId')} value={scene} onChangeText={value => { setScene(value); setFailure(null); }} placeholder={t('sceneIdPlaceholder')}
        autoCapitalize="none" autoCorrect={false} error={failure?.message} />
    </DialogField>
    <TakuText variant="caption/12-compact" color="secondary">{t('chooseGroup')}</TakuText>
    <ListGroup>
      {groups.map(item => <ListRow key={item.id} type="select" label={item.name?.trim() || item.id} selected={group?.id === item.id}
        onPress={() => setGroup(item)} />)}
    </ListGroup>
  </InlineDialog>;
}
