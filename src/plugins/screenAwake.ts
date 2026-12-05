import { registerPlugin } from '@capacitor/core';

/**
 * When the screen is kept on while the app is in front. `system` follows the
 * device's screen timeout (and attention awareness) except while a call's
 * video is on screen; `calls` keeps it on during every call; `always` while
 * the app is open.
 */
export type ScreenAwakeMode = 'system' | 'calls' | 'always';

/**
 * Called by the remote frontend, not by the bootstrap picker; see
 * `src/integration/hashtNative.ts`. The mode is per device.
 */
export interface ScreenAwakePlugin {
  getMode(): Promise<{ mode: ScreenAwakeMode }>;
  setMode(options: { mode: ScreenAwakeMode }): Promise<void>;
  /**
   * What the page is doing: in a call, and that call's video on screen.
   * Report on every change; a new document starts with both false.
   */
  setActivity(options: { call: boolean; video: boolean }): Promise<void>;
}

export const ScreenAwake = registerPlugin<ScreenAwakePlugin>('ScreenAwake');
