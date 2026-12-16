import React, {useEffect, useRef} from 'react';
import {Pressable, StyleSheet, Text, View} from 'react-native';

export interface LiveToastPayload {
  id: number;
  message: string;
  actionLabel?: string;
  onAction?: () => void;
}

/**
 * iOS-style pill toast (3s auto-dismiss, tap-to-fix or dismiss) for Live Talk (Spec B 2.1 & 2.2).
 */
export function LiveToast({
  toast,
  top,
  onDismiss,
}: {
  toast: LiveToastPayload | null;
  top: number;
  onDismiss: (id: number) => void;
}) {
  const dismissRef = useRef(onDismiss);
  useEffect(() => {
    dismissRef.current = onDismiss;
  }, [onDismiss]);

  const toastId = toast?.id ?? null;
  useEffect(() => {
    if (toastId === null) return;
    const timer = setTimeout(() => dismissRef.current(toastId), 3_000);
    return () => clearTimeout(timer);
  }, [toastId]);

  if (!toast) return null;
  return (
    <View style={[styles.wrap, {top}]} pointerEvents="box-none">
      <Pressable
        testID="live-toast"
        accessibilityRole={toast.onAction ? 'button' : 'alert'}
        accessibilityLiveRegion="polite"
        onPress={() => {
          const action = toast.onAction;
          onDismiss(toast.id);
          action?.();
        }}
        style={({pressed}) => [styles.pill, pressed && styles.pressed]}>
        <Text numberOfLines={2} style={styles.text}>
          {toast.message}
        </Text>
        {!!toast.actionLabel && <Text style={styles.action}>{toast.actionLabel}</Text>}
      </Pressable>
    </View>
  );
}

const styles = StyleSheet.create({
  wrap: {
    position: 'absolute',
    left: 20,
    right: 20,
    alignItems: 'center',
    zIndex: 60,
  },
  pill: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 8,
    maxWidth: 340,
    paddingHorizontal: 16,
    paddingVertical: 10,
    borderRadius: 999,
    backgroundColor: 'rgba(26, 27, 32, 0.96)',
    borderWidth: 1,
    borderColor: 'rgba(255, 255, 255, 0.14)',
    shadowColor: '#000000',
    shadowOpacity: 0.3,
    shadowRadius: 12,
    shadowOffset: {width: 0, height: 4},
    elevation: 8,
  },
  pressed: {
    opacity: 0.85,
  },
  text: {
    flexShrink: 1,
    color: '#FFFFFF',
    fontSize: 13,
    lineHeight: 18,
    fontWeight: '500',
  },
  action: {
    flexShrink: 0,
    color: '#7BB6FF',
    fontSize: 13,
    lineHeight: 18,
    fontWeight: '600',
  },
});
