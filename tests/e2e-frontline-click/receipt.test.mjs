import assert from 'node:assert/strict';
import { execFileSync, spawnSync } from 'node:child_process';
import { mkdirSync, mkdtempSync, writeFileSync, rmSync } from 'node:fs';
import { resolve, join } from 'node:path';
import test from 'node:test';
import { cases } from './flows.mjs';

test('release verification requires a full green run for the shipped tree', t => {
  mkdirSync('tmp', { recursive: true });
  const home = mkdtempSync(resolve('tmp/click-test-'));
  t.after(() => rmSync(home, { recursive: true }));
  const env = { ...process.env, HOME: home, USERPROFILE: home };
  const git = ref => execFileSync('git', ['rev-parse', ref], { encoding: 'utf8' }).trim();
  const sha = git('HEAD:web-admin');
  const dir = join(home, '.cretas', 'frontline-click', sha);
  mkdirSync(dir, { recursive: true });
  const file = join(dir, 'receipt.json');
  const verify = () => spawnSync(process.execPath, ['tests/e2e-frontline-click/run.mjs', '--verify'], { env }).status;
  assert.equal(verify(), 1);
  writeFileSync(file, '{');
  assert.equal(verify(), 1);
  const flows = cases.map(([name]) => ({ name, result: 0, ms: 100 }));
  const valid = { sha, mode: 'stage', stageCommit: git('HEAD'), flows, exit: 0 };
  for (const change of [{ exit: 1 }, { exit: 2 }, { sha: git('HEAD') }, { stageCommit: '' },
    { mode: '--mutation' }, { mode: '--web-only' }, { flows: [] }, { flows: flows.slice(1) }, { flows: flows.map(() => flows[0]) },
    { flows: flows.map(f => ({ ...f, result: 1 })) }]) {
    writeFileSync(file, JSON.stringify({ ...valid, ...change }));
    assert.equal(verify(), 1);
  }
  writeFileSync(file, JSON.stringify(valid));
  assert.equal(verify(), 0);
});
