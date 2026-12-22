// Run by ConnectionFormScriptTest, or by hand: node --test src/test/js/
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { test } from 'node:test';

// As a data: URL it loads as a module in every Node version, without a package.json.
const source = await readFile(new URL('../../main/resources/ui/connection.js', import.meta.url), 'base64');
const { addressDiffers, defaultPort, schemaList, typeOf } = await import('data:text/javascript;base64,' + source);

test('the database is no schema on PostgreSQL', () => {
  assert.deepEqual(schemaList('postgres', 'app', ['public']), ['public']);
  assert.deepEqual(schemaList('postgres', 'app', []), []);
});

test('public comes first in a new PostgreSQL list, and a saved order stays', () => {
  assert.deepEqual(schemaList('postgres', 'app', ['archive', 'public', 'sales']), ['public', 'archive', 'sales']);
  assert.deepEqual(schemaList('postgres', 'app', ['public', 'sales'], ['sales', 'public']), ['sales', 'public']);
  assert.deepEqual(schemaList('postgres', 'app', ['audit', 'public', 'sales'], ['sales', 'old']), ['sales', 'audit', 'public']);
});

test('the default database is always allowed on MySQL', () => {
  assert.deepEqual(schemaList('mysql', 'shop', ['crm']), ['shop', 'crm']);
  assert.deepEqual(schemaList('mysql', 'shop', ['crm', 'shop']), ['crm', 'shop']);
  assert.deepEqual(schemaList('mysql', 'shop', []), []);
});

test('types and ports', () => {
  assert.equal(typeOf({ type: 'PostgreSQL' }), 'postgres');
  assert.equal(typeOf({}), 'mysql');
  assert.equal(typeOf({ type: 'mariadb' }), 'mysql');
  assert.equal(defaultPort('postgres'), 5432);
});

test('another type is another address, also behind the same tunnel', () => {
  const tunnel = { tunnel: 'ssh -L {port}:db:1 h', user: 'u' };
  assert.equal(addressDiffers({ ...tunnel, type: 'mysql' }, { ...tunnel, type: 'postgres' }), true);
  assert.equal(addressDiffers({ ...tunnel, type: 'postgresql' }, { ...tunnel, type: 'postgres' }), false);
  const direct = { type: 'postgres', host: 'db', user: 'u' };
  assert.equal(addressDiffers(direct, { ...direct, port: 5432 }), false);
  assert.equal(addressDiffers(direct, { ...direct, port: 5433 }), true);
  assert.equal(addressDiffers(direct, { ...direct, host: 'DB' }), false);
  assert.equal(addressDiffers(direct, { ...direct, user: 'v' }), true);
});
