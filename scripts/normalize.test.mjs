import assert from 'node:assert/strict';
import test from 'node:test';
// Node strips the types itself; normalize.ts has no imports.
import { normalize } from '../src/normalize.ts';

const rejects = (raw, pattern) => assert.throws(() => normalize(raw), pattern, raw);

test('bare hosts become https origins', () => {
  assert.equal(normalize('chat.example.com'), 'https://chat.example.com');
  assert.equal(normalize('  Chat.Example.COM  '), 'https://chat.example.com');
  assert.equal(normalize('HTTPS://chat.example.com/'), 'https://chat.example.com');
  assert.equal(normalize('chat.example.com:8443'), 'https://chat.example.com:8443');
  assert.equal(normalize('chat.example.com:443'), 'https://chat.example.com');
  assert.equal(normalize('[::1]:8443'), 'https://[::1]:8443');
  assert.equal(normalize('bücher.example'), 'https://xn--bcher-kva.example');
});

test('trailing slashes and empty ? or # are harmless', () => {
  assert.equal(normalize('chat.example.com//'), 'https://chat.example.com');
  assert.equal(normalize('chat.example.com/?'), 'https://chat.example.com');
  assert.equal(normalize('chat.example.com#'), 'https://chat.example.com');
});

test('a trailing dot is dropped', () => {
  assert.equal(normalize('chat.example.com.'), 'https://chat.example.com');
  assert.equal(normalize('https://chat.example.com.:8443/'), 'https://chat.example.com:8443');
  rejects('.', /valid address/);
  rejects('chat.example.com..', /valid address/);
});

test('paths, queries and fragments are refused, not dropped', () => {
  rejects('chat.example.com/hasht', /without a path/);
  rejects('chat.example.com/?invite=1', /without a path/);
  rejects('chat.example.com#channels', /without a path/);
});

test('only https', () => {
  rejects('http://chat.example.com', /https:\/\//);
  rejects('ftp://chat.example.com', /https:\/\//);
});

test('empty and unparseable input', () => {
  rejects('', /Enter your server/);
  rejects('   ', /Enter your server/);
  rejects('chat.example.com:port', /valid address/);
  rejects('https://', /valid address/);
});
