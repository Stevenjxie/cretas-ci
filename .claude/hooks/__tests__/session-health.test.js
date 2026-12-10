#!/usr/bin/env node
// session-health.js 的 organizer 注入: 阴阳性对照, 跑真脚本 + 临时目录
'use strict';
const { spawnSync } = require('child_process');
const fs = require('fs');
const os = require('os');
const path = require('path');
const assert = require('assert');

const SCRIPT = path.join(__dirname, '..', 'session-health.js');
const REAL_SKILL = path.join(__dirname, '..', '..', 'skills', 'organizer', 'SKILL.md');
const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'session-health-'));
const home = path.join(tmp, 'home');
const store = path.join(tmp, 'store', 'acct', 'org');
fs.mkdirSync(home, { recursive: true });
fs.mkdirSync(store, { recursive: true });

function rec(cli, title) {
  fs.writeFileSync(path.join(store, `local_${cli}.json`), JSON.stringify({ sessionId: `local_${cli}`, cliSessionId: cli, title }));
}
function transcript(name, ctxTokens) {
  const p = path.join(tmp, name + '.jsonl');
  const line = JSON.stringify({ type: 'assistant', message: { usage: { input_tokens: 0, cache_creation_input_tokens: 0, cache_read_input_tokens: ctxTokens } } });
  fs.appendFileSync(p, line + '\n'); // 真实 transcript 只追加
  return p;
}
function run(sid, tp, ev = 'PostToolUse', skill = REAL_SKILL) {
  const r = spawnSync('node', [SCRIPT], {
    input: JSON.stringify({ session_id: sid, transcript_path: tp, hook_event_name: ev }),
    env: { ...process.env, HOME: home, USERPROFILE: home, CRETAS_CCD_SESSION_STORE: path.join(tmp, 'store'), CRETAS_ORGANIZER_SKILL: skill },
    encoding: 'utf8',
  });
  assert.strictEqual(r.status, 0, r.stderr);
  if (!r.stdout) return null;
  const o = JSON.parse(r.stdout).hookSpecificOutput;
  return o;
}

rec('org-1', 'Organizer｜降本｜第 3 任｜11-13');
rec('exec-1', '规则重整执行：xxx');
rec('org-2', 'Organizer｜降本｜第 4 任｜11-13');
rec('org-3', 'Organizer｜降本｜第 5 任｜11-13');

// 交接指令的标志串 (执行会话该有, organizer 不该有; Steve 2026-11-25「除非我提出来 不再交接」)
const HANDOFF_STEPS = ['交接写到', 'start_session 开新会话接手', 'get_session self', '老 organizer（交出方）'];
const hasHandoffSteps = (o) => HANDOFF_STEPS.some((k) => o.additionalContext.includes(k));

// T1 阳性: organizer 低于软线, 第一次调用注入「organizer 不交班」原文 (来自 SKILL), 不带交班步骤; 事件名跟随输入
const t1 = run('org-1', transcript('a', 100000));
assert(t1 && t1.hookEventName === 'PostToolUse', 'T1: organizer 首次应注入, 事件名 PostToolUse');
assert(t1.additionalContext.includes('organizer 不交班') && t1.additionalContext.includes('除非我提出来'), 'T1: 应带 SKILL 里「organizer 不交班」原文');
assert(!hasHandoffSteps(t1) && !t1.additionalContext.includes('没量到'), 'T1: organizer 不应拿到交班步骤, 且应截到原文而非兜底');

// T2 只注入一次
assert.strictEqual(run('org-1', transcript('a', 100000)), null, 'T2: 第二次不再注入');

// T3 阴性: 非 organizer 低于软线, 什么都不说
assert.strictEqual(run('exec-1', transcript('b', 100000)), null, 'T3: 执行会话不注入');

// T4 执行会话过软线: 只有原来的软线提醒, 不带 organizer 流程
const t4 = run('exec-1', transcript('b', 310000), 'UserPromptSubmit');
assert(t4 && t4.additionalContext.includes('软线 300K') && t4.additionalContext.includes('交接写到') && !t4.additionalContext.includes('organizer 不交班'), 'T4: 执行会话照旧拿交接提醒, 不带 organizer 条');

// T5 organizer 过软线 / 硬线: 只重申不交班, 不给交接步骤 (12-10 降本41 照旧版提示开了第 42 任)
run('org-2', transcript('c', 100000));
const t5s = run('org-2', transcript('c', 310000));
assert(t5s && t5s.additionalContext.includes('软线 300K') && t5s.additionalContext.includes('organizer 不交班'), 'T5: organizer 过软线应重申不交班');
assert(!hasHandoffSteps(t5s), 'T5: organizer 过软线不应拿到交接步骤');
const t5 = run('org-2', transcript('c', 410000));
assert(t5 && t5.additionalContext.includes('硬线 400K') && t5.additionalContext.includes('organizer 不交班'), 'T5: organizer 过硬线应重申不交班');
assert(!hasHandoffSteps(t5), 'T5: organizer 过硬线不应拿到交接步骤');
// T5b 阴性: organizer 过硬线后又涨 35K 且没有交接文件 -> 不做「还没看到交接文件」回读
const t5b = run('org-2', transcript('c', 445000));
assert(t5b === null || !t5b.additionalContext.includes('还没看到交接文件'), 'T5b: organizer 不催交接文件');

// T6 没量到: SKILL 读不到时明说, 且仍给出现行口径, 不静默
const t6 = run('org-3', transcript('d', 100000), 'SessionStart', path.join(tmp, 'nope.md'));
assert(t6 && /没量到/.test(t6.additionalContext) && t6.additionalContext.includes('除非我提出来') && t6.hookEventName === 'SessionStart', 'T6: 截不到要说没量到并给出口径');

// 过硬线后的交接回读
const hdir = path.join(home, '.claude', 'context-handoff', 'handoff');
fs.mkdirSync(hdir, { recursive: true });
const stateOf = (sid) => JSON.parse(fs.readFileSync(path.join(home, '.claude', 'context-handoff', 'health', sid + '.json'), 'utf8'));
rec('exec-2', '执行线 2');
rec('exec-3', '执行线 3');
rec('exec-4', '执行线 4');

// T7 阳性: 过硬线后又涨 35K, handoff/ 里只有硬线前的旧文件 (阴性干扰) -> 回读提醒一次, 再涨不重复
const old = path.join(hdir, 'old-batch.md');
fs.writeFileSync(old, 'x');
const past = new Date(Date.now() - 3600 * 1000);
fs.utimesSync(old, past, past);
run('exec-2', transcript('e', 100000));
const t7a = run('exec-2', transcript('e', 410000));
assert(t7a && t7a.additionalContext.includes('硬线 400K'), 'T7: 先拿到硬线提醒');
assert.strictEqual(run('exec-2', transcript('e', 420000)), null, 'T7: 涨不到 30K 不回读提醒');
const t7b = run('exec-2', transcript('e', 445000));
assert(t7b && t7b.additionalContext.includes('还没看到交接文件'), 'T7: 涨 35K 无新交接应回读提醒');
assert.strictEqual(run('exec-2', transcript('e', 470000)), null, 'T7: 回读提醒只说一次');

// T8 阴性: 硬线后写了交接 (按批次名, 不是 sid 名) -> 不提醒, 状态记 handoffSeenAt
run('exec-3', transcript('f', 100000));
run('exec-3', transcript('f', 410000));
fs.writeFileSync(path.join(hdir, '20261113-some-batch.md'), 'handoff');
assert.strictEqual(run('exec-3', transcript('f', 445000)), null, 'T8: 已写交接 (任意名) 不提醒');
assert(stateOf('exec-3').handoffSeenAt > 0, 'T8: 状态里应记下看到交接的时间');

// T9 变异对照: 交接文件 mtime 早于硬线 -> 不算写了
run('exec-4', transcript('g', 100000));
run('exec-4', transcript('g', 410000));
const f9 = path.join(hdir, '20261113-some-batch.md');
fs.utimesSync(f9, past, past);
const t9 = run('exec-4', transcript('g', 445000));
assert(t9 && t9.additionalContext.includes('还没看到交接文件'), 'T9: 硬线之前的交接不算');

// ---- 交班遗留扫描 (2026-11-18: 被接手的 BP 协调会话标题不是 Organizer｜, 一直置顶没归档) ----
function recX(cli, fields) {
  fs.writeFileSync(path.join(store, `local_${cli}.json`), JSON.stringify({ sessionId: `local_${cli}`, cliSessionId: cli, ...fields }));
}
function runScan(sid, tp) {
  process.env.CRETAS_LEFTOVER_SCAN_MS = '-1'; // 测试里每次都扫
  try { return run(sid, tp); } finally { delete process.env.CRETAS_LEFTOVER_SCAN_MS; }
}
const ago = (h) => Date.now() - h * 3600 * 1000;
const has = (o, s) => !!(o && o.additionalContext.includes(s));

// T10 阳性 B: 现任 organizer 的前任标题不是 Organizer｜、没归档、空闲 2 小时 -> 报出前任 id
recX('coord-old', { title: '产品与传统软件对比研究', isArchived: false, lastActivityAt: ago(2) });
recX('org-bp', { title: 'Organizer｜BP 对比 deck｜第 2 任｜11-18', spawnedFrom: { sessionId: 'local_coord-old' } });
const t10 = runScan('org-bp', transcript('h', 100000));
assert(has(t10, '[organizer] 交班遗留:') && has(t10, 'local_coord-old') && has(t10, '前任'), 'T10: 应报出没归档的前任');
assert(has(t10, 'organizer 不交班') && !hasHandoffSteps(t10), 'T10: 首次带不交班原文, 不带交班步骤');

// T11 名单没变 -> 不重复说
assert.strictEqual(runScan('org-bp', transcript('h', 100000)), null, 'T11: 名单不变不重复');

// T12 阳性 A: 标题已改「[已交班…」但没归档 -> 名单变了, 再说一次, 两个都在
recX('org-old', { title: '[已交班→第 6 任] Organizer｜降本｜第 5 任｜11-15', isArchived: false, lastActivityAt: ago(1) });
const t12 = runScan('org-bp', transcript('h', 100000));
assert(has(t12, 'local_org-old') && has(t12, '已改名交班') && has(t12, 'local_coord-old'), 'T12: 名单变了要再报, 含两类');

// T13 阴性: 两个都归档了 -> 不说
recX('coord-old', { title: '产品与传统软件对比研究', isArchived: true, lastActivityAt: ago(2) });
recX('org-old', { title: '[已交班→第 6 任] Organizer｜降本｜第 5 任｜11-15', isArchived: true, lastActivityAt: ago(1) });
assert.strictEqual(runScan('org-bp', transcript('h', 100000)), null, 'T13: 都归档了不报');
assert.strictEqual(stateOf('org-bp').leftoverKey, '', 'T13: 扫到的名单应为空 (不是靠「名单没变不重复」静音)');

// T14 阴性: 前任标题仍是 Organizer｜ (交班进行中) / 前任刚活动过 -> 不报
recX('org-a5', { title: 'Organizer｜意图｜第 5 任｜11-18', isArchived: false, lastActivityAt: ago(3) });
recX('org-a6', { title: 'Organizer｜意图｜第 6 任｜11-18', spawnedFrom: { sessionId: 'local_org-a5' } });
recX('coord-busy', { title: '某协调会话', isArchived: false, lastActivityAt: Date.now() });
recX('org-c2', { title: 'Organizer｜C｜第 2 任｜11-18', spawnedFrom: { sessionId: 'local_coord-busy' } });
const t14 = runScan('org-a6', transcript('i', 100000));
assert(t14 && !has(t14, '[organizer] 交班遗留:'), 'T14: 交班进行中/前任刚活动 不报 (只有不交班原文)');

// T15 阴性: 执行会话不扫
recX('coord-old2', { title: '旧协调', isArchived: false, lastActivityAt: ago(5) });
recX('exec-x', { title: '执行线 x', spawnedFrom: { sessionId: 'local_coord-old2' } });
assert.strictEqual(runScan('exec-x', transcript('j', 100000)), null, 'T15: 执行会话不扫遗留');

fs.rmSync(tmp, { recursive: true, force: true });
console.log('session-health: 15/15 passed');
