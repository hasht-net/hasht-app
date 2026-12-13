// Keep in step with hasht-chat's frontend/src/avatarColor.ts (initials,
// PALETTE, colorFor), so a server's tile looks like chat's own avatars.

export function initials(name: string): string {
  const parts = name.trim().split(/\s+/).filter(Boolean);
  if (parts.length === 0) return '?';
  if (parts.length === 1) return parts[0].substring(0, 2).toUpperCase();
  return (parts[0][0] + parts[1][0]).toUpperCase();
}

// White initials clear 4.5:1 on every entry.
const PALETTE = ['#5865F2', '#CD3C8A', '#966F1F', '#1D874A', '#D9393C', '#30854B', '#9B59B6', '#007CBA'];

export function colorFor(seed: string): string {
  let hash = 0;
  for (let i = 0; i < seed.length; i++) {
    hash = (hash * 31 + seed.charCodeAt(i)) >>> 0;
  }
  return PALETTE[hash % PALETTE.length];
}
