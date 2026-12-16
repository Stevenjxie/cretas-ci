import assert from 'node:assert/strict';
import { createRequire } from 'node:module';
import { execFileSync } from 'node:child_process';
import { mkdirSync, writeFileSync, renameSync, readFileSync } from 'node:fs';
import { homedir } from 'node:os';
import { join } from 'node:path';
import { randomUUID } from 'node:crypto';
import { connect } from 'node:net';
import { cases } from './flows.mjs';

const mode = process.argv[2] ?? 'stage';
const isolated = ['--web-only', '--mutation'].includes(mode);
const stage = 'http://127.0.0.1:13010';
const origin = isolated ? 'http://127.0.0.1:13051' : stage;
const started = Date.now();
const git = (...args) => execFileSync('git', args, { encoding: 'utf8' }).trim();
const sha = git('rev-parse', 'HEAD:web-admin');
const dir = join(homedir(), '.cretas', 'frontline-click', sha);
const file = join(dir, ['--mutation', '--unreachable'].includes(mode) ? mode.slice(2) + '.json' : 'receipt.json');
const receipt = { sha, mode, flows: [], exit: 2 };
const names = cases.map(([name]) => name);
assert(names.length && new Set(names).size === names.length);
function save() {
  writeFileSync(file + '.' + process.pid, JSON.stringify(receipt, null, 2));
  renameSync(file + '.' + process.pid, file);
}
function verify() {
  const r = JSON.parse(readFileSync(file, 'utf8'));
  assert(r.sha === sha && r.exit === 0 && Array.isArray(r.flows) && r.flows.length === names.length &&
    names.every((name, i) => r.flows[i].name === name && r.flows[i].result === 0 &&
      Number.isSafeInteger(r.flows[i].ms) && r.flows[i].ms > 0));
  assert(/^[0-9a-f]{40}$/.test(r.stageCommit));
  if (r.mode === '--web-only') {
    assert(/^[0-9a-f]{40}$/.test(r.webCommit) && git('rev-parse', r.webCommit + ':web-admin') === sha);
    assert(git('rev-parse', r.stageCommit + ':backend') === git('rev-parse', r.webCommit + ':backend'));
  } else assert(r.mode === 'stage' && git('rev-parse', r.stageCommit + ':web-admin') === sha);
}

async function health() {
  const get = async url => (await fetch(url, { redirect: 'error', signal: AbortSignal.timeout(5000) })).json();
  const web = await get((mode === '--unreachable' ? 'http://127.0.0.1:13052' : stage) + '/_stage/health');
  assert(mode !== '--unreachable', 'expected unused port 13052');
  assert(web.status === 'up' && /^[0-9a-f]{40}$/.test(web.sha), 'invalid stage');
  receipt.stageCommit ??= web.sha;
  assert(web.sha === receipt.stageCommit, 'stage changed during run');
  if (mode === '--web-only') {
    receipt.webCommit ??= git('rev-parse', web.sha + ':web-admin') === sha ? web.sha : git('rev-parse', 'HEAD');
    assert(git('rev-parse', web.sha + ':backend') === git('rev-parse', receipt.webCommit + ':backend'), 'wrong stage backend');
  } else assert(git('rev-parse', web.sha + ':web-admin') === sha, 'wrong stage web tree');
  assert(git('rev-parse', 'HEAD:web-admin') === sha, 'candidate changed');
  const ready = await get('http://127.0.0.1:11010/actuator/health/readiness');
  assert(ready.status === 'UP' && ready.components.db.status === 'UP', 'Java/database not ready');
  await new Promise((resolve, reject) => {
    const socket = connect(15436, '127.0.0.1', () => { socket.end(); resolve(); });
    socket.on('error', reject).setTimeout(3000, () => socket.destroy(Error('PG timeout')));
  });
}

let server;
async function main() {
  mkdirSync(dir, { recursive: true });
  save();
  await health();
  const password = process.env.STAGE_SMOKE_PASSWORD;
  assert(password, 'missing stage credential');
  if (isolated) {
    const { previewWeb } = await import('./preview.mjs');
    server = await previewWeb(mode === '--mutation');
    receipt.buildServeMs = Date.now() - started;
    await health();
  }
  const require = createRequire(new URL('../../web-admin/package.json', import.meta.url));
  const { chromium } = require('@playwright/test');
  const { performUiLogin } = require('../scripts/e2e/production-readonly/core/ui-login.js');
  const shots = join(dir, randomUUID());
  mkdirSync(shots);
  console.log(shots);
  const browser = await chromium.launch({ headless: false, args: ['--lang=zh-CN', '--window-size=1920,1080'] });
  try {
    const context = await browser.newContext({ baseURL: origin, locale: 'zh-CN', timezoneId: 'Asia/Shanghai',
      viewport: { width: 1920, height: 1080 }, serviceWorkers: 'block', recordVideo: { dir: shots } });
    await context.route('**/*', route => new URL(route.request().url()).origin === origin ? route.continue() : route.abort());
    await context.routeWebSocket('**/*', ws => ws.close());
    const login = await context.newPage();
    await login.goto('/login');
    try {
      await performUiLogin(login, { username: 'f006_admin', password, expectedUsername: 'f006_admin',
        expectedFactoryId: 'F006', expectedRole: 'factory_super_admin', requireFactoryResponseProof: true });
    } catch { throw Error('stage login failed'); }
    const token = await login.evaluate(() => localStorage.getItem('cretas_access_token'));
    assert(token, 'login incomplete');
    await login.close();
    async function api(path, data, method = data === undefined ? 'GET' : 'POST') {
      const url = new URL('/api/mobile/F006' + path, origin);
      assert(url.origin === origin && url.pathname.startsWith('/api/mobile/F006/'));
      const response = await context.request.fetch(url.href, { method, data, maxRedirects: 0,
        headers: { authorization: 'Bearer ' + token } });
      const json = await response.json();
      assert(response.ok() && json.success, path + ' HTTP ' + response.status());
      return json.data;
    }
    for (const [name, prepare, flow] of cases) {
      await health();
      const start = Date.now();
      const page = await context.newPage();
      page.setDefaultTimeout(8000);
      const shot = label => page.screenshot({ path: join(shots, name + '-' + label + '.png'), fullPage: true });
      let result = 2;
      try {
        const fixture = await prepare(api, 'QA-CLICK-' + sha.slice(0, 8) + '-' + randomUUID().slice(0, 8));
        result = 1;
        await flow({ page, api, fixture, shot });
        await shot('passed');
        result = 0;
      } catch (error) {
        const cause = error.message.split('\n').find(line => line.includes('intercepts pointer events'));
        console.error(name, error.message.split('\n')[0].slice(0, 200), cause?.trim() ?? '');
        await shot('failed').catch(() => {});
      } finally {
        await page.close();
        receipt.flows.push({ name, result, ms: Date.now() - start });
      }
    }
    await context.close();
  } finally { await browser.close(); }
  await health();
  receipt.exit = receipt.flows.length ? Math.max(...receipt.flows.map(f => f.result)) : 2;
}

if (process.argv.length > 3 || !['stage', '--verify', '--web-only', '--mutation', '--unreachable'].includes(mode)) {
  process.exitCode = 2;
} else if (mode === '--verify') {
  try { verify(); console.log('Frontline click PASS', sha); }
  catch { console.error('Missing or invalid frontline click receipt:', file); process.exitCode = 1; }
} else {
  try { await main(); }
  catch (error) { console.error(error.message.slice(0, 250)); receipt.exit = 2; }
  finally { await server?.close(); }
  receipt.totalMs = Date.now() - started;
  save();
  console.log(JSON.stringify(receipt));
  process.exitCode = receipt.exit;
}
