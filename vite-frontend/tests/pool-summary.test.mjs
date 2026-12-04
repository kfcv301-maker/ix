import { after, test } from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { mkdtempSync, writeFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, resolve, sep } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';

const frontend = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const temporary = mkdtempSync(resolve(tmpdir(), 'lunaris-pool-summary-'));
after(() => {
  if (!resolve(temporary).startsWith(resolve(tmpdir()) + sep)) throw new Error('Unsafe temporary path');
  rmSync(temporary, { recursive: true, force: true });
});
execFileSync(process.execPath, [resolve(frontend, 'node_modules/typescript/bin/tsc'),
  resolve(frontend, 'src/utils/pool-summary.ts'), '--outDir', temporary, '--target', 'ES2020',
  '--module', 'ES2020', '--moduleResolution', 'bundler', '--strict', '--skipLibCheck'], { cwd: frontend });
writeFileSync(resolve(temporary, 'package.json'), '{"type":"module"}');
const { summarizePool } = await import(pathToFileURL(resolve(temporary, 'pool-summary.js')).href);
const server = extra => ({ published: true, status: 'healthy', probe: { reporting: true },
  providerQuota: { remainingBytes: 100e9, running: true }, ...extra });

test('card counts report, DNS publication and serving separately', () => {
  const summary = summarizePool([server({}), server({ published: false }), server({ status: 'offline', probe: { reporting: false } })], 'synced');
  assert.deepEqual({ total: summary.total, online: summary.online, published: summary.published, serving: summary.serving },
    { total: 3, online: 2, published: 2, serving: 1 });
  assert.equal(summary.availableBytes, 100e9);
});

test('stale, suspended and unpublished quotas do not inflate confirmed available traffic', () => {
  const summary = summarizePool([server({}), server({ providerQuotaStale: true }),
    server({ providerQuota: { remainingBytes: 500e9, running: false } }), server({ published: false })], 'synced');
  assert.equal(summary.availableBytes, 100e9);
  assert.equal(summary.unknownQuota, 1);
});

test('missing data and unsynchronized DNS remain unverified instead of showing zero capacity', () => {
  assert.equal(summarizePool(undefined, 'synced').availableBytes, null);
  assert.equal(summarizePool([server({})], 'syncing').availableBytes, null);
  const pending = summarizePool([server({ published: null })], 'dns_error');
  assert.equal(pending.published, null);
  assert.equal(pending.serving, null);
  assert.equal(pending.online, 1);
  const missingPublication = summarizePool([server({ published: undefined })], 'synced');
  assert.equal(missingPublication.published, null);
  assert.equal(missingPublication.serving, null);
  assert.equal(missingPublication.availableBytes, null);
  assert.equal(summarizePool([server({ providerQuota: null })], 'synced').availableBytes, null);
  assert.equal(summarizePool([], 'synced').availableBytes, 0);
  assert.equal(summarizePool([], 'synced').serving, 0);
});
