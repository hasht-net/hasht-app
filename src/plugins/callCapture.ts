import { registerPlugin } from '@capacitor/core';

export type CaptureState = 'active' | 'muted' | 'none';

export interface CallCaptureStatus {
  microphone: CaptureState;
  camera: CaptureState;
}

/**
 * iOS only. Unmutes the page's microphone and camera after a phone call,
 * Siri or an alarm interrupted them, and on returning to the app. Called by
 * the remote frontend, not by the bootstrap picker; see
 * `src/integration/hashtNative.ts`.
 */
export interface CallCapturePlugin {
  /** WebKit's capture state for the page. `muted` is never the user's own mute. */
  state(): Promise<CallCaptureStatus>;
  /** iOS took the audio session; capture is about to be muted. */
  addListener(
    event: 'captureInterrupted',
    handler: (state: CallCaptureStatus) => void,
  ): Promise<{ remove: () => Promise<void> }>;
  /** A restore was attempted. Anything still `muted` was refused by the system. */
  addListener(
    event: 'captureResumed',
    handler: (state: CallCaptureStatus) => void,
  ): Promise<{ remove: () => Promise<void> }>;
}

export const CallCapture = registerPlugin<CallCapturePlugin>('CallCapture');
