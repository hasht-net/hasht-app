// Pure, so scripts/normalize.test.mjs can import it without the Capacitor bridge.

/** Bare host → https://host origin. Throws on input no amount of guessing fixes. */
export function normalize(raw: string): string {
  const trimmed = raw.trim();
  if (!trimmed) throw new Error("Enter your server's address.");
  const invalid = "That doesn't look like a valid address.";
  let url: URL;
  try {
    url = new URL(/^[a-z][a-z\d+.-]*:\/\//i.test(trimmed) ? trimmed : `https://${trimmed}`);
  } catch {
    throw new Error(invalid);
  }
  // Chromium percent-encodes a space in a host instead of throwing.
  if (url.hostname.includes('%')) throw new Error(invalid);
  // Release Android blocks cleartext and iOS ATS only lets it reach local
  // addresses, so http would work for some people and not others.
  if (url.protocol !== 'https:') throw new Error('Hasht needs an https:// address.');
  // Only the origin is saved; dropping any of these silently would load the wrong thing.
  if (!/^\/*$/.test(url.pathname) || url.search || url.hash) {
    throw new Error('Enter just the server address, without a path, ? or #.');
  }
  // "host." is the same server, but its origin would never match links to "host".
  if (url.hostname.endsWith('.')) url.hostname = url.hostname.slice(0, -1);
  if (!url.hostname || url.hostname.endsWith('.')) throw new Error(invalid);
  return url.origin;
}
