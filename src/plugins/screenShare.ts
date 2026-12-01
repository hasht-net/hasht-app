import { registerPlugin } from '@capacitor/core';

/**
 * Android only. Captures the screen with MediaProjection, since the WebView
 * has no getDisplayMedia, and sends JPEG frames to the page over a message
 * port. Called by the remote frontend, not by the bootstrap picker; use
 * `captureNativeScreen` in `src/integration/hashtNative.ts` rather than this
 * directly.
 */
export interface ScreenSharePlugin {
  /** False when the system WebView is too old for binary messages. */
  available(): Promise<{ available: boolean }>;
  /**
   * Shows the system consent dialog and starts capturing. Before resolving,
   * posts `hasht-screen-share:<session>` with a MessagePort to the page; each
   * ArrayBuffer on it is one JPEG frame, to be answered with `'ack'`. Rejects
   * with code `CANCELLED` when the user declines.
   */
  start(options: { session: string; width: number; height: number; frameRate: number }): Promise<{
    width: number;
    height: number;
  }>;
  stop(): Promise<void>;
  /** The system ended the share, e.g. the user tapped "Stop sharing". */
  addListener(
    event: 'stopped',
    handler: (data: { session: string }) => void,
  ): Promise<{ remove: () => Promise<void> }>;
}

export const ScreenShare = registerPlugin<ScreenSharePlugin>('ScreenShare');
