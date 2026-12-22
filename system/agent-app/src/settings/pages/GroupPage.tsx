import React, {useState} from 'react';
import {View} from 'react-native';
import {Button, Divider, IconButton, ListGroup, ListRow, SmoothSurface, TakuText, TextField, radius, size, space, useTakuTheme} from '../../design-system';
import {confirm, Note, Page, useOperation, useOverlay, useSettings} from '../kit';
import {modelName, move, validGroupId} from '../model';

/**
 * One model group: its fixed ID, a name and the models it tries in order, which can be added,
 * moved and removed. Saved with Save; Delete asks first and is refused while a scene uses it.
 */
export function GroupPage({params}: {params: Record<string, string>}) {
  const {t, call, back, toast, system, refreshSystem} = useSettings();
  const overlay = useOverlay();
  const {colors} = useTakuTheme();
  const {busy, run} = useOperation();
  const existing = params.id ? system?.groups.find(group => group.id === params.id) : undefined;
  const create = !existing;
  const [id, setId] = useState(existing?.id ?? '');
  const [name, setName] = useState(existing?.name ?? '');
  const [members, setMembers] = useState<string[]>(existing?.members ?? []);
  const [draft, setDraft] = useState('');
  const [error, setError] = useState('');
  if (!system) return null;

  const add = () => {
    const model = draft.trim();
    if (!model) return;
    setMembers([...members, model]);
    setDraft('');
    setError('');
  };
  const save = () => {
    const groupId = id.trim(), groupName = name.trim();
    if (!validGroupId(groupId) || !groupName) { setError(t('errorGroup')); return; }
    if (!members.length) { setError(t('errorMembers')); return; }
    void run(async () => {
      await call('manageSystemAi', {operation: 'saveGroup', id: groupId, name: groupName, members, create});
      refreshSystem();
      toast(t('runtimeSaved'));
      back();
    });
  };
  const remove = () => confirm(overlay, t, {
    title: t('deleteGroupTitle', {name: name.trim() || id}), message: t('deleteGroupBody'), confirmLabel: t('deleteGroup'), destructive: true,
    onConfirm: () => void run(async () => {
      await call('deleteSystemAiGroup', {group: id});
      refreshSystem();
      toast(t('groupDeleted'));
      back();
    }),
  });

  return <Page title={create ? t('addGroup') : name.trim() || id}>
    <ListGroup>
      {create ? <View style={{paddingVertical: space.standard}}>
        <TextField label={t('groupId')} value={id} onChangeText={value => { setId(value); setError(''); }} placeholder={t('groupIdPlaceholder')}
          autoCapitalize="none" autoCorrect={false} />
      </View> : <ListRow type="info" label={t('groupId')} value={id} />}
      <View style={{paddingVertical: space.standard}}>
        <TextField label={t('groupName')} value={name} onChangeText={value => { setName(value); setError(''); }} />
      </View>
    </ListGroup>
    <View style={{gap: space.standard}}>
      <TakuText variant="label/16" accessibilityRole="header">{t('groupModels')}</TakuText>
      <SmoothSurface fill={colors.fills.tagBackground} radius={radius.cardsAndMenus} style={{paddingHorizontal: space.regular}}>
        {members.map((model, index) => <View key={`${model}-${index}`}>
          {index > 0 ? <Divider /> : null}
          <View style={{minHeight: size.listRow.minHeight, flexDirection: 'row', alignItems: 'center', gap: space.small, paddingVertical: space.small}}>
            <View style={{flex: 1}}>
              <TakuText variant="body/16-24">{modelName(model, system.models, t)}</TakuText>
              <TakuText variant="caption/12-compact" color="secondary">{model}</TakuText>
            </View>
            <IconButton icon="chevronUp" hierarchy="tertiary" size="compact" accessibilityLabel={t('moveUp')} disabled={index === 0}
              onPress={() => setMembers(move(members, index, -1))} />
            <IconButton icon="chevronDown" hierarchy="tertiary" size="compact" accessibilityLabel={t('moveDown')} disabled={index === members.length - 1}
              onPress={() => setMembers(move(members, index, 1))} />
            <IconButton icon="close" hierarchy="tertiary" size="compact" accessibilityLabel={t('removeModel')}
              onPress={() => setMembers(members.filter((_, item) => item !== index))} />
          </View>
        </View>)}
        {members.length ? <Divider /> : null}
        <View style={{flexDirection: 'row', alignItems: 'center', gap: space.small, paddingVertical: space.regular}}>
          <TextField value={draft} onChangeText={setDraft} placeholder={t('modelIdPlaceholder')} autoCapitalize="none" autoCorrect={false}
            returnKeyType="done" onSubmitEditing={add} style={{flex: 1}} />
          <Button label={t('addModel')} hierarchy="secondary" disabled={!draft.trim()} onPress={add} />
        </View>
      </SmoothSurface>
      {error ? <Note tone="destructive">{error}</Note> : null}
    </View>
    <Button label={t('save')} hierarchy="primary" fill disabled={busy} onPress={save} style={{flexBasis: 'auto'}} />
    {!create ? <ListGroup><ListRow type="destructive" label={t('deleteGroup')} disabled={busy} onPress={remove} /></ListGroup> : null}
  </Page>;
}
