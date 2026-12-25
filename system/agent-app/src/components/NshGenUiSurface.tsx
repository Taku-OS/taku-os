import React, {useMemo, useState} from 'react';
import {StyleSheet, Text, View} from 'react-native';
import {requireNativeView} from 'expo';
import type {NshProjectRef} from '../model/nshGenUi';

type NativeSurfaceProps = {
  presentationRef: string;
  artifactKey: string;
  projectId: string;
  projectRevision: number;
  surfaceKind: string;
  paramsJson: string;
  grantsJson: string;
  style?: object;
  onMountStatus?: (event: {nativeEvent: {status?: string; code?: string; message?: string}}) => void;
  onContentSize?: (event: {nativeEvent: {height?: number; presentationRef?: string}}) => void;
};

const NativeSurface: React.ComponentType<NativeSurfaceProps> | null = (() => {
  try {
    return requireNativeView<NativeSurfaceProps>('TakuAgent', 'NshGenUiSurfaceView');
  } catch {
    return null;
  }
})();

export function NshGenUiSurface({
  project,
  surface,
  height = 360,
  fallbackText,
  compileState,
}: {
  project: NshProjectRef | null;
  surface: 'chat' | 'panels' | 'feed';
  height?: number;
  fallbackText?: string;
  compileState?: 'queued' | 'compiling' | 'compiled' | 'failed' | 'cancelled' | 'superseded';
}) {
  const [mountStatus, setMountStatus] = useState<'mounting' | 'mounted' | 'failed'>('mounting');
  const [mountError, setMountError] = useState('');
  const [measured, setMeasured] = useState<{key: string; height: number} | null>(null);
  const paramsJson = useMemo(() => JSON.stringify(project?.params ?? {}), [project?.params]);

  const measureKey = `${project?.presentationRef ?? ''}|${project?.artifactKey ?? ''}|${project?.projectRevision ?? 0}`;
  const maxHeight = surface === 'panels' ? 640 : surface === 'chat' ? 560 : 480;
  const resolvedHeight = measured?.key === measureKey ? measured.height : height;

  const readableFallback = fallbackText || project?.fallbackText || '';

  if (compileState === 'queued' || compileState === 'compiling') {
    return (
      <View style={styles.fallbackCard} testID="nsh-genui-compiling">
        <Text style={styles.statusText}>Compiling interactive UI on device…</Text>
        {!!readableFallback && <Text style={styles.fallbackText}>{readableFallback}</Text>}
      </View>
    );
  }

  if (!project || compileState === 'failed' || compileState === 'cancelled') {
    return (
      <View style={styles.fallbackCard} testID="nsh-genui-fallback">
        <Text style={styles.fallbackText}>
          {readableFallback || 'Interactive UI is currently unavailable.'}
        </Text>
      </View>
    );
  }

  return (
    <View style={styles.container} testID={`nsh-genui-${project.projectId}`}>
      {NativeSurface && mountStatus !== 'failed' ? (
        <NativeSurface
          presentationRef={project.presentationRef}
          artifactKey={project.artifactKey}
          projectId={project.projectId}
          projectRevision={project.projectRevision}
          surfaceKind={surface}
          paramsJson={paramsJson}
          grantsJson="{}"
          style={[styles.nativeSurface, {height: resolvedHeight}]}
          onMountStatus={(e) => {
            const st = e.nativeEvent.status;
            if (st === 'mounted') {
              setMountStatus('mounted');
              setMountError('');
            } else if (st === 'failed') {
              setMountStatus('failed');
              setMountError(e.nativeEvent.message || e.nativeEvent.code || 'Mount failed');
            }
          }}
          onContentSize={(e) => {
            const raw = e.nativeEvent.height;
            if (typeof raw === 'number' && Number.isFinite(raw) && raw > 0) {
              const clamped = Math.max(80, Math.min(maxHeight, Math.ceil(raw)));
              setMeasured((prev) =>
                prev && prev.key === measureKey && Math.abs(prev.height - clamped) < 2
                  ? prev
                  : {key: measureKey, height: clamped},
              );
            }
          }}
        />
      ) : (
        <View style={styles.fallbackCard}>
          <Text style={styles.fallbackText}>
            {readableFallback || (mountError ? `UI mount failed: ${mountError}` : 'Interactive UI unavailable')}
          </Text>
        </View>
      )}
    </View>
  );
}

const styles = StyleSheet.create({
  container: {
    borderRadius: 0,
    overflow: 'visible',
    backgroundColor: 'transparent',
  },
  nativeSurface: {
    width: '100%',
    backgroundColor: 'transparent',
  },
  fallbackCard: {
    padding: 16,
    gap: 8,
    backgroundColor: '#FFFFFF',
    borderRadius: 16,
    borderWidth: 1,
    borderColor: '#D6D6D8',
  },
  statusText: {
    fontSize: 13,
    fontWeight: '600',
    color: '#FF5A1F',
  },
  fallbackText: {
    fontSize: 14,
    lineHeight: 20,
    color: '#1B1B1B',
  },
  footer: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'space-between',
    paddingHorizontal: 12,
    paddingVertical: 8,
    backgroundColor: '#F1F1F3',
    borderTopWidth: 1,
    borderTopColor: '#D6D6D8',
  },
  metaText: {
    fontSize: 11,
    color: '#5C5C5E',
  },
  openBtn: {
    paddingHorizontal: 10,
    paddingVertical: 5,
    borderRadius: 999,
    backgroundColor: '#1B1B1B',
  },
  openBtnText: {
    fontSize: 11,
    fontWeight: '600',
    color: '#FFFFFF',
  },
});
