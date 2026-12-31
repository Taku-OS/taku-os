import React, {useMemo, useState} from 'react';
import {StyleSheet, Text, View} from 'react-native';
import {requireNativeView} from 'expo';
import {useChatAppearance} from '../chat/chatTheme';
import type {NshProjectRef} from '../model/nshGenUi';

type NativeSurfaceProps = {
  presentationRef: string;
  artifactKey: string;
  projectId: string;
  projectRevision: number;
  buildId: string;
  surfaceKind: string;
  paramsJson: string;
  grantsJson: string;
  /** Chat's own appearance; what the card stands on is decided natively, by `surfaceKind`. */
  chatDark: boolean;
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

const MIN_HEIGHT = 80;
/**
 * The highest a card is drawn, in dp. The Feed and Panels keep the limits Home gives them (`NshBodyHeight`). Chat scrolls
 * and a card in it is as high as its content: a lower limit cuts off the buttons at its end. Its own limit is only for
 * the graphics memory, for a project that never stops growing: a card is one texture, and 2000 dp stay below the
 * 8192 px every GPU takes on the densest screens (4 px per dp).
 */
const MAX_HEIGHT = {feed: 640, panels: 840, chat: 2000};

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
  const appearance = useChatAppearance();
  const [mount, setMount] = useState<{key: string; status: 'waiting' | 'mounted' | 'failed'; error?: string} | null>(null);
  const [measured, setMeasured] = useState<{key: string; height: number} | null>(null);
  const paramsJson = useMemo(() => JSON.stringify(project?.params ?? {}), [project?.params]);

  const projectKey = `${project?.presentationRef ?? ''}|${project?.artifactKey ?? ''}|${project?.buildId ?? project?.projectRevision ?? 0}`;
  // Another card or revision in this view gets its own attempt.
  const mountStatus = mount?.key === projectKey ? mount.status : 'mounting';
  const resolvedHeight = measured?.key === projectKey ? measured.height : height;

  const readableFallback = fallbackText || project?.fallbackText || '';

  const compiling = (
    <View style={styles.fallbackCard} testID="nsh-genui-compiling">
      <Text style={styles.statusText}>Compiling interactive UI on device…</Text>
      {!!readableFallback && <Text style={styles.fallbackText}>{readableFallback}</Text>}
    </View>
  );
  if (compileState === 'queued' || compileState === 'compiling') return compiling;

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
      {NativeSurface && mountStatus !== 'failed' ? <>
        <NativeSurface
          presentationRef={project.presentationRef}
          artifactKey={project.artifactKey}
          projectId={project.projectId}
          projectRevision={project.projectRevision}
          buildId={project.buildId ?? ''}
          surfaceKind={surface}
          paramsJson={paramsJson}
          grantsJson="{}"
          chatDark={appearance === 'dark'}
          style={[styles.nativeSurface, {height: resolvedHeight}]}
          onMountStatus={(e) => {
            const {status, message, code} = e.nativeEvent;
            if (status === 'mounted' || status === 'waiting') setMount({key: projectKey, status});
            else if (status === 'failed') setMount({key: projectKey, status, error: message || code || 'Mount failed'});
          }}
          onContentSize={(e) => {
            const raw = e.nativeEvent.height;
            if (typeof raw === 'number' && Number.isFinite(raw) && raw > 0) {
              const clamped = Math.max(MIN_HEIGHT, Math.min(MAX_HEIGHT[surface], Math.ceil(raw)));
              setMeasured((prev) =>
                prev && prev.key === projectKey && Math.abs(prev.height - clamped) < 2
                  ? prev
                  : {key: projectKey, height: clamped},
              );
            }
          }}
        />
        {/* The native view stays mounted under it: it is the one that mounts the project again. */}
        {mountStatus === 'waiting' && <View style={StyleSheet.absoluteFill}>{compiling}</View>}
      </> : (
        <View style={styles.fallbackCard}>
          <Text style={styles.fallbackText}>
            {readableFallback || (mount?.error ? `UI mount failed: ${mount.error}` : 'Interactive UI unavailable')}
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
