import {confirm, type useOperation, useOverlay, useSettings} from './kit';
import {AGY, agyRuntimeView, type AgentRuntime} from './model';

/** Account setup and the runtime picker use the same explicit, revalidated switch. */
export function useAgySwitch(run: ReturnType<typeof useOperation>['run'], changed: () => void) {
  const {call, t, refreshSystem, toast} = useSettings();
  const overlay = useOverlay();
  return (model: string) => confirm(overlay, t, {
    title: t('rtAgySelect'), message: t('rtAgyChange', {model}), confirmLabel: t('rtUse', {name: AGY}),
    onConfirm: () => void run(async () => {
      const now = agyRuntimeView(await call<AgentRuntime>('runtime/read', {id: AGY}));
      if (!now.ready || now.selected !== model) throw new Error('AGY_MODEL_UNAVAILABLE');
      await call('runtime/select', {id: AGY});
      refreshSystem();
      toast(t('updated'));
      changed();
    }),
  });
}
