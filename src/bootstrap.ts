import { Capacitor } from '@capacitor/core';
import { colorFor, initials } from './avatar';
import { normalize } from './normalize';
import { ServerConfig, type ServerEntry } from './plugins/serverConfig';

// hasht-desktop's picker.js mirrors this file. The usernames, default and "+"
// below haven't reached it yet; port them there when touching either.
const HOSTED_URL = 'chat.hasht.net';
const HOSTED_NAME = 'Hasht';
// Android only; see "connection warm-up".
const WARM_UP = Capacitor.getPlatform() === 'android';

const el = <T extends HTMLElement>(id: string) => document.getElementById(id) as T;

const wizard = document.querySelector('main') as HTMLElement;
const headline = el('headline');
const tagline = el('tagline');
const addHeading = el('add-heading');
const serversSection = el('servers-section');
const serversEl = el<HTMLUListElement>('servers');
const addSection = el('add-section');
const addToggle = el<HTMLButtonElement>('add-toggle');
const statusEl = el('status');
const loadError = el('load-error');
const errorEl = el('error');
const retryBtn = el<HTMLButtonElement>('retry');
const urlInput = el<HTMLInputElement>('url');
const nameInput = el<HTMLInputElement>('name');
const hostedBtn = el<HTMLButtonElement>('hosted-connect');
const hostedError = el('hosted-error');
const selfhostedForm = el<HTMLFormElement>('selfhosted-form');
const selfhostedBtn = el<HTMLButtonElement>('selfhosted-connect');
const selfhostedError = el('selfhosted-error');

// iOS uses resize:none: the native inset is the only indication that the
// keyboard covers the picker. Android/browser keyboards can shrink the visual
// viewport instead. Recheck on focus too, when moving between fields while up.
// A form's error sits just above its fields, so keep that in view as well.
function revealFocusedInput() {
  requestAnimationFrame(() => {
    const input = document.activeElement;
    if (!(input instanceof HTMLInputElement) || input.closest('.sheet-layer')) return;
    const viewport = window.visualViewport;
    if (viewport && viewport.scale > 1.001) return;
    const inset = Number.parseFloat(getComputedStyle(document.documentElement)
      .getPropertyValue('--hasht-keyboard-inset')) || 0;
    const top = viewport?.offsetTop ?? 0;
    const bottom = Math.min(top + (viewport?.height ?? window.innerHeight), window.innerHeight - inset);
    const bounds = input.getBoundingClientRect();
    const alert = input.form?.querySelector<HTMLElement>('.alert:not([hidden])');
    const first = Math.min(bounds.top, alert?.getBoundingClientRect().top ?? bounds.top);
    const below = bounds.bottom - (bottom - 16);
    const above = first - (top + 16);
    if (below > 0) window.scrollBy(0, below);
    else if (above < 0) window.scrollBy(0, Math.max(above, below));
  });
}
document.addEventListener('focusin', revealFocusedInput);
window.addEventListener('hasht:keyboard', revealFocusedInput);
window.addEventListener('resize', revealFocusedInput);
window.visualViewport?.addEventListener('resize', revealFocusedInput);

// Only one choice card is expanded at a time.
function selectCard(card: HTMLElement | null) {
  for (const other of document.querySelectorAll('.card')) {
    other.classList.toggle('selected', other === card);
    other.querySelector('.card-head')?.setAttribute('aria-expanded', String(other === card));
  }
}

for (const card of document.querySelectorAll<HTMLElement>('.card')) {
  card.querySelector('.card-head')?.addEventListener('click', () => {
    selectCard(card);
    if (card.dataset.choice === 'selfhosted') urlInput.focus();
  });
}

// With servers saved, adding one is behind the "+" on "Your servers".
let adding = false;
function setAdding(open: boolean) {
  adding = open;
  addToggle.setAttribute('aria-expanded', String(open));
  addToggle.setAttribute('aria-label', open ? 'Close' : 'Add a server');
  if (!serversSection.hidden) addSection.hidden = !open;
  if (!open) selectCard(null);
}
addToggle.addEventListener('click', () => setAdding(!adding));

function h<K extends keyof HTMLElementTagNameMap>(
  tag: K,
  className: string,
  text?: string,
): HTMLElementTagNameMap[K] {
  const node = document.createElement(tag);
  node.className = className;
  if (text !== undefined) node.textContent = text;
  return node;
}

function button(className: string, text: string, onClick: () => void): HTMLButtonElement {
  const node = h('button', className, text);
  node.type = 'button';
  node.addEventListener('click', onClick);
  return node;
}

function svg(markup: string): SVGElement {
  const template = document.createElement('template');
  template.innerHTML = markup;
  return template.content.firstChild as SVGElement;
}
const spinner = () => svg('<svg class="spinner" viewBox="0 0 24 24" aria-hidden="true"><circle cx="12" cy="12" r="9"/></svg>');

// ---------- busy state and errors ----------

/** How the control that started an action shows it working. */
interface Working {
  step(label: string): void;
  restore(): void;
}

function buttonWorking(target: HTMLButtonElement, label: string): Working {
  const idle = [...target.childNodes];
  const text = h('span', '', label);
  target.replaceChildren(spinner(), text);
  target.setAttribute('aria-busy', 'true');
  return {
    step: (next) => { text.textContent = next; },
    restore: () => {
      target.replaceChildren(...idle);
      target.removeAttribute('aria-busy');
    },
  };
}

// One native action at a time across the picker: a second tap would connect
// twice, or add another entry while the first probe is still out.
let busy = false;
let working: Working | undefined;

function setBusy(on: boolean) {
  busy = on;
  document.body.classList.toggle('busy', on);
  hostedBtn.disabled = on;
  selfhostedBtn.disabled = on;
}

function release() {
  working?.restore();
  working = undefined;
  statusEl.textContent = '';
  setBusy(false);
}

function message(error: unknown, fallback: string): string {
  return error instanceof Error && error.message ? error.message : fallback;
}

// Errors show beside what failed, not at the foot of the page, where the
// keyboard or the fold would hide them.
let rowError: { id: string; text: string } | null = null;

function showAlert(slot: HTMLElement, text: string) {
  slot.textContent = text;
  slot.hidden = false;
}

function clearErrors() {
  for (const slot of [hostedError, selfhostedError]) slot.hidden = true;
  urlInput.removeAttribute('aria-invalid');
  rowError = null;
  for (const alert of serversEl.querySelectorAll('.server > .alert')) alert.remove();
  if (sheet) sheet.alert.hidden = true;
}

interface Action {
  run(step: (label: string) => void): Promise<unknown>;
  /** Shown on the control while it works; announced too. */
  ui?: Working;
  /** Set for actions that end by loading a server: success shows the splash. */
  opening?: string;
  fallback: string;
  error(text: string): void;
}

/**
 * `connect` and `add` resolve before the new document replaces this one, so
 * success leaves the picker busy, under the splash (shown just before either
 * call, so it also paints the bars on Android before the activity restarts).
 */
async function act(action: Action) {
  if (busy) return;
  setBusy(true);
  clearErrors();
  working = action.ui;
  const step = (label: string) => {
    working?.step(label);
    statusEl.textContent = label;
  };
  try {
    await action.run(step);
    if (action.opening !== undefined) showSplash(action.opening);
    else release();
  } catch (error) {
    hideSplash();
    release();
    action.error(message(error, action.fallback));
  }
}

async function addServer(rawUrl: string, name: string | undefined, step: (label: string) => void) {
  const origin = normalize(rawUrl);
  const host = new URL(origin).host;
  let instanceName: string;
  try {
    // Native, not fetch — see ServerConfigPlugin.probe.
    ({ name: instanceName } = await ServerConfig.probe({ url: origin, wantName: name === undefined }));
  } catch (error) {
    throw new Error(message(error, `Couldn't reach ${host}. Check the address and your connection.`));
  }
  step('Opening…');
  // Up before the call: Android recreates the activity as it answers.
  showSplash(name ?? instanceName);
  await ServerConfig.add({ url: origin, name: name ?? instanceName });
  return name ?? instanceName;
}

hostedBtn.addEventListener('click', () => {
  if (busy) return;
  void act({
    ui: buttonWorking(hostedBtn, 'Checking server…'),
    run: (step) => addServer(HOSTED_URL, HOSTED_NAME, step),
    opening: HOSTED_NAME,
    fallback: `Couldn't reach ${HOSTED_URL}. Check your connection and try again.`,
    error: (text) => showAlert(hostedError, text),
  });
});

selfhostedForm.addEventListener('submit', (event) => {
  event.preventDefault();
  if (busy) return;
  const name = nameInput.value.trim() || undefined;
  void act({
    ui: buttonWorking(selfhostedBtn, 'Checking server…'),
    run: async (step) => {
      await addServer(urlInput.value, name, step);
      urlInput.value = '';
      nameInput.value = '';
    },
    opening: name ?? 'your server',
    fallback: "Couldn't reach that server.",
    error: (text) => {
      showAlert(selfhostedError, text);
      urlInput.setAttribute('aria-invalid', 'true');
      // Keeps the keyboard up on the field to fix; reveal shows the error too.
      urlInput.focus();
      revealFocusedInput();
    },
  });
});
urlInput.addEventListener('input', () => urlInput.removeAttribute('aria-invalid'));

// ---------- hand-off splash ----------

// --bg-rail, and chat's splash.css --splash-bg, per theme.
const RAIL = { dark: '#0e0f11', light: '#e8eaec' };
const SPLASH = { dark: '#141518', light: '#f7f8f9' };

let splash: HTMLElement | null = null;

function showSplash(name: string) {
  if (splash) return;
  splash = h('div', 'splash-screen');
  splash.setAttribute('role', 'status');
  splash.setAttribute('aria-label', `Opening ${name}`);
  splash.innerHTML =
    '<div class="splash-gradient" aria-hidden="true"></div>' +
    '<div class="splash-hashes" aria-hidden="true"><span class="splash-hash">#</span><span class="splash-hash">#</span><span class="splash-hash">#</span></div>' +
    '<div class="splash-caption"><p class="splash-name">Hasht</p><p class="splash-phrase"></p></div>';
  document.body.append(splash);
  wizard.inert = true;
  void paintBars();
}

function hideSplash() {
  if (!splash) return;
  splash.remove();
  splash = null;
  wizard.inert = !!sheet;
  void paintBars();
}

// The bars keep whatever the last instance page set; match them to this page,
// which follows the system theme. Native never saves the picker's colour as a
// server's: see ServerConfigPlugin.setTheme.
const dark = matchMedia('(prefers-color-scheme: dark)');
async function paintBars() {
  const colors = splash ? SPLASH : RAIL;
  try {
    await ServerConfig.setTheme({
      theme: dark.matches ? 'dark' : 'light',
      color: dark.matches ? colors.dark : colors.light,
    });
  } catch {
    // Cosmetic: the picker works without it.
  }
}
dark.addEventListener('change', () => void paintBars());
void paintBars();

// ---------- focus across re-renders ----------

// The row whose sheet is open, if any.
let sheet: {
  layer: HTMLElement;
  panel: HTMLElement;
  alert: HTMLElement;
  serverId: string;
} | null = null;

// Every refresh rebuilds the list, destroying whatever had focus; screen
// readers then drop to the top of the page. Actions name the control to land
// on (its `data-focus`), and refresh focuses it once the new rows are in.
// `ADD_FOCUS` is "+", or the hosted card once the list is empty.
const ADD_FOCUS = 'add';
let pendingFocus: string | null = null;

function focusKey(key: string | null) {
  if (!key) return;
  const target = key === ADD_FOCUS
    ? serversSection.hidden ? el('card-hosted').querySelector<HTMLElement>('.card-head') : addToggle
    : [...serversEl.querySelectorAll<HTMLElement>('[data-focus]')].find((node) => node.dataset.focus === key);
  target?.focus();
}

function applyPendingFocus() {
  const key = pendingFocus;
  pendingFocus = null;
  focusKey(key);
}

// ---------- rows ----------

function accountLabel(server: ServerEntry): string {
  return server.username ? `@${server.username}` : 'Not signed in';
}

function hostOf(server: ServerEntry): string {
  return new URL(server.url).host;
}

function tile(server: ServerEntry): HTMLElement {
  const node = h('span', 'tile', initials(server.name));
  node.setAttribute('aria-hidden', 'true');
  node.style.background = colorFor(server.id);
  return node;
}

/** Press and hold for options, as in chat's message list. */
function onLongPress(target: HTMLElement, open: () => void) {
  let timer = 0;
  let fired = false;
  let x = 0;
  let y = 0;
  const cancel = () => window.clearTimeout(timer);
  target.addEventListener('pointerdown', (event) => {
    if (event.pointerType === 'mouse' || busy) return;
    fired = false;
    x = event.clientX;
    y = event.clientY;
    timer = window.setTimeout(() => {
      fired = true;
      navigator.vibrate?.(10);
      open();
    }, 500);
  });
  target.addEventListener('pointermove', (event) => {
    if (Math.hypot(event.clientX - x, event.clientY - y) > 10) cancel();
  });
  for (const type of ['pointerup', 'pointercancel', 'pointerleave']) target.addEventListener(type, cancel);
  // Android's own long press, and the keyboard's context-menu key.
  target.addEventListener('contextmenu', (event) => {
    event.preventDefault();
    cancel();
    fired = true;
    open();
  });
  // Registered before the row's own click, so the hold doesn't also connect.
  target.addEventListener('click', (event) => {
    if (!fired) return;
    fired = false;
    event.stopImmediatePropagation();
  });
}

interface RowContext {
  activeId: string | null;
  defaultId: string | null;
  /** Origins with more than one entry: only there does the link default matter. */
  shared: Set<string>;
}

function renderServer(server: ServerEntry, ctx: RowContext): HTMLLIElement {
  const row = h('li', 'server');
  const active = server.id === ctx.activeId;
  row.dataset.active = String(active);
  const sharesOrigin = ctx.shared.has(new URL(server.url).origin);
  const opensLinks = sharesOrigin && server.id === ctx.defaultId;
  const host = hostOf(server);

  const meta = h('button', 'meta');
  meta.type = 'button';
  meta.dataset.focus = `meta:${server.id}`;
  const title = h('div', 'name-line');
  title.append(h('span', 'name', server.name));
  if (opensLinks) title.append(h('span', 'badge', 'Opens links'));
  const sub = h('div', 'sub');
  sub.append(h('span', server.username ? 'account' : 'account signed-out', accountLabel(server)));
  sub.append(h('span', 'host', host));
  const text = h('div', 'meta-text');
  text.append(title, sub);
  meta.append(tile(server), text);
  meta.setAttribute(
    'aria-label',
    [server.name, server.displayName, accountLabel(server), host, opensLinks && `opens ${host} links`, active && 'last opened']
      .filter(Boolean).join(', '),
  );

  const more = button('icon-btn more', '', () => openSheet(server, ctx));
  more.dataset.focus = `more:${server.id}`;
  more.setAttribute('aria-label', `Options for ${server.name}`);
  more.setAttribute('aria-haspopup', 'dialog');
  more.setAttribute('aria-expanded', String(sheet?.serverId === server.id));
  more.append(svg('<svg viewBox="0 0 24 24" aria-hidden="true"><circle cx="5" cy="12" r="1.6"/><circle cx="12" cy="12" r="1.6"/><circle cx="19" cy="12" r="1.6"/></svg>'));

  onLongPress(meta, () => openSheet(server, ctx));
  meta.addEventListener('pointerdown', () => preconnect(server.url, true));
  meta.addEventListener('click', () => {
    if (busy) return;
    const idleMore = [...more.childNodes];
    const idleSub = [...sub.childNodes];
    void act({
      ui: {
        step: () => {},
        restore: () => {
          row.removeAttribute('aria-busy');
          more.replaceChildren(...idleMore);
          sub.replaceChildren(...idleSub);
        },
      },
      run: async (step) => {
        row.setAttribute('aria-busy', 'true');
        more.replaceChildren(spinner());
        sub.replaceChildren('Opening…');
        step(`Opening ${server.name}…`);
        showSplash(server.name);
        await ServerConfig.connect({ id: server.id });
      },
      opening: server.name,
      fallback: `Couldn't open ${server.name}.`,
      error: (message) => {
        rowError = { id: server.id, text: message };
        renderRowError(row, message);
      },
    });
  });

  const head = h('div', 'server-head');
  head.append(meta, more);
  row.append(head);
  if (rowError?.id === server.id) renderRowError(row, rowError.text);
  return row;
}

function renderRowError(row: HTMLLIElement, text: string) {
  const alert = h('p', 'alert', text);
  alert.setAttribute('role', 'alert');
  row.append(alert);
}

// ---------- connection warm-up ----------

// Opening a server spends its first round trips on DNS, TCP and TLS. On
// Android a preconnect from here does that while the list is on screen, and
// the socket outlives the activity restart: measured, the server's document
// arrives on it. iOS WebKit opens the sockets but never uses them for the
// navigation (partitioned by top-level site, it appears), so it's off there.
// Credentialed, like the navigation, so no `crossorigin`.
const preconnects = new Map<string, HTMLLinkElement>();
function preconnect(url: string, again = false) {
  if (!WARM_UP) return;
  let origin: string;
  try {
    origin = new URL(url).origin;
  } catch {
    return;
  }
  const old = preconnects.get(origin);
  if (old && !again) return;
  // A fresh element re-issues the hint: an idle socket may have closed.
  old?.remove();
  const link = document.createElement('link');
  link.rel = 'preconnect';
  link.href = origin;
  document.head.append(link);
  preconnects.set(origin, link);
}

// ---------- options sheet: chat's .action-sheet ----------

const ICONS = {
  link: '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M10 13a5 5 0 0 0 7.5.5l3-3a5 5 0 0 0-7-7l-1.7 1.7"/><path d="M14 11a5 5 0 0 0-7.5-.5l-3 3a5 5 0 0 0 7 7l1.7-1.7"/></svg>',
  rename: '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M12 20h9"/><path d="M16.5 3.5a2.1 2.1 0 0 1 3 3L7 19l-4 1 1-4Z"/></svg>',
  remove: '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M3 6h18M8 6V4h8v2M19 6l-1 14H6L5 6M10 11v6M14 11v6"/></svg>',
};

function sheetItem(label: string, icon: string, action: string, onClick: () => void, hint?: string, danger = false) {
  const item = button(`action-sheet-item${danger ? ' danger' : ''}`, '', onClick);
  item.dataset.action = action;
  const text = h('span', 'item-text');
  text.append(h('span', '', label));
  if (hint) text.append(h('span', 'item-hint', hint));
  item.append(svg(icon), text);
  return item;
}

function openSheet(server: ServerEntry, ctx: RowContext) {
  if (busy || sheet || splash) return;
  const moreKey = `more:${server.id}`;
  const host = hostOf(server);
  const sharesOrigin = ctx.shared.has(new URL(server.url).origin);
  const opensLinks = sharesOrigin && server.id === ctx.defaultId;

  const layer = h('div', 'sheet-layer');
  const scrim = h('div', 'sheet-scrim');
  const panel = h('div', 'action-sheet');
  panel.setAttribute('role', 'dialog');
  panel.setAttribute('aria-modal', 'true');
  panel.setAttribute('aria-labelledby', 'sheet-title');
  const grabber = h('div', 'sheet-grabber');
  grabber.setAttribute('aria-hidden', 'true');
  const head = h('div', 'sheet-head');
  const headText = h('div', 'sheet-head-text');
  const titleEl = h('div', 'sheet-title', server.name);
  titleEl.id = 'sheet-title';
  headText.append(titleEl, h('div', 'sheet-host', `${accountLabel(server)} · ${host}`));
  head.append(tile(server), headText);
  const alert = h('p', 'alert');
  alert.setAttribute('role', 'alert');
  alert.hidden = true;
  const body = h('div', 'sheet-stack');
  // No Cancel card, as chat: swipe down, tap outside or Escape. This one is for assistive tech.
  const closeButton = button('sr-only', 'Close', () => void dismiss());
  panel.append(grabber, head, alert, body, closeButton);
  layer.append(scrim, panel);

  const dismiss = async () => {
    if (busy) return;
    await closeSheet();
    focusKey(moreKey);
  };
  /** Closes and reloads the list, landing on `focus`. */
  const finish = async (focus: string) => {
    await closeSheet();
    pendingFocus = focus;
    await refresh();
  };
  const failed = (text: string) => showAlert(alert, text);

  const showMain = (returnTo?: 'rename' | 'remove') => {
    const groups: HTMLElement[] = [];
    const first = h('div', 'action-sheet-group');
    if (sharesOrigin) {
      first.append(sheetItem(
        opensLinks ? 'Stop opening links here' : 'Open links here',
        ICONS.link,
        'links',
        () => void act({
          run: async () => {
            await ServerConfig.setDefault({ id: opensLinks ? null : server.id });
            await finish(moreKey);
          },
          fallback: "Couldn't save that change.",
          error: failed,
        }),
        opensLinks ? `${host} links will ask which account to use.` : `${host} links open with this account.`,
      ));
    }
    first.append(sheetItem('Rename', ICONS.rename, 'rename', showRename));
    const second = h('div', 'action-sheet-group');
    second.append(sheetItem('Remove', ICONS.remove, 'remove', showRemove, undefined, true));
    groups.push(first, second);
    body.replaceChildren(...groups);
    const target = returnTo ? body.querySelector<HTMLElement>(`[data-action="${returnTo}"]`) : body.querySelector<HTMLElement>('button');
    target?.focus();
  };

  const showRename = () => {
    alert.hidden = true;
    const form = h('form', 'sheet-stack');
    const field = h('div', 'field');
    const input = h('input', 'field-control');
    input.id = 'sheet-name';
    input.value = server.name;
    input.placeholder = ' ';
    input.maxLength = 64;
    input.autocomplete = 'off';
    input.setAttribute('autocapitalize', 'words');
    input.setAttribute('enterkeyhint', 'done');
    const label = h('label', 'field-label', 'Name');
    label.htmlFor = input.id;
    field.append(input, label);
    const save = h('button', 'primary', 'Save');
    save.type = 'submit';
    // Disabled also stops Return from submitting a blank name.
    const update = () => { save.disabled = !input.value.trim(); };
    input.addEventListener('input', update);
    update();
    const actions = h('div', 'sheet-actions');
    actions.append(button('btn-outline', 'Cancel', () => showMain('rename')), save);
    form.append(field, actions);
    form.addEventListener('submit', (event) => {
      event.preventDefault();
      const name = input.value.trim();
      if (!name || busy) return;
      void act({
        ui: buttonWorking(save, 'Save'),
        run: async () => {
          await ServerConfig.rename({ id: server.id, name });
          await finish(moreKey);
        },
        fallback: "Couldn't rename that server.",
        error: failed,
      });
    });
    body.replaceChildren(form);
    input.focus();
    input.select();
  };

  const showRemove = () => {
    alert.hidden = true;
    const remove = button('btn-danger', 'Remove', () => {
      // The row is about to go: land on its neighbour, or "+"/the cards.
      const row = serversEl.querySelector(`[data-focus="meta:${CSS.escape(server.id)}"]`)?.closest('li');
      const neighbour = row?.nextElementSibling ?? row?.previousElementSibling;
      const next = neighbour?.querySelector<HTMLElement>('.meta')?.dataset.focus ?? ADD_FOCUS;
      void act({
        ui: buttonWorking(remove, 'Removing…'),
        run: async () => {
          await ServerConfig.remove({ id: server.id });
          await finish(next);
        },
        fallback: "Couldn't remove that server.",
        error: failed,
      });
    });
    // Focus lands on Cancel, not the destructive button.
    const cancel = button('btn-outline', 'Cancel', () => showMain('remove'));
    const stack = h('div', 'sheet-stack');
    stack.append(remove, cancel);
    body.replaceChildren(
      h('p', 'sheet-message', `Remove “${server.name}” from this device? You’ll be signed out of it here.`),
      stack,
    );
    cancel.focus();
  };

  // Only a tap that starts on the scrim: the finger that long-pressed a row is
  // still down when the sheet appears, and lifting it must not close it.
  let scrimPressed = false;
  scrim.addEventListener('pointerdown', () => { scrimPressed = true; });
  scrim.addEventListener('click', () => {
    if (scrimPressed) void dismiss();
    scrimPressed = false;
  });
  layer.addEventListener('keydown', (event) => {
    if (event.key === 'Escape') {
      event.preventDefault();
      void dismiss();
    }
  });
  dragToDismiss(layer, panel, [grabber, head], () => void dismiss());

  sheet = { layer, panel, alert, serverId: server.id };
  document.body.append(layer);
  wizard.inert = true;
  serversEl.querySelector(`[data-focus="${CSS.escape(moreKey)}"]`)?.setAttribute('aria-expanded', 'true');
  showMain();
}

/** Resolves once the sheet has animated out and left the DOM. */
function closeSheet(): Promise<void> {
  const current = sheet;
  if (!current) return Promise.resolve();
  sheet = null;
  wizard.inert = !!splash;
  for (const more of serversEl.querySelectorAll('.more')) more.setAttribute('aria-expanded', 'false');
  current.layer.classList.remove('dragging');
  current.layer.classList.add('closing');
  return new Promise((resolve) => {
    let done = false;
    const finish = () => {
      if (done) return;
      done = true;
      current.layer.remove();
      resolve();
    };
    current.panel.addEventListener('animationend', finish, { once: true });
    // animationend never fires when the page is hidden mid-close.
    window.setTimeout(finish, 260);
  });
}

/** Swipe the sheet down to close it, from its grabber or header. Transform only. */
function dragToDismiss(layer: HTMLElement, panel: HTMLElement, handles: HTMLElement[], close: () => void) {
  let start: number | null = null;
  let offset = 0;
  for (const handle of handles) {
    handle.addEventListener('pointerdown', (event) => {
      if (busy) return;
      start = event.clientY;
      offset = 0;
      handle.setPointerCapture(event.pointerId);
    });
    handle.addEventListener('pointermove', (event) => {
      if (start === null) return;
      offset = Math.max(0, event.clientY - start);
      if (offset > 0) layer.classList.add('dragging');
      panel.style.transform = `translateY(${offset}px)`;
    });
    const end = () => {
      if (start === null) return;
      start = null;
      if (offset > 80) {
        layer.style.setProperty('--sheet-drag', `translateY(${offset}px)`);
        panel.style.transform = '';
        close();
        return;
      }
      layer.classList.remove('dragging');
      panel.animate([{ transform: `translateY(${offset}px)` }, { transform: 'translateY(0)' }], {
        duration: matchMedia('(prefers-reduced-motion: reduce)').matches ? 0 : 200,
        easing: 'cubic-bezier(0.32, 0.72, 0, 1)',
      });
      panel.style.transform = '';
    };
    handle.addEventListener('pointerup', end);
    handle.addEventListener('pointercancel', end);
  }
}

// ---------- list ----------

let listed = false;
async function refresh() {
  let result: Awaited<ReturnType<typeof ServerConfig.list>>;
  try {
    result = await ServerConfig.list();
  } catch (error) {
    // E.g. iOS before the first unlock. The saved servers aren't gone, so no
    // first-run cards: connecting from those would add a duplicate.
    if (!listed) {
      headline.textContent = 'Your servers';
      tagline.textContent = '';
      serversSection.hidden = true;
      addSection.hidden = true;
    }
    errorEl.textContent = message(error, "Couldn't load your servers.");
    loadError.hidden = false;
    pendingFocus = null;
    return;
  } finally {
    document.documentElement.classList.remove('loading');
  }
  listed = true;
  loadError.hidden = true;

  const { servers, activeId, defaultId = null } = result;
  const hasServers = servers.length > 0;

  serversSection.hidden = !hasServers;
  // First run shows the connect cards straight away; after that they wait
  // behind "+".
  addSection.hidden = hasServers && !adding;
  headline.textContent = hasServers ? 'Choose a server' : 'Welcome';
  tagline.textContent = hasServers ? 'Tap one to open it, or hold it for options.' : 'Choose how you want to connect.';
  addHeading.textContent = hasServers ? 'Add a server' : 'Connect';

  // On first run, nudge toward the hosted option.
  if (!hasServers && !document.querySelector('.card.selected')) {
    selectCard(el('card-hosted'));
  }

  const counts = new Map<string, number>();
  for (const server of servers) {
    const origin = new URL(server.url).origin;
    counts.set(origin, (counts.get(origin) ?? 0) + 1);
  }
  const shared = new Set([...counts].filter(([, count]) => count > 1).map(([origin]) => origin));

  if (rowError && !servers.some((s) => s.id === rowError?.id)) rowError = null;
  // A refresh nobody asked to refocus (e.g. returning to the app) keeps focus where it was.
  const focused = document.activeElement;
  if (!pendingFocus && focused instanceof HTMLElement && serversEl.contains(focused)) {
    pendingFocus = focused.dataset.focus ?? null;
  }
  serversEl.replaceChildren(...servers.map((server) => renderServer(server, { activeId, defaultId, shared })));
  applyPendingFocus();
  // The last opened first: it's the likeliest tap. A few, not every row.
  const likely = [...servers].sort((a, b) => Number(b.id === activeId) - Number(a.id === activeId));
  for (const server of likely.slice(0, 3)) preconnect(server.url);
}

retryBtn.addEventListener('click', () => void refresh());
document.addEventListener('visibilitychange', () => {
  // Not mid-action or with the sheet up: re-rendering would drop the pending
  // state or a half-typed name.
  if (document.visibilityState !== 'visible' || busy || sheet) return;
  void refresh();
});
// History can bring this same document back (iOS edge swipe), still busy and
// under the splash from the connect that left it.
window.addEventListener('pageshow', (event) => {
  if (!event.persisted) return;
  hideSplash();
  void closeSheet();
  release();
  setAdding(false);
  void refresh();
});

void refresh();
