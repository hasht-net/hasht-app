/**
 * Reference module for the *chat frontend*, not for this app's bootstrap.
 *
 * Because the shell remote-loads the instance, everything after the picker
 * runs in the Vue app served by the user's server — so that is where the
 * native bridge has to be called from. Vendor or port this into
 * `frontend/src/` in the chat repo; it is kept here so the app and the
 * contract it depends on version together.
 *
 * The native bridge (`window.Capacitor`) is injected into whatever origin the
 * webview loads, so the remote frontend can reach plugins without this repo's
 * assets being involved at all.
 *
 * Android back has no API: the shell dispatches an Escape keydown and treats
 * it as handled only if the page cancels it. A handler that closes something
 * on Escape must call `preventDefault()`; one that doesn't must not.
 */

type PluginRegistry = Record<string, Record<string, (...args: unknown[]) => Promise<unknown>>>;

interface CapacitorGlobal {
  isNativePlatform?: () => boolean;
  getPlatform?: () => string;
  Plugins?: PluginRegistry;
}

function capacitor(): CapacitorGlobal | undefined {
  return (window as unknown as { Capacitor?: CapacitorGlobal }).Capacitor;
}

export function isNativeShell(): boolean {
  return capacitor()?.isNativePlatform?.() === true;
}

export function nativePlatform(): 'ios' | 'android' | 'web' {
  const platform = capacitor()?.getPlatform?.();
  return platform === 'ios' || platform === 'android' ? platform : 'web';
}

/**
 * The relay the app's builds are registered with. Its host has to be in the
 * instance's push endpoint allowlist (`push::endpoint` in the backend); an
 * instance too old to know it answers 400 on subscribe.
 */
export const HASHT_PUSH_RELAY = 'https://push.hasht.net';

export interface NativePushSubscription {
  endpoint: string;
  p256dh: string;
  auth: string;
}

/**
 * Web Push is unavailable in the shell — WKWebView has no PushManager, and
 * Android's WebView has no Push API — so the native transport replaces it
 * rather than supplementing it. Guard the existing `PushManager.subscribe()`
 * path on `!isNativeShell()` and call `subscribeNativePush()` instead.
 *
 * Null when the user refused permission or this build can't receive push.
 */
export async function registerNativePush(
  { prompt = true, relayUrl = HASHT_PUSH_RELAY }: { prompt?: boolean; relayUrl?: string } = {},
): Promise<NativePushSubscription | null> {
  const push = capacitor()?.Plugins?.NativePush;
  if (!push) return null;
  try {
    return (await push.register({ relayUrl, prompt })) as NativePushSubscription;
  } catch (error) {
    const code = (error as { code?: string })?.code;
    if (code === 'denied' || code === 'unavailable') return null;
    throw error;
  }
}

export type NativePushResult = 'subscribed' | 'declined' | 'server-too-old';

/**
 * Registers with the relay and stores the result on this instance, exactly
 * where a browser subscription goes. `post` is the frontend's own authenticated
 * call to `POST /api/push/subscribe`; it must reject with the response status
 * on failure. Safe to call on every load: the native side reuses the existing
 * registration and the backend upserts by endpoint.
 */
export async function subscribeNativePush(
  post: (body: { endpoint: string; p256dh_key: string; auth_key: string }) => Promise<unknown>,
  options: { prompt?: boolean; relayUrl?: string } = {},
): Promise<NativePushResult> {
  const sub = await registerNativePush(options);
  if (!sub) return 'declined';
  try {
    await post({ endpoint: sub.endpoint, p256dh_key: sub.p256dh, auth_key: sub.auth });
    return 'subscribed';
  } catch (error) {
    // The endpoint allowlist predates the relay: tell the user the server
    // needs an upgrade rather than failing silently.
    if ((error as { status?: number })?.status === 400) {
      await unregisterNativePush();
      return 'server-too-old';
    }
    throw error;
  }
}

/**
 * On sign-out, alongside the instance's own unsubscribe. (`ServerConfig.signOut`
 * also does this natively, as a backstop.)
 */
export async function unregisterNativePush(): Promise<void> {
  await capacitor()?.Plugins?.NativePush?.unregister();
}

/**
 * The page read a channel: withdraw its notifications from the lock screen /
 * shade too. The native twin of `closeChannelNotifications()` — call both.
 * `tag` is the payload tag, `channel:<id>`.
 */
export async function clearNativeChannel(tag: string, through?: number): Promise<void> {
  if (!isNativeShell()) return;
  await capacitor()?.Plugins?.NativePush?.clearChannel({ tag, through });
}

/** After an authenticated read snapshot, repair missed background recalls. */
export async function reconcileNativeReads(reads: { tag: string; through: number }[]): Promise<void> {
  if (!isNativeShell()) return;
  await capacitor()?.Plugins?.NativePush?.reconcileReads?.({ reads });
}

/** Android overflow recovery. Old shells and iOS have no recovery callback. */
export async function nativePushRecovery(): Promise<{ origin: string; generation: number } | null> {
  const recovery = await capacitor()?.Plugins?.NativePush?.recoveryNeeded?.() as
    | { needed?: boolean; origin?: string; generation?: number } | undefined;
  if (!recovery?.needed || !recovery.origin || !recovery.generation) return null;
  return { origin: recovery.origin, generation: recovery.generation };
}

/** Call only after this instance's authenticated unread/channel state loads successfully. */
export async function completeNativePushRecovery(recovery: { origin: string; generation: number }): Promise<void> {
  await capacitor()?.Plugins?.NativePush?.completeRecovery?.(recovery);
}

/**
 * Tapping a notification has to land on the message it is about. `url` is
 * the payload's path on this instance. Register early: a tap that launched
 * the app is held until the first listener is added.
 */
export function onNotificationTap(handler: (url: string) => void): void {
  // Through the plugin's own addListener: that is the call that releases an
  // event the native side retained.
  void capacitor()?.Plugins?.NativePush?.addListener('notificationTapped', (data: unknown) => {
    const url = (data as { url?: string }).url;
    if (url) handler(url);
  });
}

/** Whether this shell can hand passkey sign-in to the browser (`NativeAuth`). */
export function canSignInWithBrowser(): boolean {
  return !!capacitor()?.Plugins?.NativeAuth;
}

/**
 * Passkey sign-in via the `auth::native` browser handoff — the webview itself
 * can't run WebAuthn for a self-hosted origin. The shell opens the browser
 * sheet and redeems the code; this resolves with the
 * server's `AuthResponse`, or null if the user cancelled.
 */
export async function signInWithBrowser(
  options: {
    invite?: string;
    register?: boolean;
    username?: string;
    displayName?: string;
    email?: string;
    birthday?: string;
    birthdayVisibility?: 'full' | 'month_day' | 'hidden';
  } = {},
): Promise<unknown | null> {
  try {
    const { auth } = (await capacitor()?.Plugins?.NativeAuth?.signIn(options)) as { auth: unknown };
    return auth;
  } catch (error) {
    if ((error as { code?: string })?.code === 'cancelled') return null;
    throw error;
  }
}

/**
 * Auth finished by a `hasht://signin?server=<origin>` link (the web app's
 * "Sign in to the Hasht app" setting), waiting for the page to adopt it on
 * load. Null when there is none.
 */
export async function takePendingAuth(): Promise<unknown | null> {
  try {
    const result = (await capacitor()?.Plugins?.NativeAuth?.takePendingAuth()) as
      | { auth: unknown | null }
      | undefined;
    return result?.auth ?? null;
  } catch {
    return null;
  }
}

/**
 * Android silences the WebView's mic soon after the app is backgrounded unless
 * a microphone foreground service is running, so mirror every call's lifetime
 * here: start once the call has the mic (the runtime permission must already
 * be granted) and while the page is visible, stop on every way a call ends.
 * The ongoing notification it shows is also what the Play declaration for
 * FOREGROUND_SERVICE_MICROPHONE relies on — don't start it outside a call.
 *
 * No-op elsewhere: iOS keeps the mic via `UIBackgroundModes: audio`.
 */
export async function startCallSession(title?: string): Promise<void> {
  if (nativePlatform() !== 'android') return;
  await capacitor()?.Plugins?.CallSession?.start({ title });
}

export async function endCallSession(): Promise<void> {
  if (nativePlatform() !== 'android') return;
  await capacitor()?.Plugins?.CallSession?.stop();
}

interface TrackGeneratorConstructor {
  new (init: { kind: 'video' }): MediaStreamTrack & { writable: WritableStream<VideoFrame> };
}

function trackGenerator(): TrackGeneratorConstructor | undefined {
  return (window as unknown as { MediaStreamTrackGenerator?: TrackGeneratorConstructor })
    .MediaStreamTrackGenerator;
}

/**
 * Android only: the WebView has no getDisplayMedia, so `ScreenShare` captures
 * the screen natively and this rebuilds the video track. Offer screen sharing
 * when this is true, and capture with `captureNativeScreen` instead of
 * `getDisplayMedia`. Sharing carries on with the app in the background.
 */
export function nativeScreenShareAvailable(): boolean {
  return nativePlatform() === 'android' && !!capacitor()?.Plugins?.ScreenShare && !!trackGenerator();
}

/**
 * Opens the system's screen-capture consent and returns a stream with one
 * video track, or null if the user declined. Use it like `getDisplayMedia`'s
 * stream: `track.stop()` ends the share, and the track fires `ended` when the
 * user stops it from the system instead. There is no audio.
 *
 * `width`/`height` bound the capture in either orientation; it is never
 * upscaled. `frameRate` is capped at 30.
 */
export async function captureNativeScreen(
  { width, height, frameRate }: { width: number; height: number; frameRate: number },
): Promise<MediaStream | null> {
  const plugin = capacitor()?.Plugins?.ScreenShare;
  const Generator = trackGenerator();
  if (!plugin || !Generator) throw new Error('Screen sharing needs a newer Hasht app.');

  const session = crypto.randomUUID();
  let onPort: (event: MessageEvent) => void = () => {};
  // The shell posts the port before `start` resolves, so listen first.
  const portArrived = new Promise<MessagePort>((resolve) => {
    onPort = (event) => {
      if (event.data === `hasht-screen-share:${session}` && event.ports[0]) resolve(event.ports[0]);
    };
    window.addEventListener('message', onPort);
  });
  let port: MessagePort;
  try {
    await plugin.start({ session, width, height, frameRate });
    port = await Promise.race([
      portArrived,
      new Promise<never>((_, reject) => setTimeout(() => reject(new Error('The screen share did not connect.')), 5000)),
    ]);
  } catch (error) {
    if ((error as { code?: string })?.code === 'CANCELLED') return null;
    void plugin.stop().catch(() => {});
    throw error;
  } finally {
    window.removeEventListener('message', onPort);
  }

  const track = new Generator({ kind: 'video' });
  const writer = track.writable.getWriter();
  let ended = false;
  // One frame at a time: decodes finishing out of order would run time backwards.
  let queue = Promise.resolve();
  port.onmessage = (event) => {
    const data = event.data;
    if (!(data instanceof ArrayBuffer)) return;
    queue = queue.then(async () => {
      try {
        if (ended) return;
        const bitmap = await createImageBitmap(new Blob([data], { type: 'image/jpeg' }));
        const frame = new VideoFrame(bitmap, { timestamp: Math.round(performance.now() * 1000) });
        bitmap.close();
        // The generator closes frames once written.
        await writer.write(frame);
      } catch {
        // A bad frame is skipped; the next one replaces it.
      } finally {
        // Credit for the next frame; the shell drops frames while it waits.
        port.postMessage('ack');
      }
    });
  };

  let stoppedListener: { remove: () => Promise<void> } | undefined;
  /** Null if already finished; otherwise settles once the generator is closed. */
  const finish = (): Promise<void> | null => {
    if (ended) return null;
    ended = true;
    port.onmessage = null;
    port.close();
    void stoppedListener?.remove();
    return writer.close().catch(() => {});
  };
  const stopTrack = track.stop.bind(track);
  // `stop()` is how callers end a share, as with getDisplayMedia.
  track.stop = () => {
    stopTrack();
    if (finish()) void plugin.stop().catch(() => {});
  };
  stoppedListener = (await plugin.addListener('stopped', ((data: { session?: string }) => {
    if (data?.session !== session) return;
    // Closing the generator ends the track and fires `ended`, like the
    // browser's "Stop sharing". Fire it ourselves only if that didn't happen.
    void finish()?.then(() => {
      if (track.readyState !== 'live') return;
      stopTrack();
      track.dispatchEvent(new Event('ended'));
    });
  }) as (data: unknown) => void)) as unknown as { remove: () => Promise<void> };

  return new MediaStream([track]);
}

export type NativeCaptureState = 'active' | 'muted' | 'none';

export interface NativeCaptureStatus {
  microphone: NativeCaptureState;
  camera: NativeCaptureState;
}

/**
 * iOS only. A phone call, Siri or an alarm mutes the call's mic and camera,
 * and the shell unmutes them when it ends or the app comes back, without the
 * page's help. These say when that happened so the page can resync: on
 * `interrupted`, show the user they can't be heard; on `resumed`, anything
 * still `muted` was refused by the system, so prompt the user instead of
 * assuming they are live. `muted` is never the user's own mute toggle.
 * A no-op on shells without `CallCapture`.
 */
export function onNativeCaptureChange(handlers: {
  interrupted?: (state: NativeCaptureStatus) => void;
  resumed?: (state: NativeCaptureStatus) => void;
}): void {
  const plugin = capacitor()?.Plugins?.CallCapture;
  if (!plugin) return;
  if (handlers.interrupted) {
    void plugin.addListener('captureInterrupted', handlers.interrupted as (data: unknown) => void);
  }
  if (handlers.resumed) {
    void plugin.addListener('captureResumed', handlers.resumed as (data: unknown) => void);
  }
}

/**
 * Returns the shell to the instance wizard. The shell shows no server-switching
 * control of its own, so the frontend owns this entirely — offer it both from
 * settings and from the signed-out screen, or a wrong instance is a dead end.
 */
export async function forgetInstance(): Promise<void> {
  await capacitor()?.Plugins?.ServerConfig?.reset();
}

/**
 * Who is signed in, for the shell's server list and link chooser. Call after
 * sign-in, session restore and a rename; `null` on sign-out. Older shells lack
 * it, so failures are ignored.
 */
export async function setAccount(account: { username: string; displayName: string } | null): Promise<void> {
  try {
    await capacitor()?.Plugins?.ServerConfig?.setAccount({
      username: account?.username ?? null,
      displayName: account?.displayName ?? null,
    });
  } catch {
    // Older shell.
  }
}

export type LinkMode = 'in-app' | 'system';

/**
 * Links to other sites open outside the chat webview — in a sheet over the app
 * (`in-app`, the default) or the default browser (`system`). Offer this in
 * settings when `isNativeShell()`; null where the shell predates it.
 */
export async function getLinkMode(): Promise<LinkMode | null> {
  try {
    const result = (await capacitor()?.Plugins?.ServerConfig?.getLinkMode()) as
      | { mode: LinkMode }
      | undefined;
    return result?.mode ?? null;
  } catch {
    return null;
  }
}

export async function setLinkMode(mode: LinkMode): Promise<void> {
  await capacitor()?.Plugins?.ServerConfig?.setLinkMode({ mode });
}

export type ScreenAwakeMode = 'system' | 'calls' | 'always';

/**
 * When the shell keeps the screen on: `system` (the default) leaves it to the
 * device except while a call's video is on screen, `calls` during every call,
 * `always` while the app is open. Per device. Null where the shell predates it.
 */
export async function getScreenAwakeMode(): Promise<ScreenAwakeMode | null> {
  try {
    const result = (await capacitor()?.Plugins?.ScreenAwake?.getMode()) as
      | { mode: ScreenAwakeMode }
      | undefined;
    return result?.mode ?? null;
  } catch {
    return null;
  }
}

export async function setScreenAwakeMode(mode: ScreenAwakeMode): Promise<void> {
  await capacitor()?.Plugins?.ScreenAwake?.setMode({ mode });
}

/**
 * Report whenever the call starts or stops, or its video (anyone's camera or
 * screen share, with the call view open) comes on or leaves the screen. The
 * shell forgets both when a new document commits. A no-op on older shells.
 */
export async function setScreenAwakeActivity(activity: { call: boolean; video: boolean }): Promise<void> {
  try {
    await capacitor()?.Plugins?.ScreenAwake?.setActivity(activity);
  } catch {
    // Older shell.
  }
}

/**
 * The shell's own version (`2026.10.02-beta.0` on Android; iOS reports the
 * bare store version), for About screens that would otherwise show only the
 * server's. Null outside the shell.
 */
export async function nativeAppVersion(): Promise<{ version: string; build: string } | null> {
  try {
    const info = (await capacitor()?.Plugins?.App?.getInfo()) as
      | { version?: string; build?: string }
      | undefined;
    return info?.version ? { version: info.version, build: info.build ?? '' } : null;
  } catch {
    return null;
  }
}

export interface NativeShare {
  text: string | null;
  files: File[];
  skipped: number;
}

/**
 * Content sent to the app from the system share sheet. Null when there is
 * none or the shell predates `ShareTarget`. Call on load and on every
 * `onNativeShare`; each share is returned once. Files are fetched from a
 * same-origin path the shell serves only until this resolves.
 */
export async function takeNativeShare(): Promise<NativeShare | null> {
  const plugin = capacitor()?.Plugins?.ShareTarget;
  if (!plugin) return null;
  const { share } = (await plugin.take()) as {
    share: { token: string; text: string | null; skipped: number; files: { name: string; type: string; url: string }[] } | null;
  };
  if (!share) return null;
  try {
    const files = await Promise.all(share.files.map(async (f) => {
      const response = await fetch(f.url);
      if (!response.ok) throw new Error(`shared file ${response.status}`);
      return new File([await response.blob()], f.name, { type: f.type });
    }));
    return { text: share.text, files, skipped: share.skipped };
  } finally {
    // By token: a share taken while this one was being read has its own files.
    await plugin.release({ token: share.token });
  }
}

export function onNativeShare(handler: () => void): void {
  void capacitor()?.Plugins?.ShareTarget?.addListener('shareReceived', handler);
}

export interface ShortcutConversation {
  /** Channel id. */
  id: string;
  title: string;
  subtitle?: string;
  kind: 'dm' | 'group' | 'channel';
}

/**
 * Recent conversations for the app icon's long-press menu, most recent first.
 * `snooze` adds "Snooze notifications", which should open the snooze setting.
 * The shell keeps them for the active entry and clears them on sign-out. Only
 * call on a change: Android rate-limits shortcut updates.
 */
export async function setShortcuts(conversations: ShortcutConversation[], snooze: boolean): Promise<void> {
  try {
    await capacitor()?.Plugins?.AppShortcuts?.set({ conversations, snooze });
  } catch {
    // Older shell.
  }
}

export type Shortcut = { conversationId: string } | { action: 'snooze' };

/**
 * What a shortcut asked for, once. Call after auth is restored and on every
 * `onShortcut`; a shortcut for another entry switches to it first.
 */
export async function takeShortcut(): Promise<Shortcut | null> {
  try {
    const result = (await capacitor()?.Plugins?.AppShortcuts?.take()) as
      | { conversationId: string | null; action?: 'snooze' | null }
      | undefined;
    if (result?.action === 'snooze') return { action: 'snooze' };
    return result?.conversationId ? { conversationId: result.conversationId } : null;
  } catch {
    return null;
  }
}

export function onShortcut(handler: () => void): void {
  void capacitor()?.Plugins?.AppShortcuts?.addListener('shortcutOpened', handler);
}

/** Opens Hasht's system notification settings; rejects on unsupported older shells. */
export async function openNativeNotificationSettings(): Promise<void> {
  const push = capacitor()?.Plugins?.NativePush;
  if (!isNativeShell() || !push?.openSettings) {
    throw new Error('Update the Hasht app to open notification settings.');
  }
  await push.openSettings();
}

/** Explicit attachment actions never navigate the chat WebView or carry file bytes in JS. */
export async function nativeAttachmentAction(
  action: 'openAttachment' | 'saveAttachment', url: string, filename?: string,
): Promise<void> {
  const plugin = capacitor()?.Plugins?.ServerConfig;
  if (!plugin?.[action]) throw new Error('Update the Hasht app to open and save attachments.');
  try { await plugin[action]({ url: new URL(url, location.href).href, filename }); }
  catch (error) {
    if ((error as { code?: string })?.code === 'UNIMPLEMENTED')
      throw new Error('Update the Hasht app to open and save attachments.');
    throw error;
  }
}

/**
 * Android only: the WebView has no speechSynthesis, so `NativeSpeech` reads
 * text with the system TextToSpeech. Use it only when `speechSynthesis` is
 * missing. `speak` replaces whatever is playing and resolves when it ends or
 * is stopped. Older shells reject `available()`.
 */
export async function nativeSpeechAvailable(): Promise<boolean> {
  try {
    const result = (await capacitor()?.Plugins?.NativeSpeech?.available()) as { available?: boolean } | undefined;
    return result?.available === true;
  } catch {
    return false;
  }
}

export async function nativeSpeak(text: string, rate = 1): Promise<void> {
  await capacitor()?.Plugins?.NativeSpeech?.speak({ text, rate });
}

export async function nativeStopSpeaking(): Promise<void> {
  await capacitor()?.Plugins?.NativeSpeech?.stop();
}
