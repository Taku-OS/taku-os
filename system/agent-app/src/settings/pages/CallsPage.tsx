import React, {useState} from 'react';
import {EmptyState, ListGroup, ListRow} from '../../design-system';
import {InlineDialog, Page, useOverlay, useSettings} from '../kit';
import {callReason, callSections, callStatus, consumerName, modelName, type UsageRecord} from '../model';

/**
 * Recent AI calls of Taku features: today, then earlier, newest first. A call that did not complete
 * says why when tapped.
 */
export function CallsPage() {
  const {t, system} = useSettings();
  const overlay = useOverlay();
  const [now] = useState(Date.now);
  if (!system) return null;
  const sections = callSections(system.usage, now);
  const row = (record: UsageRecord, index: number) => {
    const model = modelName(record.model, system.models, t);
    const status = callStatus(record, t);
    const reason = callReason(record, t);
    const time = new Date(record.at).toLocaleTimeString([], {hour: '2-digit', minute: '2-digit'});
    const seconds = t('callSeconds', {n: (record.elapsedMs / 1000).toFixed(1)});
    return <ListRow key={`${record.at}-${index}`} type={reason ? 'nav' : 'info'} label={consumerName(record.consumer, t)}
      note={t('callDetail', {model, status, time})} noteTone={record.status === 'completed' ? 'secondary' : 'destructive'} value={seconds}
      onPress={reason ? () => overlay.present(<InlineDialog title={consumerName(record.consumer, t)}
        message={`${model} · ${new Date(record.at).toLocaleString()}\n${reason}`} confirmLabel={t('confirm')} cancelLabel={t('back')}
        onConfirm={overlay.dismiss} onCancel={overlay.dismiss} />) : undefined} />;
  };
  return <Page title={t('recentCalls')}>
    {!system.usage.length ? <ListGroup><EmptyState message={t('noCalls')} /></ListGroup> : null}
    {sections.today.length ? <ListGroup title={t('today')}>{sections.today.map(row)}</ListGroup> : null}
    {sections.earlier.length ? <ListGroup title={t('earlier')}>{sections.earlier.map(row)}</ListGroup> : null}
  </Page>;
}
