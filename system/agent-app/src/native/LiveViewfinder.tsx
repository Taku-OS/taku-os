import React from 'react';
import {requireNativeView} from 'expo';
import {Platform, View, type ViewProps} from 'react-native';

/** What Taku Audio answered for the viewfinder: `code` is its refusal (`CAMERA_UNAVAILABLE`, `PERMISSION_DENIED`) or empty. */
export type LivePreviewState = {state: 'attached' | 'idle' | 'error'; code: string};
type Props = ViewProps & {
  /** The Live video source is the camera: lend the surface to the Audio Engine. */
  active: boolean;
  /** The snapshot's `cameraEpoch`: a change lends the surface again, as the engine lets go of it whenever the camera restarts. */
  epoch?: number;
  /** Change it to ask the engine again after a refusal. */
  attempt?: number;
  onPreviewState?: (event: {nativeEvent: LivePreviewState}) => void;
};
const NativeViewfinder = Platform.OS === 'android' ? requireNativeView<Props>('TakuHome', 'LiveViewfinderExpoView') : null;

/**
 * Live Talk's camera viewfinder (`LiveViewfinderView` in modules/taku-home). The Audio Engine owns the
 * camera and draws onto this view's surface; React only lays it out. Off-device it renders an empty box.
 */
export function LiveViewfinder(props: Props) {
  return NativeViewfinder ? <NativeViewfinder {...props} pointerEvents="none"/> : <View style={props.style}/>;
}
